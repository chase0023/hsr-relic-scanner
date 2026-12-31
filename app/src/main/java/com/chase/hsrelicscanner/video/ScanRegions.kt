package com.chase.hsrelicscanner.video

/** Normalized rectangle in display coordinates (0..1). */
data class NormRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

/**
 * Regions of the HSR relic inventory screen used for analysis and preview crops.
 *
 * The detail panel is anchored to the right edge and scales with screen height. On a
 * 16:9 recording it covers the right ~30% of the frame; on a 20:9 phone it is narrower.
 */
data class ScanRegions(
    val panelFeature: NormRect,
    val panelCrop: NormRect,
    val grid: NormRect,
) {
    companion object {
        /**
         * Panel geometry is anchored to the right screen edge and scales with screen
         * height. On a 16:9 frame the relic panel starts at x = 0.704 and ends at
         * y = 0.882 of the frame (measured on HSR's inventory screen).
         */
        private const val PANEL_WIDTH_IN_SCREEN_HEIGHTS = 0.526f
        private const val PANEL_TOP = 0.018f
        private const val PANEL_BOTTOM = 0.884f

        fun panelLeft(displayWidth: Int, displayHeight: Int): Float {
            val aspect = displayHeight.toFloat() / displayWidth.toFloat()
            return (1f - PANEL_WIDTH_IN_SCREEN_HEIGHTS * aspect).coerceIn(0.60f, 0.82f)
        }

        fun forDisplay(displayWidth: Int, displayHeight: Int): ScanRegions {
            require(displayWidth > displayHeight) {
                "Record the HSR inventory in landscape orientation."
            }
            val panelX0 = panelLeft(displayWidth, displayHeight)
            return ScanRegions(
                // Keep the analysis window strictly inside the panel so grid motion is
                // measured independently from panel motion.
                panelFeature = NormRect(
                    left = panelX0 + 0.003f,
                    top = PANEL_TOP + 0.012f,
                    right = 0.994f,
                    bottom = PANEL_BOTTOM,
                ),
                // Preview crop: whole panel with a hair of margin, without the bottom
                // Details / Enhance buttons that sit below the panel.
                panelCrop = NormRect(
                    left = panelX0 - 0.010f,
                    top = PANEL_TOP - 0.006f,
                    right = 0.998f,
                    bottom = PANEL_BOTTOM + 0.008f,
                ),
                grid = NormRect(
                    left = 0.048f,
                    top = 0.155f,
                    right = panelX0 - 0.020f,
                    bottom = 0.895f,
                ),
            )
        }
    }
}
