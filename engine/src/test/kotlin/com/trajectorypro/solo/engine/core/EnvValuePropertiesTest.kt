package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.ported.EngineTestBase
import com.trajectorypro.solo.engine.ported.childSpec
import com.trajectorypro.solo.engine.ported.children
import com.trajectorypro.solo.engine.ported.edge
import com.trajectorypro.solo.engine.ported.stepL
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.EnvValueRow
import com.trajectorypro.solo.engine.store.VALUE_BY_DEVICE
import com.trajectorypro.solo.engine.store.VALUE_BY_WORKFLOW
import com.trajectorypro.solo.engine.store.workflowEnvKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Environment value properties are live on the device (design 2026-12-20): kept in the registry at load, read and
 * written by the runs whose workflow includes the environment, and changed by the user with one verb.
 */
internal class EnvValuePropertiesTest : EngineTestBase() {
    private fun env(oid: String, values: String, name: String = "Line", actions: String = "[]") =
        """{"local_id":"$name","oid":"$oid","version":"1.0.0","last_modified_date":"2026-01-01","included_actions":[],""" +
            """"value_property_specifications":$values,"action_property_specifications":$actions}"""

    private fun prop(name: String, vararg entries: Pair<String, String>) =
        """{"name":"$name","entries":[${entries.joinToString(",") { """{"name":"${it.first}","value":"${it.second}"}""" }}]}"""

    private val speed = "[${prop("Speed", "Value" to "120", "Units" to "bpm", "Description" to "Line speed")}]"
    private val envLine = env("env-line", speed)

    private fun values(oid: String = "env-line"): Map<String, String> =
        registry().values.filter { it.envOid == oid }.associate { "${it.propertyName}.${it.entryName}" to it.value }

    private fun valueRow(key: String, oid: String = "env-line"): EnvValueRow =
        registry().values.first { it.envOid == oid && "${it.propertyName}.${it.entryName}" == key }

    /** START -> sc (SCRIPT: reads `Speed.Value` into `Seen.Value`, optionally writes [write] to `Speed.Value`) -> END. */
    private fun reader(oid: String, envs: String = envLine, write: String? = null, extra: String = ""): JsonElement {
        val source = "output.seen = v;" + (write?.let { " output.next = '$it';" } ?: "")
        val outputs = """{"id":"seen","target":"Seen.Value"}""" + (if (write != null) """,{"id":"next","target":"Speed.Value"}""" else "")
        return wf(
            oid,
            listOf(
                step("s1", "START"),
                step(
                    "sc", "SCRIPT",
                    """"script_config":{"source":"$source"},"input_parameter_specifications":[{"id":"v","default_value":"Speed.Value","value_type":"property"}],""" +
                        """"output_parameter_specifications":[$outputs]""",
                ),
                step("e1", "END"),
            ),
            listOf(conn("s1", "sc"), conn("sc", "e1")),
            """"environment_specifications":[$envs]""" + (if (extra.isEmpty()) "" else ",$extra"),
        )
    }

    // ── loading ──

    @Test
    fun loadingAnEnvironmentSeedsItsValueEntries() {
        val result = importEnv(env("env-line", speed, actions = "[${prop("Oven", "Temperature" to "0")}]"))

        assertEquals(emptyList<String>(), result.warnings)
        assertEquals(mapOf("Speed.Value" to "120", "Speed.Units" to "bpm", "Speed.Description" to "Line speed"), values())
        assertNull(valueRow("Speed.Value").changedAt)
        val def = registry().definitions.getValue("env-line")
        assertTrue(def.propertiesLoaded)
        assertEquals(listOf("Speed"), def.valueProperties.map { (it["name"] as JsonPrimitive).content })
        assertEquals(listOf("Oven"), def.actionProperties.map { (it["name"] as JsonPrimitive).content })
    }

    @Test
    fun loadingAgainKeepsAChangedValueAndAddsNewEntries() {
        importEnv(envLine)
        editRegistry { copy(values = values.map { if (it.entryName == "Value") it.copy(value = "90", changedAt = 5, changedBy = VALUE_BY_DEVICE) else it }) }

        importEnv(env("env-line", "[${prop("Speed", "Value" to "200", "Max" to "300")},${prop("Mode", "Name" to "Auto")}]"))

        assertEquals(
            mapOf("Speed.Value" to "90", "Speed.Units" to "bpm", "Speed.Description" to "Line speed", "Speed.Max" to "300", "Mode.Name" to "Auto"),
            values(),
        )
        assertEquals(VALUE_BY_DEVICE, valueRow("Speed.Value").changedBy)
    }

    @Test
    fun aPropertyWithNoEntriesIsSkippedAndAnOverlongNameWarns() {
        val long = "x".repeat(256)
        val result = importEnv(
            env(
                "env-line",
                """[{"name":"Empty"},${prop(long, "Value" to "1")},${prop("Ok", long to "1", "Value" to "2")}]""",
            ),
        )

        assertEquals(mapOf("Ok.Value" to "2"), values())
        assertEquals(
            listOf(
                "Value property was not loaded: name exceeds 255 characters.",
                "Value property \"Ok\" entry was not loaded: name exceeds 255 characters.",
            ),
            result.warnings,
        )
    }

    @Test
    fun aRegistryStoredWithoutValuesStillDecodes() {
        val old = """{"definitions":{"e":{"envOid":"e","localId":"E","version":"1","importedAt":1,"resources":[]}},"resources":{},"waiters":[],"holders":[],"nextWaiterId":1,"nextHolderId":1,"log":[]}"""

        val reg = Json { ignoreUnknownKeys = true }.decodeFromString(EnvResourceRegistry.serializer(), old)

        assertEquals(emptyList<EnvValueRow>(), reg.values)
        assertEquals(emptyMap<String, List<String>>(), reg.workflowEnvs)
        assertFalse(reg.definitions.getValue("e").propertiesLoaded)
    }

    @Test
    fun theEnvironmentsOfAWorkflowAreRecorded() {
        engine.recordWorkflowEnvironments("wf-a", "1.0.0", "Approved", listOf("env-1", "env-2", "env-1"))

        assertEquals(mapOf(workflowEnvKey("wf-a", "1.0.0", "Approved") to listOf("env-1", "env-2")), registry().workflowEnvs)
    }

    // ── what a run sees ──

    @Test
    fun aRunReadsAValueOfAnEnvironmentItsWorkflowIncludes() {
        importEnv(envLine)

        val id = run(reader("wf-read"))

        assertEquals("completed", status(id))
        assertEquals("120", props(id)["Seen.Value"])
    }

    @Test
    fun aRunDoesNotSeeAValueOfAnEnvironmentItDoesNotInclude() {
        importEnv(envLine)
        val other = env("env-other", "[${prop("Mode", "Name" to "Auto")}]", "Other")
        importEnv(other)

        val id = run(reader("wf-other", envs = other))

        assertEquals("", props(id)["Seen.Value"])
    }

    @Test
    fun aWriteGoesToTheSharedValueAndTheNextRunSeesIt() {
        importEnv(envLine)

        val a = run(reader("wf-write", write = "95"))
        assertEquals("95", values()["Speed.Value"])
        assertEquals(VALUE_BY_WORKFLOW, valueRow("Speed.Value").changedBy)
        assertEquals(clock.nowMs, valueRow("Speed.Value").changedAt)
        assertFalse("Speed.Value" in props(a), "a shared value is never copied into the run's own properties")

        val b = run(reader("wf-read"))
        assertEquals("95", props(b)["Seen.Value"])
    }

    @Test
    fun aWriteOfTheSameValueLeavesTheRowUnstamped() {
        importEnv(envLine)

        run(reader("wf-same", write = "120"))

        assertEquals("120", values()["Speed.Value"])
        assertNull(valueRow("Speed.Value").changedAt)
        assertNull(valueRow("Speed.Value").changedBy)
    }

    @Test
    fun aPropertyTheWorkflowDeclaresItselfStaysLocal() {
        importEnv(envLine)

        val id = run(reader("wf-local", write = "7", extra = """"value_property_specifications":[${prop("Speed", "Value" to "5")}]"""))

        assertEquals("5", props(id)["Seen.Value"])
        assertEquals("7", props(id)["Speed.Value"])
        assertEquals("120", values()["Speed.Value"])
    }

    @Test
    fun theFirstListedEnvironmentOwnsAPropertyNameSharedByTwo() {
        val second = env("env-two", "[${prop("Speed", "Value" to "999", "Extra" to "x")}]", "Two")
        importEnv(envLine)
        importEnv(second)

        val id = run(reader("wf-two", envs = "$envLine,$second", write = "50"))

        assertEquals("120", props(id)["Seen.Value"])
        assertEquals("50", values("env-line")["Speed.Value"])
        assertEquals("999", values("env-two")["Speed.Value"], "the second environment's property is not this run's")
    }

    @Test
    fun anEnvironmentFromAPackageFileIsInScopeThroughTheRecordedList() {
        importEnv(envLine)
        val bare = wf(
            "wf-pkg",
            listOf(
                step("s1", "START"),
                step(
                    "sc", "SCRIPT",
                    """"script_config":{"source":"output.seen = v;"},"input_parameter_specifications":[{"id":"v","default_value":"Speed.Value","value_type":"property"}],""" +
                        """"output_parameter_specifications":[{"id":"seen","target":"Seen.Value"}]""",
                ),
                step("e1", "END"),
            ),
            listOf(conn("s1", "sc"), conn("sc", "e1")),
        )
        assertEquals("", props(run(bare))["Seen.Value"], "not in scope before the load recorded it")

        engine.recordWorkflowEnvironments("wf-pkg", "1.0.0", "Approved", listOf("env-line"))

        assertEquals("120", props(run(bare))["Seen.Value"])
    }

    @Test
    fun aChildWorkflowSharesTheRootsValues() {
        importEnv(envLine)
        val child = childSpec(
            "Kid", "kid",
            listOf(
                stepL("cs", "cs", "START"),
                stepL(
                    "csc", "csc", "SCRIPT",
                    """"script_config":{"source":"output.next = String(Number(v) + 1);"},"input_parameter_specifications":[{"id":"v","default_value":"Speed.Value","value_type":"property"}],""" +
                        """"output_parameter_specifications":[{"id":"next","target":"Speed.Value"}]""",
                ),
                stepL("ce", "ce", "END"),
            ),
            listOf(edge("cs", "csc"), edge("csc", "ce")),
        )
        val spec = wf(
            "wf-parent",
            listOf(step("s1", "START"), stepL("Kid", "proxy", "WORKFLOW PROXY"), step("e1", "END")),
            listOf(conn("s1", "proxy"), conn("proxy", "e1")),
            """"environment_specifications":[$envLine],${children(child)}""",
        )

        val id = run(spec)

        assertEquals("completed", status(id))
        assertEquals("121", values()["Speed.Value"])
    }

    @Test
    fun aFinishedRunsHistoryHoldsTheSharedValuesItSaw() {
        importEnv(envLine)

        val id = run(reader("wf-hist", write = "95"))

        val h = store.transaction { history(id) }!!
        assertEquals(JsonPrimitive("95"), (h.properties as JsonObject)["Speed.Value"])
        assertEquals(JsonPrimitive("bpm"), (h.properties as JsonObject)["Speed.Units"])
    }

    @Test
    fun aWorkflowWriteOverTheSizeLimitIsDropped() {
        importEnv(envLine)
        val big = wf(
            "wf-big",
            listOf(
                step("s1", "START"),
                step("sc", "SCRIPT", """"script_config":{"source":"output.next = 'x'.repeat(65537);"},"output_parameter_specifications":[{"id":"next","target":"Speed.Value"}]"""),
                step("e1", "END"),
            ),
            listOf(conn("s1", "sc"), conn("sc", "e1")),
            """"environment_specifications":[$envLine]""",
        )

        val id = run(big)

        assertEquals("completed", status(id))
        assertEquals("120", values()["Speed.Value"], "a value this large never reaches the device's registry")
        assertNull(valueRow("Speed.Value").changedAt)
    }

    @Test
    fun anOverlongLoadedValueIsSkippedWithAWarning() {
        val result = importEnv(env("env-line", "[${prop("Speed", "Value" to "x".repeat(65537), "Units" to "bpm")}]"))

        assertEquals(mapOf("Speed.Units" to "bpm"), values())
        assertEquals(listOf("Value property \"Speed\" entry \"Value\" was not loaded: value exceeds 65536 characters."), result.warnings)
    }

    // ── editing on the device ──

    private val envGo = env("env-go", "[${prop("Go", "Value" to "no", "Description" to "Start signal")}]", "Signals")

    /** START -> g (GATE, re-checked hourly: opens when `Go.Value` is `yes`) -> END. */
    private fun gated(oid: String, envs: String) = wf(
        oid,
        listOf(
            step("s1", "START"),
            step(
                "g", "GATE",
                """"gate_config":{"cycle_seconds":3600,"source":"return go === 'yes';"},""" +
                    """"input_parameter_specifications":[{"id":"go","default_value":"Go.Value","value_type":"property"}]""",
            ),
            step("e1", "END"),
        ),
        listOf(conn("s1", "g"), conn("g", "e1")),
        """"environment_specifications":[$envs]""",
    )

    @Test
    fun editingAValueStampsTheDeviceAndLogsIt() {
        importEnv(envLine)
        advance(60)

        val result = engine.setEnvironmentValue("env-line", "Speed", "Value", "80", actor = "me")

        val r = valueRow("Speed.Value")
        assertEquals("80", r.value)
        assertEquals(VALUE_BY_DEVICE, r.changedBy)
        assertEquals(clock.nowMs, r.changedAt)
        val log = registry().log.last()
        assertEquals(listOf("set-value", "env-line:Speed.Value", "me", "Line Speed.Value"), listOf(log.verb, log.key, log.actor, log.summary))
        assertEquals("Line Speed.Value", result.summary)
    }

    @Test
    fun editingAMissingValueIsRefusedAndWritesNothing() {
        importEnv(envLine)
        val before = registry()

        val e = assertThrows<ResourceVerbException> { engine.setEnvironmentValue("env-line", "Speed", "Nope", "1") }

        assertEquals("VALUE_NOT_FOUND", e.code)
        assertEquals(before, registry())
    }

    @Test
    fun theDescriptionEntryCannotBeEdited() {
        importEnv(envLine)

        val e = assertThrows<ResourceVerbException> { engine.setEnvironmentValue("env-line", "Speed", "Description", "x") }

        assertEquals("VALUE_NOT_FOUND", e.code)
        assertEquals("Line speed", values()["Speed.Description"])
    }

    @Test
    fun aValueOverTheLimitIsRefused() {
        importEnv(envLine)

        val e = assertThrows<ResourceVerbException> { engine.setEnvironmentValue("env-line", "Speed", "Value", "x".repeat(4001)) }

        assertEquals("VALIDATION", e.code)
        assertEquals("120", values()["Speed.Value"])
        engine.setEnvironmentValue("env-line", "Speed", "Value", "x".repeat(4000))
    }

    @Test
    fun editingAValueWakesAWaitingGateOfARunThatIncludesTheEnvironment() {
        importEnv(envGo)
        val id = run(gated("wf-gate", envGo))
        assertEquals(StepState.WAITING_GATE, state(id, "g"))
        advance(10)
        var woke = 0
        engine.onWake = { woke++ }

        val result = engine.setEnvironmentValue("env-go", "Go", "Value", "yes")

        assertEquals(clock.nowMs, store.transaction { steps(id) }.first { it.stepOid == "g" }.wakeAt)
        assertEquals(listOf(id), result.affectedInstanceIds)
        assertEquals(1, woke)
        pump()
        assertEquals("completed", status(id))
    }

    @Test
    fun editingDoesNotWakeARunOfAnotherEnvironment() {
        importEnv(envGo)
        importEnv(envLine)
        val id = run(gated("wf-gate", envGo))
        val before = store.transaction { steps(id) }.first { it.stepOid == "g" }.wakeAt
        advance(10)

        val result = engine.setEnvironmentValue("env-line", "Speed", "Value", "1")

        assertEquals(before, store.transaction { steps(id) }.first { it.stepOid == "g" }.wakeAt)
        assertEquals(emptyList<String>(), result.affectedInstanceIds)
    }
}
