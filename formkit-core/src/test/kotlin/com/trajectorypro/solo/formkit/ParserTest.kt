package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.layout.PerTier
import com.trajectorypro.solo.formkit.model.*
import com.trajectorypro.solo.formkit.testkit.Corpus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.reflect.KClass

class ParserTest {
    private fun obj(s: String) = Json.parseToJsonElement(s) as JsonObject

    private fun parse(s: String) = FormDocumentParser.parse(obj(s))

    private fun blocksOf(doc: FormDocument) = doc.sections.flatMap { s -> s.rows.flatMap { it.blocks } }

    private fun single(blockJson: String): Block =
        blocksOf(parse("""{"sections":[{"id":"s","role":"content","rows":[{"id":"r","blocks":[$blockJson]}]}]}""")).single()

    @Test
    fun `kitchen sink parses to 12 blocks one of each type and no unknown`() {
        val ks = Corpus.all().first { it.first == "corpus/kitchen-sink.json" }.second
        val doc = FormDocumentParser.parse(ks)
        val blocks = blocksOf(doc)
        assertEquals(12, blocks.size)
        val classes: Set<KClass<out Block>> = blocks.map { it::class }.toSet()
        assertEquals(
            setOf<KClass<out Block>>(
                TextBlock::class, HeaderBlock::class, TextInputBlock::class, TextareaBlock::class,
                CheckboxBlock::class, RadioBlock::class, ImageBlock::class, VideoBlock::class,
                DividerBlock::class, TimerBlock::class, ButtonBlock::class, ESignatureBlock::class,
            ),
            classes,
        )
        assertEquals(listOf(SectionRole.CONTENT, SectionRole.FOOTER), doc.sections.map { it.role })
        val input = blocks.filterIsInstance<TextInputBlock>().single()
        assertEquals(PerTier(6, phone = 12), input.layout?.span)
        assertEquals(true, input.required)
        assertEquals(TextInputMode.TEXT, input.inputMode)
        assertEquals(SpaceToken.LG, doc.sections[0].rows[1].gap)
        val timer = blocks.filterIsInstance<TimerBlock>().single()
        assertEquals(300, timer.durationSeconds)
        assertEquals(TimerDirection.COUNTDOWN, timer.direction)
        assertEquals("4/3", blocks.filterIsInstance<ImageBlock>().single().layout?.aspectRatio)
    }

    @Test
    fun `unknown type becomes UnknownBlock`() {
        assertEquals(UnknownBlock("c1", "chart"), single("""{"id":"c1","type":"chart"}"""))
        assertEquals(UnknownBlock("", "chart"), single("""{"type":"chart"}"""))
    }

    @Test
    fun `a block missing a required field becomes UnknownBlock`() {
        assertTrue(single("""{"id":"t","type":"text"}""") is UnknownBlock)
        assertTrue(single("""{"id":"i","type":"textInput"}""") is UnknownBlock)
        assertTrue(single("""{"id":"c","type":"checkbox","fieldName":"f"}""") is UnknownBlock)
        assertTrue(single("""{"id":"b","type":"button","label":"x"}""") is UnknownBlock)
        assertTrue(
            single("""{"id":"m","type":"timer","label":"x","fieldName":"f","durationSeconds":5,"direction":"sideways"}""")
                is UnknownBlock,
        )
        assertTrue(single("""{"type":"text","content":"no id"}""") is UnknownBlock)
    }

    @Test
    fun `an optional field of the wrong type reads as absent`() {
        val b = single(
            """{"id":"t","type":"text","content":"hi","size":5,"sizeAt":"x","fontWeight":"heavy",
               "color":7,"align":true,"layout":{"span":{"base":"6"},"visible":"no","align":"middle","aspectRatio":3}}""",
        ) as TextBlock
        assertEquals("hi", b.content)
        assertNull(b.size)
        assertNull(b.sizeAt)
        assertNull(b.fontWeight)
        assertNull(b.color)
        assertNull(b.align)
        assertEquals(BlockLayout(), b.layout)
    }

    @Test
    fun `layout per tier keeps false and drops an out-of-range span`() {
        val b = single(
            """{"id":"t","type":"text","content":"x","layout":{"span":{"base":13},"visible":{"base":true,"phone":false},
               "order":{"base":0,"tablet":2},"minHeight":{"rem":3},"maxWidth":{"ch":70}}}""",
        )
        val l = b.layout!!
        assertNull(l.span)
        assertEquals(PerTier(true, phone = false), l.visible)
        assertEquals(PerTier(0, tablet = 2), l.order)
        assertEquals(MinHeight.Rem(3.0), l.minHeight)
        assertEquals(MaxWidth.Ch(70.0), l.maxWidth)
    }

    @Test
    fun `role other than footer reads as content and non-array rows or blocks read as empty`() {
        val doc = parse(
            """{"sections":[{"id":"a","role":"sidebar","rows":"x"},
               {"id":"b","role":"footer","rows":[{"id":"r","blocks":7}]},
               "junk",{"id":"c","rows":[]}]}""",
        )
        assertEquals(listOf(SectionRole.CONTENT, SectionRole.FOOTER, SectionRole.CONTENT), doc.sections.map { it.role })
        assertEquals(emptyList<Row>(), doc.sections[0].rows)
        assertEquals(emptyList<Block>(), doc.sections[1].rows.single().blocks)
    }

    @Test
    fun `version is not checked and rowsAt is read`() {
        val doc = parse(
            """{"version":99,"sections":[{"id":"s","role":"content","rows":[],
               "rowsAt":{"tablet":[{"id":"l1","gap":"md","blockIds":["a",3,"b"]}],"phone":"x"}}]}""",
        )
        val ra = doc.sections.single().rowsAt!!
        assertEquals(listOf(LayoutRow("l1", SpaceToken.MD, listOf("a", "b"))), ra.tablet)
        assertNull(ra.phone)
    }

    @Test
    fun `accept gates on an object with a sections array`() {
        assertNull(FormDocumentParser.accept(null))
        assertNull(FormDocumentParser.accept(JsonNull))
        assertNull(FormDocumentParser.accept(JsonPrimitive("x")))
        assertNull(FormDocumentParser.accept(obj("{}")))
        assertNull(FormDocumentParser.accept(obj("""{"sections":"x"}""")))
        assertNotNull(FormDocumentParser.accept(obj("""{"sections":[]}""")))
    }

    @Test
    fun `every corpus document is accepted and parses without throwing`() {
        val all = Corpus.all()
        assertTrue(all.size > 1, "corpus should hold the kitchen sink and sample forms")
        for ((path, doc) in all) {
            assertNotNull(FormDocumentParser.accept(doc), path)
            FormDocumentParser.parse(doc)
        }
        // Real samples carry no block this parser cannot read.
        for ((path, doc) in all.filter { it.first.startsWith("corpus/samples/") }) {
            val unknown = blocksOf(FormDocumentParser.parse(doc)).filterIsInstance<UnknownBlock>()
            assertTrue(unknown.isEmpty(), "$path has unknown blocks: $unknown")
        }
    }
 
    @Test
    fun `a note section parses with its role and title and notes() finds it`() {
        val doc = parse(
            """{"sections":[{"id":"c","role":"content","rows":[]},
            {"id":"n1","role":"note","title":"Why","rows":[]},
            {"id":"n2","role":"note","title":"  ","rows":[]},
            {"id":"n3","role":"note","rows":[]}]}""",
        )
        assertEquals(listOf(SectionRole.CONTENT, SectionRole.NOTE, SectionRole.NOTE, SectionRole.NOTE), doc.sections.map { it.role })
        assertEquals("Why", doc.sections[1].title)
        assertEquals(listOf("n1"), doc.notes().map { it.id })
        assertEquals("n1", doc.note("n1")?.id)
        assertNull(doc.note("c"))
        assertNull(doc.note("zz"))
    }
}
