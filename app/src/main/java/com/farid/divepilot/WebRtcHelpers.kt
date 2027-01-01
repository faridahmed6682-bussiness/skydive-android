package com.farid.divepilot

/**
 * Pure JVM-testable helpers for real WebRTC video encoding and honest telemetry counters.
 */
object WebRtcFrameConverter {
    /**
     * Convert an ARGB_8888 pixel array into NV21 (YUV420SP) for org.webrtc.NV21Buffer.
     * Enforces even width & height (required by 4:2:0 chroma subsampling).
     * Returns null if dimensions are invalid (< 2x2) or pixel buffer is too small.
     */
    data class Nv21Frame(val data: ByteArray, val width: Int, val height: Int)

    fun argbToNv21(argb: IntArray, width: Int, height: Int): Nv21Frame? {
        if (width < 2 || height < 2 || argb.size < width * height) return null
        val evenW = width and 1.inv()
        val evenH = height and 1.inv()
        if (evenW < 2 || evenH < 2) return null

        val frameSize = evenW * evenH
        val nv21 = ByteArray(frameSize + frameSize / 2)
        var yIndex = 0
        var uvIndex = frameSize

        for (j in 0 until evenH) {
            val rowOffset = j * width
            for (i in 0 until evenW) {
                val pixel = argb[rowOffset + i]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF

                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                nv21[yIndex++] = y.coerceIn(0, 255).toByte()

                if ((j and 1) == 0 && (i and 1) == 0) {
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    nv21[uvIndex++] = v.coerceIn(0, 255).toByte()
                    nv21[uvIndex++] = u.coerceIn(0, 255).toByte()
                }
            }
        }
        return Nv21Frame(nv21, evenW, evenH)
    }
}

/**
 * Guarantees framesSent NEVER increments artificially when disconnected, paused,
 * privacy-blocked, or when no real VideoFrame was delivered to org.webrtc.VideoSource.
 */
object WebRtcTelemetryPolicy {
    fun shouldCountFrameSent(
        peerConnected: Boolean,
        paused: Boolean,
        blocked: Boolean,
        frameEmittedToSource: Boolean
    ): Boolean = peerConnected && !paused && !blocked && frameEmittedToSource
}
