package com.chase.hsrelicscanner.video

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.Image
import kotlin.math.max
import kotlin.math.min

/** Normalize any rotation value to one of 0, 90, 180, 270. */
fun normalizeRotation(degrees: Int): Int {
    val mod = ((degrees % 360) + 360) % 360
    return (mod / 90) * 90
}

fun displaySize(rawWidth: Int, rawHeight: Int, rotationDegrees: Int): Pair<Int, Int> {
    return if (normalizeRotation(rotationDegrees) % 180 == 0) {
        rawWidth to rawHeight
    } else {
        rawHeight to rawWidth
    }
}

/** Map a display-space pixel to raw decoder-space coordinates. Rotation is clockwise. */
fun displayToRaw(
    displayX: Int,
    displayY: Int,
    rawWidth: Int,
    rawHeight: Int,
    rotationDegrees: Int,
): Pair<Int, Int> {
    return when (normalizeRotation(rotationDegrees)) {
        90 -> displayY to (rawHeight - 1 - displayX)
        180 -> (rawWidth - 1 - displayX) to (rawHeight - 1 - displayY)
        270 -> (rawWidth - 1 - displayY) to displayX
        else -> displayX to displayY
    }
}

/**
 * Compact, owned copy of one decoded YUV_420_888 frame. Only kept for the current
 * best-frame candidate, so it can be converted after the decoder releases the frame.
 */
class YuvFrameBuffer private constructor(
    val rawWidth: Int,
    val rawHeight: Int,
    val rotationDegrees: Int,
    private val y: ByteArray,
    private val u: ByteArray,
    private val v: ByteArray,
) {
    val displayWidth: Int = displaySize(rawWidth, rawHeight, rotationDegrees).first
    val displayHeight: Int = displaySize(rawWidth, rawHeight, rotationDegrees).second

    /** Convert to an ARGB_8888 bitmap in display orientation. */
    fun toDisplayBitmap(): Bitmap {
        val rotation = normalizeRotation(rotationDegrees)
        val outW = displayWidth
        val outH = displayHeight
        val argb = IntArray(outW * outH)
        val chromaWidth = rawWidth / 2

        for (ry in 0 until rawHeight) {
            val cy = ry / 2
            val yRow = ry * rawWidth
            val cRow = cy * chromaWidth
            for (rx in 0 until rawWidth) {
                val yv = y[yRow + rx].toInt() and 0xFF
                val uv = u[cRow + rx / 2].toInt() and 0xFF
                val vv = v[cRow + rx / 2].toInt() and 0xFF

                val c = yv - 16
                val d = uv - 128
                val e = vv - 128
                val r = clamp8((298 * c + 409 * e + 128) shr 8)
                val g = clamp8((298 * c - 100 * d - 208 * e + 128) shr 8)
                val b = clamp8((298 * c + 516 * d + 128) shr 8)

                val dx: Int
                val dy: Int
                when (rotation) {
                    90 -> {
                        dx = rawHeight - 1 - ry
                        dy = rx
                    }
                    180 -> {
                        dx = rawWidth - 1 - rx
                        dy = rawHeight - 1 - ry
                    }
                    270 -> {
                        dx = ry
                        dy = rawWidth - 1 - rx
                    }
                    else -> {
                        dx = rx
                        dy = ry
                    }
                }
                argb[dy * outW + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(argb, outW, outH, Bitmap.Config.ARGB_8888)
    }

    companion object {
        /**
         * Copy the crop rectangle of [image] into compact I420 arrays. Dimensions are
         * rounded down to even numbers so chroma is always 4:2:0.
         */
        fun capture(image: Image, rotationDegrees: Int): YuvFrameBuffer {
            require(image.format == ImageFormat.YUV_420_888) {
                "Expected YUV_420_888 decoder output, got format ${image.format}"
            }
            val crop = image.cropRect
            val rawW = crop.width() and 1.inv()
            val rawH = crop.height() and 1.inv()
            require(rawW > 1 && rawH > 1) { "Decoder returned an empty frame" }

            val y = ByteArray(rawW * rawH)
            val yPlane = image.planes[0]
            val yBuffer = yPlane.buffer
            val yRowStride = yPlane.rowStride
            for (row in 0 until rawH) {
                yBuffer.position((crop.top + row) * yRowStride + crop.left)
                yBuffer.get(y, row * rawW, rawW)
            }

            val cw = rawW / 2
            val ch = rawH / 2
            val u = ByteArray(cw * ch)
            val v = ByteArray(cw * ch)
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]
            val uBuffer = uPlane.buffer
            val vBuffer = vPlane.buffer
            val uRowStride = uPlane.rowStride
            val vRowStride = vPlane.rowStride
            val uPixelStride = uPlane.pixelStride
            val vPixelStride = vPlane.pixelStride
            val chromaLeft = crop.left / 2
            val chromaTop = crop.top / 2
            for (cy in 0 until ch) {
                val uRow = (chromaTop + cy) * uRowStride
                val vRow = (chromaTop + cy) * vRowStride
                for (cx in 0 until cw) {
                    u[cy * cw + cx] = uBuffer.get(uRow + (chromaLeft + cx) * uPixelStride)
                    v[cy * cw + cx] = vBuffer.get(vRow + (chromaLeft + cx) * vPixelStride)
                }
            }

            return YuvFrameBuffer(rawW, rawH, normalizeRotation(rotationDegrees), y, u, v)
        }

        private fun clamp8(value: Int): Int = max(0, min(255, value))
    }
}

object LumaSampler {
    /**
     * Copy the Y plane's crop rectangle into a compact rawWidth x rawHeight array.
     * [dest] must be at least rawWidth * rawHeight bytes.
     */
    fun copyLuma(image: android.media.Image, dest: ByteArray, rawWidth: Int, rawHeight: Int) {
        val crop = image.cropRect
        val yPlane = image.planes[0]
        val buffer = yPlane.buffer
        val rowStride = yPlane.rowStride
        for (row in 0 until rawHeight) {
            buffer.position((crop.top + row) * rowStride + crop.left)
            buffer.get(dest, row * rawWidth, rawWidth)
        }
    }

    /**
     * Sample the compact luma plane over a normalized display-space ROI into a
     * [outW] x [outH] patch using nearest-neighbor sampling.
     */
    fun samplePatch(
        luma: ByteArray,
        rawWidth: Int,
        rawHeight: Int,
        rotationDegrees: Int,
        roi: NormRect,
        outW: Int,
        outH: Int,
    ): com.chase.hsrelicscanner.core.GrayPatch {
        val (displayW, displayH) = displaySize(rawWidth, rawHeight, rotationDegrees)
        val out = ByteArray(outW * outH)
        val xStart = roi.left * displayW
        val xSpan = (roi.right - roi.left) * displayW
        val yStart = roi.top * displayH
        val ySpan = (roi.bottom - roi.top) * displayH
        val rot = normalizeRotation(rotationDegrees)

        var index = 0
        for (oy in 0 until outH) {
            val dy = (yStart + (oy + 0.5f) * ySpan / outH).toInt()
                .coerceIn(0, displayH - 1)
            for (ox in 0 until outW) {
                val dx = (xStart + (ox + 0.5f) * xSpan / outW).toInt()
                    .coerceIn(0, displayW - 1)
                val (rx, ry) = displayToRaw(dx, dy, rawWidth, rawHeight, rot)
                out[index++] = luma[ry.coerceIn(0, rawHeight - 1) * rawWidth +
                    rx.coerceIn(0, rawWidth - 1)]
            }
        }
        return com.chase.hsrelicscanner.core.GrayPatch(outW, outH, out)
    }

    /**
     * Variance of the 4-neighbour Laplacian over the ROI, computed on native luma
     * pixels every [step] pixels. Higher means crisper edges.
     */
    fun sharpness(
        luma: ByteArray,
        rawWidth: Int,
        rawHeight: Int,
        rotationDegrees: Int,
        roi: NormRect,
        step: Int = 2,
    ): Double {
        val (displayW, displayH) = displaySize(rawWidth, rawHeight, rotationDegrees)
        val rot = normalizeRotation(rotationDegrees)
        val left = (roi.left * displayW).toInt().coerceAtLeast(step)
        val right = (roi.right * displayW).toInt().coerceAtMost(displayW - 1 - step)
        val top = (roi.top * displayH).toInt().coerceAtLeast(step)
        val bottom = (roi.bottom * displayH).toInt().coerceAtMost(displayH - 1 - step)
        if (right <= left || bottom <= top) return 0.0

        fun lumaAt(dx: Int, dy: Int): Int {
            val (rx, ry) = displayToRaw(dx, dy, rawWidth, rawHeight, rot)
            return luma[ry * rawWidth + rx].toInt() and 0xFF
        }

        var sum = 0.0
        var sumSq = 0.0
        var count = 0L
        var y = top
        while (y <= bottom) {
            var x = left
            while (x <= right) {
                val lap = 4 * lumaAt(x, y) - lumaAt(x - step, y) - lumaAt(x + step, y) -
                    lumaAt(x, y - step) - lumaAt(x, y + step)
                sum += lap
                sumSq += lap.toDouble() * lap.toDouble()
                count++
                x += step
            }
            y += step
        }
        if (count == 0L) return 0.0
        val mean = sum / count
        return (sumSq / count - mean * mean).coerceAtLeast(0.0)
    }
}
