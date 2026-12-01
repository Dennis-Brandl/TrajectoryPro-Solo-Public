package com.trajectorypro.solo.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.engine.core.InstanceStatus
import com.trajectorypro.solo.engine.store.InstanceRow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Review Focus 1: `read { }` on a file-backed WAL database neither waits for a running writer nor
 * sees its uncommitted rows; it sees them once the writer commits.
 */
@RunWith(AndroidJUnit4::class)
class RoomReadIsolationTest {
    private val empty = JsonObject(emptyMap())

    private fun inst(id: String) = InstanceRow(
        id = id, runtimeLabel = "RW-$id", masterOid = "m", masterName = "M", masterVersion = "1", masterState = "released",
        status = InstanceStatus.QUEUED, triggeredBy = "manual", specJson = empty, startingParams = null,
        propertyStore = empty, engineState = empty,
        queuedAt = 1, startedAt = null, endedAt = null, updatedAt = 1, scheduleItemRunId = null, scheduleLabel = null,
    )

    @Test
    fun readDoesNotWaitForOrSeeAnUncommittedWriter() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "read-isolation-test.db"
        context.deleteDatabase(name)
        val db = SoloDatabase.open(context, name)
        val store = RoomEngineStore(db)
        val pool = Executors.newFixedThreadPool(2)
        try {
            store.transaction { insertInstance(inst("seed")) }
            val inserted = CountDownLatch(1)
            val writer = pool.submit {
                store.transaction {
                    insertInstance(inst("new"))
                    inserted.countDown()
                    Thread.sleep(3_000)
                }
            }
            assertTrue("writer inserted", inserted.await(5, TimeUnit.SECONDS))
            Thread.sleep(200)
            val reader = pool.submit<Pair<Long, Pair<InstanceRow?, Set<String>>>> {
                val t0 = System.nanoTime()
                val one = store.read { instance("new") }
                val all = store.read { instancesByStatus(setOf(InstanceStatus.QUEUED)) }.map { it.id }.toSet()
                (System.nanoTime() - t0) / 1_000_000 to (one to all)
            }
            val (elapsedMs, seen) = reader.get(5, TimeUnit.SECONDS)
            assertTrue("reads returned in ${elapsedMs} ms while the writer held its transaction", elapsedMs < 500)
            assertTrue("writer still open when the reads returned", !writer.isDone)
            assertNull("uncommitted row invisible to instance()", seen.first)
            assertEquals("uncommitted row invisible to instancesByStatus()", setOf("seed"), seen.second)

            writer.get(10, TimeUnit.SECONDS)
            assertNotNull("committed row visible", store.read { instance("new") })
            assertEquals(setOf("seed", "new"), store.read { instancesByStatus(setOf(InstanceStatus.QUEUED)) }.map { it.id }.toSet())
        } finally {
            pool.shutdownNow()
            db.close()
            context.deleteDatabase(name)
        }
    }
}
