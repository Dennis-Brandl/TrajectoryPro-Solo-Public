package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.layout.PerTier
import com.trajectorypro.solo.formkit.layout.Tier
import com.trajectorypro.solo.formkit.layout.cellWidth
import com.trajectorypro.solo.formkit.layout.placeRow
import com.trajectorypro.solo.formkit.layout.planDocument
import com.trajectorypro.solo.formkit.layout.widenCells
import com.trajectorypro.solo.formkit.model.BlockLayout
import com.trajectorypro.solo.formkit.model.FormDocumentParser
import com.trajectorypro.solo.formkit.model.Row
import com.trajectorypro.solo.formkit.model.SpaceToken
import com.trajectorypro.solo.formkit.model.TextBlock
import com.trajectorypro.solo.formkit.testkit.Corpus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class GridTest {
    private fun b(id: String, layout: BlockLayout? = null) = TextBlock(id = id, layout = layout, content = id)

    private fun spans(vararg s: Int) =
        Row("r", null, s.mapIndexed { i, n -> b("b$i", BlockLayout(span = PerTier(n))) })

    @Test
    fun `spans 6+6+6 wrap to a second line`() {
        val cells = placeRow(spans(6, 6, 6), Tier.BASE)
        assertEquals(listOf(0, 0, 1), cells.map { it.line })
        assertEquals(listOf(0, 6, 0), cells.map { it.colStart })
    }

    @Test
    fun `spans 8+6+4 never back-fill the columns left on line 0`() {
        val cells = placeRow(spans(8, 6, 4), Tier.BASE)
        assertEquals(listOf(0, 1, 1), cells.map { it.line })
        assertEquals(listOf(0, 0, 6), cells.map { it.colStart })
    }

    @Test
    fun `widenCells gives the picked cell the whole row and wraps the rest after it`() {
        val cells = widenCells(placeRow(spans(6, 6, 4, 4), Tier.BASE)) { it.block.id == "b0" }
        assertEquals(listOf(12, 6, 4, 4), cells.map { it.span })
        assertEquals(listOf(0, 1, 1, 2), cells.map { it.line })
        assertEquals(listOf(0, 0, 6, 0), cells.map { it.colStart })
    }

    @Test
    fun `widenCells in the middle of a line breaks before and after it`() {
        val cells = widenCells(placeRow(spans(4, 4, 4), Tier.BASE)) { it.block.id == "b1" }
        assertEquals(listOf(0, 1, 2), cells.map { it.line })
        assertEquals(listOf(4, 12, 4), cells.map { it.span })
    }

    @Test
    fun `widenCells with nothing picked returns the same placement`() {
        val placed = placeRow(spans(6, 6, 6), Tier.BASE)
        assertEquals(placed, widenCells(placed) { false })
    }

    @Test
    fun `default span is 12`() {
        val cells = placeRow(Row("r", null, listOf(b("x"), b("y"))), Tier.BASE)
        assertEquals(listOf(12, 12), cells.map { it.span })
        assertEquals(listOf(0, 1), cells.map { it.line })
    }

    @Test
    fun `visible phone false hides at phone only`() {
        val row = Row("r", null, listOf(b("x", BlockLayout(visible = PerTier(true, phone = false)))))
        assertEquals(1, placeRow(row, Tier.TABLET).size)
        assertEquals(1, placeRow(row, Tier.BASE).size)
        assertEquals(0, placeRow(row, Tier.PHONE).size)
    }

    @Test
    fun `visible tablet false also hides at phone`() {
        val row = Row("r", null, listOf(b("x", BlockLayout(visible = PerTier(true, tablet = false)))))
        assertEquals(1, placeRow(row, Tier.BASE).size)
        assertEquals(0, placeRow(row, Tier.TABLET).size)
        assertEquals(0, placeRow(row, Tier.PHONE).size)
    }

    @Test
    fun `automatic blocks come first then by order and ties keep document order`() {
        val row = Row(
            "r", null,
            listOf(
                b("none"),
                b("o2", BlockLayout(order = PerTier(2))),
                b("o0", BlockLayout(order = PerTier(0))),
                b("o1", BlockLayout(order = PerTier(1))),
            ),
        )
        assertEquals(listOf("none", "o0", "o1", "o2"), placeRow(row, Tier.BASE).map { it.block.id })
    }

    @Test
    fun `order phone only is automatic at base`() {
        // The parser always supplies a base, so "phone only" arrives as base 0 (automatic).
        val row = Row("r", null, listOf(b("a", BlockLayout(order = PerTier(0, phone = 1))), b("b")))
        assertEquals(listOf("a", "b"), placeRow(row, Tier.BASE).map { it.block.id })
        assertEquals(listOf("a", "b"), placeRow(row, Tier.TABLET).map { it.block.id })
        assertEquals(listOf("b", "a"), placeRow(row, Tier.PHONE).map { it.block.id })
    }

    @Test
    fun `cellWidth is span x colWidth plus gaps`() {
        assertEquals((1000f - 176f) / 12f * 6f + 5f * 16f, cellWidth(1000f, 16f, 6))
    }

    @Test
    fun `kitchen sink plan puts ks-r2 on two lines at phone and one at base`() {
        val ks = FormDocumentParser.parse(Corpus.all().first { it.first == "corpus/kitchen-sink.json" }.second)
        fun rows(tier: Tier) = planDocument(ks, tier).content.flatMap { it.rows }
        assertEquals(listOf(0, 1), rows(Tier.PHONE).first { it.id == "ks-r2" }.cells.map { it.line })
        assertEquals(listOf(0, 0), rows(Tier.BASE).first { it.id == "ks-r2" }.cells.map { it.line })
        assertEquals(SpaceToken.LG, rows(Tier.BASE).first { it.id == "ks-r2" }.gap)
        assertEquals(SpaceToken.MD, rows(Tier.BASE).first { it.id == "ks-r1" }.gap)
        val plan = planDocument(ks, Tier.PHONE)
        assertEquals(listOf("ks-footer"), plan.footer.map { it.id })
        assertEquals(listOf("ks-content"), plan.content.map { it.id })
    }

    @Test
    fun `a row whose cells are all hidden is kept with zero cells`() {
        val doc = FormDocumentParser.parse(
            Json.parseToJsonElement(
                """{"sections":[{"id":"s","role":"content","rows":[{"id":"r","blocks":[{"id":"a","type":"text","content":"A","layout":{"visible":{"base":true,"phone":false}}}]}]}]}""",
            ) as JsonObject,
        )
        val rows = planDocument(doc, Tier.PHONE).content.single().rows
        assertEquals(1, rows.size)
        assertEquals(0, rows[0].cells.size)
    }
 
    @Test
    fun `a note section is never planned`() {
        val doc = FormDocumentParser.parse(
            Json.parseToJsonElement(
                """{"sections":[{"id":"c","role":"content","rows":[{"id":"r","blocks":[{"id":"t","type":"text","content":"x"}]}]},
                {"id":"n","role":"note","title":"T","rows":[{"id":"nr","blocks":[{"id":"nt","type":"text","content":"y"}]}]}]}""",
            ) as JsonObject,
        )
        val plan = planDocument(doc, Tier.BASE)
        assertEquals(listOf("c"), plan.content.map { it.id })
        assertEquals(emptyList<String>(), plan.footer.map { it.id })
    }
}
