package com.farid.divepilot

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.NV21Buffer
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.AudioDeviceModule
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class WebRtcPhase(val label: String) {
    IDLE("Disconnected"),
    CONNECTING("Connecting"),
    CONNECTED("Connected"),
    PAUSED("Paused"),
    BLOCKED("Privacy Blocked"),
    ERROR("Error")
}

data class WebRtcSnapshot(
    val phase: WebRtcPhase = WebRtcPhase.IDLE,
    val connected: Boolean = false,
    val paused: Boolean = false,
    val micActive: Boolean = false,
    val screenActive: Boolean = false,
    val signalingUrl: String = "",
    val framesSent: Long = 0L,
    val framesBlocked: Long = 0L,
    val statusMessage: String = "Disconnected"
)

/**
 * Real WebRTC session controller backed by io.getstream:stream-webrtc-android (org.webrtc.*).
 *
 * - Mic audio uses real JavaAudioDeviceModule + PeerConnection AudioTrack (PCM is never discarded).
 * - Screen video reads real MediaProjection bitmaps from CaptureService, converts to NV21Buffer,
 *   and pushes real VideoFrame objects into VideoSource.capturerObserver.
 * - Sensitive screens (password, OTP, bKash, Nagad, Rocket, Upay, banks, PIN pads) are checked
 *   both BEFORE and AFTER capture; matching frames are dropped and framesBlocked increments.
 * - framesSent increments ONLY when PeerConnection is truly CONNECTED AND onFrameCaptured ran.
 * - Uses free public STUN servers only (no paid TURN servers).
 * - Connects ONLY to a user-configured HTTPS/WSS (or localhost/LAN) signaling URL.
 */
object WebRtcSessionController {
    private val _state = MutableStateFlow(WebRtcSnapshot())
    val state: StateFlow<WebRtcSnapshot> = _state.asStateFlow()

    private val lock = Any()
    private val factoryInitialized = AtomicBoolean(false)
    private val sessionActive = AtomicBoolean(false)
    private val frameSentCounter = AtomicLong(0L)
    private val frameBlockedCounter = AtomicLong(0L)

    private var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var videoJob: Job? = null

    private var eglBase: EglBase? = null
    private var audioDeviceModule: AudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var peerConnection: PeerConnection? = null
    private var signalingSocket: WebSocket? = null

    @Volatile private var paused = false
    @Volatile private var peerConnected = false
    @Volatile private var voiceRequested = false
    @Volatile private var screenRequested = false
    @Volatile private var activeSignalingUrl = ""

    private val wsClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    fun start(
        context: Context,
        rawSignalingUrl: String,
        enableVoice: Boolean,
        enableScreenStream: Boolean
    ): Boolean {
        val appCtx = context.applicationContext
        val trimmedUrl = rawSignalingUrl.trim()
        val parsedHost = HostAllowlist.parse(
            when {
                trimmedUrl.startsWith("wss://", ignoreCase = true) -> "https://" + trimmedUrl.substring(6)
                trimmedUrl.startsWith("ws://", ignoreCase = true) -> "http://" + trimmedUrl.substring(5)
                else -> trimmedUrl
            }
        )?.host.orEmpty()

        if (trimmedUrl.isEmpty()) {
            _state.value = WebRtcSnapshot(
                phase = WebRtcPhase.IDLE,
                connected = false,
                statusMessage = "Signaling URL দিন (HTTPS/WSS বা LAN)"
            )
            return false
        }
        val ownHosts = if (parsedHost.isNotBlank()) setOf(parsedHost) else emptySet()
        if (!WebRtcPolicy.isAllowedSignalingEndpoint(trimmedUrl, ownHosts)) {
            _state.value = WebRtcSnapshot(
                phase = WebRtcPhase.ERROR,
                connected = false,
                signalingUrl = trimmedUrl,
                statusMessage = "Signaling URL নিরাপদ নয় — wss:// / https:// বা LAN ব্যবহার করুন"
            )
            return false
        }

        val hasMicPermission = appCtx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val allowMic = enableVoice && hasMicPermission
        val allowScreen = enableScreenStream && CaptureService.instance != null

        if (!allowMic && !allowScreen) {
            val hint = when {
                enableVoice && !hasMicPermission -> "Mic অনুমতি চালু নেই"
                enableScreenStream && CaptureService.instance == null -> "আগে Screen capture চালু করুন"
                else -> "Voice অথবা Screen অন্তত একটি চালু করুন"
            }
            _state.value = WebRtcSnapshot(
                phase = WebRtcPhase.IDLE,
                connected = false,
                signalingUrl = trimmedUrl,
                statusMessage = hint
            )
            return false
        }

        stop()

        frameSentCounter.set(0L)
        frameBlockedCounter.set(0L)
        paused = false
        peerConnected = false
        voiceRequested = allowMic
        screenRequested = allowScreen
        activeSignalingUrl = WebRtcPolicy.toWebSocketUrl(trimmedUrl)
        sessionActive.set(true)

        _state.value = WebRtcSnapshot(
            phase = WebRtcPhase.CONNECTING,
            connected = false,
            paused = false,
            micActive = allowMic,
            screenActive = allowScreen,
            signalingUrl = activeSignalingUrl,
            framesSent = 0L,
            framesBlocked = 0L,
            statusMessage = "Connecting via WebRTC…"
        )

        return try {
            initWebRtcGraph(appCtx, allowMic, allowScreen)
            connectSignaling(activeSignalingUrl)
            if (allowScreen) {
                startVideoCaptureLoop()
            }
            true
        } catch (e: Exception) {
            val msg = "WebRTC শুরু করা যায়নি: ${e.message ?: "error"}"
            stop()
            _state.value = WebRtcSnapshot(
                phase = WebRtcPhase.ERROR,
                connected = false,
                signalingUrl = activeSignalingUrl,
                statusMessage = msg
            )
            false
        }
    }

    private fun initWebRtcGraph(appCtx: Context, enableMic: Boolean, enableScreen: Boolean) {
        synchronized(lock) {
            if (factoryInitialized.compareAndSet(false, true)) {
                val initOpts = PeerConnectionFactory.InitializationOptions.builder(appCtx)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
                PeerConnectionFactory.initialize(initOpts)
            }

            val egl = EglBase.create()
            val adm = JavaAudioDeviceModule.builder(appCtx)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .createAudioDeviceModule()

            val pcf = PeerConnectionFactory.builder()
                .setAudioDeviceModule(adm)
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                .createPeerConnectionFactory()

            val iceServers = WebRtcPolicy.PUBLIC_STUN_SERVERS.map { uri ->
                PeerConnection.IceServer.builder(uri).createIceServer()
            }
            val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            }

            val pc = pcf.createPeerConnection(rtcConfig, createPeerObserver())
                ?: throw IllegalStateException("PeerConnection create failed")

            val streamIds = listOf("divepilot-stream")
            var aSource: AudioSource? = null
            var aTrack: AudioTrack? = null
            if (enableMic) {
                aSource = pcf.createAudioSource(MediaConstraints())
                aTrack = pcf.createAudioTrack("ARDAMSa0", aSource).apply {
                    setEnabled(!paused)
                }
                pc.addTrack(aTrack, streamIds)
            }

            var vSource: VideoSource? = null
            var vTrack: VideoTrack? = null
            if (enableScreen) {
                vSource = pcf.createVideoSource(false)
                vTrack = pcf.createVideoTrack("ARDAMSv0", vSource).apply {
                    setEnabled(!paused)
                }
                pc.addTrack(vTrack, streamIds)
            }

            eglBase = egl
            audioDeviceModule = adm
            factory = pcf
            peerConnection = pc
            audioSource = aSource
            audioTrack = aTrack
            videoSource = vSource
            videoTrack = vTrack
        }
    }

    private fun createPeerObserver() = object : PeerConnection.Observer {
        override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}

        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
            if (!sessionActive.get()) return
            when (newState) {
                PeerConnection.IceConnectionState.CONNECTED,
                PeerConnection.IceConnectionState.COMPLETED -> updateConnectionState(true)
                PeerConnection.IceConnectionState.DISCONNECTED,
                PeerConnection.IceConnectionState.FAILED,
                PeerConnection.IceConnectionState.CLOSED -> updateConnectionState(false)
                else -> {}
            }
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
            if (!sessionActive.get()) return
            when (newState) {
                PeerConnection.PeerConnectionState.CONNECTED -> updateConnectionState(true)
                PeerConnection.PeerConnectionState.DISCONNECTED,
                PeerConnection.PeerConnectionState.FAILED,
                PeerConnection.PeerConnectionState.CLOSED -> updateConnectionState(false)
                else -> {}
            }
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {}

        override fun onIceCandidate(candidate: IceCandidate?) {
            if (candidate == null || !sessionActive.get()) return
            val payload = JSONObject()
                .put("type", "ice")
                .put("sdpMid", candidate.sdpMid ?: "")
                .put("sdpMLineIndex", candidate.sdpMLineIndex)
                .put("candidate", candidate.sdp)
            sendSignalingJson(payload)
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onAddStream(stream: MediaStream?) {}
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(dataChannel: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
    }

    private fun updateConnectionState(isConnected: Boolean) {
        peerConnected = isConnected
        if (!sessionActive.get()) return
        val phase = when {
            paused -> WebRtcPhase.PAUSED
            isConnected -> WebRtcPhase.CONNECTED
            else -> WebRtcPhase.CONNECTING
        }
        val msg = when {
            paused -> "Paused"
            isConnected -> "Connected • Real WebRTC active"
            else -> "Waiting for peer connection…"
        }
        _state.value = _state.value.copy(
            phase = phase,
            connected = isConnected,
            paused = paused,
            micActive = isConnected && voiceRequested && !paused,
            screenActive = screenRequested && CaptureService.instance != null && !paused,
            framesSent = frameSentCounter.get(),
            framesBlocked = frameBlockedCounter.get(),
            statusMessage = msg
        )
    }

    private fun connectSignaling(wsUrl: String) {
        val req = Request.Builder().url(wsUrl).build()
        val socket = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!sessionActive.get()) {
                    webSocket.close(1000, "Stopped")
                    return
                }
                createAndSendOffer()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!sessionActive.get()) return
                handleSignalingMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!sessionActive.get()) return
                peerConnected = false
                _state.value = _state.value.copy(
                    phase = WebRtcPhase.ERROR,
                    connected = false,
                    micActive = false,
                    statusMessage = "Signaling error: ${t.message ?: "connection failed"}"
                )
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!sessionActive.get()) return
                peerConnected = false
                _state.value = _state.value.copy(
                    phase = WebRtcPhase.IDLE,
                    connected = false,
                    micActive = false,
                    statusMessage = "Disconnected"
                )
            }
        })
        synchronized(lock) {
            signalingSocket = socket
        }
    }

    private fun sendSignalingJson(obj: JSONObject) {
        val ws = synchronized(lock) { signalingSocket } ?: return
        try {
            ws.send(obj.toString())
        } catch (_: Exception) {}
    }

    private fun createAndSendOffer() {
        val pc = synchronized(lock) { peerConnection } ?: return
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }
        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null || !sessionActive.get()) return
                pc.setLocalDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        sendSignalingJson(
                            JSONObject()
                                .put("type", "offer")
                                .put("sdp", desc.description)
                        )
                    }
                }, desc)
            }

            override fun onCreateFailure(error: String?) {
                if (!sessionActive.get()) return
                _state.value = _state.value.copy(
                    phase = WebRtcPhase.ERROR,
                    statusMessage = "SDP offer failed: ${error ?: "unknown"}"
                )
            }
        }, constraints)
    }

    private fun handleSignalingMessage(raw: String) {
        val pc = synchronized(lock) { peerConnection } ?: return
        val msg = try { JSONObject(raw) } catch (_: Exception) { return }
        when (msg.optString("type").lowercase()) {
            "answer" -> {
                val sdp = msg.optString("sdp")
                if (sdp.isNotBlank()) {
                    pc.setRemoteDescription(
                        SimpleSdpObserver(),
                        SessionDescription(SessionDescription.Type.ANSWER, sdp)
                    )
                }
            }
            "offer" -> {
                val sdp = msg.optString("sdp")
                if (sdp.isNotBlank()) {
                    pc.setRemoteDescription(object : SimpleSdpObserver() {
                        override fun onSetSuccess() {
                            pc.createAnswer(object : SimpleSdpObserver() {
                                override fun onCreateSuccess(desc: SessionDescription?) {
                                    if (desc == null || !sessionActive.get()) return
                                    pc.setLocalDescription(object : SimpleSdpObserver() {
                                        override fun onSetSuccess() {
                                            sendSignalingJson(
                                                JSONObject()
                                                    .put("type", "answer")
                                                    .put("sdp", desc.description)
                                            )
                                        }
                                    }, desc)
                                }
                            }, MediaConstraints())
                        }
                    }, SessionDescription(SessionDescription.Type.OFFER, sdp))
                }
            }
            "ice" -> {
                val candidate = msg.optString("candidate")
                if (candidate.isNotBlank()) {
                    pc.addIceCandidate(
                        IceCandidate(
                            msg.optString("sdpMid", ""),
                            msg.optInt("sdpMLineIndex", 0),
                            candidate
                        )
                    )
                }
            }
        }
    }

    private fun startVideoCaptureLoop() {
        videoJob?.cancel()
        videoJob = scope.launch {
            while (isActive && sessionActive.get()) {
                if (paused) {
                    delay(200L)
                    continue
                }
                val captureSvc = CaptureService.instance
                val vSrc = synchronized(lock) { videoSource }
                if (captureSvc == null || vSrc == null) {
                    delay(400L)
                    continue
                }

                val preReason = checkSensitiveScreen()
                if (preReason != null) {
                    onFrameBlocked(preReason)
                    delay(500L)
                    continue
                }

                val raw = captureSvc.captureBitmap()
                if (raw == null) {
                    delay(250L)
                    continue
                }

                var scaled: Bitmap? = null
                try {
                    val postReason = checkSensitiveScreen()
                    if (postReason != null) {
                        onFrameBlocked(postReason)
                        delay(500L)
                        continue
                    }

                    val targetW = (raw.width.coerceAtMost(WebRtcPolicy.STREAM_MAX_WIDTH)) and 1.inv()
                    val rawH = ((raw.height.toLong() * targetW) / raw.width.coerceAtLeast(1)).toInt()
                    val targetH = rawH.coerceAtLeast(2) and 1.inv()
                    val frameBmp = if (raw.width != targetW || raw.height != targetH) {
                        Bitmap.createScaledBitmap(raw, targetW, targetH, true).also { scaled = it }
                    } else {
                        raw
                    }

                    val pixels = IntArray(targetW * targetH)
                    frameBmp.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
                    val nv21 = WebRtcFrameConverter.argbToNv21(pixels, targetW, targetH)
                    if (nv21 != null && !paused && sessionActive.get()) {
                        val buffer = NV21Buffer(nv21.data, nv21.width, nv21.height, null)
                        val frame = VideoFrame(buffer, 0, SystemClock.elapsedRealtimeNanos())
                        var emitted = false
                        try {
                            vSrc.capturerObserver.onFrameCaptured(frame)
                            emitted = true
                        } finally {
                            frame.release()
                        }
                        val isPcConnected = try {
                            synchronized(lock) {
                                peerConnection?.connectionState() == PeerConnection.PeerConnectionState.CONNECTED
                            }
                        } catch (_: Exception) {
                            peerConnected
                        }
                        if (WebRtcTelemetryPolicy.shouldCountFrameSent(isPcConnected, paused, false, emitted)) {
                            val sent = frameSentCounter.incrementAndGet()
                            _state.value = _state.value.copy(
                                phase = WebRtcPhase.CONNECTED,
                                connected = true,
                                screenActive = true,
                                framesSent = sent,
                                framesBlocked = frameBlockedCounter.get(),
                                statusMessage = "Live • $sent frames sent"
                            )
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    try { scaled?.recycle() } catch (_: Exception) {}
                    try { raw.recycle() } catch (_: Exception) {}
                }
                delay(WebRtcPolicy.STREAM_MIN_INTERVAL_MS)
            }
        }
    }

    private fun checkSensitiveScreen(): String? {
        val pkg = PilotAccessibilityService.currentPackage
        if (McpBridgePolicy.isBlockedScreenshotPackage(pkg) || McpBridgePolicy.isBankingOrPaymentApp(pkg)) {
            return WebRtcPolicy.shouldBlockStreamFrame(pkg, false, false) ?: "sensitive_app"
        }
        val a11y = PilotAccessibilityService.instance ?: return null
        val signals = try { a11y.handoffSignals(limit = 40) } catch (_: Exception) { emptyList() }
        val hasPwd = signals.any { it.isPassword }
        val labels = signals.flatMap { listOf(it.label, it.hint, it.resId) }.filter { it.isNotBlank() }
        val hasOtp = labels.any { lbl ->
            val low = lbl.lowercase()
            "otp" in low || "ওটিপি" in low || "verification code" in low || "one-time" in low
        }
        return WebRtcPolicy.shouldBlockStreamFrame(
            pkg = pkg,
            hasPasswordField = hasPwd,
            hasOtpSignal = hasOtp,
            visibleLabels = labels
        )
    }

    private fun onFrameBlocked(reason: String) {
        val blocked = frameBlockedCounter.incrementAndGet()
        _state.value = _state.value.copy(
            phase = WebRtcPhase.BLOCKED,
            framesBlocked = blocked,
            statusMessage = "Privacy block: $reason"
        )
    }

    fun setPaused(pause: Boolean) {
        paused = pause
        if (!sessionActive.get()) return
        synchronized(lock) {
            try { audioTrack?.setEnabled(!pause && voiceRequested) } catch (_: Exception) {}
            try { videoTrack?.setEnabled(!pause && screenRequested) } catch (_: Exception) {}
        }
        _state.value = _state.value.copy(
            phase = when {
                pause -> WebRtcPhase.PAUSED
                peerConnected -> WebRtcPhase.CONNECTED
                else -> WebRtcPhase.CONNECTING
            },
            paused = pause,
            micActive = !pause && peerConnected && voiceRequested,
            screenActive = !pause && screenRequested && CaptureService.instance != null,
            statusMessage = if (pause) "Paused" else if (peerConnected) "Connected" else "Connecting…"
        )
    }

    fun pause() = setPaused(true)

    fun resume() = setPaused(false)

    fun isActive(): Boolean = sessionActive.get()

    fun stop() {
        sessionActive.set(false)
        paused = false
        peerConnected = false
        voiceRequested = false
        screenRequested = false
        videoJob?.cancel()
        videoJob = null

        val ws: WebSocket?
        val pc: PeerConnection?
        val aTrack: AudioTrack?
        val aSrc: AudioSource?
        val vTrack: VideoTrack?
        val vSrc: VideoSource?
        val pcf: PeerConnectionFactory?
        val adm: AudioDeviceModule?
        val egl: EglBase?

        synchronized(lock) {
            ws = signalingSocket; signalingSocket = null
            pc = peerConnection; peerConnection = null
            aTrack = audioTrack; audioTrack = null
            aSrc = audioSource; audioSource = null
            vTrack = videoTrack; videoTrack = null
            vSrc = videoSource; videoSource = null
            pcf = factory; factory = null
            adm = audioDeviceModule; audioDeviceModule = null
            egl = eglBase; eglBase = null
        }

        try { ws?.close(1000, "Stopped by user") } catch (_: Exception) {}
        try { aTrack?.setEnabled(false) } catch (_: Exception) {}
        try { vTrack?.setEnabled(false) } catch (_: Exception) {}
        try { pc?.close() } catch (_: Exception) {}
        try { pc?.dispose() } catch (_: Exception) {}
        try { aTrack?.dispose() } catch (_: Exception) {}
        try { aSrc?.dispose() } catch (_: Exception) {}
        try { vTrack?.dispose() } catch (_: Exception) {}
        try { vSrc?.dispose() } catch (_: Exception) {}
        try { adm?.release() } catch (_: Exception) {}
        try { pcf?.dispose() } catch (_: Exception) {}
        try { egl?.release() } catch (_: Exception) {}

        _state.value = WebRtcSnapshot(
            phase = WebRtcPhase.IDLE,
            connected = false,
            paused = false,
            micActive = false,
            screenActive = false,
            signalingUrl = activeSignalingUrl,
            framesSent = frameSentCounter.get(),
            framesBlocked = frameBlockedCounter.get(),
            statusMessage = "Disconnected"
        )
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }
}
