package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.InMemoryResourceManager
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.spec.ResourceProperty
import com.trajectorypro.solo.engine.validation.Validator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Port of reference spec 2026-11-27 (SYNC Synchronize with N partners): the manager cases of
 * MissionEngine/test/resources.test.ts "Synchronize with N partners", sync-partners.test.ts (validator, one run's
 * parallel branches) and sync-partners-env.test.ts (separate workflows on an environment sync resource). The
 * environment cases seed the registry with [importEnv]; registry keys are `<envOid>:<name>`.
 */
internal class SyncPartnersTest : EngineTestBase() {

    // ── InMemoryResourceManager ──

    @Nested inner class Manager {
        private val m = InMemoryResourceManager().apply {
            registerResource("wf1:Chan", ResourceProperty(name = "Chan", resourceType = "sync"), "wf1")
        }

        private fun roundTrip(mgr: InMemoryResourceManager, strip: Boolean = false): InMemoryResourceManager {
            var json = Json.parseToJsonElement(mgr.toJson().toString()) as JsonObject
            if (strip) {
                val resources = (json["resources"] as JsonArray).map { pair ->
                    val p = pair as JsonArray
                    JsonArray(listOf(p[0], JsonObject((p[1] as JsonObject) - "partners")))
                }
                json = JsonObject(json + ("resources" to JsonArray(resources)))
            }
            return InMemoryResourceManager.fromJson(json)
        }

        @Test
        fun synchronizeWith3PartnersReleasesAllThreeOnlyOnTheThirdArrival() {
            assertFalse(m.synchronize("wf1:Chan", "s1", 3))
            assertFalse(m.synchronize("wf1:Chan", "s2", 3))
            assertTrue(m.synchronize("wf1:Chan", "s3", 3))
            assertEquals(listOf("s1", "s2", "s3"), m.flushGranted().map { it.stepOid }.sorted())
            assertNull(m.syncGroupPartners("wf1:Chan"))
        }

        @Test
        fun aFourthArrivalEvenATokenThatAlreadyWentThroughStartsANewGroupWithItsOwnN() {
            for (s in listOf("s1", "s2", "s3")) m.synchronize("wf1:Chan", s, 3)
            m.flushGranted()
            assertFalse(m.synchronize("wf1:Chan", "s1", 4))
            assertEquals(4, m.syncGroupPartners("wf1:Chan"))
        }

        @Test
        fun omittedPartnersStillPairsTwo() {
            assertFalse(m.synchronize("wf1:Chan", "s1"))
            assertEquals(2, m.syncGroupPartners("wf1:Chan"))
            assertTrue(m.synchronize("wf1:Chan", "s2"))
        }

        @Test
        fun aCancelledPartnerLeavesTheGroupTheOthersKeepWaiting() {
            m.synchronize("wf1:Chan", "s1", 3)
            m.synchronize("wf1:Chan", "s2", 3)
            m.cancelQueuedWaiters(setOf("s1"))
            assertFalse(m.synchronize("wf1:Chan", "s3", 3))
            assertTrue(m.synchronize("wf1:Chan", "s4", 3))
            assertEquals(listOf("s2", "s3", "s4"), m.flushGranted().map { it.stepOid }.sorted())
        }

        @Test
        fun afterAResetClearSyncTheNextArrivalSetsAFreshN() {
            m.synchronize("wf1:Chan", "s1", 3)
            m.resetResources(setOf("wf1:Chan"))
            assertNull(m.syncGroupPartners("wf1:Chan"))
            m.synchronize("wf1:Chan", "s2", 5)
            assertEquals(5, m.syncGroupPartners("wf1:Chan"))
        }

        @Test
        fun partnerCountsSurviveToJsonFromJson() {
            m.synchronize("wf1:Chan", "s1", 3)
            assertEquals(3, roundTrip(m).syncGroupPartners("wf1:Chan"))
        }

        @Test
        fun fromJsonOfAPrePartnersStatePairsAt2() {
            m.synchronize("wf1:Chan", "s1")
            assertTrue(roundTrip(m, strip = true).synchronize("wf1:Chan", "s2"))
        }
    }

    // ── one run: parallel branches on the workflow's own sync resource ──

    private val chan = """{"name":"Chan","resource_type":"sync"}"""
    private fun orderCount(value: String) = """"value_property_specifications":[{"name":"Order","entries":[{"name":"Count","value":"$value"}]}]"""
    private fun sync(oid: String, fields: String) =
        step(oid, "MATH", """"resource_command_specifications":[{"command_type":"Synchronize","resource_name":"Chan"${if (fields.isEmpty()) "" else ",$fields"}}]""")

    /** b1 and b2 reach the SYNC at once; b3 only after the user submits gate g3. */
    private fun threeBranches(oid: String, f1: String, f2: String, f3: String, props: String? = null) = wf(
        oid,
        listOf(step("s1", "START"), step("p1", "PARALLEL"), sync("b1", f1), sync("b2", f2), step("g3", "USER_INTERACTION"), sync("b3", f3),
            step("wa", "WAIT ALL"), step("e1", "END")),
        listOf(conn("s1", "p1"), conn("p1", "b1"), conn("p1", "b2"), conn("p1", "g3"), conn("g3", "b3"),
            conn("b1", "wa"), conn("b2", "wa"), conn("b3", "wa"), conn("wa", "e1")),
        (props?.let { "$it," } ?: "") + """"resource_property_specifications":[$chan]""",
    )

    private fun blockedOn(id: String) = obj(id, "blockedOnResources").keys.sorted()

    @Test
    fun threeBranchesWithPartners3NoneMovesOnUntilTheThirdArrives() {
        val id = run(threeBranches("wf-sp-3", """"partners":3""", """"partners":3""", """"partners":3"""))
        assertEquals("running", status(id))
        assertEquals(listOf("b1", "b2"), blockedOn(id))
        submit(id, "g3", idx = 0)
        assertEquals("completed", status(id))
    }

    @Test
    fun partnersPropertyReadsTheCountFromAProperty() {
        val p = """"partners_property":"Order.Count""""
        val id = run(threeBranches("wf-sp-prop", p, p, p, orderCount(" 3 ")))
        assertEquals(listOf("b1", "b2"), blockedOn(id))
        submit(id, "g3", idx = 0)
        assertEquals("completed", status(id))
    }

    @Test
    fun omittedPartnersStillPairsTwoBranches() {
        val spec = wf(
            "wf-sp-two",
            listOf(step("s1", "START"), step("p1", "PARALLEL"), sync("b1", ""), sync("b2", ""), step("wa", "WAIT ALL"), step("e1", "END")),
            listOf(conn("s1", "p1"), conn("p1", "b1"), conn("p1", "b2"), conn("b1", "wa"), conn("b2", "wa"), conn("wa", "e1")),
            """"resource_property_specifications":[$chan]""",
        )
        assertEquals("completed", status(run(spec)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["1", "2.0", ""])
    fun aBadPartnerCountFailsTheStepWithThePartnerCountMessage(value: String) {
        val spec = wf(
            "wf-sp-bad-${value.ifEmpty { "blank" }.replace('.', '_')}",
            listOf(step("s1", "START"), sync("m", """"partners_property":"Order.Count""""), step("e1", "END")),
            listOf(conn("s1", "m"), conn("m", "e1")),
            """${orderCount(value)},"resource_property_specifications":[$chan]""",
        )
        val id = run(spec)
        val message = "Synchronize on \"Chan\" could not use \"$value\" from Order.Count as a partner count: it must be a whole number of at least 2"
        assertEquals("errored", status(id))
        assertEquals(StepState.ERRORED, state(id, "m")); assertEquals(message, row(id, "m")!!.error)
    }

    @Test
    fun twoBranchesWithPartners3And2TheLaterOneFailsWithTheMismatchMessage() {
        val id = run(threeBranches("wf-sp-mismatch", """"partners":3""", """"partners":3""", """"partners":2"""))
        assertEquals(listOf("b1", "b2"), blockedOn(id))
        submit(id, "g3", idx = 0)
        val message = "Sync \"Chan\" is waiting for 3 partners; this step expects 2"
        assertEquals(StepState.ERRORED, state(id, "b3")); assertEquals(message, row(id, "b3")!!.error)
        assertTrue(traceErrors(id).any { it.third == message })
    }

    // ── separate workflows on an environment sync resource (the weigh-and-dispense pattern) ──

    private val env = """{"local_id":"env-plant-lib","oid":"env-plant","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[],"resource_property_specifications":[{"name":"Scale cycle","resource_type":"sync"}]}"""
    private val key = "env-plant:Scale cycle"
    private var n = 0

    /** One batch: START → SYNC on the environment's "Scale cycle" → END. */
    private fun start(partners: Int): String {
        n += 1
        return run(wf(
            "wf-batch-$n",
            listOf(step("s1", "START"),
                step("sync", "MATH", """"resource_command_specifications":[{"command_type":"Synchronize","resource_name":"Scale cycle","resource_source_oid":"env-plant","partners":$partners}]"""),
                step("e1", "END")),
            listOf(conn("s1", "sync"), conn("sync", "e1")),
            """"environment_specifications":[$env]""",
        ))
    }

    private fun waiters() = waiterRows().map { Triple(it.instanceId, it.kind, it.amount) }

    @Test
    fun theWaiterRowCarriesThePartnerCount() {
        importEnv(env)
        val a = start(3)
        assertEquals(listOf(Triple(a, "sync", 3)), waiters())
    }

    @Test
    fun threeWorkflowsTheFirstTwoWaitTheThirdReleasesAllThree() {
        importEnv(env)
        val a = start(3)
        val b = start(3)
        assertEquals(listOf("running", "running"), listOf(status(a), status(b)))
        val c = start(3)
        pump()
        assertEquals(listOf("completed", "completed", "completed"), listOf(status(a), status(b), status(c)))
        assertEquals(emptyList<Any>(), waiters())
    }

    @Test
    fun aFourthWorkflowArrivingAfterTheReleaseStartsANewGroup() {
        importEnv(env)
        repeat(3) { start(3) }
        pump()
        val d = start(4)
        assertEquals("running", status(d))
        assertEquals(listOf(Triple(d, "sync", 4)), waiters())
    }

    @Test
    fun mismatchFailsTheLateStepAndLeavesTheOthersWaiting() {
        importEnv(env)
        val a = start(3)
        val b = start(3)
        val c = start(2)
        assertEquals(StepState.ERRORED, state(c, "sync"))
        assertEquals("Sync \"Scale cycle\" is waiting for 3 partners; this step expects 2", row(c, "sync")!!.error)
        assertEquals("errored", status(c))
        assertEquals(listOf("running", "running"), listOf(status(a), status(b)))
        assertEquals(listOf(Triple(a, "sync", 3), Triple(b, "sync", 3)), waiters())
    }

    @Test
    fun anAbortedPartnerLeavesTheGroupClearSyncReleasesTheRestAsToday() {
        importEnv(env)
        val a = start(3)
        val b = start(3)
        engine.abort(a); pump()
        assertEquals("aborted", status(a))
        assertEquals(listOf(Triple(b, "sync", 3)), waiters())
        engine.clearSync(key); pump()
        assertEquals(emptyList<Any>(), waiters())
        assertNotEquals("running", status(b))
    }

    // ── load-time validator ──

    private fun specWith(cmd: String) = wf(
        "wf-val",
        listOf(step("s1", "START"), sync("m", cmd), step("e1", "END")),
        listOf(conn("s1", "m"), conn("m", "e1")),
        """"resource_property_specifications":[$chan]""",
    )

    @ParameterizedTest
    @ValueSource(strings = ["1", "2.5", "0", "\"3\"", "\"abc\"", "null"])
    fun partnersThatAreNotAWholeNumberOfAtLeast2AreRejected(partners: String) {
        val r = Validator.validate(specWith(""""partners":$partners"""))
        assertEquals(false, r.valid); assertEquals("INVALID_RESOURCE_COMMAND", r.errorCode)
        assertEquals("Synchronize partners must be a whole number of at least 2", r.errorMessage)
    }

    @Test
    fun partners3AndPartnersOmittedAreAccepted() {
        assertTrue(Validator.validate(specWith(""""partners":3""")).valid)
        assertTrue(Validator.validate(specWith("")).valid)
    }

    @Test
    fun partnersPropertyMustBeANonEmptyKey() {
        val r = Validator.validate(specWith(""""partners_property":" """"))
        assertEquals(false, r.valid); assertEquals("INVALID_RESOURCE_COMMAND", r.errorCode)
        assertEquals("Synchronize partners_property must be a non-empty property key", r.errorMessage)
        assertTrue(Validator.validate(specWith(""""partners_property":"Order.Count"""")).valid)
    }
}
