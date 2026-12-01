package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.layout.Tier
import com.trajectorypro.solo.formkit.layout.documentHasRowsAt
import com.trajectorypro.solo.formkit.layout.layoutRowsFor
import com.trajectorypro.solo.formkit.layout.resolveSectionRows
import com.trajectorypro.solo.formkit.model.FormDocument
import com.trajectorypro.solo.formkit.model.FormDocumentParser
import com.trajectorypro.solo.formkit.model.LayoutRow
import com.trajectorypro.solo.formkit.model.Row
import com.trajectorypro.solo.formkit.model.RowsAt
import com.trajectorypro.solo.formkit.model.Section
import com.trajectorypro.solo.formkit.model.SectionRole
import com.trajectorypro.solo.formkit.model.SpaceToken
import com.trajectorypro.solo.formkit.model.TextBlock
import com.trajectorypro.solo.formkit.testkit.Corpus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Port of layout-rows.test.ts: resolveSectionRows, layoutRowsFor, documentHasRowsAt. */
class RowsAtTest {
    private fun t(id: String) = TextBlock(id = id, content = id)

    // Desktop: [a b c] [d]
    private fun section(rowsAt: RowsAt? = null) = Section(
        id = "s1",
        role = SectionRole.CONTENT,
        rows = listOf(
            Row("r1", SpaceToken.LG, listOf(t("a"), t("b"), t("c"))),
            Row("r2", null, listOf(t("d"))),
        ),
        rowsAt = rowsAt,
    )

    private fun lr(id: String, vararg ids: String, gap: SpaceToken? = null) = LayoutRow(id, gap, ids.toList())

    private fun ids(rows: List<Row>) = rows.map { r -> "${r.id}:${r.blocks.joinToString("") { it.id }}" }

    @Test
    fun `shows the desktop rows same list on every screen when there is no rowsAt`() {
        val s = section()
        for (tier in Tier.entries) assertSame(s.rows, resolveSectionRows(s, tier))
    }

    @Test
    fun `uses the tablet arrangement on tablet and on phone when phone has none`() {
        val s = section(RowsAt(tablet = listOf(lr("t1", "a", "d"), lr("t2", "b", "c", gap = SpaceToken.XS))))
        assertEquals(listOf("r1:abc", "r2:d"), ids(resolveSectionRows(s, Tier.BASE)))
        assertEquals(listOf("t1:ad", "t2:bc"), ids(resolveSectionRows(s, Tier.TABLET)))
        assertEquals(listOf("t1:ad", "t2:bc"), ids(resolveSectionRows(s, Tier.PHONE)))
        assertEquals(SpaceToken.XS, resolveSectionRows(s, Tier.TABLET)[1].gap)
        assertNull(resolveSectionRows(s, Tier.TABLET)[0].gap)
    }

    @Test
    fun `uses the phone arrangement on phone only`() {
        val s = section(RowsAt(phone = listOf(lr("p1", "d", "c", "b", "a"))))
        assertEquals(listOf("r1:abc", "r2:d"), ids(resolveSectionRows(s, Tier.TABLET)))
        assertEquals(listOf("p1:dcba"), ids(resolveSectionRows(s, Tier.PHONE)))
    }

    @Test
    fun `returns the same block objects never copies`() {
        val s = section(RowsAt(tablet = listOf(lr("t1", "c"))))
        assertSame(s.rows[0].blocks[2], resolveSectionRows(s, Tier.TABLET)[0].blocks[0])
    }

    @Test
    fun `skips unknown and repeated ids drops emptied rows and never loses a block`() {
        val s = section(RowsAt(tablet = listOf(lr("t1", "zz", "b"), lr("t2", "b", "gone"), lr("t3", "d"))))
        assertEquals(listOf("t1:b", "t3:d", "r1:ac"), ids(resolveSectionRows(s, Tier.TABLET)))
        assertEquals(SpaceToken.LG, resolveSectionRows(s, Tier.TABLET)[2].gap)
    }

    @Test
    fun `gives a left-over row a fresh id when its desktop id is taken by an arranged row`() {
        val s = section(RowsAt(tablet = listOf(lr("r1", "d"))))
        val rows = resolveSectionRows(s, Tier.TABLET)
        assertEquals(listOf("r1:d", "r1~tablet:abc"), ids(rows))
        assertEquals(rows.size, rows.map { it.id }.toSet().size)
    }

    @Test
    fun `a repeated row id is skipped and its blocks still show`() {
        val s = section(RowsAt(tablet = listOf(lr("x", "a"), lr("x", "b"))))
        assertEquals(listOf("x:a", "r1:bc", "r2:d"), ids(resolveSectionRows(s, Tier.TABLET)))
    }

    @Test
    fun `an empty arrangement shows the desktop grouping`() {
        assertEquals(listOf("r1:abc", "r2:d"), ids(resolveSectionRows(section(RowsAt(tablet = emptyList())), Tier.TABLET)))
    }

    @Test
    fun `layoutRowsFor reports the arrangement each tier uses`() {
        val none = section()
        for (tier in Tier.entries) assertNull(layoutRowsFor(none, tier))
        val tab = section(RowsAt(tablet = listOf(lr("t", "a"))))
        assertEquals(listOf(lr("t", "a")), layoutRowsFor(tab, Tier.TABLET))
        assertEquals(listOf(lr("t", "a")), layoutRowsFor(tab, Tier.PHONE))
        val ph = section(RowsAt(phone = listOf(lr("p", "a"))))
        assertNull(layoutRowsFor(ph, Tier.TABLET))
        assertNull(layoutRowsFor(ph, Tier.BASE))
        assertEquals(listOf(lr("p", "a")), layoutRowsFor(ph, Tier.PHONE))
    }

    @Test
    fun `documentHasRowsAt is true only when a section has a tablet or phone arrangement`() {
        fun doc(s: Section) = FormDocument(listOf(s))
        assertTrue(documentHasRowsAt(doc(section(RowsAt(tablet = listOf(lr("t1", "a")), phone = listOf(lr("p1", "b", "a")))))))
        assertTrue(documentHasRowsAt(doc(section(RowsAt(phone = listOf(lr("p1", "a")))))))
        assertFalse(documentHasRowsAt(doc(section())))
        assertFalse(documentHasRowsAt(doc(section(RowsAt()))))
    }

    @Test
    fun `parsed edge-rowsat document resolves per the reference rules`() {
        val json = Corpus.all().first { it.first.endsWith("edge-rowsat.json") }.second
        val doc = FormDocumentParser.parse(json)
        assertTrue(documentHasRowsAt(doc))
        // lr1:[a b] ; second lr1 skipped ; lr-empty dropped ; "~tablet":[d] ; left-overs c (r1), e (r2)
        assertEquals(listOf("lr1:ab", "~tablet:d", "r1:c", "r2:e"), ids(resolveSectionRows(doc.sections[0], Tier.TABLET)))
    }
}
