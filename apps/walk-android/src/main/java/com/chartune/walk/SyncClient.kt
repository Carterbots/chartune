package com.chartune.walk

import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONException
import org.json.JSONObject

/**
 * Multiplayer sync client (SPEC 5.2):
 * wss://<host>/ws/sync?room_id=<id>&token=<jwt>, JSON peer_state
 * messages with WGS-84 lat/lng and UTC millisecond timestamps.
 *
 * WebSocket implementation choice: Android's platform APIs include no
 * WebSocket client (java.net.http.WebSocket is desktop JDK only and
 * HttpURLConnection cannot upgrade), and SPEC's locked stack names a
 * WebSocket library only for the Go server. OkHttp is therefore the
 * single minimal client dependency outside the locked stack, used
 * exclusively here; it provides RFC 6455 framing, TLS and ping/pong
 * heartbeat (20 s, matching the server) without hand-rolling a
 * protocol implementation. This deviation is declared in
 * build.gradle.kts and should be folded into SPEC at next revision.
 */
class SyncClient(
    private val syncWsUrl: String = BuildConfig.SYNC_WS_URL,
    private val onPeerState: (PeerState?) -> Unit,
    private val onConnectionChanged: (Boolean) -> Unit,
) {
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(HEARTBEAT_SECONDS, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // long-lived socket
        .build()

    // Join/leave, listener delivery and the retry timer all run on main. Even
    // a synchronous failure is processed after newWebSocket installs its handle.
    private val main = Handler(Looper.getMainLooper())
    private var webSocket: WebSocket? = null
    private var retry: Runnable? = null
    private var retryDelayMs = INITIAL_RETRY_MS
    private val expirePeer = Runnable { onPeerState(null) }
    // Capture one token on the socket thread; null means paused. Replacing it
    // invalidates even reports that have already been posted to main.
    private class PeerWindow(val resumedAtUtcMs: Long? = null)
    @Volatile private var peerWindow: PeerWindow? = PeerWindow()

    @MainThread
    fun setPeerDeliveryPaused(paused: Boolean) {
        peerWindow = if (paused) null else PeerWindow(System.currentTimeMillis())
        main.removeCallbacks(expirePeer)
    }

    @get:MainThread
    var isConnected: Boolean = false
        private set

    @MainThread
    fun connect(roomId: String, token: String) {
        require(roomId.isNotBlank()) { "room_id must not be blank" }
        require(token.isNotBlank()) { "token must not be blank" }
        disconnect()
        val url = "$syncWsUrl?room_id=${BackendHttp.encodeQueryValue(roomId)}" +
            "&token=${BackendHttp.encodeQueryValue(token)}"
        val request = Request.Builder().url(url).build()
        webSocket = httpClient.newWebSocket(request, listener)
    }

    @MainThread
    fun disconnect() {
        peerWindow = PeerWindow()
        main.removeCallbacks(expirePeer)
        retry?.let { main.removeCallbacks(it) }
        retry = null
        retryDelayMs = INITIAL_RETRY_MS
        val previous = webSocket
        webSocket = null
        if (isConnected) previous?.close(NORMAL_CLOSURE, "client disconnect") else previous?.cancel()
        isConnected = false
        onConnectionChanged(false)
    }

    /** Send this device's peer_state. Returns false when offline; the
     * caller simply retries on the next location fix. */
    @MainThread
    fun sendPeerState(state: PeerState): Boolean {
        if (!isConnected) return false
        val socket = webSocket ?: return false
        val json = JSONObject()
            .put("type", "peer_state")
            .put("user_id", state.userId)
            .put("lat", state.latWgs84)
            .put("lng", state.lngWgs84)
            .put("heading", state.headingDeg)
            .put("timestamp_ms", state.timestampMs)
        return socket.send(json.toString())
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            main.post {
                if (this@SyncClient.webSocket !== webSocket) return@post
                retryDelayMs = INITIAL_RETRY_MS
                updateConnection(true)
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val window = peerWindow ?: return
            val peer = parsePeerState(text, window.resumedAtUtcMs) ?: return
            main.post {
                if (window !== peerWindow || this@SyncClient.webSocket !== webSocket || !isConnected) return@post
                main.removeCallbacks(expirePeer)
                main.postDelayed(expirePeer, PEER_EXPIRY_MS)
                onPeerState(peer)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            main.post {
                if (this@SyncClient.webSocket !== webSocket) return@post
                webSocket.close(NORMAL_CLOSURE, null)
                updateConnection(false)
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            handleSocketEnd(webSocket)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            handleSocketEnd(webSocket)
        }
    }

    private fun handleSocketEnd(socket: WebSocket) {
        main.post {
            if (webSocket !== socket) return@post
            webSocket = null
            scheduleReconnect(socket.request())
            updateConnection(false)
        }
    }

    private fun updateConnection(connected: Boolean) {
        if (!connected) main.removeCallbacks(expirePeer)
        if (connected == isConnected) return
        isConnected = connected
        onConnectionChanged(connected)
    }

    private fun parsePeerState(text: String, resumedAtUtcMs: Long?): PeerState? {
        val json = try {
            JSONObject(text)
        } catch (_: JSONException) {
            return null
        }
        if (json.optString("type") != "peer_state") return null
        val lat = json.optDouble("lat")
        val lng = json.optDouble("lng")
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
        // Check in-flight reports against UTC capture time, never against the replay clock.
        val timestamp = json.optLong("timestamp_ms", 0L)
        if (resumedAtUtcMs != null && timestamp <= resumedAtUtcMs) return null
        return PeerState(
            userId = json.optString("user_id"),
            latWgs84 = lat,
            lngWgs84 = lng,
            headingDeg = json.optDouble("heading", 0.0).takeIf { it.isFinite() } ?: 0.0,
            timestampMs = timestamp.takeIf { it > 0L } ?: System.currentTimeMillis(),
        )
    }

    /** A dropped companion link must never interrupt local playback. */
    private fun scheduleReconnect(request: Request) {
        if (retry != null) return
        val task = object : Runnable {
            override fun run() {
                if (retry !== this) return
                retry = null
                webSocket = httpClient.newWebSocket(request, listener)
            }
        }
        retry = task
        main.postDelayed(task, retryDelayMs)
        retryDelayMs = minOf(MAX_RETRY_MS, retryDelayMs * 2)
    }

    private companion object {
        const val HEARTBEAT_SECONDS = 20L
        const val PEER_EXPIRY_MS = 60_000L
        const val NORMAL_CLOSURE = 1000
        const val INITIAL_RETRY_MS = 1_000L
        const val MAX_RETRY_MS = 30_000L
    }
}
