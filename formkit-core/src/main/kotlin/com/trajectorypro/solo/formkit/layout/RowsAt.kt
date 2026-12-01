package com.trajectorypro.solo.formkit.layout

import com.trajectorypro.solo.formkit.model.Block
import com.trajectorypro.solo.formkit.model.FormDocument
import com.trajectorypro.solo.formkit.model.LayoutRow
import com.trajectorypro.solo.formkit.model.Row
import com.trajectorypro.solo.formkit.model.Section

/** The arrangement a tier uses, or null when it shows the desktop rows (reference layoutRowsFor). */
fun layoutRowsFor(section: Section, tier: Tier): List<LayoutRow>? {
    val at = section.rowsAt
    if (tier == Tier.BASE || at == null) return null
    return if (tier == Tier.TABLET) at.tablet else at.phone ?: at.tablet
}

/** True when any section has a tablet or phone arrangement of its own. */
fun documentHasRowsAt(doc: FormDocument): Boolean =
    doc.sections.any { it.rowsAt?.tablet != null || it.rowsAt?.phone != null }

/**
 * The rows a section shows on a tier, as full rows of blocks (spec L.4). Tolerant: unknown or
 * already-placed ids are skipped, emptied rows are dropped, and blocks the arrangement does not
 * list follow, grouped as on desktop. A block is never lost.
 */
fun resolveSectionRows(section: Section, tier: Tier): List<Row> {
    val layout = layoutRowsFor(section, tier) ?: return section.rows
    val byId = HashMap<String, Block>()
    for (row in section.rows) for (b in row.blocks) byId[b.id] = b
    val placed = HashSet<String>()
    val usedRowIds = HashSet<String>()
    val out = ArrayList<Row>()
    for (lr in layout) {
        if (lr.id in usedRowIds) continue
        val blocks = ArrayList<Block>()
        for (id in lr.blockIds) {
            val b = byId[id]
            if (b == null || id in placed) continue
            placed.add(id)
            blocks.add(b)
        }
        if (blocks.isEmpty()) continue
        usedRowIds.add(lr.id)
        out.add(Row(lr.id, lr.gap, blocks))
    }
    for (row in section.rows) {
        val rest = row.blocks.filter { it.id !in placed }
        if (rest.isEmpty()) continue
        var id = row.id
        while (id in usedRowIds) id = "$id~${tier.key}"
        usedRowIds.add(id)
        out.add(Row(id, row.gap, rest))
    }
    return out
}
