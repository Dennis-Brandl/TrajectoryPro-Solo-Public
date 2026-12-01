package com.trajectorypro.solo.library.pkg

import com.trajectorypro.solo.library.zip.MemoryStaging
import com.trajectorypro.solo.library.zip.PackageKind
import com.trajectorypro.solo.library.zip.PackageRefused
import com.trajectorypro.solo.library.zip.Refusal
import com.trajectorypro.solo.library.zip.TestZips
import com.trajectorypro.solo.library.zip.ZipLimits
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PackageParserTest {
    private fun parse(name: String?, bytes: ByteArray, limits: ZipLimits = ZipLimits()) =
        PackageParser.parse(name, { bytes.inputStream() }, limits, MemoryStaging())

    private fun refusal(name: String?, bytes: ByteArray, limits: ZipLimits = ZipLimits()) =
        assertThrows<PackageRefused> { parse(name, bytes, limits) }.reason

    private fun master(local: String, oid: String = "w1", extra: String = "") =
        """{"local_id":"$local","oid":"$oid","steps":[],"connections":[]$extra}"""

    private fun env(oid: String, name: String) = """{"oid":"$oid","local_id":"$name"}"""
    private fun envLib(vararg envs: String) = """{"local_id":"lib","environment_specifications":[${envs.joinToString(",")}]}"""
    private fun str(o: JsonObject, k: String) = (o[k] as JsonPrimitive).content

    @Test fun firstRootWfmasterWinsOverSubfolder() {
        val zip = TestZips.zip {
            entry("sub/other.WFmaster", master("Other", "o2"))
            entry("Main.WFmaster", master("Main", "o1"))
            entry("Second.WFmaster", master("Second", "o3"))
        }
        val p = parse("x.WFmasterX", zip)
        assertEquals(PackageKind.Kind.MASTER_X, p.kind)
        assertEquals("Main", p.workflows.single().name)
        assertEquals(
            listOf("Ignored unknown file Second.WFmaster.", "Ignored unknown file sub/other.WFmaster."),
            p.warnings.sorted(),
        )
    }

    @Test fun libraryEnvOverridesInlineEnvWithSameOid() {
        val inline = ""","environment_specifications":[${env("e1", "inline")},${env("e2", "only-inline")},{"local_id":"no-oid"}]"""
        val zip = TestZips.zip {
            entry("W.WFmaster", master("W", extra = inline))
            entry("environments/Lib.WFenvir", envLib(env("e1", "library"), env("e3", "lib-only")))
        }
        val envs = parse("W.WFmasterX", zip).workflows.single().environments
        assertEquals(
            mapOf("e1" to "library", "e2" to "only-inline", "e3" to "lib-only"),
            envs.associate { str(it, "oid") to str(it, "local_id") },
        )
    }

    @Test fun mergeEnvironmentsDropsEntriesWithoutOid() {
        fun o(s: String) = Json.parseToJsonElement(s) as JsonObject
        val merged = mergeEnvironments(listOf(o("""{"local_id":"x"}"""), o("""{"oid":"a"}""")), listOf(o("""{"local_id":"y"}""")))
        assertEquals(1, merged.size)
    }

    @Test fun badEnvFileGivesExactlyThatWarning() {
        val zip = TestZips.zip {
            entry("W.WFmaster", master("W"))
            entry("environments/Bad.WFenvir", "{ not json")
        }
        val p = parse("W.WFmasterX", zip)
        assertEquals(listOf("Skipped environment file environments/Bad.WFenvir: not valid JSON."), p.warnings)
        assertTrue(p.workflows.single().environments.isEmpty())
    }

    @Test fun strayFileWarnsButActionsStepsAndManifestAreSilent() {
        val zip = TestZips.zip {
            entry("W.WFmaster", master("W"))
            entry("notes.txt", "hi")
            entry("actions/x", "a")
            entry("steps/y.WFslib", "{}")
            entry("manifest.json", "{}")
            dir("images")
        }
        assertEquals(listOf("Ignored unknown file notes.txt."), parse("W.WFmasterX", zip).warnings)
    }

    /** Every staged copy is either a workflow's image or in unusedStaged, so a caller can discard each handle. */
    @Test fun unusedStagedHoldsEveryStagedCopyNoWorkflowUsesEvenWithTheSameContent() {
        val zip = TestZips.zip {
            entry("W.WFmaster", master("A", extra = ""","steps":[{"ui_parameter_specifications":[{"type":"Image","value":"a.png"}]}]"""))
            entry("images/a.png", "SAME")
            entry("images/7-a.png", "SAME") // same bytes, separate staged copy, not the one resolved
            entry("images/other.png", "OTHER")
        }
        val p = parse("W.WFmasterX", zip)
        val used = p.workflows.single().images.values.single()
        assertEquals(2, p.unusedStaged.size)
        assertTrue(p.unusedStaged.none { it === used })
        assertEquals(setOf(4L, 5L), p.unusedStaged.map { it.size }.toSet())
    }

    @Test fun libraryWithTwoSpecsGivesTwoWorkflowsSharingImages() {
        val shared = """{"type":"image","src":"shared.png","imageOid":"5"}"""
        fun spec(name: String, oid: String, extra: String = "") =
            """{"local_id":"$name","oid":"$oid","version":"1.0.0","state":"Draft","library_name":"L","steps":[{"form_document":{"sections":[{"rows":[{"blocks":[$shared]}]}]}}],"connections":[]$extra}"""
        val inlineEnv = ""","environment_specifications":[${env("e1", "inline")}]"""
        val lib = """{"local_id":"L","workflow_specifications":[${spec("A", "a")},${spec("B", "b", inlineEnv)}]}"""
        val zip = TestZips.zip {
            entry("L.WFlib", lib)
            entry("images/5-shared.png", "PNGDATA")
            entry("images/unused.png", "UNUSED")
            entry("environments/E.WFenvir", envLib(env("e1", "lib"), env("e2", "x")))
        }
        val p = parse("L.WFlibX", zip)
        assertEquals(PackageKind.Kind.LIBRARY_X, p.kind)
        assertEquals(listOf("A", "B"), p.workflows.map { it.name })
        assertEquals(listOf("L", "L"), p.workflows.map { it.libraryName })
        assertNotNull(p.workflows[0].images["shared.png"])
        assertEquals(p.workflows[0].images["shared.png"], p.workflows[1].images["shared.png"])
        // Both get the library's environments; the library wins over B's inline e1.
        assertEquals(2, p.workflows[0].environments.size)
        assertEquals(2, p.workflows[1].environments.size)
        assertEquals("lib", str(p.workflows[1].environments.first { str(it, "oid") == "e1" }, "local_id"))
        assertEquals(1, p.unusedStaged.size)
        assertEquals(6L, p.unusedStaged.single().size)
    }

    @Test fun nonObjectSpecEntryIsBadJson() {
        val zip = TestZips.zip { entry("L.WFlib", """{"workflow_specifications":[1]}""") }
        assertEquals(Refusal.BAD_JSON, refusal("L.WFlibX", zip))
    }

    @Test fun emptyLibraryIsNoRoot() {
        val zip = TestZips.zip { entry("L.WFlib", """{"workflow_specifications":[]}""") }
        assertEquals(Refusal.NO_ROOT, refusal("L.WFlibX", zip))
    }

    @Test fun namelessZipIsClassifiedByItsRoot() {
        val m = TestZips.zip { entry("W.WFmaster", master("W")) }
        assertEquals(PackageKind.Kind.MASTER_X, parse(null, m).kind)
        val l = TestZips.zip { entry("L.WFlib", """{"workflow_specifications":[${master("A")}]}""") }
        assertEquals(PackageKind.Kind.LIBRARY_X, parse(null, l).kind)
        val neither = TestZips.zip { entry("readme.txt", "x") }
        assertEquals(Refusal.NO_ROOT, refusal(null, neither))
    }

    @Test fun rootMissingOrBadJson() {
        assertEquals(Refusal.NO_ROOT, refusal("a.WFmasterX", TestZips.zip { entry("x/W.WFmaster", "{}") }))
        assertEquals(Refusal.BAD_JSON, refusal("a.WFmasterX", TestZips.zip { entry("W.WFmaster", "nope") }))
        // No fallthrough to a second root when the first is not JSON.
        val two = TestZips.zip { entry("A.WFmaster", "nope"); entry("B.WFmaster", master("B")) }
        assertEquals(Refusal.BAD_JSON, refusal("a.WFmasterX", two))
        // A JSON root that is not an object.
        assertEquals(Refusal.BAD_JSON, refusal("a.WFmasterX", TestZips.zip { entry("W.WFmaster", "[1]") }))
    }

    @Test fun bareWfmaster() {
        val inlineEnv = ""","environment_specifications":[${env("e", "n")}]"""
        val p = parse("w.WFmaster", master("Bare", extra = inlineEnv).toByteArray())
        assertEquals(PackageKind.Kind.MASTER, p.kind)
        assertEquals("Bare", p.workflows.single().name)
        assertTrue(p.workflows.single().images.isEmpty())
        assertEquals(1, p.workflows.single().environments.size)
        // Sniffed by content when nameless.
        assertEquals(PackageKind.Kind.MASTER, parse(null, "  ${master("x")}".toByteArray()).kind)
        assertEquals(Refusal.BAD_JSON, refusal("w.WFmaster", "oops".toByteArray()))
        assertEquals(Refusal.TOO_LARGE, refusal("w.WFmaster", master("Bare").toByteArray(), ZipLimits(maxJsonEntryBytes = 10)))
    }

    @Test fun refusedKinds() {
        assertEquals(Refusal.V2_PACKAGE, refusal("Kitchen.WFenvirBundleX", ByteArray(8)))
        assertEquals(Refusal.NOT_A_PACKAGE, refusal("notes.txt", "hello".toByteArray()))
    }

    @Test fun identityComesFromTheRoot() {
        val extra = ""","version":"2.0.0","state":"In Test","description":"d","library_name":"Lib""""
        val zip = TestZips.zip { entry("W.WFmaster", master("W", "oid9", extra)) }
        val w = parse("W.WFmasterX", zip).workflows.single()
        assertEquals(EntryKey("oid9", "2.0.0", "InTest"), w.key)
        assertEquals("d", w.description)
        assertEquals("Lib", w.libraryName)
    }

    // ── nesting depth (C1) ──

    private fun nested(levels: Int) = """{"a":""" + "[".repeat(levels - 1) + "]".repeat(levels - 1) + "}"

    @Test fun nestingDepthIgnoresBracketsInStrings() {
        assertEquals(0, PackageParser.nestingDepth("1"))
        assertEquals(1, PackageParser.nestingDepth("""{"a":"[[[{{{"}"""))
        assertEquals(2, PackageParser.nestingDepth("""{"a\\":["\"[["]}"""))
        assertEquals(256, PackageParser.nestingDepth(nested(256)))
    }

    @Test fun bareWfmasterNestedDeeperThan256IsBadJson() {
        assertEquals(Refusal.BAD_JSON, refusal("deep.WFmaster", nested(100_000).toByteArray()))
        assertEquals(Refusal.BAD_JSON, refusal("deep.WFmaster", nested(257).toByteArray()))
        // 256 levels is allowed (it is then an ordinary, if odd, workflow root).
        assertEquals(1, parse("ok.WFmaster", nested(256).toByteArray()).workflows.size)
    }

    @Test fun wfmasterXRootNestedTooDeepIsBadJson() {
        val zip = TestZips.zip { entry("W.WFmaster", nested(100_000)) }
        assertEquals(Refusal.BAD_JSON, refusal("deep.WFmasterX", zip))
    }

    @Test fun wflibXRootNestedTooDeepIsBadJson() {
        val zip = TestZips.zip { entry("L.WFlib", nested(100_000)) }
        assertEquals(Refusal.BAD_JSON, refusal("deep.WFlibX", zip))
    }

    /** An environment file is optional data: too deep is treated like invalid JSON, skipped with the warning. */
    @Test fun envFileNestedTooDeepIsSkippedWithTheEnvWarning() {
        val zip = TestZips.zip {
            entry("W.WFmaster", master("W"))
            entry("environments/Deep.WFenvir", nested(100_000))
        }
        val p = parse("W.WFmasterX", zip)
        assertEquals(listOf("Skipped environment file environments/Deep.WFenvir: not valid JSON."), p.warnings)
        assertEquals(emptyList<JsonObject>(), p.workflows.single().environments)
    }
}
