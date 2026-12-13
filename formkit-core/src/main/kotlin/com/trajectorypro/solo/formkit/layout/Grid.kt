package com.trajectorypro.solo.formkit.layout

import com.trajectorypro.solo.formkit.model.Block
import com.trajectorypro.solo.formkit.model.FormDocument
import com.trajectorypro.solo.formkit.model.Row
import com.trajectorypro.solo.formkit.model.SectionRole
import com.trajectorypro.solo.formkit.model.SpaceToken

const val GRID_COLUMNS = 12

/** A placed block: its [line] (0-based), first column [colStart] (0-based) and column [span]. */
data class Cell(val block: Block, val line: Int, val colStart: Int, val span: Int)

/**
 * Spec L.5 steps 1-3: drop blocks hidden at [tier], stable-sort by resolved order (none = 0),
 * then lay them left to right, wrapping to a new line when a block does not fit. No back-fill.
 */
fun placeRow(row: Row, tier: Tier): List<Cell> {
    val shown = row.blocks.filter { it.layout?.visible.resolve(tier, true) }
    val sorted = shown.sortedBy { it.layout?.order.resolve(tier, 0) } // sortedBy is stable
    val cells = ArrayList<Cell>(sorted.size)
    var line = 0
    var col = 0
    for (b in sorted) {
        val span = b.layout?.span.resolve(tier, GRID_COLUMNS).coerceIn(1, GRID_COLUMNS)
        if (col + span > GRID_COLUMNS) {
            line++
            col = 0
        }
        cells.add(Cell(b, line, col, span))
        col += span
    }
    return cells
}

/**
 * Solo D12: the cells [widen] picks take the whole row (span 12); every line is then wrapped again in the same
 * order with [placeRow]'s rule (no back-fill). Used for a YouTube player too narrow for YouTube's minimum size.
 */
fun widenCells(cells: List<Cell>, widen: (Cell) -> Boolean): List<Cell> {
    if (cells.none(widen)) return cells
    val out = ArrayList<Cell>(cells.size)
    var line = 0
    var col = 0
    for (c in cells) {
        val span = if (widen(c)) GRID_COLUMNS else c.span
        if (col + span > GRID_COLUMNS) {
            line++
            col = 0
        }
        out.add(c.copy(line = line, colStart = col, span = span))
        col += span
    }
    return out
}

/** Spec L.5 step 4: span x colWidth + (span - 1) x gap, colWidth = (rowWidth - 11 x gap) / 12. */
fun cellWidth(rowWidth: Float, gap: Float, span: Int): Float {
    val colWidth = (rowWidth - (GRID_COLUMNS - 1) * gap) / GRID_COLUMNS
    return span * colWidth + (span - 1) * gap
}

data class RowPlan(val id: String, val gap: SpaceToken = SpaceToken.MD, val cells: List<Cell>)

data class SectionPlan(val id: String, val rows: List<RowPlan>)

data class DocumentPlan(val content: List<SectionPlan>, val footer: List<SectionPlan>)

/**
 * Resolves rows per section for [tier], places each row, and splits sections by role in document
 * order. A row whose cells are all hidden is kept with zero cells (the renderer gives it no height).
 */
fun planDocument(doc: FormDocument, tier: Tier): DocumentPlan {
    val plans = doc.sections.filter { it.role != SectionRole.NOTE }.map { s ->
        s.role to SectionPlan(
            s.id,
            resolveSectionRows(s, tier).map { RowPlan(it.id, it.gap ?: SpaceToken.MD, placeRow(it, tier)) },
        )
    }
    return DocumentPlan(
        content = plans.filter { it.first == SectionRole.CONTENT }.map { it.second },
        footer = plans.filter { it.first == SectionRole.FOOTER }.map { it.second },
    )
}
