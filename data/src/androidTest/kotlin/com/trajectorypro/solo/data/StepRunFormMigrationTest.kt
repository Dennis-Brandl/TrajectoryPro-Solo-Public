package com.trajectorypro.solo.data

import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** v4 to v5 is Room's generated auto-migration: step_run rows survive, with no entered form values. */
class StepRunFormMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), SoloDatabase::class.java)

    @Test
    fun v4ToV5KeepsStepRunsAndAddsFormValues() {
        val name = "migration-test-5.db"
        helper.createDatabase(name, 4).use { db ->
            db.execSQL(
                "INSERT INTO step_run (id, instance_id, runtime_label, step_instance_id, step_oid, step_name, step_type, run_number, " +
                    "started_at, finished_at, result, error, input_parameters, output_parameters, performed_by_login_name, " +
                    "performed_by_kind, node_path) " +
                    "VALUES ('r-1', 'i-1', 'RW-1', 's-1', 'A', 'Enter', 'USER_INTERACTION', 1, 1, 2, 'completed', NULL, NULL, NULL, NULL, 'user', '[]')",
            )
        }
        val db = helper.runMigrationsAndValidate(name, 5, true)
        db.query("SELECT id, step_name, form_values FROM step_run").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(listOf("r-1", "Enter"), (0..1).map { c.getString(it) })
            assertTrue(c.isNull(2))
        }
        db.execSQL("UPDATE step_run SET form_values = '{\"Any Text\":\"three\"}' WHERE id = 'r-1'")
    }
}
