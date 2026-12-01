package com.trajectorypro.solo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** P16: the lineage listing never waits on the writer connection and never loads spec JSON. */
@RunWith(AndroidJUnit4::class)
class LibraryListingDeviceTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var rig: LibraryRig

    @Before fun setUp() {
        LibraryRig(ctx).close()
        rig = LibraryRig(ctx)
    }

    @After fun tearDown() = rig.close()

    @Test fun listingFinishesWhileAnEngineWriteIsHeldAndRecordLoadsTheSpec() = runBlocking {
        val plan = rig.repo.plan(rig.packageNames().filter { it.endsWith(".WFmasterX") }.take(3).map { rig.uriOf(it) })
        rig.repo.commit(plan, emptySet(), emptySet())
        val stored = rig.store.transaction { allMasters() }
        assertEquals(3, stored.size)

        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val writer = Thread {
            try {
                rig.runtime.database.runInTransaction { held.countDown(); release.await(10, TimeUnit.SECONDS) }
            } catch (t: Throwable) {
                failure.set(t)
                held.countDown()
            }
        }.also { it.start() }
        try {
            assertTrue("write transaction opened", held.await(5, TimeUnit.SECONDS))
            val started = System.nanoTime()
            val lineages = withTimeout(1_000) { rig.repo.lineages.first() }
            val ms = (System.nanoTime() - started) / 1_000_000
            assertEquals(3, lineages.size)
            assertTrue("listing took ${ms}ms while the writer was held", ms < 1_000)
            val versions = withTimeout(1_000) { rig.repo.versions(lineages.first().oid) }
            assertEquals(1, versions.size)
        } finally {
            release.countDown()
            writer.join(5_000)
        }
        failure.get()?.let { throw it }

        for (m in stored) assertEquals(m.specJson, rig.repo.record(m.id)!!.specJson)
        assertEquals(null, rig.repo.record(Long.MAX_VALUE))
    }
}
