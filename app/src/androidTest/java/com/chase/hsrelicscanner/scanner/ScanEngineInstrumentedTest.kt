package com.chase.hsrelicscanner.scanner

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chase.hsrelicscanner.core.FinalizedRun
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

/**
 * On-device smoke test of the real MediaCodec + frame-selection + JPEG pipeline.
 *
 * Not part of CI. Run locally against an emulator or phone:
 *   adb push sample.mp4 /sdcard/Android/data/com.chase.hsrelicscanner/files/sample.mp4
 *   ./gradlew connectedDebugAndroidTest
 *
 * The synthetic clip is 30 fps, 126 frames, and shows panel A for ~1.15 s, a 0.35 s
 * cross-fade to panel B, panel B for ~1.85 s, a cross-fade back to A, then A again.
 * Expected: 2 relics kept, the last panel treated as a duplicate re-tap.
 */
@RunWith(AndroidJUnit4::class)
class ScanEngineInstrumentedTest {

    @Test
    fun scansSyntheticRecordingEndToEnd() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val external = context.getExternalFilesDir(null) ?: context.filesDir
        val videoName = InstrumentationRegistry.getArguments().getString("video") ?: "sample.mp4"
        val video = File(external, videoName)
        assumeTrue(
            "Push $videoName to ${video.absolutePath} before running this test",
            video.isFile && video.length() > 0L,
        )
        val expected = InstrumentationRegistry.getArguments()
        val expectWidth = expected.getString("width")?.toIntOrNull() ?: 1920
        val expectHeight = expected.getString("height")?.toIntOrNull() ?: 1080
        val expectKept = expected.getString("kept")?.toIntOrNull() ?: 2
        val expectRetaps = expected.getString("retaps")?.toIntOrNull() ?: 1
        val expectFrames = expected.getString("frames")?.toIntOrNull() ?: 126

        val events = ArrayList<FinalizedRun>()
        val progressCount = intArrayOf(0)
        val result = runBlocking {
            ScanEngine(context).scan(
                uri = Uri.fromFile(video),
                onProgress = { progressCount[0]++ },
                onRunFinalized = { events += it },
            )
        }

        val summary = buildString {
            appendLine(
                String.format(
                    Locale.US,
                    "kept=%d retaps=%d scroll=%d decoded=%d sampled=%d size=%dx%d elapsed=%dms progress=%d",
                    result.kept, result.retapsSkipped, result.scrollRunsSkipped,
                    result.decodedFrames, result.sampledFrames, result.displayWidth,
                    result.displayHeight, result.elapsedMs, progressCount[0],
                ),
            )
            events.forEach { e ->
                appendLine(
                    String.format(
                        Locale.US,
                        "run #%d %s at %d us sharp=%.2f frames=%d duplicateOf=%s",
                        e.runId, e.outcome, e.timestampUs, e.sharpness, e.framesInRun,
                        e.duplicateOf?.toString() ?: "-",
                    ),
                )
            }
            result.captures.forEach { c ->
                appendLine(
                    String.format(
                        Locale.US,
                        "capture #%d at %d us sharp=%.2f runFrames=%d panel=%s full=%s",
                        c.number, c.timestampUs, c.sharpness, c.framesInRun,
                        File(c.panelImagePath).name, File(c.fullImagePath).name,
                    ),
                )
            }
        }
        // Second pass: measure what the selector actually sees for the three held panels
        // (raw luma patches, before JPEG), so thresholds can be tuned against real codec output.
        val gridPatches = LinkedHashMap<String, com.chase.hsrelicscanner.core.GrayPatch>()
        val panelPatches = LinkedHashMap<String, com.chase.hsrelicscanner.core.GrayPatch>()
        val probeTimes = listOf(933_333L to "A", 2_666_666L to "B", 3_866_666L to "A2")
        val decoder = com.chase.hsrelicscanner.video.VideoFrameDecoder(context)
        val diagRegions = com.chase.hsrelicscanner.video.ScanRegions.forDisplay(expectWidth, expectHeight)
        var diagRawW = 0
        var diagRawH = 0
        var diagLuma = ByteArray(0)
        val pendingProbes = probeTimes.toMutableList()
        var diagPos = 0
        decoder.decode(Uri.fromFile(video)) { ptsUs, image ->
            while (diagPos < pendingProbes.size && ptsUs >= pendingProbes[diagPos].first) {
                val crop = image.cropRect
                val rawW = crop.width() and 1.inv()
                val rawH = crop.height() and 1.inv()
                if (diagRawW != rawW || diagRawH != rawH) {
                    diagRawW = rawW
                    diagRawH = rawH
                    diagLuma = ByteArray(rawW * rawH)
                }
                com.chase.hsrelicscanner.video.LumaSampler.copyLuma(image, diagLuma, rawW, rawH)
                val label = pendingProbes[diagPos].second
                panelPatches[label] = com.chase.hsrelicscanner.video.LumaSampler.samplePatch(
                    diagLuma, rawW, rawH, 0, diagRegions.panelFeature,
                    ScanEngine.PANEL_PATCH_W, ScanEngine.PANEL_PATCH_H,
                )
                gridPatches[label] = com.chase.hsrelicscanner.video.LumaSampler.samplePatch(
                    diagLuma, rawW, rawH, 0, diagRegions.grid,
                    ScanEngine.GRID_PATCH_W, ScanEngine.GRID_PATCH_H,
                )
                diagPos++
            }
        }
        val pairs = listOf("A" to "B", "A" to "A2", "B" to "A2")
        val probeReport = buildString {
            appendLine("--- raw luma patch metrics ---")
            for ((x, y) in pairs) {
                val p1 = panelPatches.getValue(x)
                val p2 = panelPatches.getValue(y)
                val g1 = gridPatches.getValue(x)
                val g2 = gridPatches.getValue(y)
                appendLine(
                    String.format(
                        Locale.US,
                        "panel %s-%s MAD=%.2f | grid %s-%s MAD=%.2f changed>12=%.4f >16=%.4f >24=%.4f >32=%.4f",
                        x, y, com.chase.hsrelicscanner.core.meanAbsoluteDifference(p1, p2),
                        x, y, com.chase.hsrelicscanner.core.meanAbsoluteDifference(g1, g2),
                        com.chase.hsrelicscanner.core.changedFraction(g1, g2, 12),
                        com.chase.hsrelicscanner.core.changedFraction(g1, g2, 16),
                        com.chase.hsrelicscanner.core.changedFraction(g1, g2, 24),
                        com.chase.hsrelicscanner.core.changedFraction(g1, g2, 32),
                    ),
                )
            }
        }
        File(external, "scan-probe.txt").writeText(probeReport)
        File(external, "scan-report.txt").writeText(summary + "\n" + probeReport)

        try {
            result.captures.forEach { capture ->
                val panel = BitmapFactory.decodeFile(capture.panelImagePath)
                val full = BitmapFactory.decodeFile(capture.fullImagePath)
                assertNotNull("Panel JPEG missing for #${capture.number}", panel)
                assertNotNull("Full JPEG missing for #${capture.number}", full)
                assertEquals(expectWidth, full!!.width)
                assertEquals(expectHeight, full.height)
                assertTrue(panel!!.width > expectWidth * 0.2 && panel.height > expectHeight * 0.6)
                assertTrue(File(capture.panelImagePath).length() > 3_000L)
                assertTrue(File(capture.fullImagePath).length() > 10_000L)
            }

            assertTrue("Progress was never reported\n$summary", progressCount[0] > 0)
            assertEquals("display width\n$summary", expectWidth, result.displayWidth)
            assertEquals("display height\n$summary", expectHeight, result.displayHeight)
            assertEquals("decoded frames\n$summary", expectFrames, result.decodedFrames)
            assertEquals("kept\n$summary", expectKept, result.kept)
            assertEquals("captures\n$summary", expectKept, result.captures.size)
            assertEquals("retaps\n$summary", expectRetaps, result.retapsSkipped)
            assertEquals("scroll runs\n$summary", 0, result.scrollRunsSkipped)
            assertTrue("capture timestamps\n$summary", result.captures[0].timestampUs < result.captures[1].timestampUs)
        } catch (e: AssertionError) {
            throw AssertionError(e.message + "\n--- full report ---\n" + summary + "\n" + probeReport, e)
        }
    }
}
