package com.chartune.walk

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.math.log10
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Records one Echo take: 3-10 seconds of mono WAV (44.1 kHz, 16-bit
 * linear PCM), mirroring iOS EchoRecorder. AudioRecord is the
 * platform API that yields raw PCM, so the WAV container is written
 * by hand; the format matches what the server accepts ("wav") and
 * what iOS uploads, keeping one audio format across platforms.
 * Files land in filesDir/echo-drafts/ until uploaded or discarded.
 *
 * Engine coordination: the caller ducks libctune's master gain to
 * 0.12 while recording (EchoController), so the music neither
 * bleeds into the take nor masks the walker's voice; the engine
 * itself keeps rendering through Oboe.
 */
class EchoRecorder(context: Context) {

    sealed class RecorderException(message: String) : IOException(message) {
        class PermissionDenied :
            RecorderException("需要麦克风权限才能录制回声，请在系统设置中允许")

        class AlreadyRecording : RecorderException("正在录制中")

        class RecorderFailed : RecorderException("录音启动失败")

        class TooShort : RecorderException("回声至少要录 3 秒，再多说一句吧")
    }

    data class RecorderState(
        val isRecording: Boolean = false,
        val elapsedMs: Long = 0L,
        /** Normalized input level 0..1 for the level meter. */
        val level: Float = 0f,
    )

    private val appContext = context.applicationContext

    private val _state = MutableStateFlow(RecorderState())
    val state: StateFlow<RecorderState> = _state.asStateFlow()

    /** Called on the recording thread when the 10-second cap stops
     * the take automatically; hop to the main thread in the handler. */
    var onAutoStop: ((file: File, durationMs: Long) -> Unit)? = null

    private var audioRecord: AudioRecord? = null
    private var recordingThread: Thread? = null
    private var currentFile: File? = null
    private var startedAtUtcMs: Long = 0L

    @Volatile
    private var stopRequested = false

    @Volatile
    private var cancelRequested = false

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

    fun draftsDirectory(): File =
        File(appContext.filesDir, "echo-drafts").apply { mkdirs() }

    /**
     * Start recording. Throws [RecorderException.PermissionDenied]
     * when RECORD_AUDIO is missing; the UI requests it first
     * (runtime permission, declared in AndroidManifest).
     */
    fun start() {
        if (_state.value.isRecording) throw RecorderException.AlreadyRecording()
        if (!hasPermission()) throw RecorderException.PermissionDenied()

        val minBufferBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufferBytes <= 0) throw RecorderException.RecorderFailed()
        val bufferBytes = maxOf(minBufferBytes, SAMPLE_RATE_HZ) // ~0.5 s

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes,
            )
        } catch (e: SecurityException) {
            throw RecorderException.PermissionDenied()
        } catch (e: IllegalArgumentException) {
            throw RecorderException.RecorderFailed()
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw RecorderException.RecorderFailed()
        }

        val file = File(
            draftsDirectory(),
            "echo-${System.currentTimeMillis()}.wav",
        )
        audioRecord = record
        currentFile = file
        stopRequested = false
        cancelRequested = false
        startedAtUtcMs = System.currentTimeMillis()
        _state.value = RecorderState(isRecording = true)

        try {
            record.startRecording()
        } catch (e: IllegalStateException) {
            teardown()
            throw RecorderException.RecorderFailed()
        }
        recordingThread = Thread({ recordingLoop(record, file) }, "echo-recorder")
            .apply {
                isDaemon = true
                start()
            }
    }

    /**
     * Stop and return the take. Throws [RecorderException.TooShort]
     * (and deletes the file) when the walker stopped before the
     * server's 3-second minimum, so an unregistrable Echo never
     * reaches upload. Blocks until the WAV header is finalized.
     */
    fun stop(): Pair<File, Long> {
        val file = currentFile ?: throw RecorderException.RecorderFailed()
        val durationMs = currentDurationMs()
        stopRequested = true
        joinRecordingThread()
        teardown()
        if (durationMs < EchoProximity.MIN_DURATION_MS) {
            file.delete()
            throw RecorderException.TooShort()
        }
        return file to minOf(durationMs, EchoProximity.MAX_DURATION_MS)
    }

    fun cancel() {
        cancelRequested = true
        stopRequested = true
        joinRecordingThread()
        currentFile?.delete()
        teardown()
    }

    private fun currentDurationMs(): Long =
        System.currentTimeMillis() - startedAtUtcMs

    private fun joinRecordingThread() {
        val thread = recordingThread ?: return
        if (thread !== Thread.currentThread()) {
            thread.join(JOIN_TIMEOUT_MS)
        }
        recordingThread = null
    }

    private fun teardown() {
        audioRecord?.let { record ->
            runCatching { record.stop() }
            record.release()
        }
        audioRecord = null
        currentFile = null
        _state.value = RecorderState()
    }

    /**
     * PCM pump: read shorts, append little-endian bytes after a
     * placeholder WAV header, patch the header sizes at the end.
     * Runs until stop/cancel or the 10-second cap.
     */
    private fun recordingLoop(record: AudioRecord, file: File) {
        var totalPcmBytes = 0L
        var autoStopped = false
        try {
            RandomAccessFile(file, "rw").use { out ->
                out.setLength(0)
                out.write(ByteArray(WAV_HEADER_BYTES)) // patched below
                val buffer = ShortArray(READ_CHUNK_SAMPLES)
                val byteBuffer = ByteArray(READ_CHUNK_SAMPLES * 2)
                while (!stopRequested) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read <= 0) {
                        if (read == AudioRecord.ERROR_INVALID_OPERATION ||
                            read == AudioRecord.ERROR_BAD_VALUE
                        ) {
                            break
                        }
                        continue
                    }
                    for (i in 0 until read) {
                        val sample = buffer[i].toInt()
                        byteBuffer[i * 2] = (sample and 0xFF).toByte()
                        byteBuffer[i * 2 + 1] =
                            ((sample shr 8) and 0xFF).toByte()
                    }
                    out.write(byteBuffer, 0, read * 2)
                    totalPcmBytes += read * 2L
                    val elapsedMs = currentDurationMs()
                    _state.value = RecorderState(
                        isRecording = true,
                        elapsedMs = minOf(
                            elapsedMs,
                            EchoProximity.MAX_DURATION_MS,
                        ),
                        level = levelOf(buffer, read),
                    )
                    if (elapsedMs >= EchoProximity.MAX_DURATION_MS) {
                        autoStopped = true
                        break
                    }
                }
                writeWavHeader(out, totalPcmBytes)
            }
        } catch (e: IOException) {
            // Disk failure mid-take: drop the partial file; the UI
            // surfaces the missing draft as a recording failure.
            file.delete()
        } finally {
            runCatching { record.stop() }
        }
        if (autoStopped && !cancelRequested) {
            val durationMs = EchoProximity.MAX_DURATION_MS
            teardown()
            onAutoStop?.invoke(file, durationMs)
        }
    }

    /** RMS level mapped from the useful -50..0 dBFS range to 0..1,
     * matching the iOS meter curve. */
    private fun levelOf(buffer: ShortArray, count: Int): Float {
        if (count <= 0) return 0f
        var sumSquares = 0.0
        for (i in 0 until count) {
            val normalized = buffer[i] / 32768.0
            sumSquares += normalized * normalized
        }
        val rms = sqrt(sumSquares / count)
        if (rms <= 0.0) return 0f
        val dbfs = 20.0 * log10(rms)
        return ((dbfs + 50.0) / 50.0).coerceIn(0.0, 1.0).toFloat()
    }

    private fun writeWavHeader(out: RandomAccessFile, pcmBytes: Long) {
        val byteRate = SAMPLE_RATE_HZ * CHANNELS * BITS_PER_SAMPLE / 8
        val blockAlign = CHANNELS * BITS_PER_SAMPLE / 8
        out.seek(0)
        out.writeBytes("RIFF")
        out.writeIntLe((36 + pcmBytes).toInt())
        out.writeBytes("WAVE")
        out.writeBytes("fmt ")
        out.writeIntLe(16) // PCM fmt chunk size
        out.writeShortLe(1) // audio format: PCM
        out.writeShortLe(CHANNELS)
        out.writeIntLe(SAMPLE_RATE_HZ)
        out.writeIntLe(byteRate)
        out.writeShortLe(blockAlign)
        out.writeShortLe(BITS_PER_SAMPLE)
        out.writeBytes("data")
        out.writeIntLe(pcmBytes.toInt())
    }

    private fun RandomAccessFile.writeIntLe(value: Int) {
        write(value and 0xFF)
        write((value shr 8) and 0xFF)
        write((value shr 16) and 0xFF)
        write((value shr 24) and 0xFF)
    }

    private fun RandomAccessFile.writeShortLe(value: Int) {
        write(value and 0xFF)
        write((value shr 8) and 0xFF)
    }

    companion object {
        const val SAMPLE_RATE_HZ = 44_100
        private const val CHANNELS = 1
        private const val BITS_PER_SAMPLE = 16
        private const val WAV_HEADER_BYTES = 44
        private const val READ_CHUNK_SAMPLES = 2_205 // 50 ms
        private const val JOIN_TIMEOUT_MS = 2_000L
    }
}
