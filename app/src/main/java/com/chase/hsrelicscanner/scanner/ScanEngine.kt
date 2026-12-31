package com.chase.hsrelicscanner.scanner

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.chase.hsrelicscanner.core.CaptureCandidate
import com.chase.hsrelicscanner.core.FrameSample
import com.chase.hsrelicscanner.core.FrameSelector
import com.chase.hsrelicscanner.core.FinalizedRun
import com.chase.hsrelicscanner.core.RunOutcome
import com.chase.hsrelicscanner.video.LumaSampler
import com.chase.hsrelicscanner.video.ScanRegions
import com.chase.hsrelicscanner.video.VideoFrameDecoder
import com.chase.hsrelicscanner.video.VideoInputException
import com.chase.hsrelicscanner.video.YuvFrameBuffer
import com.chase.hsrelicscanner.video.displaySize
import com.chase.hsrelicscanner.video.normalizeRotation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Stage 1 pipeline: MediaCodec decode -> low-rate luma analysis -> stable-run state
 * machine -> sharpest frame per run -> cached panel crop + full frame.
 */
class ScanEngine(context: Context) {
    private val appContext = context.applicationContext
    private val decoder = VideoFrameDecoder(appContext)
    private val store = CaptureStore(File(appContext.filesDir, "scans"))

    suspend fun scan(
        uri: Uri,
        onProgress: (ScanProgress) -> Unit,
        onRunFinalized: (FinalizedRun) -> Unit = {},
    ): ScanResult = withContext(Dispatchers.Default) {
        val startedAt = SystemClock.elapsedRealtime()
        val job = coroutineContext[Job]
        val info = decoder.readInfo(uri)
        if (info.displayWidth <= info.displayHeight) {
            throw VideoInputException(
                "This recording is portrait (${info.displayWidth}x${info.displayHeight}). " +
                    "Record the HSR relic inventory in landscape, then import it again.",
            )
        }

        val scanDir = try {
            store.prepareScanDir()
        } catch (e: Exception) {
            throw VideoInputException(e.message ?: "Could not prepare the scan cache.", e)
        }

        val selector = FrameSelector()
        val captures = ArrayList<CaptureRecord>()
        val rotation = normalizeRotation(info.rotationDegrees)
        // Four samples a second is not enough for fast tapping: a quick tap-and-hold can be
        // as short as a quarter second, which left most relics with too few still samples.
        val sampleIntervalUs = 50_000L
        var lastSampledPts = Long.MIN_VALUE
        var lastProgressAt = 0L
        var decodedFrames = 0
        var sampledFrames = 0
        var retapsSkipped = 0
        var scrollRunsSkipped = 0

        var regions: ScanRegions? = null
        var analysisLuma = ByteArray(0)
        var analysisRawW = 0
        var analysisRawH = 0
        var rawBest: YuvFrameBuffer? = null
        var rawBestRunId = -1
        var displayWidth = 0
        var displayHeight = 0

        fun emitProgress(ptsUs: Long, force: Boolean = false) {
            val now = SystemClock.elapsedRealtime()
            if (!force && now - lastProgressAt < 90L) return
            lastProgressAt = now
            onProgress(
                ScanProgress(
                    decodedFrames = decodedFrames,
                    sampledFrames = sampledFrames,
                    kept = captures.size,
                    retapsSkipped = retapsSkipped,
                    scrollRunsSkipped = scrollRunsSkipped,
                    ptsUs = ptsUs,
                    durationUs = info.durationUs,
                ),
            )
        }

        fun handleFinalized(finalized: List<FinalizedRun>) {
            for (event in finalized) {
                onRunFinalized(event)
                when (event.outcome) {
                    RunOutcome.DUPLICATE_REVISIT -> retapsSkipped++
                    RunOutcome.SKIPPED_SCROLL -> scrollRunsSkipped++
                    RunOutcome.CAPTURED -> {
                        val candidate = event.candidate
                            ?: throw IllegalStateException("Captured run had no candidate")
                        val best = rawBest
                        if (best == null || rawBestRunId != candidate.runId) {
                            throw IllegalStateException(
                                "Best-frame payload out of sync (run ${candidate.runId}, " +
                                    "stored run $rawBestRunId)",
                            )
                        }
                        val activeRegions = regions
                            ?: throw IllegalStateException("Frame regions were not initialized")
                        val frame = best.toDisplayBitmap()
                        try {
                            captures += store.saveCapture(scanDir, frame, activeRegions, candidate)
                        } finally {
                            frame.recycle()
                        }
                        rawBest = null
                        rawBestRunId = -1
                    }
                }
            }
        }

        emitProgress(0L, force = true)

        try {
            decoder.decode(uri) { ptsUs, image ->
                if (job?.isActive == false) throw CancellationException("Scan cancelled")
                decodedFrames++

                val due = lastSampledPts == Long.MIN_VALUE || ptsUs - lastSampledPts >= sampleIntervalUs
                if (due) {
                    val crop = image.cropRect
                    val rawW = crop.width() and 1.inv()
                    val rawH = crop.height() and 1.inv()
                    if (rawW > 1 && rawH > 1) {
                        if (analysisRawW != rawW || analysisRawH != rawH) {
                            analysisRawW = rawW
                            analysisRawH = rawH
                            analysisLuma = ByteArray(rawW * rawH)
                        }
                        LumaSampler.copyLuma(image, analysisLuma, rawW, rawH)

                        val activeRegions = regions ?: run {
                            val (dw, dh) = displaySize(rawW, rawH, rotation)
                            if (dw <= dh) {
                                throw VideoInputException(
                                    "The decoded video is portrait. Record the HSR inventory in landscape.",
                                )
                            }
                            displayWidth = dw
                            displayHeight = dh
                            ScanRegions.forDisplay(dw, dh).also { regions = it }
                        }

                        val panel = LumaSampler.samplePatch(
                            analysisLuma,
                            rawW,
                            rawH,
                            rotation,
                            activeRegions.panelFeature,
                            PANEL_PATCH_W,
                            PANEL_PATCH_H,
                        )
                        val grid = LumaSampler.samplePatch(
                            analysisLuma,
                            rawW,
                            rawH,
                            rotation,
                            activeRegions.grid,
                            GRID_PATCH_W,
                            GRID_PATCH_H,
                        )
                        val sharpness = LumaSampler.sharpness(
                            analysisLuma,
                            rawW,
                            rawH,
                            rotation,
                            activeRegions.panelFeature,
                            step = 2,
                        )

                        val step = selector.add(
                            FrameSample(
                                timestampUs = ptsUs,
                                panel = panel,
                                grid = grid,
                                sharpness = sharpness,
                            ),
                        )
                        handleFinalized(step.finalized)
                        val keepRun = step.keepForRunId
                        if (keepRun != null) {
                            rawBest = YuvFrameBuffer.capture(image, rotation)
                            rawBestRunId = keepRun
                        }
                        sampledFrames++
                        lastSampledPts = ptsUs
                    }
                }
                emitProgress(ptsUs)
            }

            handleFinalized(selector.flush())
        } catch (e: CancellationException) {
            throw e
        } catch (e: VideoInputException) {
            throw e
        } catch (e: Exception) {
            throw VideoInputException(
                "Video decoding failed: ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        }

        val finalRegions = regions
        if (finalRegions == null || displayWidth == 0 || displayHeight == 0) {
            throw VideoInputException("No usable video frames were found in this recording.")
        }

        emitProgress(info.durationUs, force = true)
        ScanResult(
            captures = captures.toList(),
            kept = captures.size,
            retapsSkipped = retapsSkipped,
            scrollRunsSkipped = scrollRunsSkipped,
            decodedFrames = decodedFrames,
            sampledFrames = sampledFrames,
            durationUs = info.durationUs,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            rotationDegrees = rotation,
            elapsedMs = SystemClock.elapsedRealtime() - startedAt,
        )
    }

    companion object {
        // Higher-resolution analysis patches: fine enough that a selection outline or a
        // single changed digit in the panel moves several sampled pixels, which the
        // re-tap vs. new-relic checks rely on.
        const val PANEL_PATCH_W = 160
        const val PANEL_PATCH_H = 240
        const val GRID_PATCH_W = 240
        const val GRID_PATCH_H = 144
    }
}
