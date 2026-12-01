package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.testkit.FakeClock
import com.trajectorypro.solo.engine.ported.T0
import com.trajectorypro.solo.engine.store.EngineStore
import com.trajectorypro.solo.engine.store.InMemoryEngineStore
import com.trajectorypro.solo.engine.store.InstanceRow
import com.trajectorypro.solo.engine.store.StepRow
import com.trajectorypro.solo.engine.store.StoreTx
import com.trajectorypro.solo.script.graal.GraalScriptRunner
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Final review, item 7: ANY throw out of the start transaction (not only StartRecoveryFailedError)
 * goes through recoverFailedStart, so a poisoned queued run rotates / settles errored at the cap
 * instead of staying queued-oldest and stopping every later pump on itself.
 */
internal class StartFailureTest {
    private val poisoned = HashSet<String>()

    /** Throws a plain IllegalStateException on the acquire write (queued -> running) of a poisoned instance. */
    private val store = object : EngineStore {
        val inner = InMemoryEngineStore()
        override fun <T> transaction(block: StoreTx.() -> T): T = inner.transaction {
            val outer = this
            object : StoreTx by outer {
                override fun updateInstance(row: InstanceRow) {
                    if (row.id in poisoned && row.status == InstanceStatus.RUNNING) throw IllegalStateException("disk on fire")
                    outer.updateInstance(row)
                }
            }.block()
        }
    }
    private val clock = FakeClock(T0)
    private val engine = MissionEngine(store, clock, GraalScriptRunner(), zone = ZoneOffset.UTC)

    private fun spec(oid: String) = Json.parseToJsonElement(
        """{"local_id":"wf","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01","steps":[""" +
            """{"local_id":"s","oid":"s","step_type":"START","version":"1.0.0","last_modified_date":"2026-01-01"},""" +
            """{"local_id":"ui","oid":"ui","step_type":"USER_INTERACTION","version":"1.0.0","last_modified_date":"2026-01-01"},""" +
            """{"local_id":"e","oid":"e","step_type":"END","version":"1.0.0","last_modified_date":"2026-01-01"}],""" +
            """"connections":[{"from_step_id":"s","to_step_id":"ui"},{"from_step_id":"ui","to_step_id":"e"}]}""",
    )

    @Test
    fun aGenericStartThrowDoesNotBlockAnotherQueuedRunAndSettlesErroredAtTheCap() {
        val bad = engine.createInstance(spec("wf-bad"), emptyMap())
        poisoned.add(bad)
        clock.advance(1000)
        val good = engine.createInstance(spec("wf-good"), emptyMap())

        engine.pumpUntilQuiet()

        assertEquals("running", engine.instance(good)!!.status, "the healthy run started in the same pump")
        assertEquals(listOf("ui"), engine.waitingSteps(good).map { it.stepOid })
        val b = engine.instance(bad)!!
        assertEquals("errored", b.status, "settled errored after ${MissionEngine.MAX_START_ATTEMPTS} attempts")
    }
    /**
     * Final whole-branch review, IMPORTANT 1: a STORE failure inside the start cascade (here a duplicate runtime
     * label, raised from the step write) is caught by Instance.kt's recovery, but the transaction is poisoned: the
     * recovery writes are refused, the start rolls back and throws, and the bounded start retry (outside the
     * transaction) settles the run errored at the cap. Nothing loops; the healthy run is unaffected.
     */
    @Test
    fun aStoreFailureCaughtInsideTheStartCascadeRollsBackAndSettlesErroredAtTheCap() {
        val storeFailing = HashSet<String>()
        var startTransactions = 0
        val failing = object : EngineStore {
            val inner = InMemoryEngineStore()
            override fun <T> transaction(block: StoreTx.() -> T): T = inner.transaction {
                val outer = this
                object : StoreTx by outer {
                    override fun upsertStep(row: StepRow) {
                        if (row.instanceId in storeFailing) {
                            startTransactions++
                            val me = outer.instance(row.instanceId)!!
                            outer.insertInstance(me.copy(id = "dup-${row.id}-$startTransactions")) // duplicate label: store failure
                        }
                        outer.upsertStep(row)
                    }
                }.block()
            }
        }
        val eng = MissionEngine(failing, clock, GraalScriptRunner(), zone = ZoneOffset.UTC)
        val bad = eng.createInstance(spec("wf-bad"), emptyMap())
        storeFailing.add(bad)
        clock.advance(1000)
        val good = eng.createInstance(spec("wf-good"), emptyMap())

        eng.pumpUntilQuiet()

        assertEquals("running", eng.instance(good)!!.status, "the healthy run started")
        val b = eng.instance(bad)!!
        assertEquals("errored", b.status, "settled errored after ${MissionEngine.MAX_START_ATTEMPTS} attempts")
        assertEquals(MissionEngine.MAX_START_ATTEMPTS, startTransactions, "one store failure per start attempt, no more")
        assertEquals(emptyList<String>(), failing.inner.read { steps(bad) }.map { it.stepOid }, "no step row of a poisoned start committed")
        val errors = failing.inner.read { trace(bad) }.mapNotNull { it.error }
        assert(errors.any { it.contains("store transaction rolled back after a store failure") && it.contains("duplicate runtime label") }) {
            "the settle trace names the store failure: $errors"
        }
        val all = InstanceStatus.TERMINAL + InstanceStatus.RUNNING_LIKE + InstanceStatus.QUEUED
        assertEquals(setOf(bad, good), failing.inner.read { instancesByStatus(all) }.map { it.id }.toSet(), "no duplicate row committed")
    }
}
