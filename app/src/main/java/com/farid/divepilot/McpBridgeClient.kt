package com.farid.divepilot

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class McpBridgeStatus(val labelBn: String) {
    OFFLINE("অফলাইন"),
    CONNECTING("কানেক্ট হচ্ছে…"),
    ONLINE("অনলাইন"),
    ERROR("ত্রুটি")
}

data class McpBridgeSnapshot(
    val status: McpBridgeStatus = McpBridgeStatus.OFFLINE,
    val detail: String = "সংযুক্ত নয়",
    val endpoint: String = "",
    val lastPongAtMs: Long = 0L,
    val reconnectAttempt: Int = 0,
    val logs: List<String> = emptyList()
)

/**
 * WebSocket bridge client connecting DivePilot Android to the FastMCP Render server.
 *
 * Guarantees:
 * - Handshake carries Authorization: Bearer <token> (never hardcoded, never logged)
 * - Public endpoints require wss://; ws:// permitted only on localhost/LAN
 * - Application-layer text heartbeat every 15s (bridge/ping -> bridge/pong)
 * - OkHttp control pingInterval = 0 (Render proxy drops WS control ping/pong frames)
 * - Any inbound text frame resets watchdog; pong timeout 45s; socket idle timeout 65s
 * - Reconnect exponential backoff starting at 2s (capped at 30s)
 * - Socket writes and tool execution run strictly on Dispatchers.IO (never Main thread)
 * - Incoming message handling wrapped in try/catch; exceptions return JSON-RPC error
 */
object McpBridgeClient {
    private const val TAG = "DivePilotMcpBridge"
    private const val MAX_LOG_LINES = 25

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // streaming WS
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(0, TimeUnit.MILLISECONDS) // CRITICAL for Render proxy
        .retryOnConnectionFailure(false)
        .build()

    private val wakeClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    private val _state = MutableStateFlow(McpBridgeSnapshot())
    val state: StateFlow<McpBridgeSnapshot> = _state.asStateFlow()

    private val shouldBeConnected = AtomicBoolean(false)
    private val reconnectAttempt = AtomicInteger(0)
    private val lastInboundAtMs = AtomicLong(0L)
    private val lastPongAtMs = AtomicLong(0L)
    private val connGeneration = AtomicInteger(0)

    @Volatile private var activeSocket: WebSocket? = null
    @Volatile private var activeToken: String = ""
    @Volatile private var activeEndpoint: String = ""
    @Volatile private var activeAppCtx: Context? = null
    @Volatile private var toolExecutor: McpBridgeToolExecutor? = null
    @Volatile private var heartbeatJob: Job? = null
    @Volatile private var reconnectJob: Job? = null
    @Volatile private var connectJob: Job? = null
    @Volatile private var activeToolJob: Job? = null
    private val toolExecMutex = Mutex()

    fun connect(context: Context, skipWake: Boolean = false) {
        val appCtx = context.applicationContext
        activeAppCtx = appCtx
        if (toolExecutor == null) {
            toolExecutor = McpBridgeToolExecutor(appCtx)
        }
        val store = McpBridgeSettingsStore(appCtx)
        val rawEndpoint = store.endpoint.trim()
        val token = store.getToken().trim()

        val check = McpBridgePolicy.validateEndpoint(rawEndpoint)
        if (!check.allowed) {
            shouldBeConnected.set(false)
            updateError("ভুল Endpoint: ${endpointReasonBn(check.reason)}", rawEndpoint)
            return
        }
        if (token.isEmpty()) {
            shouldBeConnected.set(false)
            updateError("Bridge Token বসান (Render-এর DIVEPILOT_BRIDGE_TOKEN)", check.normalizedWsUrl)
            return
        }

        shouldBeConnected.set(true)
        reconnectAttempt.set(0)
        activeEndpoint = check.normalizedWsUrl
        activeToken = token

        if (store.allowBackgroundBridge) {
            McpBridgeService.start(appCtx)
        }

        reconnectJob?.cancel()
        connectJob?.cancel()
        connectJob = scope.launch {
            if (!skipWake && store.autoWakeServer) {
                wakeServer(check.healthUrl)
            }
            openSocket(check.normalizedWsUrl, token)
        }
    }

    /**
     * Auto-wake Render Free server on app open/resume when enabled, then reconnect if desired.
     */
    fun autoWakeAndConnectIfConfigured(context: Context) {
        val appCtx = context.applicationContext
        val store = McpBridgeSettingsStore(appCtx)
        if (!store.autoWakeServer) return
        val check = McpBridgePolicy.validateEndpoint(store.endpoint)
        if (!check.allowed) return

        scope.launch {
            wakeServer(check.healthUrl)
            if (store.hasToken() && (store.allowBackgroundBridge || shouldBeConnected.get())) {
                if (_state.value.status == McpBridgeStatus.OFFLINE || _state.value.status == McpBridgeStatus.ERROR) {
                    connect(appCtx, skipWake = true)
                }
            }
        }
    }

    fun disconnect(reason: String = "ব্যবহারকারী বন্ধ করেছেন") {
        shouldBeConnected.set(false)
        connGeneration.incrementAndGet()
        reconnectJob?.cancel()
        connectJob?.cancel()
        heartbeatJob?.cancel()
        activeToolJob?.cancel()
        activeToolJob = null
        // Real kill-switch: immediately deny any waiting approval and revoke 10-min session passes.
        McpApprovalCoordinator.cancelAllPending()
        McpApprovalCoordinator.clearSessionApprovals()
        val ws = activeSocket
        activeSocket = null
        if (ws != null) {
            scope.launch {
                try {
                    ws.close(1000, "Client disconnect")
                } catch (_: Exception) {}
            }
        }
        appendLog("🔌 Disconnected: ${McpBridgePolicy.redactForLog(reason, activeToken)}")
        _state.update {
            it.copy(
                status = McpBridgeStatus.OFFLINE,
                detail = reason,
                reconnectAttempt = 0
            )
        }
        activeAppCtx?.let {
            McpBridgeService.updateNotification(it, "অফলাইন", reason)
            DivePilotWidgets.refreshAll(it)
        }
    }

    fun onTokenRotatedOrCleared() {
        if (shouldBeConnected.get() || activeSocket != null) {
            disconnect("Token পরিবর্তিত হয়েছে — নতুন Token দিয়ে আবার Connect করুন")
        }
    }

    private fun wakeServer(healthUrl: String) {
        _state.update {
            it.copy(
                status = McpBridgeStatus.CONNECTING,
                detail = "Render সার্ভার জাগানো হচ্ছে (/health)…",
                endpoint = activeEndpoint
            )
        }
        try {
            val req = Request.Builder()
                .url(healthUrl)
                .get()
                .build()
            wakeClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    appendLog("☀️ /health ready (${resp.code})")
                } else {
                    appendLog("⚠️ /health HTTP ${resp.code}")
                }
            }
        } catch (e: Exception) {
            appendLog("⚠️ /health wake warning: ${McpBridgePolicy.redactForLog(e.message ?: "failed", activeToken)}")
        }
    }

    private fun openSocket(wsUrl: String, token: String) {
        if (!shouldBeConnected.get()) return
        val gen = connGeneration.incrementAndGet()
        heartbeatJob?.cancel()
        try {
            activeSocket?.close(1000, "Reconnecting")
        } catch (_: Exception) {}
        activeSocket = null

        _state.update {
            it.copy(
                status = McpBridgeStatus.CONNECTING,
                detail = "WebSocket handshake হচ্ছে…",
                endpoint = wsUrl,
                reconnectAttempt = reconnectAttempt.get()
            )
        }
        activeAppCtx?.let { McpBridgeService.updateNotification(it, "কানেক্ট হচ্ছে…", wsUrl) }

        val request = Request.Builder()
            .url(wsUrl)
            .header("Authorization", "Bearer $token")
            .build()

        val ws = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (gen != connGeneration.get()) {
                    try { webSocket.close(1000, "Stale generation") } catch (_: Exception) {}
                    return
                }
                val now = System.currentTimeMillis()
                activeSocket = webSocket
                reconnectAttempt.set(0)
                lastInboundAtMs.set(now)
                lastPongAtMs.set(now)
                appendLog("✅ MCP Bridge online")
                _state.update {
                    it.copy(
                        status = McpBridgeStatus.ONLINE,
                        detail = "সংযুক্ত — Muse কমান্ডের জন্য প্রস্তুত",
                        endpoint = wsUrl,
                        lastPongAtMs = now,
                        reconnectAttempt = 0
                    )
                }
                activeAppCtx?.let {
                    McpBridgeService.updateNotification(it, "অনলাইন", "Muse-এর সাথে সংযুক্ত")
                    DivePilotWidgets.refreshAll(it)
                }
                startHeartbeatAndWatchdog(gen, webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen != connGeneration.get()) return
                val now = System.currentTimeMillis()
                // Every inbound text frame resets the idle watchdog.
                lastInboundAtMs.set(now)
                val kind = McpBridgePolicy.classifyInboundMessage(text)
                if (kind == McpBridgePolicy.InboundKind.BRIDGE_PING || kind == McpBridgePolicy.InboundKind.BRIDGE_PONG) {
                    scope.launch {
                        handleInboundSafely(webSocket, text, gen)
                    }
                } else {
                    scope.launch {
                        toolExecMutex.withLock {
                            if (gen != connGeneration.get() || !shouldBeConnected.get()) return@withLock
                            val job = scope.launch {
                                handleInboundSafely(webSocket, text, gen)
                            }
                            activeToolJob = job
                            try {
                                job.join()
                            } finally {
                                if (activeToolJob === job) activeToolJob = null
                            }
                        }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                try { webSocket.close(code, reason) } catch (_: Exception) {}
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (gen != connGeneration.get()) return
                handleDisconnect(gen, "closed ($code) ${reason.ifBlank { "" }}".trim())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (gen != connGeneration.get()) return
                val httpCode = response?.code
                val msg = when {
                    httpCode == 401 -> "Unauthorized (401): Token মেলেনি"
                    httpCode == 403 -> "Forbidden (403): Access rejected"
                    httpCode == 503 -> "Server token সেট করা হয়নি (503)"
                    httpCode != null -> "HTTP $httpCode: ${t.message ?: "handshake failed"}"
                    else -> t.message ?: t.javaClass.simpleName
                }
                handleDisconnect(gen, msg, fatalAuth = (httpCode == 401 || httpCode == 403))
            }
        })
        activeSocket = ws
    }

    private fun startHeartbeatAndWatchdog(gen: Int, ws: WebSocket) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            var lastPingSentMs = 0L
            while (isActive && gen == connGeneration.get() && shouldBeConnected.get()) {
                val now = System.currentTimeMillis()
                if (McpBridgePolicy.isSocketIdleTimedOut(now, lastInboundAtMs.get())) {
                    appendLog("⏱️ Socket idle timeout (65s) — reconnecting")
                    try { ws.close(1001, "Idle timeout") } catch (_: Exception) {}
                    handleDisconnect(gen, "Socket idle timeout (65s)")
                    break
                }
                if (McpBridgePolicy.isPongTimedOut(now, lastPongAtMs.get())) {
                    appendLog("⏱️ Pong timeout (45s) — reconnecting")
                    try { ws.close(1001, "Pong timeout") } catch (_: Exception) {}
                    handleDisconnect(gen, "Heartbeat pong timeout (45s)")
                    break
                }
                if (now - lastPingSentMs >= McpBridgePolicy.HEARTBEAT_INTERVAL_MS) {
                    lastPingSentMs = now
                    val ping = JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("method", "bridge/ping")
                        .put("params", JSONObject().put("ts", now))
                    sendJsonOnIo(ws, ping)
                }
                delay(2_500L)
            }
        }
    }

    private fun handleInboundSafely(ws: WebSocket, rawText: String, gen: Int = connGeneration.get()) {
        if (gen != connGeneration.get()) return
        var msgId: Any? = null
        try {
            val kind = McpBridgePolicy.classifyInboundMessage(rawText)
            val json = JSONObject(rawText)
            if (json.has("id") && !json.isNull("id")) {
                msgId = json.get("id")
            }

            when (kind) {
                McpBridgePolicy.InboundKind.BRIDGE_PONG -> {
                    val now = System.currentTimeMillis()
                    lastPongAtMs.set(now)
                    _state.update { it.copy(lastPongAtMs = now) }
                    return
                }
                McpBridgePolicy.InboundKind.BRIDGE_PING -> {
                    val ts = json.optJSONObject("params")?.optLong("ts", System.currentTimeMillis())
                        ?: System.currentTimeMillis()
                    val pong = JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("method", "bridge/pong")
                        .put("params", JSONObject().put("ts", ts))
                    sendJsonOnIo(ws, pong)
                    return
                }
                McpBridgePolicy.InboundKind.TOOL_CALL -> {
                    if (msgId == null) {
                        appendLog("⚠️ tool/call missing id")
                        return
                    }
                    val params = json.optJSONObject("params") ?: JSONObject()
                    val toolName = params.optString("name", "").trim()
                    val args = params.optJSONObject("arguments") ?: JSONObject()
                    if (toolName.isEmpty()) {
                        sendErrorOnIo(ws, msgId, -32602, "Missing tool name")
                        return
                    }
                    appendLog("🛠️ Running tool: $toolName")
                    val executor = toolExecutor ?: activeAppCtx?.let { McpBridgeToolExecutor(it) }
                    if (executor == null) {
                        sendErrorOnIo(ws, msgId, -32000, "Bridge executor not initialized")
                        return
                    }
                    val result = executor.execute(toolName, args)
                    if (gen != connGeneration.get() || !shouldBeConnected.get()) {
                        appendLog("↳ $toolName cancelled (bridge disconnected)")
                        return
                    }
                    val response = JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", msgId)
                        .put("result", result)
                    sendJsonOnIo(ws, response)
                    val status = result.optString("status", "unknown")
                    appendLog("↳ $toolName → $status")
                }
                McpBridgePolicy.InboundKind.UNKNOWN, McpBridgePolicy.InboundKind.INVALID_JSON -> {
                    // Ignore unknown notifications safely
                }
            }
        } catch (e: Exception) {
            val safeErr = McpBridgePolicy.redactForLog(e.message ?: e.javaClass.simpleName, activeToken)
            Log.w(TAG, "Inbound handling error: $safeErr")
            appendLog("⚠️ Message error: $safeErr")
            if (msgId != null) {
                sendErrorOnIo(ws, msgId, -32000, "Android bridge error: $safeErr")
            }
        }
    }

    private fun sendJsonOnIo(ws: WebSocket, payload: JSONObject) {
        scope.launch {
            try {
                ws.send(payload.toString())
            } catch (e: Exception) {
                val safeErr = McpBridgePolicy.redactForLog(e.message ?: "send_failed", activeToken)
                Log.w(TAG, "WebSocket send failed: $safeErr")
            }
        }
    }

    private fun sendErrorOnIo(ws: WebSocket, id: Any, code: Int, message: String) {
        val err = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("error", JSONObject().put("code", code).put("message", message.take(200)))
        sendJsonOnIo(ws, err)
    }

    private fun handleDisconnect(gen: Int, reason: String, fatalAuth: Boolean = false) {
        if (gen != connGeneration.get()) return
        heartbeatJob?.cancel()
        activeSocket = null
        val safeReason = McpBridgePolicy.redactForLog(reason, activeToken)

        if (fatalAuth || !shouldBeConnected.get()) {
            if (fatalAuth) {
                shouldBeConnected.set(false)
                updateError(safeReason, activeEndpoint)
            }
            return
        }

        val attempt = reconnectAttempt.getAndIncrement()
        val delayMs = McpBridgePolicy.nextBackoffMs(attempt)
        appendLog("🔄 $safeReason — ${delayMs / 1000}s পর আবার চেষ্টা")
        _state.update {
            it.copy(
                status = McpBridgeStatus.ERROR,
                detail = "$safeReason (${delayMs / 1000}s পর retry)",
                reconnectAttempt = attempt + 1
            )
        }
        activeAppCtx?.let {
            McpBridgeService.updateNotification(it, "পুনঃসংযোগ হচ্ছে…", "${delayMs / 1000}s পর retry")
        }

        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            if (shouldBeConnected.get() && activeEndpoint.isNotBlank() && activeToken.isNotBlank()) {
                openSocket(activeEndpoint, activeToken)
            }
        }
    }

    private fun updateError(message: String, endpoint: String) {
        val safe = McpBridgePolicy.redactForLog(message, activeToken)
        appendLog("❌ $safe")
        _state.update {
            it.copy(
                status = McpBridgeStatus.ERROR,
                detail = safe,
                endpoint = endpoint
            )
        }
        activeAppCtx?.let { McpBridgeService.updateNotification(it, "ত্রুটি", safe) }
    }

    private fun appendLog(line: String) {
        val safe = McpBridgePolicy.redactForLog(line, activeToken)
        _state.update { cur ->
            val updated = (listOf(safe) + cur.logs).take(MAX_LOG_LINES)
            cur.copy(logs = updated)
        }
    }

    private fun endpointReasonBn(reason: String): String = when (reason) {
        "empty_endpoint" -> "URL খালি আছে"
        "missing_scheme" -> "wss:// বা ws:// দিন"
        "scheme_must_be_wss_or_ws" -> "শুধু wss:// (public) বা ws:// (LAN/localhost)"
        "wss_required_for_public_host" -> "Public সার্ভারে অবশ্যই wss:// ব্যবহার করতে হবে"
        "credentials_not_allowed" -> "URL-এ username/password রাখা যাবে না"
        "private_ip_blocked" -> "এই private IP অনুমোদিত নয়"
        else -> "সঠিক wss://<server>.onrender.com/ws URL দিন"
    }
}
