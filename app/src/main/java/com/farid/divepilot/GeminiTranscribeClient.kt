package com.farid.divepilot

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** Pure JVM-testable protocol helpers for Gemini Transcribe Live 1 & Transcribe 1 fallback STT. */
object TranscribeProtocol {
    const val LIVE_MODEL = "gemini-transcribe-live-1"
    const val BATCH_MODEL = "gemini-transcribe-1"

    fun setupJson(languageCode: String = "bn-BD"): String {
        val lang = languageCode.trim().ifBlank { "bn-BD" }
        return """{"setup":{"model":"models/$LIVE_MODEL","generationConfig":{"responseModalities":["TEXT"]},"inputAudioTranscription":{"languageCodes":["${LiveProtocol.esc(lang)}"],"mode":"SMART","customVocabulary":["DivePilot","Facebook","WhatsApp","YouTube","Chrome","bKash","Nagad","Daraz","Settings"]}}}"""
    }

    fun realtimeAudioJson(pcm16Base64: String): String =
        """{"realtimeInput":{"mediaChunks":[{"mimeType":"audio/pcm;rate=16000","data":"$pcm16Base64"}]}}"""

    fun wrapPcm16AsWav(pcm: ByteArray, sampleRate: Int = 16000, channels: Int = 1): ByteArray {
        val byteRate = sampleRate * channels * 2
        val totalDataLen = pcm.size + 36
        val header = ByteArray(44)
        fun putAscii(offset: Int, s: String) { s.toByteArray(Charsets.US_ASCII).copyInto(header, offset) }
        fun putIntLE(offset: Int, v: Int) {
            header[offset] = (v and 0xff).toByte()
            header[offset + 1] = ((v shr 8) and 0xff).toByte()
            header[offset + 2] = ((v shr 16) and 0xff).toByte()
            header[offset + 3] = ((v shr 24) and 0xff).toByte()
        }
        fun putShortLE(offset: Int, v: Int) {
            header[offset] = (v and 0xff).toByte()
            header[offset + 1] = ((v shr 8) and 0xff).toByte()
        }
        putAscii(0, "RIFF")
        putIntLE(4, totalDataLen)
        putAscii(8, "WAVE")
        putAscii(12, "fmt ")
        putIntLE(16, 16)
        putShortLE(20, 1) // PCM
        putShortLE(22, channels)
        putIntLE(24, sampleRate)
        putIntLE(28, byteRate)
        putShortLE(32, channels * 2)
        putShortLE(34, 16)
        putAscii(36, "data")
        putIntLE(40, pcm.size)
        return header + pcm
    }

    fun extractTranscript(rawJson: String): String? {
        if (rawJson.isBlank()) return null
        Regex(""""(?:inputTranscription|transcript)"\s*:\s*\{[^{}]*"text"\s*:\s*"((?:\\.|[^"\\])*)"""")
            .find(rawJson)?.groupValues?.getOrNull(1)?.let { return unescapeBasic(it).trim().takeIf { s -> s.isNotBlank() } }
        Regex(""""text"\s*:\s*"((?:\\.|[^"\\])*)"""")
            .find(rawJson)?.groupValues?.getOrNull(1)?.let { return unescapeBasic(it).trim().takeIf { s -> s.isNotBlank() } }
        return null
    }

    /**
     * Merges progressive/interim STT updates without duplicating overlapping prefixes
     * (e.g. "ফেস" -> "ফেসবুক" -> "ফেসবুকে খোলো" collapses to "ফেসবুকে খোলো").
     */
    fun mergeTranscriptChunk(parts: MutableList<String>, rawChunk: String) {
        val chunk = rawChunk.trim()
        if (chunk.isBlank()) return
        if (parts.isEmpty()) {
            parts.add(chunk)
            return
        }
        val combined = parts.joinToString(" ")
        if (chunk == combined || combined.startsWith(chunk)) return
        if (chunk.startsWith(combined)) {
            parts.clear()
            parts.add(chunk)
            return
        }
        val last = parts.last()
        when {
            chunk == last || last.startsWith(chunk) -> return
            chunk.startsWith(last) -> parts[parts.lastIndex] = chunk
            else -> parts.add(chunk)
        }
    }

    private fun unescapeBasic(s: String): String =
        s.replace("\\n", "\n").replace("\\\"", "\"").replace("\\\\", "\\")
}

/**
 * Fallback Speech-to-Text using:
 * 1. `gemini-transcribe-live-1` (Unlimited RPM/RPD, 50K TPM, low-latency streaming BidiGenerateContent)
 * 2. `gemini-transcribe-1` (300 RPD, REST `generateContent` with WAV-wrapped PCM16)
 * Triggered when Android SpeechRecognizer fails or is unavailable on the device.
 */
object GeminiTranscribeClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    private val running = AtomicBoolean(false)

    fun isRecording(): Boolean = running.get()

    @SuppressLint("MissingPermission")
    fun captureAndTranscribeAsync(
        apiKey: String,
        languageCode: String = "bn-BD",
        maxDurationMs: Long = 6500L,
        onStatus: (String) -> Unit = {},
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            onError("Gemini key নেই")
            return
        }
        if (!running.compareAndSet(false, true)) return

        Thread({
            var recorder: AudioRecord? = null
            var ws: WebSocket? = null
            val pcmBuffer = ByteArrayOutputStream()
            val transcriptParts = ArrayList<String>()
            val wsReady = CountDownLatch(1)
            val wsDone = CountDownLatch(1)
            val wsFailed = AtomicBoolean(false)
            try {
                val sampleRate = 16_000
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuf <= 0) {
                    onError("মাইক শুরু করা যায়নি")
                    return@Thread
                }
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, sampleRate / 2 * 2)
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    onError("মাইক অডিও ইনিশিয়ালাইজ হয়নি")
                    return@Thread
                }

                onStatus("🎙️ Gemini Transcribe Live শুনছে…")
                ws = httpClient.newWebSocket(
                    Request.Builder().url(LiveProtocol.wsUrl(cleanKey)).build(),
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send(TranscribeProtocol.setupJson(languageCode))
                            wsReady.countDown()
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            parseLiveTranscript(text)?.let { chunk ->
                                synchronized(transcriptParts) {
                                    TranscribeProtocol.mergeTranscriptChunk(transcriptParts, chunk)
                                }
                            }
                            if (text.contains("turnComplete") || text.contains("final")) {
                                wsDone.countDown()
                            }
                        }

                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            onMessage(webSocket, bytes.utf8())
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            wsFailed.set(true)
                            wsReady.countDown()
                            wsDone.countDown()
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            wsDone.countDown()
                        }
                    }
                )
                wsReady.await(3, TimeUnit.SECONDS)

                recorder.startRecording()
                val chunk = ByteArray(3200) // 100ms at 16kHz mono PCM16
                val startMs = System.currentTimeMillis()
                var heardSpeech = false
                var lastLoudMs = startMs
                while (System.currentTimeMillis() - startMs < maxDurationMs) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read < 0) break
                    if (read == 0) continue
                    pcmBuffer.write(chunk, 0, read)
                    val avgAmp = averageAmplitude(chunk, read)
                    val now = System.currentTimeMillis()
                    if (avgAmp > 450) {
                        heardSpeech = true
                        lastLoudMs = now
                    }
                    if (!wsFailed.get()) {
                        val b64 = Base64.encodeToString(chunk, 0, read, Base64.NO_WRAP)
                        ws?.send(TranscribeProtocol.realtimeAudioJson(b64))
                    }
                    if (heardSpeech && now - lastLoudMs > 1400L) break
                    if (!heardSpeech && now - startMs > 4000L) break
                }
                recorder.stop()
                ws?.send("""{"realtimeInput":{"audioStreamEnd":true}}""")
                wsDone.await(2500, TimeUnit.MILLISECONDS)
                ws?.close(1000, "done")

                val liveText = synchronized(transcriptParts) { transcriptParts.joinToString(" ").trim() }
                if (liveText.isNotBlank()) {
                    onResult(liveText)
                    return@Thread
                }

                // Secondary fallback: batch REST gemini-transcribe-1 (300 RPD)
                val pcmBytes = pcmBuffer.toByteArray()
                if (pcmBytes.size < 3200) {
                    onError("কোনো কথা শোনা যায়নি")
                    return@Thread
                }
                val batchText = transcribeBatchRest(cleanKey, pcmBytes, languageCode)
                if (!batchText.isNullOrBlank()) {
                    onResult(batchText)
                } else {
                    onError("কথা বোঝা যায়নি")
                }
            } catch (e: Exception) {
                val safe = LiveProtocol.sanitizeReason(e.message.orEmpty(), cleanKey)
                onError("ট্রান্সক্রিপশন ব্যর্থ: $safe")
            } finally {
                try { recorder?.release() } catch (_: Exception) {}
                try { ws?.cancel() } catch (_: Exception) {}
                running.set(false)
            }
        }, "DivePilot-Transcribe").apply {
            isDaemon = true
            start()
        }
    }

    private fun parseLiveTranscript(raw: String): String? {
        try {
            val obj = JSONObject(raw)
            val sc = obj.optJSONObject("serverContent") ?: return null
            sc.optJSONObject("inputTranscription")?.optString("text", "")
                ?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                val sb = StringBuilder()
                for (i in 0 until parts.length()) {
                    parts.optJSONObject(i)?.optString("text", "")?.let { sb.append(it) }
                }
                val t = sb.toString().trim()
                if (t.isNotBlank()) return t
            }
        } catch (_: Exception) {}
        return null
    }

    private fun transcribeBatchRest(apiKey: String, pcmBytes: ByteArray, languageCode: String): String? {
        val wavB64 = Base64.encodeToString(TranscribeProtocol.wrapPcm16AsWav(pcmBytes), Base64.NO_WRAP)
        val url = "https://generativelanguage.googleapis.com/v1beta/models/${TranscribeProtocol.BATCH_MODEL}:generateContent"
        val body = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", JSONArray().apply {
                    put(JSONObject().put("text", "Transcribe this audio accurately in $languageCode. Output only the spoken words."))
                    put(JSONObject().put("inlineData", JSONObject().apply {
                        put("mimeType", "audio/wav")
                        put("data", wavB64)
                    }))
                })
            }))
        }
        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody(jsonMediaType))
            .build()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (resp.code !in 200..299) return null
                val raw = resp.body?.string().orEmpty()
                val parts = JSONObject(raw).optJSONArray("candidates")
                    ?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                val sb = StringBuilder()
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        parts.optJSONObject(i)?.optString("text", "")?.let { sb.append(it) }
                    }
                }
                sb.toString().trim().takeIf { it.isNotBlank() }
                    ?: TranscribeProtocol.extractTranscript(raw)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun averageAmplitude(pcm: ByteArray, len: Int): Int {
        var sum = 0L
        var count = 0
        var i = 0
        while (i + 1 < len) {
            val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)).toShort().toInt()
            sum += abs(sample)
            count++
            i += 2
        }
        return if (count == 0) 0 else (sum / count).toInt()
    }
}
