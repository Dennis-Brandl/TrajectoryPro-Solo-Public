package com.trajectorypro.solo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.library.importing.DeleteOutcome
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.MasterRecord
import com.trajectorypro.solo.schedule.LibraryScheduleCatalog
import com.trajectorypro.solo.schedule.RuntimeScheduleGateway
import com.trajectorypro.solo.scheduling.definition.ScheduleDefinition
import com.trajectorypro.solo.scheduling.definition.ScheduleItemInput
import com.trajectorypro.solo.scheduling.definition.WorkflowRef
import com.trajectorypro.solo.scheduling.ports.ScheduleActor
import com.trajectorypro.solo.scheduling.recurrence.IntervalUnit
import com.trajectorypro.solo.scheduling.recurrence.RangeEnd
import com.trajectorypro.solo.scheduling.recurrence.Recurrence
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** Review focus 3: a library version a live Runtime Schedule uses cannot be deleted (Plan 6 Task 11). */
@RunWith(AndroidJUnit4::class)
class LibraryDeleteGuardTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val rig = LibraryRig(ctx)

    @After
    fun cleanup() = rig.close()

    private val spec =
        """{"local_id":"Guarded","oid":"wf-guard","version":"1.0.0","state":"Effective","last_modified_date":"2026-01-01","schemaVersion":"5.0",""" +
            """"steps":[{"local_id":"s","oid":"s","step_type":"START","version":"1.0.0","last_modified_date":"2026-01-01"},""" +
            """{"local_id":"e","oid":"e","step_type":"END","version":"1.0.0","last_modified_date":"2026-01-01"}],""" +
            """"connections":[{"from_step_id":"s","to_step_id":"e"}]}"""

    @Test
    fun aVersionUsedByALiveScheduleCannotBeDeleted() = runBlocking {
        val id = rig.store.transaction {
            insert(MasterRecord(
                id = 0, key = EntryKey("wf-guard", "1.0.0", "Effective"), name = "Guarded", libraryName = null, description = null,
                specJson = spec, contentHash = "hash-guard", needsV2Reasons = emptyList(), warnings = emptyList(),
                importedAt = System.currentTimeMillis(), sourceName = null,
            ))
        }
        val schedules = RuntimeScheduleGateway(rig.runtime, LibraryScheduleCatalog(rig.store)) { ScheduleActor.User("Tester") }
        val def = ScheduleDefinition(
            "Hourly guard", null,
            Recurrence.Interval(1, IntervalUnit.HOURS, LocalDateTime.now().plusHours(1).withSecond(0).withNano(0), RangeEnd.NoEnd),
            listOf(ScheduleItemInput(WorkflowRef("wf-guard", "Guarded", null), null, emptyMap(), emptyList())),
        )
        val rs = schedules.enable(schedules.saveMaster(null, def, null).id)

        assertEquals(
            DeleteOutcome.Refused("Schedule ${rs.label} uses this version. Cancel it before deleting this version."),
            rig.repo.delete(id),
        )
        assertNotNull(rig.store.read { byId(id) })

        schedules.cancel(rs.id, "Retiring the workflow")
        assertEquals(DeleteOutcome.Deleted, rig.repo.delete(id))
        assertNull(rig.store.read { byId(id) })
    }
}
