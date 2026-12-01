package com.trajectorypro.solo.engine.testkit

import com.trajectorypro.solo.engine.core.SubmitOutcome
import com.trajectorypro.solo.engine.core.UserAction
import com.trajectorypro.solo.engine.spec.EnvironmentSpecification
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.engine.store.EngineStore
import com.trajectorypro.solo.engine.store.EnvWaiterRow
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * The [EngineStore.transaction] serializability contract, checked through the environment-tier
 * registry (read-modify-written by every unit of work of every instance). Two threads each drive
 * their own instances against ONE store and engine: every instance acquires one unit of a shared
 * countable pool and keeps it (holds outlive the run), and a second batch acquires and releases
 * the same pool through a screen. With serializable transactions the end state is independent of
 * the interleaving: in_use == holder units == the number of holding runs, and no waiter is left.
 * A store whose transactions overlap loses counter / holder writes and fails it. Every store
 * (in-memory, Room) must pass [assertSerializable].
 */
object EnvRegistrySerializabilityContract {
    private const val PER_THREAD = 25

    private val ENV = """{"local_id":"env-lib","oid":"env-c","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[],
        "resource_property_specifications":[{"name":"Pool","resource_type":"countable use with pool limits","use_limit":1000}]}"""

    private fun spec(oid: String, park: Boolean): JsonElement {
        fun cmd(type: String) = """{"command_type":"$type","resource_name":"Pool","resource_source_oid":"env-c","amount":1}"""
        val cmds = if (park) "${cmd("Acquire Pool Amount")},${cmd("Release Pool Amount")}" else cmd("Acquire Pool Amount")
        fun step(o: String, t: String, extra: String = "") =
            """{"local_id":"$o","oid":"$o","step_type":"$t","version":"1.0.0","last_modified_date":"2026-01-01"$extra}"""
        return Json.parseToJsonElement(
            """{"local_id":"wf","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01","environment_specifications":[$ENV],""" +
                """"steps":[${step("s", "START")},${step("x", if (park) "USER_INTERACTION" else "MATH", ""","resource_command_specifications":[$cmds]""")},${step("e", "END")}],""" +
                """"connections":[{"from_step_id":"s","to_step_id":"x"},{"from_step_id":"x","to_step_id":"e"}]}""",
        )
    }

    /** Run the contract against a fresh [store], with the engine built by [engines]. */
    fun assertSerializable(store: EngineStore, engines: EngineFactory) {
        val engine = engines.create(store, FakeClock(ExecutionHarness.START_MS))
        engine.importEnvironmentDefinition(SpecJson.json.decodeFromJsonElement(EnvironmentSpecification.serializer(), Json.parseToJsonElement(ENV)))
        val holdSpec = spec("wf-hold", park = false)
        val cycleSpec = spec("wf-cycle", park = true)
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        val holders = ConcurrentLinkedQueue<String>()
        try {
            val work = (0 until 2).map {
                pool.submit {
                    barrier.await()
                    repeat(PER_THREAD) {
                        holders.add(engine.createInstance(holdSpec, emptyMap()))
                        engine.pumpUntilQuiet()
                        val c = engine.createInstance(cycleSpec, emptyMap())
                        engine.pumpUntilQuiet()
                        var tries = 0
                        while (engine.submit(c, "x", UserAction("submit")) is SubmitOutcome.Rejected) { // busy: retry
                            check(++tries < 10_000) { "submit kept being rejected" }
                            Thread.yield()
                        }
                        engine.pumpUntilQuiet()
                    }
                }
            }
            work.forEach { it.get(120, TimeUnit.SECONDS) }
        } finally {
            pool.shutdown()
        }
        engine.pumpUntilQuiet()

        val reg = engine.resourceRegistry()
        val row = reg.resources.getValue("env-c:Pool")
        checkEquals(2 * PER_THREAD, holders.size, "holding runs")
        checkEquals(holders.size, row.inUse, "in_use counts every kept hold (no lost counter update)")
        checkEquals(holders.size, reg.holders.sumOf { it.amount }, "one holder unit per holding run (no lost holder row)")
        checkEquals(holders.toSet(), reg.holders.map { it.instanceId }.toSet(), "holder instance ids")
        checkEquals(emptyList<EnvWaiterRow>(), reg.waiters, "waiters")
        for (id in holders) checkEquals("completed", engine.instance(id)!!.status, "status of $id")
    }
}
