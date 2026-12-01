package com.trajectorypro.solo.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.data.schedule.RoomScheduleStore
import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.script.RepeatingRun
import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.script.ScriptRunner
import com.trajectorypro.solo.engine.testkit.ExecutionHarness
import com.trajectorypro.solo.engine.testkit.FakeClock
import com.trajectorypro.solo.scheduling.store.DuplicateKeyException
import com.trajectorypro.solo.scheduling.store.ItemRunRow
import com.trajectorypro.solo.scheduling.store.MasterScheduleRow
import com.trajectorypro.solo.scheduling.store.OccurrenceRow
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * S4: on one [SoloDatabase], [RoomScheduleStore.transaction] opens the SQLite transaction and
 * `MissionEngine.createInstance` (on [RoomEngineStore]) joins it, so a scheduled run and its
 * `schedule_item_run` row commit together or not at all.
 */
@RunWith(AndroidJUnit4::class)
class ScheduleEngineAtomicityTest {
    private object NoScripts : ScriptRunner {
        private fun refuse(): Nothing = throw AssertionError("this test runs no scripts")
        override fun runOneShot(source: String, inputs: LinkedHashMap<String, String>, outputSpecIds: List<String>?): ScriptResult<Map<String, String?>> = refuse()
        override fun runRepeating(source: String, inputs: LinkedHashMap<String, String>, outputSpecIds: List<String>?, stateJson: String): ScriptResult<RepeatingRun> = refuse()
        override fun runGate(source: String, inputs: LinkedHashMap<String, String>): ScriptResult<Boolean> = refuse()
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName = "schedule-atomicity-test.db"
    private lateinit var db: SoloDatabase
    private lateinit var schedules: RoomScheduleStore
    private lateinit var engine: MissionEngine

    private val spec: JsonElement = Json.parseToJsonElement(
        """{"local_id":"wf","oid":"wf","version":"1.0.0","last_modified_date":"2026-01-01","steps":[""" +
            """{"local_id":"s","oid":"s","step_type":"START","version":"1.0.0","last_modified_date":"2026-01-01"},""" +
            """{"local_id":"e","oid":"e","step_type":"END","version":"1.0.0","last_modified_date":"2026-01-01"}],""" +
            """"connections":[{"from_step_id":"s","to_step_id":"e"}]}""",
    )

    private fun newItemRun(id: String, occurrenceId: String = "o1", itemId: String = "i1") = ItemRunRow(
        id = id, occurrenceId = occurrenceId, itemId = itemId, parentRunId = null, workflowInstanceId = null, runtimeLabel = null,
        status = "started", finalState = null, triggerValues = null, detail = null, acknowledgedAt = null,
        createdAt = 1, finishedAt = null, lostSeenAt = null,
    )

    private fun master(id: String, name: String) = MasterScheduleRow(id, name, null, JsonObject(emptyMap()), 1, 1, 1)

    @Before
    fun open() {
        context.deleteDatabase(dbName)
        db = SoloDatabase.open(context, dbName)
        schedules = RoomScheduleStore(db)
        engine = MissionEngine(RoomEngineStore(db), FakeClock(ExecutionHarness.START_MS), NoScripts, zone = ZoneOffset.UTC)
    }

    @After
    fun close() {
        db.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun aRunAndItsItemRunCommitTogether() {
        try {
            schedules.transaction {
                insertItemRun(newItemRun("ir-1"))
                engine.createInstance(spec, emptyMap(), triggeredBy = "schedule", scheduleItemRunId = "ir-1", scheduleLabel = "RS-1 / occurrence 1")
                throw IllegalStateException("roll back")
            }
            fail("the block's throw must surface")
        } catch (e: IllegalStateException) {
            assertEquals("roll back", e.message)
        }
        assertNull("no item run after the throw", schedules.read { itemRun("ir-1") })
        assertTrue("no run after the throw", engine.liveRuns().isEmpty())

        val instanceId = schedules.transaction {
            insertItemRun(newItemRun("ir-2"))
            val id = engine.createInstance(spec, emptyMap(), triggeredBy = "schedule", scheduleItemRunId = "ir-2", scheduleLabel = "RS-1 / occurrence 1")
            updateItemRun(newItemRun("ir-2").copy(workflowInstanceId = id))
            id
        }
        assertEquals("item run committed", instanceId, schedules.read { itemRun("ir-2") }?.workflowInstanceId)
        assertEquals("run committed", listOf(instanceId), engine.liveRuns().map { it.instanceId })
    }

    @Test
    fun anEngineTransactionAroundTheScheduleStoreAlsoJoins() {
        val engineStore = RoomEngineStore(db)
        val e = runCatching {
            engineStore.transaction { schedules.transaction { insertItemRun(newItemRun("ir-1")) }; error("outer") }
        }.exceptionOrNull()
        assertEquals("outer", e?.message)
        assertNull("the inner schedule write rolled back with the outer engine unit", schedules.read { itemRun("ir-1") })
    }

    @Test
    fun aDuplicateCaughtInsideATransactionKeepsTheRestOfTheUnit() {
        schedules.transaction {
            insertOccurrence(OccurrenceRow("o1", "r1", 1, 100, null, "on_time", null))
            insertItemRun(newItemRun("a"))
            insertMaster(master("m1", "Line 1"))
        }
        schedules.transaction {
            val keys = listOf(
                runCatching { insertOccurrence(OccurrenceRow("o2", "r1", 2, 100, null, "on_time", null)) },
                runCatching { insertItemRun(newItemRun("b")) },
                runCatching { insertMaster(master("m2", "LINE 1")) },
            ).map { (it.exceptionOrNull() as DuplicateKeyException).key }
            assertEquals(listOf("schedule_occurrence_slot_uq", "schedule_item_run_uq", "master_schedule_name_uq"), keys)
            insertItemRun(newItemRun("c", itemId = "i2"))
        }
        assertNotNull("the unit committed after the caught duplicates", schedules.read { itemRun("c") })
    }

    @Test
    fun aWriteInsideReadIsRefused() {
        val e = runCatching { schedules.read { insertItemRun(newItemRun("x")) } }.exceptionOrNull()
        assertTrue("$e", e is UnsupportedOperationException)
        assertNull(schedules.read { itemRun("x") })
    }
}
