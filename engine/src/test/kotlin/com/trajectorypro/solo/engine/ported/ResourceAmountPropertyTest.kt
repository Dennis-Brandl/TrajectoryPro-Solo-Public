package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.validation.Validator
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * Port of MissionEngine/test/resource-amount-property.test.ts ('Acquire Pool Amount' /
 * 'Release Pool Amount' with `amount_property`, D.4.2), all cases. The environment-tier cases seed
 * the registry with [importEnv] (the reference inserts the `wc_resource` row directly); registry
 * keys are `<envOid>:<name>`, so the reference's `name: 'Slots'` reads `env-slots:Slots` here.
 */
internal class ResourceAmountPropertyTest : EngineTestBase() {
    private fun orderCount(value: String) = """"value_property_specifications":[{"name":"Order","entries":[{"name":"Count","value":"$value"}]}]"""
    private val slots = """{"name":"Slots","resource_type":"countable use with pool limits","use_limit":5}"""

    // ── workflow tier ──

    @Test
    fun workflowTierAcquirePoolAmountTakesItsCountFromTheProperty() {
        val spec = wf(
            "wf-amt-acq",
            listOf(step("s1", "START"),
                step("ui", "USER_INTERACTION", """"resource_command_specifications":[{"oid":"cmd-acq","command_type":"Acquire Pool Amount","resource_name":"Slots","amount_property":"Order.Count"}]"""),
                step("e1", "END")),
            listOf(conn("s1", "ui"), conn("ui", "e1")),
            """${orderCount(" 3 ")},"resource_property_specifications":[$slots]""",
        )
        val id = run(spec)
        assertEquals("running", status(id))
        assertEquals(StepState.WAITING_USER, state(id, "ui"))
        assertEquals(3, pool(id, "wf-amt-acq:Slots").int("inUse"))
        assertEquals(JsonObject(emptyMap()), obj(id, "resolvedAmounts"))
        submit(id, "ui", idx = 0)
        assertEquals("completed", status(id))
    }

    @Test
    fun workflowTierALiteralAmountBehavesAsBefore() {
        val spec = wf(
            "wf-amt-literal",
            listOf(step("s1", "START"),
                step("ui", "USER_INTERACTION", """"resource_command_specifications":[{"command_type":"Acquire Pool Amount","resource_name":"Slots","amount":4}]"""),
                step("rel", "MATH", """"resource_command_specifications":[{"command_type":"Release Pool Amount","resource_name":"Slots","amount":1}]"""),
                step("e1", "END")),
            listOf(conn("s1", "ui"), conn("ui", "rel"), conn("rel", "e1")),
            """"resource_property_specifications":[$slots]""",
        )
        val id = run(spec)
        assertEquals(4, pool(id, "wf-amt-literal:Slots").int("inUse"))
        submit(id, "ui", idx = 0)
        assertEquals("completed", status(id))
        assertEquals(3, pool(id, "wf-amt-literal:Slots").int("inUse"))
    }

    @Test
    fun workflowTierTheCountIsKeptFromTheFirstAttemptWhileTheStepWaitsAndGrantedWithItAfterARelease() {
        val spec = wf(
            "wf-amt-frozen",
            listOf(step("s1", "START"), step("p1", "PARALLEL"),
                step("holder", "USER_INTERACTION", """"resource_command_specifications":[{"command_type":"Acquire Pool Amount","resource_name":"Slots","amount":4},{"command_type":"Release Pool Amount","resource_name":"Slots","amount":4}]"""),
                step("waiter", "SCRIPT", """"script_config":{"source":"output.w = 'done';"},"output_parameter_specifications":[{"id":"w","target":"Result.W"}],"resource_command_specifications":[{"oid":"cmd-wait","command_type":"Acquire Pool Amount","resource_name":"Slots","amount_property":"Order.Count"}]"""),
                step("wa", "WAIT ALL"), step("e1", "END")),
            listOf(conn("s1", "p1"), conn("p1", "holder"), conn("p1", "waiter"), conn("holder", "wa"), conn("waiter", "wa"), conn("wa", "e1")),
            """${orderCount("2")},"resource_property_specifications":[$slots]""",
        )
        val id = run(spec)
        assertEquals(StepState.READY, state(id, "waiter"))
        assertNotNull(obj(id, "blockedOnResources")["waiter"])
        assertEquals(j("""{"waiter":{"cmd-wait":2}}"""), obj(id, "resolvedAmounts"))
        val p = pool(id, "wf-amt-frozen:Slots")
        assertEquals(4, p.int("inUse")); assertEquals(listOf("waiter" to 2), p.queueAmounts())

        setProps(id, "Order.Count" to "9")
        pump()
        assertEquals(listOf("waiter" to 2), pool(id, "wf-amt-frozen:Slots").queueAmounts())

        submit(id, "holder", idx = 0)
        assertEquals("completed", status(id))
        assertEquals("done", props(id)["Result.W"]); assertEquals("9", props(id)["Order.Count"])
        val f = pool(id, "wf-amt-frozen:Slots")
        assertEquals(2, f.int("inUse")); assertEquals(emptyList<Pair<String, Int>>(), f.queueAmounts())
        assertEquals(JsonObject(emptyMap()), obj(id, "resolvedAmounts"))
    }

    @Test
    fun workflowTierACountAboveTheCapacityWaits() {
        val spec = wf(
            "wf-amt-over",
            listOf(step("s1", "START"),
                step("grab", "MATH", """"resource_command_specifications":[{"oid":"cmd-over","command_type":"Acquire Pool Amount","resource_name":"Slots","amount_property":"Order.Count"}]"""),
                step("e1", "END")),
            listOf(conn("s1", "grab"), conn("grab", "e1")),
            """${orderCount("7")},"resource_property_specifications":[$slots]""",
        )
        val id = run(spec)
        assertEquals("running", status(id))
        assertEquals(StepState.READY, state(id, "grab"))
        assertEquals(listOf("WAITING" to null), traceOf(id, "grab"))
        val p = pool(id, "wf-amt-over:Slots")
        assertEquals(0, p.int("inUse")); assertEquals(listOf("grab" to 7), p.queueAmounts())
        assertEquals(j("""{"grab":{"cmd-over":7}}"""), obj(id, "resolvedAmounts"))
    }

    private fun badCountSpec(oid: String, value: String?) = wf(
        oid,
        listOf(step("s1", "START"),
            step("pre", "MATH", """"resource_command_specifications":[{"command_type":"Acquire Pool Amount","resource_name":"Slots","amount":2}]"""),
            step("grab", "SCRIPT", """"script_config":{"source":"output.g = 'ran';"},"output_parameter_specifications":[{"id":"g","target":"Result.G"}],"try_specifications":[{"mode":"ERROR","catch_id":"C1"}],"resource_command_specifications":[{"command_type":"Acquire Pool Amount","resource_name":"Other","amount":1},{"command_type":"Acquire Pool Amount","resource_name":"Slots","amount_property":"Order.Count"},{"command_type":"Release Pool Amount","resource_name":"Slots","amount":1}]"""),
            step("e1", "END"),
            step("c1", "CATCH", """"catch_id":"C1","output_parameter_specifications":[{"id":"Message","target":"Caught.Message"},{"id":"Reason","target":"Caught.Reason"}]"""),
            step("r1", "RETURN", """"return_config":{"command":"COMPLETE"}""")),
        listOf(conn("s1", "pre"), conn("pre", "grab"), conn("grab", "e1"), conn("c1", "r1")),
        (if (value == null) """"value_property_specifications":[]""" else orderCount(value)) +
            ""","resource_property_specifications":[$slots,{"name":"Other","resource_type":"countable use with pool limits","use_limit":5}]""",
    )

    @ParameterizedTest(name = "{0}")
    @MethodSource("badCounts")
    fun anUnusableAcquireCountFailsTheStepATryCatchesItWithNothingHeldOrQueued(label: String, value: String?, raw: String) {
        val oid = "wf-amt-bad-${label.replace(' ', '-')}"
        val id = run(badCountSpec(oid, value))
        assertEquals("completed", status(id))
        val message = "Acquire of \"Slots\" could not use \"$raw\" from Order.Count as a count: it must be a whole number of at least 1"
        assertEquals(message, props(id)["Caught.Message"]); assertEquals("ERROR", props(id)["Caught.Reason"])
        assertNull(props(id)["Result.G"])
        val s = pool(id, "$oid:Slots"); assertEquals(2, s.int("inUse")); assertEquals(emptyList<Pair<String, Int>>(), s.queueAmounts())
        val o = pool(id, "$oid:Other"); assertEquals(0, o.int("inUse")); assertEquals(emptyList<Pair<String, Int>>(), o.queueAmounts())
        assertEquals(JsonObject(emptyMap()), obj(id, "blockedOnResources"))
        assertEquals(JsonObject(emptyMap()), obj(id, "resolvedAmounts"))
        assertEquals(JsonObject(emptyMap()), obj(id, "releasedOnCatch"))
        val caught = store.transaction { stepRuns(id) }.firstOrNull { it.stepOid == "grab" && it.result == "caught" }
        assertEquals(message, caught?.error)
    }

    @Test
    fun anUnusableAcquireCountWithNoTryErrorsTheWorkflow() {
        val spec = wf(
            "wf-amt-uncaught",
            listOf(step("s1", "START"),
                step("grab", "MATH", """"resource_command_specifications":[{"command_type":"Acquire Pool Amount","resource_name":"Slots","amount_property":"Order.Count"}]"""),
                step("e1", "END")),
            listOf(conn("s1", "grab"), conn("grab", "e1")),
            """${orderCount("two")},"resource_property_specifications":[$slots]""",
        )
        val id = run(spec)
        assertEquals("errored", status(id))
        val message = "Acquire of \"Slots\" could not use \"two\" from Order.Count as a count: it must be a whole number of at least 1"
        assertEquals(StepState.ERRORED, state(id, "grab")); assertEquals(message, row(id, "grab")!!.error)
        assertTrue(Triple("grab", "ERRORED", message) in traceErrors(id))
        val p = pool(id, "wf-amt-uncaught:Slots"); assertEquals(0, p.int("inUse")); assertEquals(emptyList<Pair<String, Int>>(), p.queueAmounts())
    }

    private fun releaseSpec(oid: String) = wf(
        oid,
        listOf(step("s1", "START"),
            step("ui", "USER_INTERACTION", """"resource_command_specifications":[{"command_type":"Acquire Pool Amount","resource_name":"Slots","amount":4}]"""),
            step("rel", "MATH", """"resource_command_specifications":[{"command_type":"Release Pool Amount","resource_name":"Slots","amount_property":"Order.Count"}]"""),
            step("e1", "END")),
        listOf(conn("s1", "ui"), conn("ui", "rel"), conn("rel", "e1")),
        """${orderCount("1")},"resource_property_specifications":[$slots]""",
    )

    private fun runRelease(value: String): Pair<String, Int> {
        val oid = "wf-amt-rel-${value.replace('.', '_')}"
        val id = run(releaseSpec(oid))
        setProps(id, "Order.Count" to value)
        submit(id, "ui", idx = 0)
        return id to pool(id, "$oid:Slots").int("inUse")
    }

    @Test fun workflowTierReleasePoolAmountReleasesTheCountReadWhenItRuns() {
        val (id, inUse) = runRelease("3"); assertEquals("completed", status(id)); assertEquals(1, inUse)
    }

    @Test fun workflowTierAReleaseCountAboveWhatIsHeldReleasesAsAskedFloorsAtZero() {
        val (id, inUse) = runRelease("9"); assertEquals("completed", status(id)); assertEquals(0, inUse)
    }

    @Test
    fun workflowTierAnUnusableReleaseCountReleasesNothingAndRecordsAnErroredTraceRow() {
        val (id, inUse) = runRelease("2.5")
        assertEquals("completed", status(id)); assertEquals(4, inUse)
        assertEquals(listOf("COMPLETED" to null), traceOf(id, "rel"))
        assertTrue(Triple(null, "ERRORED", "Step \"rel\": Release of \"Slots\" could not use \"2.5\" from Order.Count as a count: it must be a whole number of at least 1 — nothing was released") in traceErrors(id))
    }

    // ── shared environment tier ──

    private val envSlots = """{"local_id":"env-slots-lib","oid":"env-slots","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[],"resource_property_specifications":[{"name":"Slots","resource_type":"countable use with pool limits","use_limit":5}]}"""
    private val key = "env-slots:Slots"

    private fun envGrabSpec(oid: String, count: String, release: String? = null) = wf(
        oid,
        listOf(step("s1", "START"),
            step("grab", "MATH", """"resource_command_specifications":[{"oid":"cmd-env","command_type":"Acquire Pool Amount","resource_name":"Slots","resource_source_oid":"env-slots","amount_property":"Order.Count"}""" +
                (release?.let { """,{"command_type":"Release Pool Amount","resource_name":"Slots","resource_source_oid":"env-slots",$it}""" } ?: "") + "]"),
            step("ui", "USER_INTERACTION"), step("e1", "END")),
        listOf(conn("s1", "grab"), conn("grab", "ui"), conn("ui", "e1")),
        """"environment_specifications":[$envSlots],${orderCount(count)}""",
    )

    @Test
    fun environmentTierAcquirePoolAmountTakesItsCountFromThePropertyTheHolderRowCarriesIt() {
        importEnv(envSlots)
        val id = run(envGrabSpec("wf-env-amt", "3"))
        assertEquals(StepState.WAITING_USER, state(id, "ui"))
        val h = holdersOf(id)
        assertEquals(1, h.size); assertEquals(Triple(key, "grab", 3), Triple(h[0].key, h[0].stepOid, h[0].amount))
        assertEquals(3, resourceRow(key).inUse)
        assertEquals(listOf(hold(key, "grab", 3)), holds(id))
    }

    @Test
    fun environmentTierAQueuedCountIsKeptFromTheFirstAttemptAndGrantedWithItAfterAnotherRunReleases() {
        importEnv(envSlots)
        val hold4 = wf(
            "wf-env-hold4",
            listOf(step("s1", "START"),
                step("ui", "USER_INTERACTION", """"resource_command_specifications":[{"command_type":"Acquire Pool Amount","resource_name":"Slots","resource_source_oid":"env-slots","amount":4},{"command_type":"Release Pool Amount","resource_name":"Slots","resource_source_oid":"env-slots","amount":4}]"""),
                step("e1", "END")),
            listOf(conn("s1", "ui"), conn("ui", "e1")),
            """"environment_specifications":[$envSlots]""",
        )
        val a = run(hold4)
        val b = run(envGrabSpec("wf-env-amt-b", "2"))
        val w = waiterRows()
        assertEquals(1, w.size)
        assertEquals(listOf<Any?>(b, "grab", 2, false), listOf(w[0].instanceId, w[0].stepOid, w[0].amount, w[0].granted))
        assertEquals(j("""{"grab":{"cmd-env":2}}"""), obj(b, "resolvedAmounts"))

        setProps(b, "Order.Count" to "5")
        submit(a, "ui", idx = 0)
        assertEquals("completed", status(a))
        pump()

        assertEquals(StepState.WAITING_USER, state(b, "ui"))
        val h = holdersOf(b)
        assertEquals(1, h.size); assertEquals(Triple(key, "grab", 2), Triple(h[0].key, h[0].stepOid, h[0].amount))
        assertEquals(2, resourceRow(key).inUse)
        assertEquals(listOf(hold(key, "grab", 2)), holds(b))
        assertEquals(JsonObject(emptyMap()), obj(b, "resolvedAmounts"))
    }

    @Test
    fun environmentTierReleasePoolAmountFromAPropertyReleasesThatCountAndReconcilesTheHold() {
        importEnv(envSlots)
        val id = run(envGrabSpec("wf-env-amt-rel", "3", """"amount_property":"Order.Count""""))
        assertEquals(StepState.WAITING_USER, state(id, "ui"))
        assertEquals(emptyList<Any>(), holdersOf(id))
        assertEquals(0, resourceRow(key).inUse)
        assertEquals(emptyList<Any>(), holds(id))
    }

    @Test
    fun environmentTierAnUnusableReleaseCountReleasesNothingAndKeepsTheHold() {
        importEnv(envSlots)
        val id = run(envGrabSpec("wf-env-amt-badrel", "3", """"amount_property":"Release.Count""""))
        assertEquals(StepState.WAITING_USER, state(id, "ui"))
        val h = holdersOf(id)
        assertEquals(1, h.size); assertEquals(Triple(key, "grab", 3), Triple(h[0].key, h[0].stepOid, h[0].amount))
        assertEquals(3, resourceRow(key).inUse)
        assertTrue(Triple(null, "ERRORED", "Step \"grab\": Release of \"Slots\" could not use \"\" from Release.Count as a count: it must be a whole number of at least 1 — nothing was released") in traceErrors(id))
    }

    // ── load-time validator ──

    private fun specWith(cmd: String) = wf(
        "wf-val",
        listOf(step("s1", "START"), step("m", "MATH", """"resource_command_specifications":[{"resource_name":"Slots",$cmd}]"""), step("e1", "END")),
        listOf(conn("s1", "m"), conn("m", "e1")),
        """"resource_property_specifications":[$slots]""",
    )

    @ParameterizedTest
    @ValueSource(strings = ["Acquire Pool Amount", "Release Pool Amount"])
    fun validatorAcceptsAmountPropertyWithNoAmount(commandType: String) {
        assertTrue(Validator.validate(specWith(""""command_type":"$commandType","amount_property":"Order.Count"""")).valid)
    }

    @ParameterizedTest
    @ValueSource(strings = ["5", "\"\"", "\"   \"", "null"])
    fun validatorRejectsABadAmountProperty(amountProperty: String) {
        val r = Validator.validate(specWith(""""command_type":"Acquire Pool Amount","amount_property":$amountProperty"""))
        assertEquals(false, r.valid); assertEquals("INVALID_RESOURCE_COMMAND", r.errorCode)
    }

    @Test
    fun validatorLiteralAmountsKeepTheirChecks() {
        assertTrue(Validator.validate(specWith(""""command_type":"Acquire Pool Amount","amount":2""")).valid)
        assertEquals("INVALID_RESOURCE_COMMAND", Validator.validate(specWith(""""command_type":"Acquire Pool Amount","amount":0""")).errorCode)
        assertEquals("INVALID_RESOURCE_COMMAND", Validator.validate(specWith(""""command_type":"Release Pool Amount"""")).errorCode)
    }

    companion object {
        @JvmStatic
        fun badCounts(): List<Arguments> = listOf(
            Arguments.of("zero", "0", "0"),
            Arguments.of("a fraction", "2.5", "2.5"),
            Arguments.of("text", "abc", "abc"),
            Arguments.of("a negative number", "-1", "-1"),
            Arguments.of("blank", "  ", "  "),
            Arguments.of("a missing key", null, ""),
        )
    }

}
