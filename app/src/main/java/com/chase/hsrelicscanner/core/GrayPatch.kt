package com.chase.hsrelicscanner.core

/**
 * A small, allocation-light grayscale image patch sampled from a decoded video frame.
 * Pixels are unsigned 8-bit luminance values stored in a ByteArray.
 */
class GrayPatch(
    val width: Int,
    val height: Int,
    val pixels: ByteArray,
) {
    init {
        require(width > 0 && height > 0) { "Patch dimensions must be positive" }
        require(pixels.size == width * height) {
            "Expected ${width * height} pixels, got ${pixels.size}"
        }
    }

    operator fun get(x: Int, y: Int): Int = pixels[y * width + x].toInt() and 0xFF

    fun copy(): GrayPatch = GrayPatch(width, height, pixels.copyOf())
}

/** Mean absolute luminance difference, in 0..255. */
fun meanAbsoluteDifference(a: GrayPatch, b: GrayPatch): Double {
    require(a.width == b.width && a.height == b.height) { "Patch dimensions differ" }
    var sum = 0L
    val ap = a.pixels
    val bp = b.pixels
    for (i in ap.indices) {
        sum += kotlin.math.abs((ap[i].toInt() and 0xFF) - (bp[i].toInt() and 0xFF))
    }
    return sum.toDouble() / ap.size
}

/**
 * Fraction of pixels whose luminance changed by more than [delta].
 * Used to tell a small selection-border move apart from a full-grid scroll.
 */
fun changedFraction(a: GrayPatch, b: GrayPatch, delta: Int): Double {
    require(a.width == b.width && a.height == b.height) { "Patch dimensions differ" }
    var changed = 0
    val ap = a.pixels
    val bp = b.pixels
    for (i in ap.indices) {
        if (kotlin.math.abs((ap[i].toInt() and 0xFF) - (bp[i].toInt() and 0xFF)) > delta) {
            changed++
        }
    }
    return changed.toDouble() / ap.size
}
