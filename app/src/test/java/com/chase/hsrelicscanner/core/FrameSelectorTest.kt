package com.chase.hsrelicscanner.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class FrameSelectorTest {

    private val panelW = 64
    private val panelH = 96
    private val gridW = 96
    private val gridH = 64
    private val stepUs = 120_000L

    private class Harness {
        val selector = FrameSelector()
        val finalized = mutableListOf<FinalizedRun>()
        var timeUs = 0L
        var runIdSeen = 0

        fun feed(
            panel: GrayPatch,
            grid: GrayPatch,
            sharpness: Double = 100.0,
            frames: Int = 1,
        ) {
            repeat(frames) {
                timeUs += 120_000L
                val step = selector.add(FrameSample(timeUs, panel, grid, sharpness))
                finalized += step.finalized
            }
        }

        fun flush() {
            finalized += selector.flush()
        }
    }

    private fun panel(seed: Int): GrayPatch {
        val data = ByteArray(panelW * panelH)
        val rnd = Random(7000L + seed * 131L)
        for (y in 0 until panelH) {
            for (x in 0 until panelW) {
                val gradient = 20 + ((x * 3 + y + seed * 17) % 36)
                data[y * panelW + x] = gradient.toByte()
            }
        }
        repeat(12) {
            val x0 = rnd.nextInt(panelW - 14)
            val y0 = rnd.nextInt(panelH - 8)
            val w = 8 + rnd.nextInt(14)
            val h = 3 + rnd.nextInt(8)
            val value = 120 + rnd.nextInt(120)
            for (y in y0 until minOf(panelH, y0 + h)) {
                for (x in x0 until minOf(panelW, x0 + w)) {
                    data[y * panelW + x] = value.toByte()
                }
            }
        }
        // A bright horizontal title bar makes panels visually distinct, like a relic name.
        val titleY = 8 + seed * 5 % 20
        for (x in 4 until panelW - 4) {
            data[titleY * panelW + x] = 235.toByte()
            data[(titleY + 1) * panelW + x] = 200.toByte()
        }
        return GrayPatch(panelW, panelH, data)
    }

    private fun grid(selCol: Int, selRow: Int, scroll: Int = 0, noise: Int = 0): GrayPatch {
        val data = ByteArray(gridW * gridH)
        for (y in 0 until gridH) {
            for (x in 0 until gridW) {
                val col = x / 10
                val row = y / 12
                val value = if (col < 9 && row < 5) {
                    val shiftedRow = row + scroll
                    val tileSeed = shiftedRow * 37 + col * 53 + (shiftedRow / 5) * 19
                    (35 + ((tileSeed * 29 + (x % 10) * 13 + (y % 12) * 7) % 150))
                } else {
                    22
                }
                data[y * gridW + x] = value.toByte()
            }
        }
        // Selected-card outline (1 px in the low-res analysis patch).
        val x0 = selCol * 10
        val y0 = selRow * 12
        for (x in x0 until x0 + 10) {
            data[y0 * gridW + x] = 250.toByte()
            data[(y0 + 11) * gridW + x] = 250.toByte()
        }
        for (y in y0 until y0 + 12) {
            data[y * gridW + x0] = 250.toByte()
            data[y * gridW + x0 + 9] = 250.toByte()
        }
        if (noise != 0) {
            for (i in data.indices) {
                val delta = if (i % 2 == 0) noise else -noise
                data[i] = (data[i].toInt() + delta).coerceIn(0, 255).toByte()
            }
        }
        return GrayPatch(gridW, gridH, data)
    }

    private fun blend(a: GrayPatch, b: GrayPatch, t: Double): GrayPatch {
        val data = ByteArray(a.pixels.size)
        for (i in data.indices) {
            val av = a.pixels[i].toInt() and 0xFF
            val bv = b.pixels[i].toInt() and 0xFF
            data[i] = (av + (bv - av) * t).toInt().coerceIn(0, 255).toByte()
        }
        return GrayPatch(a.width, a.height, data)
    }

    private fun withNoise(patch: GrayPatch, noise: Int): GrayPatch {
        val data = ByteArray(patch.pixels.size)
        for (i in data.indices) {
            val delta = if (i % 3 == 0) noise else -noise
            data[i] = ((patch.pixels[i].toInt() and 0xFF) + delta).coerceIn(0, 255).toByte()
        }
        return GrayPatch(patch.width, patch.height, data)
    }

    private fun transition(h: Harness, from: GrayPatch, to: GrayPatch, gridFrom: GrayPatch, gridTo: GrayPatch) {
        h.feed(blend(from, to, 0.30), blend(gridFrom, gridTo, 0.30), sharpness = 40.0)
        h.feed(blend(from, to, 0.65), blend(gridFrom, gridTo, 0.65), sharpness = 25.0)
        h.feed(blend(from, to, 0.92), blend(gridFrom, gridTo, 0.92), sharpness = 35.0)
    }

    @Test
    fun keepsOneFramePerStablePanelAndSkipsTransitions() {
        val h = Harness()
        val a = panel(1)
        val b = panel(2)
        val c = panel(3)
        val g0 = grid(1, 1)

        h.feed(a, g0, frames = 6, sharpness = 80.0)
        transition(h, a, b, g0, grid(2, 1))
        h.feed(b, grid(2, 1), frames = 6, sharpness = 120.0)
        transition(h, b, c, grid(2, 1), grid(3, 1))
        h.feed(c, grid(3, 1), frames = 6, sharpness = 95.0)
        h.flush()

        val captured = h.finalized.filter { it.outcome == RunOutcome.CAPTURED }
        assertEquals(3, captured.size)
        assertEquals(listOf(1, 2, 3), captured.map { it.candidate?.number })
        assertEquals(0, h.finalized.count { it.outcome == RunOutcome.DUPLICATE_REVISIT })
        assertEquals(0, h.finalized.count { it.outcome == RunOutcome.SKIPPED_SCROLL })
        // Transition frames have low sharpness and must never become the chosen frame.
        assertTrue(captured.all { it.sharpness >= 80.0 })
    }

    private fun flipBlock(p: GrayPatch, x0: Int, y0: Int, w: Int, h: Int): GrayPatch {
        val data = p.pixels.copyOf()
        for (y in y0 until y0 + h) {
            for (x in x0 until x0 + w) {
                val i = y * p.width + x
                val v = data[i].toInt() and 0xFF
                data[i] = (if (v < 128) 255 else 0).toByte()
            }
        }
        return GrayPatch(p.width, p.height, data)
    }

    @Test
    fun choosesSharpestFrameInsideStableRun() {
        val h = Harness()
        val a = panel(11)
        val g = grid(0, 0)
        // Two stable pairs (three still samples) open the run on the third sample; from
        // there the sharpest frame wins.
        val sharpness = listOf(70.0, 110.0, 145.5, 90.0, 100.0, 150.0, 120.0, 130.0)
        sharpness.forEach { h.feed(a, g, sharpness = it) }
        h.flush()

        val captured = h.finalized.single { it.outcome == RunOutcome.CAPTURED }
        assertEquals(150.0, captured.sharpness, 0.0001)
        assertEquals(150.0, captured.candidate?.sharpness ?: 0.0, 0.0001)
        assertEquals(6, captured.framesInRun)
    }

    @Test
    fun shortHoldsOfThreeStillSamplesAreCaptured() {
        val h = Harness()
        val a = panel(81)
        val b = panel(82)
        val g = grid(1, 1)

        h.feed(a, g, frames = 4) // a quick hold
        transition(h, a, b, g, g)
        h.feed(b, g, frames = 3) // only three still samples for the second relic
        h.flush()

        val outcomes = h.finalized.map { it.outcome }
        assertEquals(listOf(RunOutcome.CAPTURED, RunOutcome.CAPTURED), outcomes)
    }

    @Test
    fun lookAlikeRelicWithUnmovedSelectionBorderIsNotADuplicate() {
        val h = Harness()
        val a = panel(91)
        // Same set, slot and art; only a few pixels of stat text differ. Selection border
        // stays on the same tile (worst case for grid-based detection).
        val b = flipBlock(a, 20, 30, 8, 5)
        val g = grid(2, 2)

        h.feed(a, g, frames = 6)
        h.feed(b, g, frames = 6)
        h.flush()

        val outcomes = h.finalized.map { it.outcome }
        assertEquals(listOf(RunOutcome.CAPTURED, RunOutcome.CAPTURED), outcomes)
        assertEquals(2, h.selector.acceptedCount)
    }

    @Test
    fun scrollStartingBeforeAnyStableRunIsSkipped() {
        val h = Harness()
        val a = panel(101)
        val g0 = grid(0, 0, scroll = 0)
        val g1 = grid(0, 0, scroll = 2)
        val g2 = grid(0, 0, scroll = 3)

        h.feed(a, g0)
        h.feed(a, g1) // big grid shift with the same panel still on screen
        h.feed(a, g1)
        h.feed(a, g2)
        h.feed(a, g2, frames = 8) // settled after the scroll
        h.flush()

        val outcomes = h.finalized.map { it.outcome }
        assertEquals(listOf(RunOutcome.SKIPPED_SCROLL), outcomes)
        assertEquals(0, h.selector.acceptedCount)
    }

    @Test
    fun afterScrollALookAlikeRelicOnAnotherTileIsCaptured() {
        val h = Harness()
        val a = panel(111)
        val b = flipBlock(a, 20, 30, 8, 5)
        val g0 = grid(0, 0, scroll = 0)
        val gEnd = grid(0, 0, scroll = 4)
        val gTap = grid(3, 2, scroll = 4)

        h.feed(a, g0)
        h.feed(a, gEnd)
        h.feed(a, gEnd, frames = 8) // settles after scroll, skipped
        h.feed(b, gTap, frames = 6) // then the user taps a look-alike relic
        h.flush()

        val outcomes = h.finalized.map { it.outcome }
        assertEquals(listOf(RunOutcome.SKIPPED_SCROLL, RunOutcome.CAPTURED), outcomes)
        assertEquals(1, h.selector.acceptedCount)
    }

    @Test
    fun tappingTheSameRelicAgainIsReportedAsARevisit() {
        val h = Harness()
        val a = panel(21)
        val b = panel(22)
        val ga = grid(1, 1)
        val gb = grid(4, 2)

        h.feed(a, ga, frames = 6)
        transition(h, a, b, ga, gb)
        h.feed(b, gb, frames = 6)
        transition(h, b, a, gb, ga)
        h.feed(a, ga, frames = 6)
        h.flush()

        val outcomes = h.finalized.map { it.outcome }
        assertEquals(
            listOf(RunOutcome.CAPTURED, RunOutcome.CAPTURED, RunOutcome.DUPLICATE_REVISIT),
            outcomes,
        )
        val revisit = h.finalized.last()
        assertEquals(1, revisit.duplicateOf)
        assertEquals(2, h.selector.acceptedCount)
    }

    @Test
    fun revisitSurvivesSmallCodecNoise() {
        val h = Harness()
        val a = panel(31)
        val b = panel(32)
        val ga = grid(1, 1)
        val gb = grid(4, 2)

        h.feed(a, ga, frames = 6)
        transition(h, a, b, ga, gb)
        h.feed(b, gb, frames = 6)
        transition(h, b, a, gb, ga)
        h.feed(withNoise(a, 3), withNoise(ga, 3), frames = 6)
        h.flush()

        val outcomes = h.finalized.map { it.outcome }
        assertEquals(
            listOf(RunOutcome.CAPTURED, RunOutcome.CAPTURED, RunOutcome.DUPLICATE_REVISIT),
            outcomes,
        )
    }

    @Test
    fun adjacentRelicsWithIdenticalStatsStaySeparate() {
        val h = Harness()
        val samePanel = panel(41)
        val g1 = grid(1, 1)
        val g2 = grid(2, 1) // selection border moved, panel is pixel-identical

        h.feed(samePanel, g1, frames = 6)
        h.feed(samePanel, g2, frames = 6)
        h.flush()

        val captured = h.finalized.filter { it.outcome == RunOutcome.CAPTURED }
        assertEquals(2, captured.size)
        assertEquals(0, h.finalized.count { it.outcome == RunOutcome.DUPLICATE_REVISIT })
    }

    @Test
    fun differentPanelOnTheSameTileIsNotADuplicate() {
        val h = Harness()
        val g = grid(2, 2)

        h.feed(panel(71), g, frames = 6)
        h.feed(panel(72), g, frames = 6)
        h.flush()

        val outcomes = h.finalized.map { it.outcome }
        assertEquals(listOf(RunOutcome.CAPTURED, RunOutcome.CAPTURED), outcomes)
        assertEquals(2, h.selector.acceptedCount)
    }

    @Test
    fun scrollingIsSkippedAndDoesNotCreateADuplicate() {
        val h = Harness()
        val a = panel(51)
        val gStart = grid(1, 1, scroll = 0)

        h.feed(a, gStart, frames = 6)
        // Four scroll steps with the panel staying on screen.
        for (scroll in 1..4) {
            h.feed(a, grid(1, 1, scroll = scroll), frames = 1)
        }
        val gEnd = grid(1, 1, scroll = 5)
        h.feed(a, gEnd, frames = 7) // settled after scroll: quiet run, must not be exported
        h.feed(a, grid(3, 2, scroll = 5), frames = 6) // then the user taps another relic
        h.flush()

        val outcomes = h.finalized.map { it.outcome }
        assertEquals(
            listOf(RunOutcome.CAPTURED, RunOutcome.SKIPPED_SCROLL, RunOutcome.CAPTURED),
            outcomes,
        )
        assertEquals(2, h.selector.acceptedCount)
    }

    @Test
    fun flushWithoutAnyStableRunProducesNothing() {
        val h = Harness()
        val a = panel(61)
        val b = panel(62)
        h.feed(a, grid(0, 0), frames = 2)
        h.feed(b, grid(1, 1), frames = 2)
        h.flush()
        assertTrue(h.finalized.isEmpty())
    }
}
