package me.rerere.rikkahub.browser.cdp

import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * CDP (Chrome DevTools Protocol) client over WebSocket.
 * Connects to a Chrome devtools endpoint (unix socket via adb forward, or remote debugging port).
 * Provides typed JSON-RPC request/response + event streaming.
 */
class CdpClient private constructor(
    private val webSocket: WebSocket,
    private val scope: CoroutineScope,
) {
    private val TAG = "CdpClient"
    private val idGen = AtomicLong(1)
    private val pending = mutableMapOf<Long, CompletableDeferred<JsonObject>>()
    private val events = Channel<JsonObject>(Channel.UNLIMITED)
    private val _connected = MutableStateFlow(true)
    val connected: kotlinx.coroutines.flow.StateFlow<Boolean> = _connected.asStateFlow()
    private val mutex = Mutex()

    companion object {
        private const val PING_INTERVAL_MS = 15_000L

        /**
         * Connect to a CDP WebSocket endpoint.
         * [endpoint] - ws:// or wss:// URL (e.g. ws://localhost:9222/devtools/page/xxx)
         * Returns a connected client or throws on failure.
         */
        @JvmStatic
        suspend fun connect(
            endpoint: String,
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        ): CdpClient = withContext(Dispatchers.IO) {
            val client = OkHttpClient.Builder()
                .pingInterval(PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
                .build()

            val request = Request.Builder().url(endpoint).build()
            val completer = CompletableDeferred<CdpClient>()

            client.newWebSocket(request, object : WebSocketListener() {
                private var connectedClient: CdpClient? = null

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val c = CdpClient(webSocket, scope)
                    connectedClient = c
                    completer.complete(c)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    connectedClient?.onMessage(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                    // CDP doesn't use binary frames
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    connectedClient?._connected?.value = false
                    connectedClient?.failAllPending("WebSocket closing: $code $reason")
                    completer.completeExceptionally(IOException("WebSocket closed: $code $reason"))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    connectedClient?._connected?.value = false
                    connectedClient?.failAllPending(t.message ?: t.toString())
                    if (!completer.isCompleted) {
                        completer.completeExceptionally(t)
                    }
                }
            })

            completer.await()
        }

        /**
         * Discover CDP endpoints by fetching the list of pages from a CDP HTTP frontend.
         * [baseUrl] - e.g. "http://localhost:9222" or "http://127.0.0.1:9222"
         * Returns list of WebSocket debugger URLs for each page/target.
         */
        @JvmStatic
        suspend fun discoverEndpoints(baseUrl: String): List<String> = withContext(Dispatchers.IO) {
            val client = OkHttpClient.Builder()
                .callTimeout(5, TimeUnit.SECONDS)
                .build()

            val request = Request.Builder().url("$baseUrl/json/list").build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Discovery failed: ${response.code}")
                val body = response.body?.string() ?: "[]"
                val json = Json.decodeFromString<JsonArray>(body)
                json.mapNotNull { obj ->
                    obj.jsonObject["webSocketDebuggerUrl"]?.jsonPrimitive?.content
                        ?.takeIf { it.startsWith("ws://") || it.startsWith("wss://") }
                }
            }
        }
    }

    private fun onMessage(text: String) {
        val obj = try {
            Json.decodeFromString<JsonObject>(text)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse CDP message: $text", e)
            return
        }

        val id = obj["id"]?.jsonPrimitive?.let { it.content.toLong() }
        if (id != null) {
            pending.remove(id)?.complete(obj)
        } else {
            // Event - broadcast to subscribers
            events.trySend(obj)
        }
    }

    private fun failAllPending(reason: String) {
        pending.values.forEach { it.completeExceptionally(IOException(reason)) }
        pending.clear()
    }

    /**
     * Send a CDP command and wait for the response.
     * [method] - CDP method name (e.g. "Page.navigate", "Runtime.evaluate")
     * [params] - Optional JSON object with parameters
     * [timeoutMs] - Timeout for this request
     */
    suspend fun send(
        method: String,
        params: JsonObject? = null,
        timeoutMs: Long = 30_000,
    ): JsonObject {
        val id = idGen.getAndIncrement()
        val request = buildJsonObject {
            put("id", id)
            put("method", method)
            params?.let { put("params", it) }
        }

        val deferred = CompletableDeferred<JsonObject>()
        mutex.withLock {
            pending[id] = deferred
            webSocket.send(request.toString())
        }

        return try {
            withTimeout(timeoutMs) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            mutex.withLock { pending.remove(id) }
            throw IOException("CDP request timed out: $method")
        }
    }

    /**
     * Subscribe to CDP events. Returns a flow of events.
     * Caller must ensure the returned channel is consumed, otherwise events back up.
     */
    fun eventFlow(): ReceiveChannel<JsonObject> = events

    /**
     * Enable a CDP domain (e.g. "Page.enable", "Runtime.enable").
     */
    suspend fun enableDomain(domain: String): JsonObject = send("$domain.enable")

    /**
     * Close the WebSocket connection.
     */
    fun close() {
        _connected.value = false
        webSocket.close(1000, "client close")
        failAllPending("Client closed")
        scope.coroutineContext.cancelChildren()
    }

    /** True if the WebSocket is still open. */
    val isOpen: Boolean get() = _connected.value
}

/** CDP failure codes that map to BrowserError-style messages. */
enum class CdpError {
    ENDPOINT_UNREACHABLE,
    CONNECTION_LOST,
    REQUEST_TIMEOUT,
    UNSUPPORTED_METHOD,
}

fun cdpErrorJson(code: String, message: String): String =
    buildJsonObject {
        put("ok", false)
        put("code", code)
        put("message", message)
    }.toString()