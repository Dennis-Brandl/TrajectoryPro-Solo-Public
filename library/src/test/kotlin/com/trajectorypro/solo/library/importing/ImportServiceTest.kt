package com.trajectorypro.solo.library.importing

import com.trajectorypro.solo.engine.core.EnvImportResult
import com.trajectorypro.solo.library.blob.BlobStore
import com.trajectorypro.solo.library.blob.InMemoryBlobStore
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.pkg.runKeyOf
import com.trajectorypro.solo.library.store.InMemoryLibraryStore
import com.trajectorypro.solo.library.zip.Refusal
import com.trajectorypro.solo.library.zip.StagedBlob
import com.trajectorypro.solo.library.zip.TestZips
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

class ImportServiceTest {
    private val store = InMemoryLibraryStore()
    private val blobs = InMemoryBlobStore()
    private val envCalls = ArrayList<List<JsonObject>>()
    private val liveRuns = HashMap<EntryKey, Int>()
    private val scheduledBy = HashMap<Long, String>()
    private var now = 1_000L

    private val envRecords = ArrayList<Pair<EntryKey, List<String>>>()

    private fun service(b: BlobStore = blobs) = ImportService(
        store, b,
        envs = { list -> envCalls += list; list.map { EnvImportResult(listOf("env ${(it["oid"] as JsonPrimitive).content}"), emptyList()) } },
        live = { HashMap(liveRuns) },
        clock = { now++ },
        scheduled = { id -> scheduledBy[id] },
        workflowEnvs = { key, oids -> envRecords += key to oids },
    )

    private val svc = service()

    // ── spec builders ──

    private fun env(oid: String) = """{"local_id":"env-$oid","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[]}"""

    private fun spec(
        oid: String = "wf-1", version: String = "1.0.0", state: String? = "Draft", name: String = "Flow",
        image: String? = null, envs: List<String> = emptyList(), middle: String? = null, extra: String = "",
    ): String {
        val img = if (image == null) "" else ""","ui_parameter_specifications":[{"id":"pic","type":"Image","value":"$image"}]"""
        val start = """{"local_id":"start","oid":"$oid-s","version":"1.0.0","last_modified_date":"2026-01-01","step_type":"START"$img}"""
        val end = """{"local_id":"end","oid":"$oid-e","version":"1.0.0","last_modified_date":"2026-01-01","step_type":"END"}"""
        val steps = listOfNotNull(start, middle, end).joinToString(",")
        val conns = if (middle == null) """{"from_step_id":"$oid-s","to_step_id":"$oid-e"}"""
        else """{"from_step_id":"$oid-s","to_step_id":"$oid-m"},{"from_step_id":"$oid-m","to_step_id":"$oid-e"}"""
        val st = if (state == null) "" else ""","state":"$state""""
        return """{"schemaVersion":"4.0","local_id":"$name","oid":"$oid","version":"$version"$st,"last_modified_date":"2026-01-01",""" +
            """"library_name":"Lib","description":"About $name"$extra,"environment_specifications":[${envs.joinToString(",")}],""" +
            """"steps":[$steps],"connections":[$conns]}"""
    }

    private fun actionProxy(oid: String) =
        """{"local_id":"Pick","oid":"$oid-m","version":"1.0.0","last_modified_date":"2026-01-01","step_type":"ACTION PROXY",""" +
            """"action_proxy_config":{"action_oid":"a1","environment_oid":"env-a","action_name":"PickAndPlace","environment_name":"env"}}"""

    private fun masterX(spec: String, vararg images: Pair<String, ByteArray>) = TestZips.zip {
        entry("flow.WFmaster", spec)
        for ((n, b) in images) entry("images/$n", b)
    }

    private fun file(name: String, bytes: ByteArray) = ImportFile(name) { ByteArrayInputStream(bytes) }
    private fun plan(vararg files: ImportFile) = runBlocking { svc.plan(files.toList()) }
    private fun commit(p: ImportPlan, replace: Set<EntryKey> = emptySet(), categories: Set<Long> = emptySet()) =
        runBlocking { svc.commit(p, replace, categories) }
    private fun load(name: String, bytes: ByteArray, categories: Set<Long> = emptySet()) = commit(plan(file(name, bytes)), categories = categories)

    private val key1 = EntryKey("wf-1", "1.0.0", "Draft")
    private val png1 = byteArrayOf(1, 2, 3)
    private val png2 = byteArrayOf(4, 5, 6)

    // ── cases ──

    @Test fun aLoadedWorkflowsEnvironmentsAreRecordedInOrderUnderItsRunKey() {
        val zip = TestZips.zip {
            entry("flow.WFmaster", spec(envs = listOf(env("e1"), env("e2"))))
            entry("environments/x.WFenvir", """{"environment_specifications":[${env("e2")},${env("e3")}]}""")
        }

        assertEquals(ImportStatus.LOADED, load("flow.WFmasterX", zip).items.single().status)

        val (key, oids) = envRecords.single()
        assertEquals(runKeyOf(Json.parseToJsonElement(store.transaction { byKey(key1) }!!.specJson) as JsonObject), key)
        assertEquals(listOf("e1", "e2", "e3"), oids)
    }

    /** Loading the same file again is how an environment loaded before properties were kept gets them. */
    @Test fun loadingAnIdenticalWorkflowAgainStillLoadsItsEnvironmentsAndRecordsThem() {
        val zip = TestZips.zip { entry("flow.WFmaster", spec(envs = listOf(env("e1")))) }
        load("flow.WFmasterX", zip)
        envCalls.clear(); envRecords.clear()

        assertEquals(ImportStatus.ALREADY_PRESENT, load("flow.WFmasterX", zip).items.single().status)

        assertEquals(listOf("e1"), envCalls.single().map { (it["oid"] as JsonPrimitive).content })
        assertEquals(listOf(listOf("e1")), envRecords.map { it.second })
    }

    @Test fun newImportLoadsAndCallsTheEnvPortOnceWithTheMergedEnvs() {
        val zip = TestZips.zip {
            entry("flow.WFmaster", spec(image = "a.png", envs = listOf(env("e1"), env("e2"))))
            entry("environments/x.WFenvir", """{"environment_specifications":[${env("e2").replace("env-e2", "lib-e2")},${env("e3")}]}""")
            entry("images/a.png", png1)
        }
        val p = plan(file("flow.WFmasterX", zip))
        val item = p.items.single()
        assertEquals(Decision.New, item.decision)
        assertEquals(key1, item.key)
        assertEquals("Flow", item.workflowName)
        val s = commit(p).items.single()
        assertEquals(ImportStatus.LOADED, s.status)
        assertNull(s.message)
        assertEquals(1, envCalls.size)
        val envs = envCalls.single()
        assertEquals(listOf("e1", "e2", "e3"), envs.map { (it["oid"] as JsonPrimitive).content }.sorted())
        assertEquals("lib-e2", (envs.first { (it["oid"] as JsonPrimitive).content == "e2" }["local_id"] as JsonPrimitive).content, "the library env wins")
        assertEquals(listOf("env e1", "env e2", "env e3"), s.envWarnings.sorted())

        val rec = store.transaction { byKey(key1) }!!
        assertEquals("Flow", rec.name)
        assertEquals("Lib", rec.libraryName)
        assertEquals("About Flow", rec.description)
        assertEquals("flow.WFmasterX", rec.sourceName)
        assertEquals(emptyList<String>(), rec.needsV2Reasons)
        val img = store.transaction { images(rec.id) }.single()
        assertEquals("a.png", img.filename)
        assertEquals("image/png", img.mime)
        assertEquals(3L, img.size)
        assertTrue(blobs.file(img.sha256)!!.contentEquals(png1))
        assertEquals(0, blobs.staged, "nothing left staged")
    }

    @Test fun reimportingTheSameBytesIsAlreadyPresentAndLoadsItsEnvsAgainWithoutWarnings() {
        val zip = masterX(spec(image = "a.png", envs = listOf(env("e1"))), "a.png" to png1)
        load("flow.WFmasterX", zip)
        envCalls.clear()
        val p = plan(file("flow.WFmasterX", zip))
        assertEquals(Decision.Identical, p.items.single().decision)
        val s = commit(p).items.single()
        assertEquals(ImportStatus.ALREADY_PRESENT, s.status)
        assertEquals("No changes since the last load.", s.message)
        assertEquals(1, envCalls.size, "environments are loaded again, so one kept by an older version gets its properties")
        assertEquals(emptyList<String>(), s.envWarnings)
        assertEquals(1, store.transaction { allMasters() }.size)
        assertEquals(0, blobs.staged, "the unused staged image is discarded")
    }

    @Test fun keyOrderDoesNotMakeADifference() {
        load("a.WFmaster", spec().toByteArray())
        val reordered = spec().replace(""""schemaVersion":"4.0","local_id":"Flow",""", """"local_id":"Flow","schemaVersion":"4.0",""")
        assertEquals(Decision.Identical, plan(file("a.WFmaster", reordered.toByteArray())).items.single().decision)
    }

    @Test fun aChangedDraftIsOfferedAndReplacedOnlyWhenChosen() {
        load("flow.WFmasterX", masterX(spec(image = "a.png"), "a.png" to png1))
        val id = store.transaction { byKey(key1) }!!.id
        val changed = masterX(spec(name = "Flow v2", image = "b.png"), "b.png" to png2)

        val offered = plan(file("flow.WFmasterX", changed))
        assertEquals(Decision.ReplaceOffered(0), offered.items.single().decision)
        val untouched = commit(offered).items.single()
        assertEquals(ImportStatus.ALREADY_PRESENT, untouched.status)
        assertEquals("Flow", store.transaction { byId(id) }!!.name)
        assertEquals(0, blobs.staged)

        val again = plan(file("flow.WFmasterX", changed))
        val s = commit(again, replace = setOf(key1)).items.single()
        assertEquals(ImportStatus.REPLACED, s.status)
        val rec = store.transaction { byKey(key1) }!!
        assertEquals(id, rec.id, "same id")
        assertEquals("Flow v2", rec.name)
        val img = store.transaction { images(id) }.single()
        assertEquals("b.png", img.filename)
        assertTrue(blobs.file(img.sha256)!!.contentEquals(png2))
    }

    @Test fun aChangedDraftWithLiveRunsIsOfferedButNotReplaced() {
        load("a.WFmaster", spec().toByteArray())
        // Runs are counted by runKeyOf of the stored spec (state kept verbatim).
        liveRuns[EntryKey("wf-1", "1.0.0", "Draft")] = 2
        liveRuns[EntryKey("wf-1", "1.0.0", "Approved")] = 7 // another key: ignored
        val p = plan(file("a.WFmaster", spec(name = "Changed").toByteArray()))
        assertEquals(Decision.ReplaceOffered(2), p.items.single().decision)
        val s = commit(p, replace = setOf(key1)).items.single()
        assertEquals(ImportStatus.REFUSED, s.status)
        assertEquals("Finish or stop its 2 live run(s) before replacing it.", s.message)
        assertEquals("Flow", store.transaction { byKey(key1) }!!.name)
    }

    @Test fun liveRunsOfAStateWithSpacesAreFoundThroughTheStoredSpec() {
        load("a.WFmaster", spec(state = "In Test").toByteArray())
        liveRuns[EntryKey("wf-1", "1.0.0", "In Test")] = 1
        val p = plan(file("a.WFmaster", spec(state = "In Test", name = "Changed").toByteArray()))
        assertEquals(EntryKey("wf-1", "1.0.0", "InTest"), p.items.single().key)
        assertEquals(Decision.ReplaceOffered(1), p.items.single().decision)
    }

    @Test fun aChangedEffectiveIsRefused() {
        load("a.WFmaster", spec(state = "Effective").toByteArray())
        val p = plan(file("a.WFmaster", spec(state = "Effective", name = "Changed").toByteArray()))
        assertEquals(Decision.RefusedReleased, p.items.single().decision)
        val s = commit(p, replace = setOf(EntryKey("wf-1", "1.0.0", "Effective"))).items.single()
        assertEquals(ImportStatus.REFUSED, s.status)
        assertEquals("Version 1.0.0 Effective is already loaded; raise the version to load changes.", s.message)
        assertEquals("Flow", store.transaction { allMasters() }.single().name)
    }

    @Test fun anA8FatalErrorIsRefusedWithTheValidatorsFirstError() {
        val noStart = spec().replace(""""step_type":"START"""", """"step_type":"USER_INTERACTION","form_layout_config":{"elements":[]}""")
        val p = plan(file("a.WFmaster", noStart.toByteArray()))
        val d = p.items.single().decision
        assertTrue(d is Decision.Invalid, "$d")
        val expected = com.trajectorypro.solo.engine.validation.Validator.validate(kotlinx.serialization.json.Json.parseToJsonElement(noStart)).errorMessage!!
        assertEquals(Decision.Invalid(expected), d)
        envCalls.clear()
        val s = commit(p).items.single()
        assertEquals(ImportStatus.REFUSED, s.status)
        assertEquals("The workflow is not valid: $expected", s.message)
        assertEquals(0, envCalls.size)
        assertEquals(emptyList<Any>(), store.transaction { allMasters() })
    }

    @Test fun aSpecOver768KiBIsRefusedAsTooLarge() {
        val big = spec(extra = ""","padding":"${"x".repeat(800 * 1024)}"""")
        val p = plan(file("a.WFmaster", big.toByteArray()))
        assertEquals(Decision.TooLarge, p.items.single().decision)
        val s = commit(p).items.single()
        assertEquals(ImportStatus.REFUSED, s.status)
        assertEquals("This workflow is too large to run on this device.", s.message)
        assertEquals(emptyList<Any>(), store.transaction { allMasters() })
    }

    @Test fun aRepeatedKeyInALibraryIsDuplicateInPackage() {
        val lib = TestZips.zip {
            entry("L.WFlib", """{"local_id":"L","workflow_specifications":[${spec()},${spec(name = "Other")},${spec(oid = "wf-2")}]}""")
        }
        val p = plan(file("L.WFlibX", lib))
        assertEquals(listOf(Decision.New, Decision.DuplicateInPackage, Decision.New), p.items.map { it.decision })
        val s = commit(p).items
        assertEquals(listOf(ImportStatus.LOADED, ImportStatus.REFUSED, ImportStatus.LOADED), s.map { it.status })
        assertEquals("Duplicate of an earlier workflow in this package.", s[1].message)
        assertEquals("Flow", store.transaction { byKey(key1) }!!.name, "the first one wins")
    }

    @Test fun theSameWorkflowInTwoFilesOfOnePlanIsLoadedOnce() {
        val p = plan(file("a.WFmaster", spec().toByteArray()), file("b.WFmaster", spec().toByteArray()))
        assertEquals(listOf(Decision.New, Decision.Identical), p.items.map { it.decision })
        assertEquals(listOf(ImportStatus.LOADED, ImportStatus.ALREADY_PRESENT), commit(p).items.map { it.status })
        assertEquals(1, store.transaction { allMasters() }.size)
    }

    @Test fun anEnvironmentBundleIsFileRefusedV2() {
        val p = plan(file("Kitchen.WFenvirBundleX", TestZips.zip { entry("x.WFenvir", env("e")) }))
        val item = p.items.single()
        assertEquals(Decision.FileRefused(Refusal.V2_PACKAGE), item.decision)
        assertNull(item.key)
        val s = commit(p).items.single()
        assertEquals(ImportStatus.REFUSED, s.status)
        assertEquals("Environment and action packages need Mission Solo version 2.", s.message)
        assertEquals("Kitchen.WFenvirBundleX", s.name)
    }

    @Test fun everyFileRefusalHasItsCopy() {
        assertEquals(
            mapOf(
                Refusal.V2_PACKAGE to "Environment and action packages need Mission Solo version 2.",
                Refusal.NOT_A_PACKAGE to "This is not a workflow package. Mission Solo imports .WFmasterX, .WFmaster and .WFlibX files.",
                Refusal.UNSAFE_PATH to "The package contains an unsafe file path.",
                Refusal.TOO_LARGE to "The package is too large to import.",
                Refusal.DAMAGED to "The package could not be read. It may be damaged.",
                Refusal.NO_ROOT to "No workflow was found in the package.",
                Refusal.BAD_JSON to "The workflow file is not valid JSON.",
            ),
            Refusal.entries.associateWith { Messages.refusal(it) },
        )
        val p = plan(file("notes.txt", "hello".toByteArray()), file("bad.WFmaster", "{nope".toByteArray()))
        assertEquals(listOf(Decision.FileRefused(Refusal.NOT_A_PACKAGE), Decision.FileRefused(Refusal.BAD_JSON)), p.items.map { it.decision })
    }

    @Test fun anActionProxySpecLoadsWithItsNeedsV2Reasons() {
        val p = plan(file("a.WFmaster", spec(middle = actionProxy("wf-1")).toByteArray()))
        assertEquals(Decision.New, p.items.single().decision)
        assertEquals(listOf("Step 'Pick' uses an environment action"), p.items.single().needsV2Reasons)
        val s = commit(p).items.single()
        assertEquals(ImportStatus.LOADED, s.status)
        assertEquals(listOf("Step 'Pick' uses an environment action"), s.needsV2Reasons)
        assertEquals(listOf("Step 'Pick' uses an environment action"), store.transaction { byKey(key1) }!!.needsV2Reasons)
    }

    @Test fun categoriesAttachToNewLineagesOnly() {
        val c1 = store.transaction { createCategory("One") }
        val c2 = store.transaction { createCategory("Two") }
        load("a.WFmaster", spec().toByteArray(), categories = setOf(c1))
        assertEquals(setOf(c1), store.transaction { categoriesOf("wf-1") })
        // A new version of the same lineage keeps the lineage's categories.
        load("a.WFmaster", spec(version = "2.0.0").toByteArray(), categories = setOf(c2))
        assertEquals(setOf(c1), store.transaction { categoriesOf("wf-1") })
        // A replace keeps them too.
        val p = plan(file("a.WFmaster", spec(name = "Changed").toByteArray()))
        commit(p, replace = setOf(key1), categories = setOf(c2))
        assertEquals(setOf(c1), store.transaction { categoriesOf("wf-1") })
        // A deleted category id is ignored.
        store.transaction { deleteCategory(c1) }
        load("b.WFmaster", spec(oid = "wf-2").toByteArray(), categories = setOf(c1, c2))
        assertEquals(setOf(c2), store.transaction { categoriesOf("wf-2") })
    }

    @Test fun deleteIsRefusedWhileALiveScheduleUsesTheVersionThenAllowed() {
        load("a.WFmasterX", masterX(spec(image = "a.png"), "a.png" to png1))
        val a = store.transaction { byKey(key1) }!!.id
        scheduledBy[a] = "RS-3"
        assertEquals(
            DeleteOutcome.Refused("Schedule RS-3 uses this version. Cancel it before deleting this version."),
            runBlocking { svc.delete(a) },
        )
        assertTrue(store.transaction { byId(a) } != null)
        scheduledBy.clear()
        assertEquals(DeleteOutcome.Deleted, runBlocking { svc.delete(a) })
        assertNull(store.transaction { byId(a) })
    }

    @Test fun deleteIsRefusedWhileLiveRunsExistThenAllowedAndOrphansAreSwept() {
        load("a.WFmasterX", masterX(spec(image = "a.png"), "a.png" to png1))
        load("b.WFmasterX", masterX(spec(oid = "wf-2", image = "a.png"), "a.png" to png1))
        load("c.WFmasterX", masterX(spec(oid = "wf-3", image = "c.png"), "c.png" to png2))
        val a = store.transaction { byKey(key1) }!!.id
        val c = store.transaction { byKey(EntryKey("wf-3", "1.0.0", "Draft")) }!!.id
        assertEquals(2, blobs.all().size)

        liveRuns[EntryKey("wf-3", "1.0.0", "Draft")] = 1
        assertEquals(DeleteOutcome.Refused("This version has live runs. Finish or stop them first."), runBlocking { svc.delete(c) })
        assertTrue(store.transaction { byId(c) } != null)
        liveRuns.clear()

        assertEquals(DeleteOutcome.Deleted, runBlocking { svc.delete(c) })
        assertEquals(DeleteOutcome.Deleted, runBlocking { svc.delete(a) })
        svc.sweepOrphans()
        assertNull(store.transaction { byId(c) })
        val shared = store.transaction { images(store.transaction { byKey(EntryKey("wf-2", "1.0.0", "Draft")) }!!.id) }.single().sha256
        assertEquals(setOf(shared), blobs.all(), "only the blob wf-2 still uses is kept")
    }

    @Test fun sweepOrphansDropsUnreferencedBlobsAndStaging() {
        blobs.stage(ByteArrayInputStream(png1), 100) // a leftover staged copy
        val orphan = blobs.stage(ByteArrayInputStream(png2), 100)
        blobs.commit(orphan)
        assertEquals(1, blobs.staged)
        svc.sweepOrphans()
        assertEquals(emptySet<String>(), blobs.all())
        assertEquals(0, blobs.staged)
    }

    @Test fun aBlobStoreThatThrowsDuringCommitLeavesNoRecord() {
        val failing = object : BlobStore by blobs {
            override fun commit(staged: StagedBlob) = throw java.io.IOException("disk full")
        }
        val s2 = service(failing)
        val s = runBlocking {
            s2.commit(s2.plan(listOf(file("a.WFmasterX", masterX(spec(image = "a.png"), "a.png" to png1)))), emptySet(), emptySet())
        }.items.single()
        assertEquals(ImportStatus.FAILED, s.status)
        assertFalse(s.message.isNullOrEmpty())
        assertEquals(emptyList<Any>(), store.transaction { allMasters() })
        assertEquals(emptySet<String>(), store.transaction { referencedBlobs() })
        assertEquals(0, blobs.staged, "the staged copy is discarded")
    }

    @Test fun cancelDiscardsEveryStagedBlob() {
        val p = plan(file("a.WFmasterX", TestZips.zip {
            entry("flow.WFmaster", spec(image = "a.png"))
            entry("images/a.png", png1)
            entry("images/unused.png", png2)
        }))
        assertEquals(2, blobs.staged)
        svc.cancel(p)
        assertEquals(0, blobs.staged)
        assertEquals(emptySet<String>(), blobs.all())
    }

    @Test fun aRowChangedSincePlanIsReDecided() {
        val first = plan(file("a.WFmaster", spec().toByteArray()))
        val second = plan(file("a.WFmaster", spec().toByteArray()))
        assertEquals(Decision.New, second.items.single().decision)
        commit(first)
        val s = commit(second).items.single()
        assertEquals(ImportStatus.ALREADY_PRESENT, s.status, "now identical")
        assertEquals("No changes since the last load.", s.message)
        assertEquals(1, store.transaction { allMasters() }.size)

        val changed = plan(file("a.WFmaster", spec(name = "Changed").toByteArray()))
        liveRuns[key1] = 1 // a run started between plan and commit
        assertEquals(ImportStatus.REFUSED, commit(changed, replace = setOf(key1)).items.single().status)
    }

    // ── hostile input and unreadable files (C1, C2, M5) ──

    private fun nested(levels: Int) = """{"a":""" + "[".repeat(levels - 1) + "]".repeat(levels - 1) + "}"

    @Test fun deeplyNestedJsonIsFileRefusedBadJsonAndTheOtherFilesStillPlan() {
        val deep = nested(100_000)
        val p = plan(
            file("deep.WFmaster", deep.toByteArray()),
            file("deep.WFmasterX", TestZips.zip { entry("W.WFmaster", deep) }),
            file("good.WFmaster", spec().toByteArray()),
        )
        assertEquals(
            listOf(Decision.FileRefused(Refusal.BAD_JSON), Decision.FileRefused(Refusal.BAD_JSON), Decision.New),
            p.items.map { it.decision },
        )
        assertEquals(listOf(ImportStatus.REFUSED, ImportStatus.REFUSED, ImportStatus.LOADED), commit(p).items.map { it.status })
    }

    @Test fun aDeeplyNestedEnvironmentFileIsSkippedWithItsWarningAndTheWorkflowLoads() {
        val zip = TestZips.zip { entry("flow.WFmaster", spec()); entry("environments/Deep.WFenvir", nested(100_000)) }
        val item = plan(file("a.WFmasterX", zip)).items.single()
        assertEquals(Decision.New, item.decision)
        assertTrue("Skipped environment file environments/Deep.WFenvir: not valid JSON." in item.warnings)
    }

    @Test fun aSmallElementJsonBombIsRefusedTooLargeByTheEntryCap() {
        // [0,0,0,...] just over 8 MiB inflates from a few KiB; as a tree it would be millions of elements.
        val bomb = ByteArray((8 shl 20) + 2) { if (it % 2 == 0) '0'.code.toByte() else ','.code.toByte() }
        bomb[0] = '['.code.toByte(); bomb[bomb.size - 1] = ']'.code.toByte()
        val zipped = TestZips.zip { entry("flow.WFmaster", bomb) }
        assertTrue(zipped.size < 100 * 1024)
        val p = plan(file("bomb.WFmasterX", zipped), file("bomb.WFmaster", bomb), file("good.WFmaster", spec().toByteArray()))
        assertEquals(
            listOf(Decision.FileRefused(Refusal.TOO_LARGE), Decision.FileRefused(Refusal.TOO_LARGE), Decision.New),
            p.items.map { it.decision },
        )
    }

    private fun failingOn(oid: String, error: () -> Throwable) = ImportService(
        store, blobs, envs = { list -> list.map { EnvImportResult(emptyList(), emptyList()) } }, live = { emptyMap() }, clock = { now++ },
        validate = { root ->
            if ((root as JsonObject)["oid"] == JsonPrimitive(oid)) throw error()
            com.trajectorypro.solo.engine.validation.Validator.validate(root)
        },
    )

    @Test fun aStackOverflowWhileDecidingAFileRefusesThatFileAsBadJsonAndDiscardsItsStagedImages() {
        val svc = failingOn("wf-bad") { StackOverflowError() }
        val bad = masterX(spec(oid = "wf-bad", image = "a.png"), "a.png" to png1, "spare.png" to png2)
        val p = runBlocking { svc.plan(listOf(file("bad.WFmasterX", bad), file("good.WFmaster", spec().toByteArray()))) }
        assertEquals(listOf(Decision.FileRefused(Refusal.BAD_JSON), Decision.New), p.items.map { it.decision })
        assertEquals("bad.WFmasterX", p.items[0].workflowName)
        assertEquals(0, blobs.staged, "the refused file's staged images are discarded")
    }

    @Test fun anOutOfMemoryErrorWhileDecidingAFileRefusesThatFileAsTooLarge() {
        val svc = failingOn("wf-bad") { OutOfMemoryError() }
        val p = runBlocking { svc.plan(listOf(file("good.WFmaster", spec().toByteArray()), file("bad.WFmaster", spec(oid = "wf-bad").toByteArray()))) }
        assertEquals(listOf(Decision.New, Decision.FileRefused(Refusal.TOO_LARGE)), p.items.map { it.decision })
        val s = runBlocking { svc.commit(p, emptySet(), emptySet()) }.items
        assertEquals(listOf(ImportStatus.LOADED, ImportStatus.REFUSED), s.map { it.status })
        assertEquals("The package is too large to import.", s[1].message)
    }

    @Test fun aFileThatCannotBeOpenedIsFileRefusedDamagedAndTheGoodFileStillPlans() {
        val p = plan(
            ImportFile("gone.WFmasterX") { throw java.io.IOException("provider died") },
            ImportFile("denied.WFmasterX") { throw SecurityException("permission revoked") },
            object : java.io.InputStream() { override fun read(): Int = throw java.io.IOException("read failed") }.let { s -> ImportFile("cut.WFmaster") { s } },
            file("good.WFmaster", spec().toByteArray()),
        )
        assertEquals(
            listOf(Decision.FileRefused(Refusal.DAMAGED), Decision.FileRefused(Refusal.DAMAGED), Decision.FileRefused(Refusal.DAMAGED), Decision.New),
            p.items.map { it.decision },
        )
        assertEquals("The package could not be read. It may be damaged.", commit(p).items[0].message)
    }
}
