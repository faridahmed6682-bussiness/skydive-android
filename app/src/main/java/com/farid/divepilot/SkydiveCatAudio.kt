package com.farid.divepilot

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

/**
 * Zero-asset, copyright-free AudioTrack PCM synth engine for the Skydive Cat.
 * Generates cute chimes, meow trills, and lullabies directly in Kotlin and emits
 * real-time RMS amplitude (0f..1f) so the cat's mouth & notes sync frame-accurately.
 * Automatically acquires AudioFocus and yields to phone calls / media playback.
 */
class SkydiveCatAudio(context: Context) {
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val playing = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var focusRequest: AudioFocusRequest? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        ) {
            stop()
        }
    }

    fun isPlaying(): Boolean = playing.get()

    fun stop() {
        generation.incrementAndGet()
        playing.set(false)
        val t = activeTrack
        activeTrack = null
        try {
            t?.let {
                it.pause()
                it.flush()
                it.release()
            }
        } catch (_: Exception) {}
        abandonFocus()
    }

    fun playMelody(
        melody: SynthMelody,
        onLevel: (Float) -> Unit,
        onDone: () -> Unit
    ) {
        stop()
        val gen = generation.incrementAndGet()
        if (!requestFocus()) {
            onDone()
            return
        }
        playing.set(true)
        Thread {
            var track: AudioTrack? = null
            try {
                val sampleRate = 22050
                val notes = melodyNotes(melody)
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4096)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                if (gen != generation.get()) return@Thread
                activeTrack = track
                if (gen != generation.get()) {
                    if (activeTrack === track) activeTrack = null
                    return@Thread
                }
                track.play()

                val chunkSamples = 735 // ~33ms frame sync chunk
                val pcm = ShortArray(chunkSamples)
                var phase = 0.0
                for (note in notes) {
                    if (gen != generation.get()) break
                    val totalSamples = (note.durationMs * sampleRate / 1000L).toInt().coerceAtLeast(1)
                    var written = 0
                    while (written < totalSamples && gen == generation.get()) {
                        val n = minOf(chunkSamples, totalSamples - written)
                        var sumSq = 0.0
                        for (i in 0 until n) {
                            val idx = written + i
                            val t = idx.toDouble() / totalSamples.toDouble()
                            // Smooth ADSR-like envelope prevents speaker clicks/pops.
                            val env = when {
                                t < 0.08 -> t / 0.08
                                t > 0.78 -> ((1.0 - t) / 0.22).coerceAtLeast(0.0)
                                else -> 1.0 - 0.18 * ((t - 0.08) / 0.70)
                            }
                            val freq = note.startHz + (note.endHz - note.startHz) * t
                            val sample = if (note.startHz <= 1f) {
                                0.0
                            } else {
                                phase += 2.0 * PI * freq / sampleRate
                                // Warm blend of sine + subtle 2nd harmonic = cute bell/meow timbre.
                                (0.78 * sin(phase) + 0.22 * sin(phase * 2.0)) * env * note.gain
                            }
                            val s = (sample * Short.MAX_VALUE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                            pcm[i] = s.toShort()
                            sumSq += sample * sample
                        }
                        val rms = (kotlin.math.sqrt(sumSq / n) * 2.7).toFloat().coerceIn(0f, 1f)
                        onLevel(rms)
                        try {
                            track.write(pcm, 0, n)
                        } catch (_: Exception) {
                            break
                        }
                        written += n
                    }
                }
            } catch (_: Exception) {
            } finally {
                if (gen == generation.get()) {
                    onLevel(0f)
                    playing.set(false)
                }
                if (activeTrack === track) activeTrack = null
                try {
                    track?.pause()
                    track?.flush()
                    track?.release()
                } catch (_: Exception) {}
                if (gen == generation.get()) {
                    abandonFocus()
                    onDone()
                }
            }
        }.apply {
            name = "skydive-cat-synth"
            isDaemon = true
            start()
        }
    }

    private fun requestFocus(): Boolean {
        val am = audioManager ?: return true
        return try {
            if (Build.VERSION.SDK_INT >= 26) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setOnAudioFocusChangeListener(focusListener)
                    .build()
                focusRequest = req
                am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    focusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        } catch (_: Exception) {
            true
        }
    }

    private fun abandonFocus() {
        val am = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusListener)
            }
        } catch (_: Exception) {}
    }

    private data class SynthNote(
        val startHz: Float,
        val endHz: Float,
        val durationMs: Long,
        val gain: Float = 0.28f
    )

    private fun melodyNotes(melody: SynthMelody): List<SynthNote> = when (melody) {
        SynthMelody.MEOW_TRILL -> listOf(
            SynthNote(520f, 890f, 150L, 0.30f),
            SynthNote(890f, 640f, 210L, 0.24f),
            SynthNote(0f, 0f, 60L, 0f),
            SynthNote(680f, 980f, 120L, 0.20f)
        )
        SynthMelody.HAPPY_CHIME -> listOf(
            SynthNote(523f, 523f, 190L), // C5
            SynthNote(659f, 659f, 190L), // E5
            SynthNote(784f, 784f, 190L), // G5
            SynthNote(1047f, 1047f, 300L), // C6
            SynthNote(880f, 880f, 170L), // A5
            SynthNote(784f, 784f, 220L), // G5
            SynthNote(0f, 0f, 80L, 0f),
            SynthNote(659f, 659f, 180L), // E5
            SynthNote(784f, 784f, 180L), // G5
            SynthNote(698f, 698f, 180L), // F5
            SynthNote(659f, 659f, 180L), // E5
            SynthNote(587f, 587f, 190L), // D5
            SynthNote(523f, 523f, 360L, 0.26f), // C5
            SynthNote(580f, 920f, 180L, 0.22f) // tiny happy meow finale!
        )
        SynthMelody.LULLABY -> listOf(
            SynthNote(392f, 392f, 360L, 0.18f), // G4
            SynthNote(392f, 392f, 240L, 0.17f),
            SynthNote(440f, 440f, 500L, 0.18f), // A4
            SynthNote(392f, 392f, 420L, 0.17f), // G4
            SynthNote(523f, 523f, 420L, 0.18f), // C5
            SynthNote(494f, 494f, 680L, 0.16f), // B4
            SynthNote(0f, 0f, 100L, 0f),
            SynthNote(392f, 392f, 340L, 0.16f),
            SynthNote(440f, 440f, 440L, 0.15f),
            SynthNote(392f, 392f, 400L, 0.14f),
            SynthNote(587f, 587f, 420L, 0.15f),
            SynthNote(523f, 523f, 700L, 0.14f)
        )
    }

    companion object {
        val CUTE_BANGLA_RHYMES = listOf(
            "মেঘের ওপরে উড়ে চলি, আমি স্কাইডাইভ বিড়াল! বলো কী কাজ করব?",
            "লা লা লা, তারা গনি আকাশে, তোমার ফোনে আছি পাশে!",
            "মিউ মিউ, ছোট্ট ডানা মেলে, সব কাজ দেব সহজে খেলে!"
        )
    }
}
