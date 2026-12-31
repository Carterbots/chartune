package com.chartune.walk

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.UUID

/** The service and WalkViewModel share the main thread and process. Never restart
 * playback or recording from a stale notification: only live sessions accept controls. */
class WalkForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val walk = current
        if (walk == null) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == walk.startAction) {
            if (walk.foreground) return START_NOT_STICKY
            try {
                val notification = walk.notification()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val types = if (walk.recording) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                        else ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    startForeground(NOTIFICATION_ID, notification, types)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                walk.foreground = true
            } catch (_: RuntimeException) {
                // Permission or foreground eligibility can change after start() returns.
                walk.close()
                walk.onStartFailed()
                return START_NOT_STICKY
            }
            walk.onStarted()
        } else {
            walk.handle(intent?.action)
        }
        return START_NOT_STICKY
    }

    internal class Session(
        private val context: Context,
        private val title: String,
        private val pause: () -> Unit,
        private val resume: (() -> Unit)?,
        val onStarted: () -> Unit = {},
        val onStartFailed: () -> Unit,
    ) : AutoCloseable {
        // A track session only supports stopping; it never owns media playback.
        val recording: Boolean get() = resume == null
        private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        private var paused = false
        private var waiting = false
        val startAction = newAction()
        private var action = newAction()
        internal var foreground = false

        fun start() {
            check(current == null) { "已有行走或录轨正在进行" }
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "行走和录轨", NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "空间音乐行走播放或创作录轨进行中" })
            current = this
            try {
                ContextCompat.startForegroundService(context,
                    Intent(context, WalkForegroundService::class.java).setAction(startAction))
            } catch (error: RuntimeException) {
                current = null
                throw error
            }
        }

        fun update(paused: Boolean, waiting: Boolean) {
            if (current !== this || (this.paused == paused && this.waiting == waiting)) return
            this.paused = paused
            this.waiting = waiting
            action = newAction()
            // Updating the existing notification must not start another location
            // service from a background audio focus callback.
            if (foreground && manager.areNotificationsEnabled()) {
                try {
                    manager.notify(NOTIFICATION_ID, notification())
                } catch (_: SecurityException) {
                    // Notification permission can change while the walk is active.
                }
            }
        }

        internal fun handle(received: String?) {
            if (received != action) return
            if (resume != null && paused && !waiting) resume() else pause()
        }

        // PendingIntent identity includes action, not extras. Each transition
        // invalidates queued taps, including taps from previous walks.
        private fun newAction() = "com.chartune.walk.CONTROL.${UUID.randomUUID()}"

        internal fun notification(): Notification {
            val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE)
            val control = PendingIntent.getService(context, 1,
                Intent(context, WalkForegroundService::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE)
            val (message, label) = when {
                recording -> "正在记录路线 · 锁屏后继续采集定位" to "停止录轨"
                waiting -> "音频被打断 · 焦点恢复后自动继续" to "保持暂停"
                paused -> "行走已暂停 · 计时继续，导出保留静音" to "继续行走"
                else -> "请收起手机，把眼睛留给风景" to "暂停行走"
            }
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_map)
                .setContentTitle(title)
                .setContentText(message)
                .addAction(0, label, control)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build()
        }

        override fun close() {
            if (current !== this) return
            current = null
            context.stopService(Intent(context, WalkForegroundService::class.java))
        }
    }

    companion object {
        private const val CHANNEL_ID = "chartune_walk"
        private const val NOTIFICATION_ID = 1001
        private var current: Session? = null
    }
}
