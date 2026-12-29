package com.chartune.walk

import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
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
    private val onPeerState: (PeerState) -> Unit,
    private val onConnectionChanged: (Boolean) -> Unit,
) {
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(HEARTBEAT_SECONDS, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // long-lived socket
        .build()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var closedByUser = false

    private var roomId: String = ""
    private var token: String = ""
    private var reconnectAttempt = 0
    private var reconnectThread: Thread? = null

    val isConnected: Boolean get() = webSocket != null

    fun connect(roomId: String, token: String) {
        require(roomId.isNotBlank()) { "room_id must not be blank" }
        require(token.isNotBlank()) { "token must not be blank" }
        disconnect()
        this.roomId = roomId
        this.token = token
        closedByUser = false
        reconnectAttempt = 0
        openSocket()
    }

    fun disconnect() {
        closedByUser = true
        reconnectThread?.interrupt()
        reconnectThread = null
        webSocket?.close(NORMAL_CLOSURE, "client disconnect")
        webSocket = null
        onConnectionChanged(false)
    }

    /** Send this device's peer_state. Returns false when offline; the
     * caller simply retries on the next location fix. */
    fun sendPeerState(state: PeerState): Boolean {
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

    private fun openSocket() {
        val url = "$syncWsUrl?room_id=${BackendHttp.encodeQueryValue(roomId)}" +
            "&token=${BackendHttp.encodeQueryValue(token)}"
        val request = Request.Builder().url(url).build()
        webSocket = httpClient.newWebSocket(request, listener)
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            reconnectAttempt = 0
            onConnectionChanged(true)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            parsePeerState(text)?.let(onPeerState)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSURE, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (this@SyncClient.webSocket === webSocket) {
                this@SyncClient.webSocket = null
            }
            onConnectionChanged(false)
            scheduleReconnect()
        }

        override fun onFailure(
            webSocket: WebSocket,
            t: Throwable,
            response: Response?,
        ) {
            if (this@SyncClient.webSocket === webSocket) {
                this@SyncClient.webSocket = null
            }
            onConnectionChanged(false)
            scheduleReconnect()
        }
    }

    private fun parsePeerState(text: String): PeerState? {
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (json.optString("type") != "peer_state") return null
        if (!json.has("lat") || !json.has("lng")) return null
        return PeerState(
            userId = json.optString("user_id"),
            latWgs84 = json.getDouble("lat"),
            lngWgs84 = json.getDouble("lng"),
            headingDeg = json.optDouble("heading", 0.0),
            timestampMs = json.optLong("timestamp_ms", System.currentTimeMillis()),
        )
    }

    /** Exponential backoff 1s -> 30s cap; a dropped companion link must
     * never interrupt local playback (docs/architecture.md §5.3, journey C). */
    private fun scheduleReconnect() {
        if (closedByUser || roomId.isBlank()) return
        reconnectThread?.interrupt()
        val delayMs = minOf(30_000L, 1_000L shl minOf(reconnectAttempt, 5))
        reconnectAttempt += 1
        reconnectThread = Thread {
            try {
                Thread.sleep(delayMs)
                if (!closedByUser) openSocket()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }.apply {
            isDaemon = true
            name = "chartune-sync-reconnect"
            start()
        }
    }

    private companion object {
        const val HEARTBEAT_SECONDS = 20L
        const val NORMAL_CLOSURE = 1000
    }
}
