package com.termux.terminal.compose

import android.graphics.Rect
import android.graphics.Typeface

/**
 * Font and viewport geometry for the terminal canvas.
 *
 * Mouse, selection, link, and cursor hit testing must use this type (and never
 * platform renderer internals). Cell conversion methods are cell-based:
 * [columnToX] returns the left edge of a cell column, [rowToY] returns the top
 * edge of an absolute row relative to the viewport top.
 */
@Suppress("LongParameterList")
class TerminalMetrics private constructor(
    val fontSizePx: Float,
    /** Raw, unscaled width of the base monospace cell. */
    val measuredCellWidthPx: Float,
    /** Rounded width used for visual cell placement and hit testing. */
    val cellWidthPx: Float,
    /** Paint scale that maps [measuredCellWidthPx] to [cellWidthPx]. */
    val textScaleX: Float,
    val cellHeightPx: Float,
    val fontAscentPx: Float,
    val lineSpacingAndAscentPx: Float,
    val viewportWidthPx: Int,
    val viewportHeightPx: Int,
    /**
     * How far the canvas is moved over a frame larger than itself (laid out at the size of a session on the other
     * end): the frame pixel shown at the canvas's left and top edges. 0 for a frame of the canvas's own size.
     */
    val panXPx: Float = 0f,
    val panYPx: Float = 0f
) {

    /** The same geometry moved over a larger frame by [x] and [y]. */
    fun withPan(x: Float, y: Float): TerminalMetrics =
        if (x == panXPx && y == panYPx) {
            this
        } else {
            TerminalMetrics(
                fontSizePx, measuredCellWidthPx, cellWidthPx, textScaleX, cellHeightPx, fontAscentPx,
                lineSpacingAndAscentPx, viewportWidthPx, viewportHeightPx, x, y
            )
        }

    fun xToColumn(x: Float): Int =
        ((x + panXPx) / cellWidthPx).toInt().coerceAtLeast(0)

    /** Row in viewport coordinates (0-based) for a y pixel position. */
    fun yToViewportRow(y: Float): Int =
        ((y + panYPx - lineSpacingAndAscentPx) / cellHeightPx).toInt()

    /** Absolute row for a y pixel position and the current viewport top. */
    fun yToRow(y: Float, topRow: Int): Int = yToViewportRow(y) + topRow

    fun columnToX(column: Int): Float = column * cellWidthPx - panXPx

    fun viewportRowToY(row: Int): Float =
        row * cellHeightPx + lineSpacingAndAscentPx - panYPx

    fun rowToY(row: Int, topRow: Int): Float =
        (row - topRow) * cellHeightPx + lineSpacingAndAscentPx - panYPx

    /**
     * Cursor rectangle for a cell, in viewport pixel coordinates. The shape
     * follows [TerminalCursor.style] the same way the renderer draws it.
     */
    fun cursorRect(cursor: TerminalCursor, topRow: Int): Rect {
        val left = cursor.column * cellWidthPx - panXPx
        val top = (cursor.row - topRow) * cellHeightPx - panYPx
        val right = left + cellWidthPx
        val bottom = top + cellHeightPx
        return when (cursor.style) {
            TerminalCursor.STYLE_UNDERLINE ->
                Rect(left.toInt(), (bottom - cellHeightPx / 4f).toInt(), right.toInt(), bottom.toInt())
            TerminalCursor.STYLE_BAR ->
                Rect(left.toInt(), top.toInt(), (left + cellWidthPx / 4f).toInt(), bottom.toInt())
            else -> Rect(left.toInt(), top.toInt(), right.toInt(), bottom.toInt())
        }
    }

    companion object {
        /**
         * Builds metrics from a text size and viewport size. [typeface] is the
         * consumer's font choice; null uses the platform monospace font. Cell
         * geometry follows the emulator's convention: line spacing is the
         * rounded font spacing, and the visual cell width is the rounded
         * measurement of 'X'.
         */
        fun from(
            fontSizePx: Float,
            typeface: Typeface?,
            viewportWidthPx: Int,
            viewportHeightPx: Int
        ): TerminalMetrics {
            val fontMetrics = TerminalFontMetrics.from(typeface, fontSizePx)
            return TerminalMetrics(
                fontSizePx = fontSizePx,
                measuredCellWidthPx = fontMetrics.measuredCellWidthPx,
                cellWidthPx = fontMetrics.cellWidthPx,
                textScaleX = fontMetrics.textScaleX,
                cellHeightPx = fontMetrics.lineSpacingPx.toFloat(),
                fontAscentPx = fontMetrics.ascentPx.toFloat(),
                lineSpacingAndAscentPx = fontMetrics.lineSpacingAndAscentPx.toFloat(),
                viewportWidthPx = viewportWidthPx,
                viewportHeightPx = viewportHeightPx
            )
        }

        /** Convenience constructor for tests and fakes. */
        fun of(
            cellWidthPx: Float,
            cellHeightPx: Float,
            ascentPx: Float,
            lineSpacingAndAscentPx: Float,
            viewportWidthPx: Int,
            viewportHeightPx: Int,
            fontSizePx: Float = 14f
        ): TerminalMetrics = TerminalMetrics(
            fontSizePx = fontSizePx,
            measuredCellWidthPx = cellWidthPx,
            cellWidthPx = cellWidthPx,
            textScaleX = 1f,
            cellHeightPx = cellHeightPx,
            fontAscentPx = ascentPx,
            lineSpacingAndAscentPx = lineSpacingAndAscentPx,
            viewportWidthPx = viewportWidthPx,
            viewportHeightPx = viewportHeightPx
        )
    }
}
