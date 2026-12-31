package com.chase.hsrelicscanner.core

/** One analyzed video frame. [panel] is the right-hand relic detail region, [grid] is the inventory grid. */
data class FrameSample(
    val timestampUs: Long,
    val panel: GrayPatch,
    val grid: GrayPatch,
    val sharpness: Double,
)

data class SelectorConfig(
    /** Number of consecutive low-motion frame pairs required before a run counts as stable. */
    val stablePairsRequired: Int = 4,
    /** Consecutive-frame panel MAD at or below which the panel counts as still. */
    val panelStableMad: Double = 1.8,
    /** Consecutive-frame grid MAD at or below which the grid counts as still. */
    val gridStableMad: Double = 2.0,
    /** Maximum drift from a run's reference panel before it is treated as a different panel. */
    val panelSameMaxMad: Double = 3.5,
    /** Changed-pixel fraction above which a grid change is treated as scrolling / a large shift. */
    val scrollGridDiffFraction: Double = 0.08,
    /** Smallest changed-pixel fraction that is treated as a selection change inside the grid. */
    val selectionGridDiffFraction: Double = 0.0012,
    /** Per-pixel luminance delta used when counting changed pixels. */
    val changedPixelDelta: Int = 24,
    /**
     * Maximum mean absolute luminance difference between two panel patches for them to
     * be treated as the same relic details (re-tap detection).
     *
     * Measured on a noisy 640x360 H.264 clip: the same panel held twice differed by
     * MAD 2.1, while two different panels differed by 41. The gap is wide; the value
     * leaves headroom for 1080p recordings without merging visibly different panels.
     */
    val panelRevisitMaxMad: Double = 6.0,
    /**
     * A grid only counts as "the same selection" when at most this fraction of its pixels
     * changed by more than [changedPixelDelta]. Kept equal to the selection-change
     * threshold so a grid that split a run can never later match it as a duplicate.
     */
    val gridRevisitMaxChangedFraction: Double = 0.0012,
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

    fun add(sample: FrameSample): StepResult {
        val prev = previous
        previous = sample
        if (prev == null) {
            stablePairs = 0
            return StepResult(null, emptyList())
        }

        val events = ArrayList<FinalizedRun>(1)
        val run = activeRun
        val pairPanelMad = meanAbsoluteDifference(prev.panel, sample.panel)
        val pairGridMad = meanAbsoluteDifference(prev.grid, sample.grid)
        val pairStable = pairPanelMad <= config.panelStableMad &&
            pairGridMad <= config.gridStableMad

        if (run != null) {
            if (!pairStable) {
                // Motion started: close the run using the best frame captured before this sample.
                activeRun = null
                finalize(run, events)
                stablePairs = 0

                val panelStillSame = meanAbsoluteDifference(sample.panel, run.panelRef) <=
                    config.panelSameMaxMad
                val gridMovedFar = changedFraction(
                    sample.grid,
                    run.gridRef,
                    config.changedPixelDelta,
                ) > config.scrollGridDiffFraction
                if (panelStillSame && gridMovedFar) {
                    pendingQuiet = true
                    quietPanelRef = run.panelRef
                } else if (!panelStillSame) {
                    pendingQuiet = false
                    quietPanelRef = null
                }
                return StepResult(null, events)
            }

            val panelDrift = meanAbsoluteDifference(sample.panel, run.panelRef)
            if (panelDrift > config.panelSameMaxMad) {
                // A slow cross-fade slipped under the pairwise threshold.
                activeRun = null
                finalize(run, events)
                stablePairs = 0
                pendingQuiet = false
                quietPanelRef = null
                return StepResult(null, events)
            }

            val gridChangedVsRef = changedFraction(
                sample.grid,
                run.gridRef,
                config.changedPixelDelta,
            )
            if (gridChangedVsRef > config.scrollGridDiffFraction) {
                // Slow or freshly started scroll: close the current run and do not emit the settled view.
                activeRun = null
                finalize(run, events)
                stablePairs = 0
                pendingQuiet = true
                quietPanelRef = run.panelRef
                return StepResult(null, events)
            }
            if (gridChangedVsRef > config.selectionGridDiffFraction) {
                // The selection border moved while the panel stayed the same (e.g. two identical relics).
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
            val quietRef = quietPanelRef
            if (pendingQuiet && quietRef != null &&
                meanAbsoluteDifference(sample.panel, quietRef) > config.panelSameMaxMad
            ) {
                // The panel did change after all, so the next settled view is capturable.
                pendingQuiet = false
                quietPanelRef = null
            }
            return StepResult(null, events)
        }

        stablePairs++
        if (stablePairs < config.stablePairsRequired) {
            return StepResult(null, emptyList())
        }

        var capturable = !pendingQuiet
        val quietRef = quietPanelRef
        if (pendingQuiet && quietRef != null &&
            meanAbsoluteDifference(sample.panel, quietRef) > config.panelSameMaxMad
        ) {
            capturable = true
        }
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

        // A re-tap shows the same relic details on the same selected grid tile. Both have
        // to match: identical stats on a *different* tile fail the grid check and stay
        // separate, and a different relic on the same tile fails the panel check.
        val duplicate = accepted.firstOrNull { previous ->
            meanAbsoluteDifference(run.best.panel, previous.panel) <= config.panelRevisitMaxMad &&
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
