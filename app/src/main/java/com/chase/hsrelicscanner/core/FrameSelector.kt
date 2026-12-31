package com.chase.hsrelicscanner.core

/** One analyzed video frame. [panel] is the right-hand relic detail region, [grid] is the inventory grid. */
data class FrameSample(
    val timestampUs: Long,
    val panel: GrayPatch,
    val grid: GrayPatch,
    val sharpness: Double,
)

data class SelectorConfig(
    /**
     * Number of consecutive low-motion frame pairs required before a run counts as stable.
     * Two pairs mean three still samples in a row: about 0.1-0.2 s of video, short enough
     * for quick tapping between relics.
     */
    val stablePairsRequired: Int = 2,
    /** Consecutive-frame panel MAD at or below which the panel counts as still. */
    val panelStableMad: Double = 2.2,
    /** Consecutive-frame grid MAD at or below which the grid counts as still. */
    val gridStableMad: Double = 2.2,
    /** Maximum drift from a run's reference panel before it is treated as a different panel. */
    val panelSameMaxMad: Double = 8.0,
    /** Changed-pixel fraction above which a grid change is treated as scrolling / a large shift. */
    val scrollGridDiffFraction: Double = 0.08,
    /** Smallest changed-pixel fraction that is treated as a selection change inside the grid. */
    val selectionGridDiffFraction: Double = 0.0006,
    /** Per-pixel luminance delta used when counting changed grid pixels. */
    val changedPixelDelta: Int = 24,
    /**
     * Per-pixel luminance delta used when counting changed panel pixels. A re-tap shows
     * exactly the same text, so even a few pixels changing by more than this means the
     * panel is showing different content (e.g. another relic with the same set and slot
     * but different substat values), which a plain MAD would dilute below notice.
     */
    val panelChangedPixelDelta: Int = 20,
    /** Maximum panel MAD for two panels to be treated as the same relic details (re-tap). */
    val panelRevisitMaxMad: Double = 4.0,
    /**
     * Maximum fraction of panel pixels that may change by more than [panelChangedPixelDelta]
     * for the panel to still count as the same content. Kept very small because a static
     * screen recording only changes at the pixels where UI content actually changed.
     */
    val panelRevisitMaxChangedFraction: Double = 0.0005,
    /**
     * A grid only counts as "the same selection" when at most this fraction of its pixels
     * changed by more than [changedPixelDelta].
     */
    val gridRevisitMaxChangedFraction: Double = 0.0004,
    /** A new best frame must beat the previous best by this much sharpness. */
    val sharpnessEpsilon: Double = 0.01,
)

enum class RunOutcome { CAPTURED, DUPLICATE_REVISIT, SKIPPED_SCROLL }

data class CaptureCandidate(
    /** 1-based index among kept relics. */
    val number: Int,
    val runId: Int,
    val timestampUs: Long,
    val runStartUs: Long,
    val runEndUs: Long,
    val sharpness: Double,
    val framesInRun: Int,
)

data class FinalizedRun(
    val outcome: RunOutcome,
    val runId: Int,
    val timestampUs: Long,
    val runStartUs: Long,
    val runEndUs: Long,
    val sharpness: Double,
    val framesInRun: Int,
    val candidate: CaptureCandidate?,
    /** Set when [outcome] is [RunOutcome.DUPLICATE_REVISIT]. */
    val duplicateOf: Int?,
)

/**
 * Result of feeding one sampled frame to [FrameSelector].
 *
 * When [keepForRunId] is non-null, the caller must copy this frame's pixels as the
 * best frame for that run. Any [finalized] runs were closed *before* this frame and
 * must be flushed using the previously stored best frame.
 */
data class StepResult(
    val keepForRunId: Int?,
    val finalized: List<FinalizedRun>,
)

/**
 * Pure-Kotlin stable-panel state machine.
 *
 * - A run starts only after several consecutive still frames.
 * - While a run is open, the sharpest frame replaces the stored best frame.
 * - Any panel change, scroll, or selection move closes the run.
 * - Panel-only changes start a fresh run once still.
 * - A small grid-only change (the selection border moving) also starts a fresh run,
 *   so adjacent relics with identical stats stay separate.
 * - A large grid-only change is treated as scrolling: its settled frame is used as a
 *   quiet reference and is not emitted.
 * - Re-visiting the same panel in the same grid context is reported as a duplicate
 *   re-tap and is not emitted.
 */
class FrameSelector(private val config: SelectorConfig = SelectorConfig()) {

    private class ActiveRun(
        val id: Int,
        val capturable: Boolean,
        val panelRef: GrayPatch,
        val gridRef: GrayPatch,
        val startUs: Long,
        var endUs: Long,
        var best: FrameSample,
        var samples: Int,
    )

    /** Downsampled patches of a kept relic, used to recognise a re-visit of the same relic. */
    private data class AcceptedSignature(
        val number: Int,
        val panel: GrayPatch,
        val grid: GrayPatch,
    )

    private var previous: FrameSample? = null
    private var activeRun: ActiveRun? = null
    private var stablePairs = 0
    private var nextRunId = 1
    private var pendingQuiet = false
    private var quietPanelRef: GrayPatch? = null
    private val accepted = mutableListOf<AcceptedSignature>()

    val acceptedCount: Int get() = accepted.size

    /** True when two panel patches show different content (another relic, or a changed stat). */
    private fun panelDiffers(a: GrayPatch, b: GrayPatch): Boolean =
        meanAbsoluteDifference(a, b) > config.panelSameMaxMad ||
            changedFraction(a, b, config.panelChangedPixelDelta) >
            config.panelRevisitMaxChangedFraction

    fun add(sample: FrameSample): StepResult {
        val prev = previous
        previous = sample
        if (prev == null) {
            stablePairs = 0
            return StepResult(null, emptyList())
        }

        val events = ArrayList<FinalizedRun>(1)
        val run = activeRun

        // Scrolling shows up as a large grid shift between consecutive samples while the
        // detail panel stays on screen. Mark the view that settles after it as quiet so
        // the unchanged panel is not emitted again. This is checked even when no run is
        // open, because a scroll can start while the selector is still waiting for
        // stability.
        val pairPanelMad = meanAbsoluteDifference(prev.panel, sample.panel)
        val pairGridMad = meanAbsoluteDifference(prev.grid, sample.grid)
        val gridScrolledNow = changedFraction(prev.grid, sample.grid, config.changedPixelDelta) >
            config.scrollGridDiffFraction
        if (gridScrolledNow && !panelDiffers(prev.panel, sample.panel)) {
            pendingQuiet = true
            quietPanelRef = sample.panel.copy()
        }

        val pairStable = pairPanelMad <= config.panelStableMad &&
            pairGridMad <= config.gridStableMad

        if (run != null) {
            if (panelDiffers(sample.panel, run.panelRef)) {
                // The panel content changed (new relic, or a slow transition getting close
                // to its end). Close the run and wait for the new panel to settle.
                activeRun = null
                finalize(run, events)
                stablePairs = 0
                return StepResult(null, events)
            }

            val gridVsRef = changedFraction(
                sample.grid,
                run.gridRef,
                config.changedPixelDelta,
            )
            if (gridVsRef > config.scrollGridDiffFraction) {
                // A scroll started: close the current run and skip the settled scroll view.
                activeRun = null
                finalize(run, events)
                stablePairs = 0
                pendingQuiet = true
                quietPanelRef = run.panelRef.copy()
                return StepResult(null, events)
            }
            if (!pairStable) {
                // Motion started: close the run using the best frame captured before this sample.
                activeRun = null
                finalize(run, events)
                stablePairs = 0
                return StepResult(null, events)
            }
            if (gridVsRef > config.selectionGridDiffFraction) {
                // The selection border moved while the panel stayed the same (e.g. two relics
                // with identical stats). No scroll happened, so the next settled view is a relic.
                activeRun = null
                finalize(run, events)
                stablePairs = 0
                pendingQuiet = false
                quietPanelRef = null
                return StepResult(null, events)
            }

            run.samples++
            run.endUs = sample.timestampUs
            if (sample.sharpness > run.best.sharpness + config.sharpnessEpsilon) {
                run.best = sample
                return StepResult(run.id, events)
            }
            return StepResult(null, events)
        }

        if (!pairStable) {
            stablePairs = 0
            return StepResult(null, emptyList())
        }

        stablePairs++
        if (stablePairs < config.stablePairsRequired) {
            return StepResult(null, emptyList())
        }

        // The view that settles right after a scroll is skipped, unless its panel differs
        // from the panel that was on screen during the scroll (the user tapped a relic).
        val quietRef = quietPanelRef
        val capturable = !(pendingQuiet && quietRef != null && !panelDiffers(sample.panel, quietRef))
        pendingQuiet = false
        quietPanelRef = null
        stablePairs = 0

        val newRun = ActiveRun(
            id = nextRunId++,
            capturable = capturable,
            panelRef = sample.panel.copy(),
            gridRef = sample.grid.copy(),
            startUs = sample.timestampUs,
            endUs = sample.timestampUs,
            best = sample,
            samples = 1,
        )
        activeRun = newRun
        return StepResult(if (capturable) newRun.id else null, emptyList())
    }

    /** Close the final run at end-of-video. */
    fun flush(): List<FinalizedRun> {
        val run = activeRun ?: return emptyList()
        activeRun = null
        val events = ArrayList<FinalizedRun>(1)
        finalize(run, events)
        stablePairs = 0
        pendingQuiet = false
        quietPanelRef = null
        return events
    }

    private fun finalize(run: ActiveRun, out: MutableList<FinalizedRun>) {
        if (!run.capturable) {
            out += FinalizedRun(
                outcome = RunOutcome.SKIPPED_SCROLL,
                runId = run.id,
                timestampUs = run.best.timestampUs,
                runStartUs = run.startUs,
                runEndUs = run.endUs,
                sharpness = run.best.sharpness,
                framesInRun = run.samples,
                candidate = null,
                duplicateOf = null,
            )
            return
        }

        // A re-tap shows the same relic details on the same selected grid tile. All three
        // have to match: a different relic on the same tile fails the panel checks, and
        // identical stats on a different tile fail the grid check. The changed-pixel test
        // on the panel is what keeps look-alike relics (same set and slot, only a few
        // glyphs of substat text different) from being mistaken for a re-tap when the
        // selection border in the grid is too thin to register.
        val duplicate = accepted.firstOrNull { previous ->
            meanAbsoluteDifference(run.best.panel, previous.panel) <= config.panelRevisitMaxMad &&
                changedFraction(
                    run.best.panel,
                    previous.panel,
                    config.panelChangedPixelDelta,
                ) <= config.panelRevisitMaxChangedFraction &&
                changedFraction(
                    run.best.grid,
                    previous.grid,
                    config.changedPixelDelta,
                ) <= config.gridRevisitMaxChangedFraction
        }
        if (duplicate != null) {
            out += FinalizedRun(
                outcome = RunOutcome.DUPLICATE_REVISIT,
                runId = run.id,
                timestampUs = run.best.timestampUs,
                runStartUs = run.startUs,
                runEndUs = run.endUs,
                sharpness = run.best.sharpness,
                framesInRun = run.samples,
                candidate = null,
                duplicateOf = duplicate.number,
            )
            return
        }

        val number = accepted.size + 1
        val candidate = CaptureCandidate(
            number = number,
            runId = run.id,
            timestampUs = run.best.timestampUs,
            runStartUs = run.startUs,
            runEndUs = run.endUs,
            sharpness = run.best.sharpness,
            framesInRun = run.samples,
        )
        accepted += AcceptedSignature(
            number = number,
            panel = run.best.panel.copy(),
            grid = run.best.grid.copy(),
        )
        out += FinalizedRun(
            outcome = RunOutcome.CAPTURED,
            runId = run.id,
            timestampUs = run.best.timestampUs,
            runStartUs = run.startUs,
            runEndUs = run.endUs,
            sharpness = run.best.sharpness,
            framesInRun = run.samples,
            candidate = candidate,
            duplicateOf = null,
        )
    }
}
