package com.trajectorypro.solo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.library.importing.Decision
import com.trajectorypro.solo.library.importing.DeleteOutcome
import com.trajectorypro.solo.library.importing.ImportStatus
import com.trajectorypro.solo.library.importing.ImportSummary
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryRepositoryDeviceTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var rig: LibraryRig

    @Before fun setUp() {
        LibraryRig(ctx).close() // clear leftovers from a crashed earlier run
        rig = LibraryRig(ctx)
    }

    @After fun tearDown() = rig.close()

    private val spaghetti = "Spaghetti_Bolognese_Dinner(1.0.0).WFmasterX"

    private fun import(vararg names: String): ImportSummary = runBlocking {
        val plan = rig.repo.plan(names.map { rig.uriOf(it) })
        rig.repo.commit(plan, emptySet(), emptySet())
    }

    private fun stagedCount() = rig.stagingDir.listFiles()?.size ?: 0

    @Test fun packageImportStoresRowImagesAndBlobs() {
        val s = import(spaghetti).items.single()
        assertEquals(s.message, ImportStatus.LOADED, s.status)
        val masters = rig.store.transaction { allMasters() }
        assertEquals(1, masters.size)
        assertEquals(spaghetti, masters.single().sourceName)
        assertEquals(12, rig.store.transaction { images(masters.single().id) }.size)
        assertEquals(12, rig.blobDir.listFiles()!!.size)
        assertEquals(0, stagedCount())
        val lineages = runBlocking { rig.repo.lineages.first() }
        assertEquals(1, lineages.size)
        assertEquals(masters.single().name, lineages.single().defaultVersion.name)
        assertEquals(0, lineages.single().otherVersions)
    }

    @Test fun reimportIsAlreadyPresent() {
        import(spaghetti)
        val s = import(spaghetti).items.single()
        assertEquals(ImportStatus.ALREADY_PRESENT, s.status)
        assertEquals("No changes since the last load.", s.message)
        assertEquals(12, rig.blobDir.listFiles()!!.size)
        assertEquals(0, stagedCount())
    }

    @Test fun importingTestSync1RegistersItsEnvironment() {
        val s = import("Test_Sync_1(1.0.1).WFmasterX").items.single()
        assertEquals(ImportStatus.LOADED, s.status)
        val registry = runBlocking { rig.runtime.read { resourceRegistry() } }
        assertTrue(registry.toString().contains("bf68a9c8-e81f-47d1-b760-8678928a2876"))
    }

    @Test fun sweepRemovesStagedFilesLeftByACrash() {
        val staged = rig.blobs.stage("crashed".byteInputStream(), 1024)
        val file = staged.handle as File
        assertTrue(file.exists())
        // The next process start: a new repository sweeps before anything else runs.
        runBlocking { rig.newRepository().awaitStartup() }
        assertFalse(file.exists())
        assertEquals(0, stagedCount())
    }

    @Test fun sweepRemovesBlobsNothingReferences() {
        val staged = rig.blobs.stage("orphan".byteInputStream(), 1024)
        rig.blobs.commit(staged)
        assertEquals(setOf(staged.sha256), rig.blobs.all())
        runBlocking { rig.newRepository().awaitStartup() }
        assertEquals(emptySet<String>(), rig.blobs.all())
    }

    /** Collects [lineages] once, runs [change], and returns the next emission (a cold re-read would not prove a refresh). */
    private suspend fun <T> emissionAfter(change: suspend () -> T): List<com.trajectorypro.solo.library.LineageView> = coroutineScope {
        val seen = Channel<List<com.trajectorypro.solo.library.LineageView>>(Channel.UNLIMITED)
        val job = launch(Dispatchers.IO) { rig.repo.lineages.collect { seen.send(it) } }
        try {
            withTimeout(10_000) { seen.receive() } // the initial emission
            change()
            withTimeout(10_000) { seen.receive() }
        } finally {
            job.cancel()
        }
    }

    @Test fun categoryChangesReemitLineages() = runBlocking {
        import(spaghetti)
        val id = rig.repo.createCategory("Dinner")
        val oid = rig.repo.lineages.first().single().oid
        val withCat = emissionAfter { rig.repo.setCategories(oid, setOf(id)) }
        assertEquals(listOf("Dinner"), withCat.single().categories.map { it.name })
        val without = emissionAfter { rig.repo.deleteCategory(id) }
        assertTrue(without.single().categories.isEmpty())
    }

    @Test fun commitAndDeleteReemitLineages() = runBlocking {
        val afterImport = emissionAfter { import(spaghetti) }
        assertEquals(1, afterImport.size)
        val id = afterImport.single().defaultVersion.id
        val afterDelete = emissionAfter { assertEquals(DeleteOutcome.Deleted, rig.repo.delete(id)) }
        assertTrue(afterDelete.isEmpty())
        assertEquals(0, rig.blobDir.listFiles()?.size ?: 0)
    }

    @Test fun commitOfALostStagedBlobThrows() {
        val staged = rig.blobs.stage("lost".byteInputStream(), 1024)
        (staged.handle as File).delete()
        assertTrue(runCatching { rig.blobs.commit(staged) }.exceptionOrNull() is java.io.IOException)
        assertEquals(emptySet<String>(), rig.blobs.all())
    }

    @Test fun aLostStagedFileMakesTheItemFailedWithNoRow() = runBlocking {
        val plan = rig.repo.plan(listOf(rig.uriOf(spaghetti)))
        rig.stagingDir.listFiles()!!.forEach { it.delete() } // the cache was cleared while the Review dialog sat open
        val s = rig.repo.commit(plan, emptySet(), emptySet()).items.single()
        assertEquals(ImportStatus.FAILED, s.status)
        assertTrue(rig.store.transaction { allMasters() }.isEmpty())
    }

    @Test fun cancelDiscardsStagedFiles() = runBlocking {
        val plan = rig.repo.plan(listOf(rig.uriOf(spaghetti)))
        assertTrue(stagedCount() > 0)
        rig.repo.cancel(plan)
        assertEquals(0, stagedCount())
    }

    /** Spec section 11: every vendored sample, through Room, files and the real engine runtime (mirrors SampleImportTest). */
    @Test fun everySamplePackageImportsAsExpected() {
        val names = rig.packageNames()
        val masters = names.filter { it.endsWith(".WFmasterX") }
        val v2 = names.filter { ".WFenvir" in it || ".WFaction" in it }
        val library = "Workflow Test Library(1.0.0).WFlibX"
        val needsV2 = setOf("Pizza - Counter Order Screen", "Pizza - Make and Cook", "Test of ISA88 Recipe", "Test of Kitchen Actions", "Test of TRY CATCH")
        assertEquals(12, masters.size)

        val loaded = import(*masters.toTypedArray()).items
        assertEquals(12, loaded.size)
        for (s in loaded) assertEquals("${s.name}: ${s.message}", ImportStatus.LOADED, s.status)
        assertEquals(needsV2, loaded.filter { it.needsV2Reasons.isNotEmpty() }.map { it.name }.toSet())
        assertEquals(12, rig.store.transaction { allMasters() }.size)
        assertEquals(0, stagedCount())
        val images = rig.store.transaction { allMasters().sumOf { images(it.id).size } }
        assertEquals(1 + 0 + 12 + 8 + 0 + 1 + 2 + 1 + 0 + 0 + 6 + 0, images)
        assertEquals(rig.store.transaction { referencedBlobs() }, rig.blobs.all())

        // The library overlaps the 12 masters with changed content: un-chosen replace offers.
        val libPlan = runBlocking { rig.repo.plan(listOf(rig.uriOf(library))) }
        val overlapping = libPlan.items.filter { it.workflowName !in setOf("Simple Single Step", "Test Distribution of Workflows") }
        assertEquals(12, overlapping.size)
        for (i in overlapping) assertEquals(i.workflowName, Decision.ReplaceOffered(0), i.decision)
        val lib = runBlocking { rig.repo.commit(libPlan, emptySet(), emptySet()) }.items
        assertEquals(14, lib.size)
        val already = lib.filter { it.status == ImportStatus.ALREADY_PRESENT }
        assertEquals(12, already.size)
        for (s in already) assertNull(s.name, s.message)
        val fresh = lib.filter { it.status == ImportStatus.LOADED }
        assertEquals(setOf("Simple Single Step", "Test Distribution of Workflows"), fresh.map { it.name }.toSet())
        assertEquals(setOf("Test Distribution of Workflows"), fresh.filter { it.needsV2Reasons.isNotEmpty() }.map { it.name }.toSet())
        assertEquals(14, rig.store.transaction { allMasters() }.size)

        val refused = import(*v2.toTypedArray()).items
        assertEquals(6, refused.size)
        for (s in refused) {
            assertEquals(s.name, ImportStatus.REFUSED, s.status)
            assertEquals("Environment and action packages need Mission Solo version 2.", s.message)
        }

        for (s in import(*masters.toTypedArray()).items) {
            assertEquals(s.name, ImportStatus.ALREADY_PRESENT, s.status)
            assertEquals("No changes since the last load.", s.message)
        }
        assertEquals(14, runBlocking { rig.repo.lineages.first() }.size)
        assertEquals(rig.store.transaction { referencedBlobs() }, rig.blobs.all())
        assertEquals(0, stagedCount())
    }
}
