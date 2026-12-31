package com.chase.hsrelicscanner.scanner

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import com.chase.hsrelicscanner.core.CaptureCandidate
import com.chase.hsrelicscanner.video.ScanRegions
import kotlin.math.roundToInt

data class ScanProgress(
    val decodedFrames: Int = 0,
    val sampledFrames: Int = 0,
    val kept: Int = 0,
    val retapsSkipped: Int = 0,
    val scrollRunsSkipped: Int = 0,
    val ptsUs: Long = 0L,
    val durationUs: Long = 0L,
) {
    val fraction: Float
        get() = if (durationUs > 0L) {
            (ptsUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
}

data class CaptureRecord(
    val number: Int,
    val timestampUs: Long,
    val runStartUs: Long,
    val runEndUs: Long,
    val sharpness: Double,
    val framesInRun: Int,
    val panelImagePath: String,
    val fullImagePath: String,
    val frameWidth: Int,
    val frameHeight: Int,
)

data class ScanResult(
    val captures: List<CaptureRecord>,
    val kept: Int,
    val retapsSkipped: Int,
    val scrollRunsSkipped: Int,
    val decodedFrames: Int,
    val sampledFrames: Int,
    val durationUs: Long,
    val displayWidth: Int,
    val displayHeight: Int,
    val rotationDegrees: Int,
    val elapsedMs: Long,
)

/**
 * Writes only the chosen frames: a crop of the relic detail panel plus the full frame.
 * Every new scan replaces the previous scan directory, so cache stays bounded.
 */
class CaptureStore(private val baseDir: java.io.File) {

    fun prepareScanDir(): java.io.File {
        val dir = java.io.File(baseDir, "latest")
        if (dir.exists()) dir.deleteRecursively()
        if (!dir.mkdirs() && !dir.isDirectory) {
            throw java.io.IOException("Could not create the scan cache folder.")
        }
        return dir
    }

    fun saveCapture(
        dir: java.io.File,
        frame: Bitmap,
        regions: ScanRegions,
        candidate: CaptureCandidate,
    ): CaptureRecord {
        require(frame.width > 1 && frame.height > 1) { "Frame bitmap is empty" }
        val crop = panelCropRect(regions, frame.width, frame.height)
        val panel = Bitmap.createBitmap(frame, crop.left, crop.top, crop.width(), crop.height())
        val stem = "relic_%03d".format(candidate.number)
        val panelFile = java.io.File(dir, "${stem}_panel.jpg")
        val fullFile = java.io.File(dir, "${stem}_full.jpg")
        try {
            writeJpeg(panel, panelFile, 92)
            writeJpeg(frame, fullFile, 86)
        } finally {
            panel.recycle()
        }
        return CaptureRecord(
            number = candidate.number,
            timestampUs = candidate.timestampUs,
            runStartUs = candidate.runStartUs,
            runEndUs = candidate.runEndUs,
            sharpness = candidate.sharpness,
            framesInRun = candidate.framesInRun,
            panelImagePath = panelFile.absolutePath,
            fullImagePath = fullFile.absolutePath,
            frameWidth = frame.width,
            frameHeight = frame.height,
        )
    }

    private fun panelCropRect(regions: ScanRegions, width: Int, height: Int): Rect {
        val roi = regions.panelCrop
        val left = (roi.left * width).roundToInt().coerceIn(0, width - 1)
        val top = (roi.top * height).roundToInt().coerceIn(0, height - 1)
        val right = (roi.right * width).roundToInt().coerceIn(left + 1, width)
        val bottom = (roi.bottom * height).roundToInt().coerceIn(top + 1, height)
        return Rect(left, top, right, bottom)
    }

    private fun writeJpeg(bitmap: Bitmap, file: java.io.File, quality: Int) {
        java.io.FileOutputStream(file).use { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                throw java.io.IOException("Could not write ${file.name}.")
            }
        }
    }

    companion object {
        fun decodeFile(path: String): Bitmap? = BitmapFactory.decodeFile(path)
    }
}
