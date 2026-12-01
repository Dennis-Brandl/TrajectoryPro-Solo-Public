package com.trajectorypro.solo.data

import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** v3 to v4 is Room's generated auto-migration: engine and library rows survive; v4 adds the scheduling tables and their indexes. */
class ScheduleMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), SoloDatabase::class.java)

    @Test
    fun v3ToV4KeepsRowsAndAddsTheSchedulingTables() {
        val name = "migration-test-4.db"
        helper.createDatabase(name, 3).use { db ->
            db.execSQL(
                "INSERT INTO workflow_instance (id, runtime_label, master_oid, master_name, master_version, master_state, status, " +
                    "triggered_by, spec_json, property_store, engine_state, updated_at, created_at, runtime_number) " +
                    "VALUES ('i-1', 'WF-1', 'oid-1', 'Pizza', '1.0.0', 'Draft', 'Running', 'operator', '{}', '{}', '{}', 5, 4, 1)",
            )
            db.execSQL("INSERT INTO category (name) VALUES ('Pizza')")
        }
        val db = helper.runMigrationsAndValidate(name, 4, true)
        db.query("SELECT id, runtime_label, status FROM workflow_instance").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(listOf("i-1", "WF-1", "Running"), (0..2).map { c.getString(it) })
            assertEquals(1, c.count)
        }
        db.query("SELECT name FROM category").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("Pizza", c.getString(0))
        }

        val tables = db.query("SELECT name FROM sqlite_master WHERE type = 'table'").use { c ->
            generateSequence { if (c.moveToNext()) c.getString(0) else null }.toSet()
        }
        assertTrue(
            tables.toString(),
            tables.containsAll(setOf(
                "master_schedule", "master_schedule_item", "master_schedule_change", "runtime_schedule", "runtime_schedule_item",
                "schedule_occurrence", "schedule_item_run", "runtime_schedule_event", "schedule_history",
            )),
        )
        val indexes = db.query("SELECT name FROM sqlite_master WHERE type = 'index'").use { c ->
            generateSequence { if (c.moveToNext()) c.getString(0) else null }.toSet()
        }
        assertTrue(
            indexes.toString(),
            indexes.containsAll(setOf("master_schedule_name_uq", "schedule_occurrence_slot_uq", "schedule_item_run_uq")),
        )

        // The unique keys hold in the database itself; the master name folds ASCII case only (NOCASE).
        fun violates(sql: String) = runCatching { db.execSQL(sql) }.exceptionOrNull() is android.database.sqlite.SQLiteConstraintException
        fun master(id: String, name: String) =
            "INSERT INTO master_schedule (id, name, recurrence, revision, created_at, updated_at) VALUES ('$id', '$name', '{}', 1, 1, 1)"
        db.execSQL(master("m1", "Line 1"))
        assertTrue("name folds ASCII case", violates(master("m2", "LINE 1")))
        db.execSQL(master("m3", "Äpfel"))
        db.execSQL(master("m4", "äpfel")) // non-ASCII letters do not fold
        fun occurrence(id: String) = "INSERT INTO schedule_occurrence (id, runtime_id, number, scheduled_at, origin) VALUES ('$id', 'r1', 1, 100, 'on_time')"
        db.execSQL(occurrence("o1"))
        assertTrue("one occurrence per slot", violates(occurrence("o2")))
        fun itemRun(id: String) = "INSERT INTO schedule_item_run (id, occurrence_id, item_id, status, created_at) VALUES ('$id', 'o1', 'i1', 'started', 1)"
        db.execSQL(itemRun("a"))
        assertTrue("one item run per occurrence and item", violates(itemRun("b")))
    }
}
