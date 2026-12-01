package com.trajectorypro.solo.data

import android.database.sqlite.SQLiteConstraintException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.data.schedule.MasterScheduleEntity
import com.trajectorypro.solo.data.schedule.RoomScheduleStore
import com.trajectorypro.solo.data.schedule.ScheduleOccurrenceEntity
import com.trajectorypro.solo.scheduling.store.RuntimeScheduleRow
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Final review minor: only a UNIQUE violation of the named key becomes `DuplicateKeyException`; a primary
 * key clash or any other constraint failure is rethrown. Checked against the messages SQLite really gives.
 */
@RunWith(AndroidJUnit4::class)
class RoomScheduleUniqueKeyTest {
    private val db = SoloDatabase.open(InstrumentationRegistry.getInstrumentation().targetContext, name = null)
    private val dao = db.schedule()
    private val empty = JsonObject(emptyMap())

    @After
    fun close() = db.close()

    private fun messageOf(write: () -> Unit): String {
        try {
            write()
        } catch (e: SQLiteConstraintException) {
            return e.message ?: ""
        }
        fail("no constraint failure")
        error("unreachable")
    }

    private fun occ(id: String, at: Long) = ScheduleOccurrenceEntity(id, "r1", 1, at, null, "on_time", null)

    @Test
    fun theSlotKeyIsRecognisedAndAPrimaryKeyClashIsNot() {
        RoomScheduleStore(db).transaction {
            insertRuntime(RuntimeScheduleRow(
                id = "r1", masterScheduleId = null, runtimeNumber = 1, label = "RS-1", name = "N", recurrence = empty,
                timeZone = "UTC", masterRevision = 1, status = "active", nextFireAt = null, missedFrom = null, missedTo = null,
                catchupMode = null, catchupCursor = null, catchupTo = null, enabledAt = 1, pausedAt = null, endedAt = null, removedAt = null,
            ))
        }
        dao.insertOccurrence(occ("o1", 100))
        val slot = messageOf { dao.insertOccurrence(occ("o2", 100)) }
        assertTrue(slot, RoomScheduleStore.violatesUniqueKey("schedule_occurrence_slot_uq", slot))
        assertFalse(slot, RoomScheduleStore.violatesUniqueKey("schedule_item_run_uq", slot))
        assertFalse(slot, RoomScheduleStore.violatesUniqueKey("master_schedule_name_uq", slot))

        val pk = messageOf { dao.insertOccurrence(occ("o1", 200)) }
        assertFalse(pk, RoomScheduleStore.violatesUniqueKey("schedule_occurrence_slot_uq", pk))
    }

    @Test
    fun theMasterNameKeyIsRecognised() {
        dao.insertMaster(MasterScheduleEntity("m1", "Bake", null, empty, 1, 1, 1))
        val name = messageOf { dao.insertMaster(MasterScheduleEntity("m2", "BAKE", null, empty, 1, 1, 1)) }
        assertTrue(name, RoomScheduleStore.violatesUniqueKey("master_schedule_name_uq", name))
        val pk = messageOf { dao.insertMaster(MasterScheduleEntity("m1", "Other", null, empty, 1, 1, 1)) }
        assertFalse(pk, RoomScheduleStore.violatesUniqueKey("master_schedule_name_uq", pk))
    }

    @Test
    fun otherMessagesAreNotDuplicateKeys() {
        assertFalse(RoomScheduleStore.violatesUniqueKey("schedule_item_run_uq", "FOREIGN KEY constraint failed (code 787)"))
        assertFalse(RoomScheduleStore.violatesUniqueKey("schedule_item_run_uq", "NOT NULL constraint failed: schedule_item_run.status"))
        assertFalse(RoomScheduleStore.violatesUniqueKey("schedule_item_run_uq", null))
        assertTrue(RoomScheduleStore.violatesUniqueKey(
            "schedule_item_run_uq",
            "UNIQUE constraint failed: schedule_item_run.occurrence_id, schedule_item_run.item_id (code 2067 SQLITE_CONSTRAINT_UNIQUE)",
        ))
    }
}
