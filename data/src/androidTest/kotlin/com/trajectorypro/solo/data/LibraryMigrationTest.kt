package com.trajectorypro.solo.data

import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** v1 to v2 and v2 to v3 are Room's generated auto-migrations: rows survive; v2 adds the four library tables, v3 the History indexes. */
class LibraryMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), SoloDatabase::class.java)

    @Test
    fun v1ToV2KeepsInstancesAndAddsTheLibraryTables() {
        val name = "migration-test.db"
        helper.createDatabase(name, 1).use { db ->
            db.execSQL(
                "INSERT INTO workflow_instance (id, runtime_label, master_oid, master_name, master_version, master_state, status, " +
                    "triggered_by, spec_json, property_store, engine_state, updated_at, created_at, runtime_number) " +
                    "VALUES ('i-1', 'WF-1', 'oid-1', 'Pizza', '1.0.0', 'Draft', 'Running', 'operator', '{}', '{}', '{}', 5, 4, 1)",
            )
        }
        val db = helper.runMigrationsAndValidate(name, 2, true)
        db.query("SELECT id, runtime_label, master_name, status FROM workflow_instance").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(listOf("i-1", "WF-1", "Pizza", "Running"), (0..3).map { c.getString(it) })
            assertEquals(1, c.count)
        }
        val tables = db.query("SELECT name FROM sqlite_master WHERE type = 'table'").use { c ->
            generateSequence { if (c.moveToNext()) c.getString(0) else null }.toSet()
        }
        assertTrue(tables.toString(), tables.containsAll(setOf("master_workflow", "master_image", "category", "lineage_category")))
        // The category name index is case-insensitive in the database itself (the backstop behind checkCategoryName).
        db.execSQL("INSERT INTO category (name) VALUES ('Pizza')")
        val clash = runCatching { db.execSQL("INSERT INTO category (name) VALUES ('pIZZA')") }.exceptionOrNull()
        assertTrue("expected a unique violation, got $clash", clash is android.database.sqlite.SQLiteConstraintException)
    }

    @Test
    fun v2ToV3KeepsHistoryAndAddsTheHistoryIndexes() {
        val name = "migration-test-3.db"
        helper.createDatabase(name, 2).use { db ->
            db.execSQL(
                "INSERT INTO runtime_history (instance_id, final_state, history_id, runtime_number, runtime_label, master_name, master_oid, " +
                    "master_version, master_state, finished_at, trace, created_at) " +
                    "VALUES ('i-1', 'completed', 'h-1', 1, 'RW-1', 'Pizza', 'oid-1', '1.0.0', 'Draft', 9, '[]', 4)",
            )
        }
        val db = helper.runMigrationsAndValidate(name, 3, true)
        db.query("SELECT history_id, final_state FROM runtime_history").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(listOf("h-1", "completed"), (0..1).map { c.getString(it) })
        }
        val indexes = db.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'runtime_history'").use { c ->
            generateSequence { if (c.moveToNext()) c.getString(0) else null }.toSet()
        }
        assertTrue(
            indexes.toString(),
            indexes.containsAll(setOf(
                "index_runtime_history_finished_at", "index_runtime_history_final_state_finished_at", "index_runtime_history_history_id",
            )),
        )
    }
}
