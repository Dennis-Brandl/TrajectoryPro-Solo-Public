package com.trajectorypro.solo.library.importing

import com.trajectorypro.solo.engine.core.InstanceStatus
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.script.RepeatingRun
import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.script.ScriptRunner
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.engine.store.InMemoryEngineStore
import com.trajectorypro.solo.engine.testkit.FakeClock
import com.trajectorypro.solo.library.blob.InMemoryBlobStore
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.InMemoryLibraryStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * End to end on the JVM: every vendored sample package through [ImportService], with the ports
 * backed by a real [MissionEngine] on [InMemoryEngineStore].
 */
class SampleImportTest {
    private val loader = SampleImportTest::class.java.classLoader

    /** None of the runs here reach a SCRIPT or GATE step. */
    private object NoScripts : ScriptRunner {
        override fun runOneShot(source: String, inputs: LinkedHashMap<String, String>, outputSpecIds: List<String>?) =
            ScriptResult.Failed("no scripts in this test")
        override fun runRepeating(source: String, inputs: LinkedHashMap<String, String>, outputSpecIds: List<String>?, stateJson: String): ScriptResult<RepeatingRun> =
            ScriptResult.Failed("no scripts in this test")
        override fun runGate(source: String, inputs: LinkedHashMap<String, String>) = ScriptResult.Failed("no scripts in this test")
    }

    private val engine = MissionEngine(InMemoryEngineStore(), FakeClock(1_000_000L), NoScripts)
    private val store = InMemoryLibraryStore()
    private val blobs = InMemoryBlobStore()
    private val svc = ImportService(
        store, blobs,
        envs = { list -> list.map { engine.importEnvironmentDefinition(SpecJson.parseEnvironment(it)) } },
        live = { engine.liveInstances().groupingBy { EntryKey(it.masterOid, it.masterVersion, it.masterState) }.eachCount() },
        clock = { System.currentTimeMillis() },
    )

    private fun names(): List<String> =
        loader.getResourceAsStream("packages/index.txt")!!.bufferedReader().readLines().map { it.trim() }.filter { it.isNotEmpty() }

    private fun file(name: String) = ImportFile(name) { loader.getResourceAsStream("packages/$name")!! }

    private fun import(vararg files: String): ImportSummary = runBlocking { svc.commit(svc.plan(files.map(::file)), emptySet(), emptySet()) }

    private val masters get() = names().filter { it.endsWith(".WFmasterX") }
    private val v2Packages get() = names().filter { ".WFenvir" in it || ".WFaction" in it }
    private val library = "Workflow Test Library(1.0.0).WFlibX"

    private val needsV2 = setOf("Pizza - Counter Order Screen", "Pizza - Make and Cook", "Test of ISA88 Recipe", "Test of Kitchen Actions", "Test of TRY CATCH")

    @Test fun everySamplePackageImportsAsExpected() {
        assertEquals(12, masters.size)
        val loaded = import(*masters.toTypedArray()).items
        assertEquals(12, loaded.size)
        for (s in loaded) assertEquals(ImportStatus.LOADED, s.status, "${s.name}: ${s.message}")
        assertEquals(needsV2, loaded.filter { it.needsV2Reasons.isNotEmpty() }.map { it.name }.toSet(), "NeedsV2 workflows")
        assertEquals(12, store.transaction { allMasters() }.size)
        assertEquals(0, blobs.staged)
        val images = store.transaction { allMasters().sumOf { images(it.id).size } }
        assertEquals(1 + 0 + 12 + 8 + 0 + 1 + 2 + 1 + 0 + 0 + 6 + 0, images, "resolved images stored (SamplePackagesTest counts)")
        assertEquals(store.transaction { referencedBlobs() }, blobs.all())

        // Brief expected the 12 overlapping workflows to be ALREADY_PRESENT with "No changes since the
        // last load.". Real outcome: ALREADY_PRESENT, but as an un-chosen replace offer (no message).
        // The .WFlibX copies are NOT content-identical to the .WFmasterX ones: the library export
        // re-stamped every step's last_modified_date, and several carry real edits (Make and Cook /
        // Counter Order Screen rename "Moma" -> "Mama Jane's Pizza Environment" and add
        // value_type_specifications; Loops-Scripts-Resources has no children[]; User Input Elements
        // has an extra form section; Select Branches adds scalePercent). L2 compares the full
        // canonical JSON, so each is a changed Draft/InTest: ReplaceOffered(0), untouched unless chosen.
        val libPlan = runBlocking { svc.plan(listOf(file(library))) }
        val overlapping = libPlan.items.filter { it.workflowName !in setOf("Simple Single Step", "Test Distribution of Workflows") }
        assertEquals(12, overlapping.size)
        for (i in overlapping) assertEquals(Decision.ReplaceOffered(0), i.decision, i.workflowName)
        val lib = runBlocking { svc.commit(libPlan, emptySet(), emptySet()) }.items
        assertEquals(14, lib.size)
        val already = lib.filter { it.status == ImportStatus.ALREADY_PRESENT }
        assertEquals(12, already.size, lib.joinToString("\n") { "${it.name}: ${it.status} ${it.message}" })
        for (s in already) assertEquals(null, s.message, s.name)
        val fresh = lib.filter { it.status == ImportStatus.LOADED }
        assertEquals(setOf("Simple Single Step", "Test Distribution of Workflows"), fresh.map { it.name }.toSet())
        assertEquals(setOf("Test Distribution of Workflows"), fresh.filter { it.needsV2Reasons.isNotEmpty() }.map { it.name }.toSet())
        assertEquals(14, store.transaction { allMasters() }.size)
        assertEquals(0, blobs.staged)

        val refused = import(*v2Packages.toTypedArray()).items
        assertEquals(6, refused.size)
        for (s in refused) {
            assertEquals(ImportStatus.REFUSED, s.status, s.name)
            assertEquals("Environment and action packages need Mission Solo version 2.", s.message, s.name)
        }

        // Re-importing every .WFmasterX is a no-op, and so are the library's two new workflows.
        val again = import(*masters.toTypedArray()).items
        for (s in again) {
            assertEquals(ImportStatus.ALREADY_PRESENT, s.status, s.name)
            assertEquals("No changes since the last load.", s.message, s.name)
        }
        val libAgain = runBlocking { svc.plan(listOf(file(library))) }
        assertEquals(
            listOf(Decision.Identical, Decision.Identical),
            libAgain.items.filter { it.workflowName in setOf("Simple Single Step", "Test Distribution of Workflows") }.map { it.decision },
        )
        svc.cancel(libAgain)
        assertEquals(0, blobs.staged)
        assertEquals(14, store.transaction { allMasters() }.size)

        // Choosing to replace the 12 offered workflows replaces them in place, ids kept.
        val ids = store.transaction { allMasters() }.associate { it.key to it.id }
        val replacePlan = runBlocking { svc.plan(listOf(file(library))) }
        val replaced = runBlocking { svc.commit(replacePlan, replacePlan.replaceOffers.mapNotNull { it.key }.toSet(), emptySet()) }.items
        assertEquals(12, replaced.count { it.status == ImportStatus.REPLACED })
        assertEquals(ids, store.transaction { allMasters() }.associate { it.key to it.id })
        assertEquals(store.transaction { referencedBlobs() }, blobs.all() intersect store.transaction { referencedBlobs() })
        assertEquals(0, blobs.staged)
    }

    /** Plan 1 carry-forward: importing Test_Sync_1 registers its environment, so its first step can acquire. */
    @Test fun testSync1RunsPastItsFirstStepOnceItsEnvironmentIsImported() {
        val s = import("Test_Sync_1(1.0.1).WFmasterX").items.single()
        assertEquals(ImportStatus.LOADED, s.status)
        val spec = Json.parseToJsonElement(store.transaction { allMasters() }.single().specJson)
        val id = engine.createInstance(spec, emptyMap())
        engine.pumpUntilQuiet()
        assertNotEquals(InstanceStatus.ERRORED, engine.instance(id)!!.status)
        assertTrue(engine.liveInstances().any { it.id == id }, "the run is live")
        val waiting = engine.waitingSteps(id)
        assertEquals(listOf("Ready to Start"), waiting.map { w -> spec.stepName(w.stepOid) }, "parked at its first screen")
        assertTrue(waiting.all { it.stepType.name == "USER_INTERACTION" })
        assertTrue(engine.resourceRegistry().toString().contains("bf68a9c8-e81f-47d1-b760-8678928a2876"), "its environment is registered")
    }

    private fun kotlinx.serialization.json.JsonElement.stepName(oid: String): String? =
        (this as kotlinx.serialization.json.JsonObject)["steps"].let { it as kotlinx.serialization.json.JsonArray }
            .map { it as kotlinx.serialization.json.JsonObject }
            .firstOrNull { (it["oid"] as kotlinx.serialization.json.JsonPrimitive).content == oid }
            ?.let { (it["local_id"] as kotlinx.serialization.json.JsonPrimitive).content }

    /** Control for the case above: without the import, the same run errors at its first step. */
    @Test fun withoutTheImportTheSameRunErrors() {
        val bare = MissionEngine(InMemoryEngineStore(), FakeClock(1_000_000L), NoScripts)
        val spec = Json.parseToJsonElement(loader.getResourceAsStream("samples/Test_Sync_1(1.0.1).WFmaster")!!.readBytes().toString(Charsets.UTF_8).removePrefix("﻿"))
        val id = bare.createInstance(spec, emptyMap())
        bare.pumpUntilQuiet()
        assertEquals(InstanceStatus.ERRORED, bare.instance(id)!!.status)
    }
}
