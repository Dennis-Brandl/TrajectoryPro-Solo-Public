package com.trajectorypro.solo.library.pkg

import com.trajectorypro.solo.library.zip.StagedBlob
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ImageResolutionTest {
    private fun blob(tag: String) = StagedBlob(tag, 1, tag)
    private fun obj(s: String) = Json.parseToJsonElement(s) as JsonObject

    @Test fun bareBeatsOidPrefixBeatsSuffix() {
        val bare = blob("bare"); val oid = blob("oid"); val suffix = blob("suffix")
        val all = linkedMapOf("zz-pic.png" to suffix, "7-pic.png" to oid, "pic.png" to bare)
        assertSame(bare, resolveImages(listOf(ImageRef("pic.png", "7")), all)["pic.png"])
        all.remove("pic.png")
        assertSame(oid, resolveImages(listOf(ImageRef("pic.png", "7")), all)["pic.png"])
        all.remove("7-pic.png")
        assertSame(suffix, resolveImages(listOf(ImageRef("pic.png", "7")), all)["pic.png"])
    }

    @Test fun stepOidPrefixIsFoundBySuffix() {
        val b = blob("s")
        assertSame(b, resolveImages(listOf(ImageRef("pic.png", null)), mapOf("stepOid123-pic.png" to b))["pic.png"])
    }

    @Test fun unresolvedAreDropped() {
        assertTrue(resolveImages(listOf(ImageRef("gone.png", "1")), mapOf("other.png" to blob("o"))).isEmpty())
    }

    @Test fun firstResolutionOfAFilenameWins() {
        val a = blob("a"); val b = blob("b")
        val got = resolveImages(listOf(ImageRef("p.png", "1"), ImageRef("p.png", "2")), mapOf("1-p.png" to a, "2-p.png" to b))
        assertEquals(1, got.size)
        assertSame(a, got["p.png"])
    }

    @Test fun skipCasesAreNotReferences() {
        for (v in listOf("", "http://x/a.png", "https://x/a.png", "data:image/png;base64,AA", "No image selected")) {
            val spec = obj(
                """{"steps":[{"ui_parameter_specifications":[{"type":"Image","value":"$v"}],
                "form_document":{"sections":[{"rows":[{"blocks":[{"type":"image","src":"$v"},{"type":"video","src":"v.mp4","posterUrl":"$v"}]}]}]}}]}""",
            )
            assertTrue(imageRefs(spec).isEmpty(), "skipped: '$v'")
        }
    }

    @Test fun refsComeFromParamsBlocksPostersAndChildrenInWalkOrder() {
        val spec = obj(
            """{"steps":[
              {"ui_parameter_specifications":[{"type":"Image","value":"p.png"},{"type":"Text","value":"t.png"}],
               "form_document":{"sections":[{"rows":[{"blocks":[
                 {"type":"image","src":"b.png","imageOid":"9"},
                 {"type":"video","src":"v.mp4","posterUrl":"poster.jpg"},
                 {"type":"image","src":"noOid.png"}]}]}]}}],
              "children":[{"steps":[{"ui_parameter_specifications":[{"type":"Image","value":"c.png"}]}],
                          "children":[{"steps":[{"form_document":{"sections":[{"rows":[{"blocks":[{"type":"image","src":"g.png"}]}]}]}}]}]}]}""",
        )
        assertEquals(
            listOf(
                ImageRef("p.png", null), ImageRef("b.png", "9"), ImageRef("poster.jpg", null), ImageRef("noOid.png", null),
                ImageRef("c.png", null), ImageRef("g.png", null),
            ),
            imageRefs(spec),
        )
    }

    @Test fun malformedShapesAreIgnored() {
        assertTrue(
            imageRefs(obj("""{"steps":[null,1,{"ui_parameter_specifications":"x","form_document":{"sections":[{"rows":5}]}}],"children":[3]}""")).isEmpty(),
        )
    }
 
    @Test fun anImageInsideANoteSectionIsFound() {
        val spec = obj(
            """{"steps":[{"form_document":{"sections":[{"id":"n","role":"note","title":"T","rows":[{"rows":[],"blocks":[{"type":"image","src":"note.png","imageOid":"4"}]}]}]}}]}""",
        )
        assertEquals(listOf(ImageRef("note.png", "4")), imageRefs(spec))
    }
}
