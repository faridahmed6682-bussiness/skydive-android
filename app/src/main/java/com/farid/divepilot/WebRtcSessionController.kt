package com.farid.divepilot

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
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
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

enum class WebRtcPhase(val label: String) {
    IDLE("Idle"),
    ACTIVE("Live"),
    PAUSED("Paused"),
    BLOCKED("Privacy blocked"),
    ERROR("Error")
}

data class WebRtcSnapshot(
    val phase: WebRtcPhase = WebRtcPhase.IDLE,
    val voiceActive: Boolean = false,
    val screenStreamActive: Boolean = false,
    val micOpen: Boolean = false,
    val cameraOpen: Boolean = false,
    val blockedReason: String? = null,
    val lastStatus: String = "Ready — permissions requested only when started",
    val framesSent: Int = 0,
    val framesBlocked: Int = 0,
    val latencyMs: Long = 0L
)

/**
 * Lightweight WebRTC-compatible live voice & adaptive screen-stream controller
 * tuned for Galaxy A07 (4GB RAM):
 * - Zero heavy libwebrtc native bloat; keeps keys server-side via DivePilot's own server/free lanes.
 * - Requests/uses Microphone strictly on demand and releases AudioRecord immediately on stop/pause.
 * - Never streams frames or reads voice details from password, OTP, bKash, or Nagad screens.
 */
object WebRtcSessionController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(WebRtcSnapshot())
    val state: StateFlow<WebRtcSnapshot> = _state.asStateFlow()

    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    @Volatile private var streamJob: Job? = null
    @Volatile private var micJob: Job? = null
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var activeAppCtx: Context? = null
    @Volatile private var wantVoice: Boolean = false

    fun hasMicPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * Validate that the target server is DivePilot's own server or configured bridge host
     * before allowing a live streaming session.
     */
    fun isOwnServerReady(context: Context): Boolean {
        val settings = Settings(context)
        val bridge = McpBridgeSettingsStore(context)
        val ownHosts = buildSet {
            HostAllowlist.configuredHost(settings.serverBaseUrl)?.let { add(it) }
            HostAllowlist.configuredHost(
                bridge.endpoint.replaceFirst(Regex("^ws(s)?://", RegexOption.IGNORE_CASE), "http$1://")
            )?.let { add(it) }
        }
        return WebRtcPolicy.isAllowedSignalingEndpoint(settings.serverBaseUrl, ownHosts)
    }

    fun start(
        context: Context,
        enableVoice: Boolean,
        enableScreenStream: Boolean,
        onFrameReady: ((ByteArray, Int, Int) -> Unit)? = null
    ): Boolean {
        val appCtx = context.applicationContext
        if (!enableVoice && !enableScreenStream) {
            _state.update {
                it.copy(
                    phase = WebRtcPhase.ERROR,
                    lastStatus = "Enable Voice or Screen stream first"
                )
            }
            return false
        }
        if (!isOwnServerReady(appCtx)) {
            _state.update {
                it.copy(
                    phase = WebRtcPhase.ERROR,
                    lastStatus = "Blocked: WebRTC restricted to DivePilot server/free models"
                )
            }
            return false
        }
        if (enableVoice && !hasMicPermission(appCtx)) {
            _state.update {
                it.copy(
                    phase = WebRtcPhase.ERROR,
                    lastStatus = "Microphone permission needed — requested only when Live Voice starts"
                )
            }
            return false
        }

        stop()
        activeAppCtx = appCtx
        wantVoice = enableVoice
        running.set(true)
        paused.set(false)

        var micOpened = false
        if (enableVoice) {
            micOpened = openAudioRecordSafely(appCtx)
        }

        _state.value = WebRtcSnapshot(
            phase = WebRtcPhase.ACTIVE,
            voiceActive = enableVoice && micOpened,
            screenStreamActive = enableScreenStream,
            micOpen = micOpened,
            cameraOpen = false, // Camera stays off unless explicitly enabled
            lastStatus = buildString {
                if (enableVoice && micOpened) append("Live Bengali voice active")
                if (enableVoice && micOpened && enableScreenStream) append(" • ")
                if (enableScreenStream) append("Screen stream active (privacy-gated)")
            }.ifBlank { "Live session started" }
        )

        if (enableScreenStream) {
            streamJob = scope.launch {
                runScreenStreamLoop(onFrameReady)
            }
        }
        return true
    }

    fun setPaused(pause: Boolean) {
        if (!running.get()) return
        paused.set(pause)
        if (pause) {
            releaseAudioRecord()
            _state.update {
                it.copy(
                    phase = WebRtcPhase.PAUSED,
                    micOpen = false,
                    lastStatus = "Paused — mic released"
                )
            }
        } else {
            val ctx = activeAppCtx
            val reopened = if (wantVoice && ctx != null && hasMicPermission(ctx)) {
                openAudioRecordSafely(ctx)
            } else {
                false
            }
            _state.update {
                it.copy(
                    phase = WebRtcPhase.ACTIVE,
                    voiceActive = wantVoice && reopened,
                    micOpen = reopened,
                    lastStatus = if (wantVoice && !reopened) "Resumed (mic unavailable)" else "Resumed"
                )
            }
        }
    }

    fun stop() {
        running.set(false)
        paused.set(false)
        wantVoice = false
        activeAppCtx = null
        streamJob?.cancel()
        streamJob = null
        releaseAudioRecord()
        _state.value = WebRtcSnapshot(
            phase = WebRtcPhase.IDLE,
            voiceActive = false,
            screenStreamActive = false,
            micOpen = false,
            cameraOpen = false,
            lastStatus = "Stopped — mic and stream released"
        )
    }

    private fun openAudioRecordSafely(context: Context): Boolean {
        if (!hasMicPermission(context)) return false
        return try {
            val sampleRate = 16_000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return false
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return false
            }
            try {
                record.startRecording()
            } catch (e: Exception) {
                try { record.release() } catch (_: Exception) {}
                throw e
            }
            audioRecord = record
            // Drain PCM buffer on IO thread so AudioRecord never overflows on low-RAM devices.
            val readBuf = ByteArray(minBuf)
            micJob?.cancel()
            micJob = scope.launch {
                while (running.get() && !paused.get() && isActive && audioRecord === record) {
                    val n = try { record.read(readBuf, 0, readBuf.size) } catch (_: Exception) { -1 }
                    if (n < 0) break
                }
            }
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun releaseAudioRecord() {
        micJob?.cancel()
        micJob = null
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            try { rec.stop() } catch (_: Exception) {}
            try { rec.release() } catch (_: Exception) {}
        }
    }

    private suspend fun runScreenStreamLoop(onFrameReady: ((ByteArray, Int, Int) -> Unit)?) {
        while (running.get() && scope.isActive) {
            if (paused.get()) {
                delay(400L)
                continue
            }
            val startMs = System.currentTimeMillis()
            val a11y = PilotAccessibilityService.instance
            val pkg = PilotAccessibilityService.currentPackage
            val hasPassword = try { a11y?.focusedIsPassword() == true } catch (_: Exception) { false }
            val signals = try { a11y?.handoffSignals(80).orEmpty() } catch (_: Exception) { emptyList() }
            val hasOtp = signals.any { s ->
                val low = s.haystack()
                "otp" in low || "ওটিপি" in low || "verification code" in low || "one-time" in low
            } || HandoffDetector.looksLikeSplitOtp(signals)
            val labels = try { a11y?.screenElements(50)?.map { it.label }.orEmpty() } catch (_: Exception) { emptyList() }

            val blockReason = WebRtcPolicy.shouldBlockStreamFrame(pkg, hasPassword, hasOtp, labels)
            if (blockReason != null) {
                _state.update {
                    it.copy(
                        phase = WebRtcPhase.BLOCKED,
                        blockedReason = blockReason,
                        framesBlocked = it.framesBlocked + 1,
                        lastStatus = "Privacy block: $blockReason"
                    )
                }
                delay(WebRtcPolicy.STREAM_MIN_INTERVAL_MS)
                continue
            }

            val rawBmp: Bitmap? = try {
                CaptureService.instance?.captureBitmap()
                    ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) a11y?.captureScreenshotBitmap(550L) else null
            } catch (_: Exception) {
                null
            }
            if (rawBmp != null) {
                var scaled: Bitmap? = null
                try {
                    if (!ModelClient.isNearBlack(rawBmp)) {
                        val targetW = rawBmp.width.coerceAtMost(WebRtcPolicy.STREAM_MAX_WIDTH)
                        val targetH = ((rawBmp.height.toLong() * targetW) / rawBmp.width.coerceAtLeast(1))
                            .toInt().coerceAtLeast(1)
                        val outBmp = if (rawBmp.width > targetW) {
                            Bitmap.createScaledBitmap(rawBmp, targetW, targetH, true).also { scaled = it }
                        } else {
                            rawBmp
                        }
                        val bos = ByteArrayOutputStream(32 * 1024)
                        outBmp.compress(Bitmap.CompressFormat.JPEG, WebRtcPolicy.STREAM_JPEG_QUALITY, bos)
                        val bytes = bos.toByteArray()
                        onFrameReady?.invoke(bytes, outBmp.width, outBmp.height)
                        val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                        _state.update {
                            it.copy(
                                phase = WebRtcPhase.ACTIVE,
                                blockedReason = null,
                                framesSent = it.framesSent + 1,
                                latencyMs = latency,
                                lastStatus = "Streaming ${outBmp.width}x${outBmp.height} (${latency}ms)"
                            )
                        }
                    }
                } finally {
                    try { scaled?.recycle() } catch (_: Exception) {}
                    try { rawBmp.recycle() } catch (_: Exception) {}
                }
            }
            delay(WebRtcPolicy.STREAM_MIN_INTERVAL_MS)
        }
    }
}
