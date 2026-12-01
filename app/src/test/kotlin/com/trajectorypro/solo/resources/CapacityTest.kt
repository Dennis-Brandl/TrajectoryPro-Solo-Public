package com.trajectorypro.solo.resources

import com.trajectorypro.solo.engine.core.CapacityKind
import com.trajectorypro.solo.engine.store.EnvDefinition
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.EnvResourceRow
import com.trajectorypro.solo.run.RegistryVerb
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** Commander's CapacityDialog tests (reference e43f7b4d), on the dialog's rules. */
class CapacityTest {
    private fun def(vararg res: String) = EnvDefinition("env", resources = res.map { Json.parseToJsonElement(it).jsonObject })
    private val scales = EnvResourceRow("env:Scales", "env", "Scales", "countable use with pool limits", 2, inUse = 3)
    private val oven = EnvResourceRow("env:Oven", "env", "Oven", "binary shared use with pool limits", 4)
    private val docks = EnvResourceRow("env:Docks", "env", "Docks", "named pool", poolNames = listOf("D1", "D2"), availableNames = listOf("D1"))
    private val reg = EnvResourceRegistry(
        definitions = mapOf("env" to def("""{"name":"Scales","use_limit":3}""", """{"name":"Docks","names":["Dock A"]}""")),
        resources = listOf(scales, oven, docks).associateBy { it.key },
    )

    @Test
    fun theButtonSaysWhatItChangesAndTypesWithoutCapacityHaveNone() {
        assertEquals("Change count…", capacityView(reg, scales)!!.buttonLabel)
        assertEquals("Change shares…", capacityView(reg, oven)!!.buttonLabel)
        assertEquals("Change names…", capacityView(reg, docks)!!.buttonLabel)
        assertNull(capacityView(reg, scales.copy(resourceType = "binary exclusive use")))
        assertNull(capacityView(reg, scales.copy(resourceType = "sync")))
    }

    @Test
    fun designersValueComesFromTheImportedDefinition() {
        assertEquals(3, capacityView(reg, scales)!!.designerLimit)
        assertEquals(listOf("Dock A"), capacityView(reg, docks)!!.designerNames)
        assertNull(capacityView(reg, oven)!!.designerLimit, "no definition for Oven")
        assertEquals(listOf("D2"), capacityView(reg, docks)!!.heldNames)
        assertEquals(CapacityKind.NAMES, capacityView(reg, docks)!!.kind)
    }

    @Test
    fun aCountSavesTheNumberAndLoweringBelowWhatIsInUseSaysWhatHappens() {
        val cap = capacityView(reg, scales)!!
        assertEquals("2", capacityStartText(cap))
        assertEquals(CapacityCheck(RegistryVerb.SetCapacity("env:Scales", 5, null), null, null), checkCapacity("env:Scales", cap, "5"))
        val low = checkCapacity("env:Scales", cap, "1")
        assertEquals(RegistryVerb.SetCapacity("env:Scales", 1, null), low.verb)
        assertEquals("3 are in use; they finish, and nothing new starts until there is room.", low.note)
        for (t in listOf("0", "", "x", "99999999999")) {
            val c = checkCapacity("env:Scales", cap, t)
            assertNull(c.verb, t)
            assertEquals("Enter a whole number of at least 1.", c.problem)
        }
    }

    @Test
    fun namesAreOnePerLineTrimmedBlankLinesDroppedAndARemovedHeldNameIsCalledOut() {
        val cap = capacityView(reg, docks)!!
        assertEquals("D1\nD2", capacityStartText(cap))
        val c = checkCapacity("env:Docks", cap, " North \n\nD1\n")
        assertEquals(RegistryVerb.SetCapacity("env:Docks", null, listOf("North", "D1")), c.verb)
        assertEquals("D2 is in use; it finishes, then is not handed out again.", c.note)
        assertEquals("Enter at least one name.", checkCapacity("env:Docks", cap, " \n ").problem)
        assertEquals("\"A\" is listed twice.", checkCapacity("env:Docks", cap, "A\n A").problem)
        assertEquals("\"xxxxxxxxxxxxxxxxxxxx…\" is longer than 200 characters.", checkCapacity("env:Docks", cap, "x".repeat(201)).problem)
        assertEquals("At most 500 names.", checkCapacity("env:Docks", cap, (0..500).joinToString("\n") { "D$it" }).problem)
    }
}
