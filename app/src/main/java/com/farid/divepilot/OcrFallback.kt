package com.farid.divepilot

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Pure bounding-box entry produced by an OCR engine, independent of Android APIs for JVM testing. */
data class OcrLine(
    val text: String,
    val leftPx: Int,
    val topPx: Int,
    val rightPx: Int,
    val bottomPx: Int
)

object OcrBoxMapper {
    /**
     * Convert raw pixel OCR lines into normalized 0..1000 ScreenElements with `o#` IDs.
     * Skips blanks, tiny specks, and lines whose center overlaps an existing Accessibility element.
     */
    fun mapLines(
        lines: List<OcrLine>,
        imageWidth: Int,
        imageHeight: Int,
        existingElements: List<ScreenElement> = emptyList(),
        maxItems: Int = 60
    ): List<ScreenElement> {
        if (imageWidth <= 0 || imageHeight <= 0 || lines.isEmpty()) return emptyList()
        val out = ArrayList<ScreenElement>()
        val seenKeys = HashSet<String>()
        val allowedSingleGlyphs = setOf("+", "×", "x", "X", "?", "!")
        for (line in lines) {
            if (out.size >= maxItems) break
            val clean = line.text.trim().replace(Regex("\\s+"), " ")
            if (clean.length < 2 && clean !in allowedSingleGlyphs) continue
            val l = (line.leftPx * 1000 / imageWidth).coerceIn(0, 1000)
            val t = (line.topPx * 1000 / imageHeight).coerceIn(0, 1000)
            val r = (line.rightPx * 1000 / imageWidth).coerceIn(0, 1000)
            val b = (line.bottomPx * 1000 / imageHeight).coerceIn(0, 1000)
            if (r - l < 6 || b - t < 6) continue
            val cx = (l + r) / 2
            val cy = (t + b) / 2
            val dedupeKey = "${clean.lowercase()}|${cx / 40}|${cy / 40}"
            if (!seenKeys.add(dedupeKey)) continue
            val overlapsExisting = existingElements.any { el ->
                val sameLabel = el.label.isNotBlank() &&
                    (el.label.equals(clean, ignoreCase = true) ||
                        el.label.contains(clean, ignoreCase = true))
                val closeCenter = abs(el.cx - cx) <= 35 && abs(el.cy - cy) <= 28
                sameLabel && closeCenter
            }
            if (overlapsExisting) continue
            out.add(
                ScreenElement(
                    id = "o${out.size + 1}",
                    kind = "text",
                    label = clean.take(64),
                    cx = cx,
                    cy = cy,
                    left = l,
                    top = t,
                    right = r,
                    bottom = b,
                    resId = "ocr"
                )
            )
        }
        return out
    }
}

/**
 * On-device ML Kit Text Recognition fallback (~50–80ms, fully offline, zero server required).
 * Reads Canvas, WebView, Flutter, and game screens when the Accessibility tree is sparse.
 */
object OcrFallback {
    @Volatile private var recognizerInstance: com.google.mlkit.vision.text.TextRecognizer? = null

    private fun recognizer(): com.google.mlkit.vision.text.TextRecognizer =
        recognizerInstance ?: synchronized(this) {
            recognizerInstance ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                .also { recognizerInstance = it }
        }

    fun recognize(
        bitmap: Bitmap,
        existingElements: List<ScreenElement> = emptyList(),
        timeoutMs: Long = 1600L
    ): List<ScreenElement> {
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val latch = CountDownLatch(1)
            val extracted = ArrayList<OcrLine>()
            recognizer().process(image)
                .addOnSuccessListener { visionText ->
                    for (block in visionText.textBlocks) {
                        for (line in block.lines) {
                            val box = line.boundingBox ?: continue
                            extracted.add(
                                OcrLine(
                                    text = line.text,
                                    leftPx = box.left,
                                    topPx = box.top,
                                    rightPx = box.right,
                                    bottomPx = box.bottom
                                )
                            )
                        }
                    }
                    latch.countDown()
                }
                .addOnFailureListener { latch.countDown() }
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            OcrBoxMapper.mapLines(extracted, bitmap.width, bitmap.height, existingElements)
        } catch (_: Exception) {
            emptyList()
        }
    }
}
