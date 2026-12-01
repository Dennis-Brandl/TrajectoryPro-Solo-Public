package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.PropertyStore
import com.trajectorypro.solo.engine.core.SharedDirtyEntry
import com.trajectorypro.solo.engine.core.SharedPropertyTier
import com.trajectorypro.solo.engine.core.SharedValueRow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/shared-properties.test.ts: the work-center-shared tier, all pure
 * in-memory (the reference file has no DB cases). The v1 app never populates a tier (no work
 * center) but the engine keeps the reference semantics so the behaviour is proven.
 */
class SharedPropertiesTest {
    private fun tier() = SharedPropertyTier.fromRows(
        listOf(
            SharedValueRow("Recipe", "Target", "80"),
            SharedValueRow("Recipe", "Tolerance", "2"),
            SharedValueRow("Recipe", "Description", "fill parameters"),
            SharedValueRow("Line", "Speed", "10"),
        ),
    )

    private fun store(vararg declared: Pair<String, List<Pair<String, String>>>): PropertyStore {
        val s = PropertyStore()
        s.attachShared(tier())
        s.bindDeclaredNames(wfWith(*declared))
        return s
    }

    private val recipe5 = arrayOf("Recipe" to listOf("Target" to "5"))
    private fun dirty(s: PropertyStore) = s.sharedTier()!!.takeDirty()
    private fun local(s: PropertyStore, k: String) = s.toJson()[k]?.jsonPrimitive?.content
    private val none = emptyList<SharedDirtyEntry>()

    @Test fun aSharedValueIsReadableWhenTheWorkflowDeclaresNothing() {
        val s = store()
        assertEquals("80", s.get("Recipe.Target"))
        assertEquals("80", s.resolveKey("Recipe.Target"))
    }

    @Test fun anUndeclaredUnsharedKeyStillResolvesToEmptyString() {
        assertEquals("", store().resolveKey("Nope.Nothing"))
    }

    @Test fun aLocalValueShadowsTheSharedOneForTheSameKey() {
        val s = store(*recipe5)
        s.initializeFromWorkflow(wfWith(*recipe5))
        assertEquals("5", s.get("Recipe.Target"))
        assertEquals("2", s.get("Recipe.Tolerance"))
    }

    @Test fun aGroupReadMergesBothTiersLocalWinningPerEntryDescriptionExcluded() {
        val s = store(*recipe5)
        s.initializeFromWorkflow(wfWith(*recipe5))
        val merged = groupOf(s.resolveKey("Recipe")!!)
        assertEquals(mapOf("Target" to "5", "Tolerance" to "2"), merged.toMap())
        assertFalse(merged.any { it.first == "Description" })
    }

    @Test fun aGroupReadOfAPurelySharedPropertyWorks() {
        assertEquals(listOf("Speed" to "10"), groupOf(store().resolveKey("Line")!!))
    }

    @Test fun writingAWorkflowDeclaredNameStaysLocalAndNeverDirtiesTheTier() {
        val s = store(*recipe5)
        s.initializeFromWorkflow(wfWith(*recipe5))
        s.set("Recipe.Target", "7")
        assertEquals("7", s.get("Recipe.Target"))
        assertEquals("7", local(s, "Recipe.Target"))
        assertEquals(none, dirty(s))
    }

    @Test fun i1FixALocalEntryForAKeyTheTierAlsoHoldsStaysLocalWhenWritten() {
        val s = store()
        s.initializeFromSetup(mapOf("Recipe.Target" to "5"))
        s.set("Recipe.Target", "9")
        assertEquals("9", s.get("Recipe.Target"))
        assertEquals("9", local(s, "Recipe.Target"))
        assertEquals(none, dirty(s))
    }

    @Test fun writingAnExactRegistryPairTheWorkflowDoesNotDeclareGoesShared() {
        val s = store()
        s.set("Recipe.Target", "95")
        assertEquals("95", s.get("Recipe.Target"))
        assertNull(local(s, "Recipe.Target"))
        assertEquals(listOf(SharedDirtyEntry("Recipe", "Target", "95")), dirty(s))
    }

    @Test fun writingAPropertyTheRegistryKnowsButAnEntryItDoesNotStaysLocal() {
        val s = store()
        s.set("Recipe.BrandNew", "x")
        assertEquals("x", local(s, "Recipe.BrandNew"))
        assertEquals(none, dirty(s))
    }

    @Test fun takeDirtyDrainsSoASecondFlushWritesNothing() {
        val s = store()
        s.set("Recipe.Target", "95")
        assertEquals(1, dirty(s).size)
        assertEquals(none, dirty(s))
    }

    @Test fun toJsonAndToFlatMapAreLocalOnly() {
        val s = store()
        assertEquals("80", s.get("Recipe.Target"))
        assertEquals(JsonObject(emptyMap()), s.toJson())
        assertEquals(emptyMap<String, String>(), s.toFlatMap())
    }

    @Test fun toHistoryJsonMergesSharedUnderLocal() {
        val s = store(*recipe5)
        s.initializeFromWorkflow(wfWith(*recipe5))
        val h = s.toHistoryJson()
        assertEquals("5", h["Recipe.Target"]!!.jsonPrimitive.content)
        assertEquals("10", h["Line.Speed"]!!.jsonPrimitive.content)
    }

    @Test fun withNoTierAttachedBehaviourIsExactlyAsBefore() {
        val s = PropertyStore()
        s.bindDeclaredNames(wfWith())
        s.set("Anything.Goes", "v")
        assertEquals("v", s.get("Anything.Goes"))
        assertEquals(jobj("Anything.Goes" to "v"), s.toJson())
        assertEquals("", s.resolveKey("Missing.Key"))
    }

    @Test fun twoStoresSharingOneTierObserveEachOthersWrites() {
        val shared = tier()
        val a = PropertyStore()
        a.attachShared(shared)
        a.bindDeclaredNames(wfWith())
        val b = PropertyStore()
        b.attachShared(shared)
        b.bindDeclaredNames(wfWith())
        a.set("Recipe.Target", "42")
        assertEquals("42", b.get("Recipe.Target"))
    }

    @Test fun setSyncTargetABareTargetThatIsNotAnExactRegistryPairStaysLocal() {
        val s = store()
        s.setSyncTarget("Incoming", "plain string value")
        assertEquals("plain string value", local(s, "Incoming"))
        assertEquals(none, dirty(s))
    }

    @Test fun setSyncTargetAnExplodedChildThatIsAnExactRegistryPairRoutesShared() {
        val s = store()
        val data = """[{"name":"Target","value":"99"}]"""
        s.setSyncTarget("Recipe", data)
        assertEquals(data, local(s, "Recipe"))
        assertEquals("99", s.get("Recipe.Target"))
        assertNull(local(s, "Recipe.Target"))
        assertEquals(listOf(SharedDirtyEntry("Recipe", "Target", "99")), dirty(s))
    }

    @Test fun captureFormOutputsAnExactRegistryPairTargetRoutesShared() {
        val s = store()
        s.captureFormOutputs(listOf(el("f1", "Recipe.Target")), mapOf("f1" to JsonPrimitive("77")), null)
        assertEquals("77", s.get("Recipe.Target"))
        assertNull(local(s, "Recipe.Target"))
        assertEquals(listOf(SharedDirtyEntry("Recipe", "Target", "77")), dirty(s))
    }

    @Test fun captureFormOutputsAWorkflowDeclaredNameStaysLocal() {
        val s = store("Recipe" to emptyList())
        s.captureFormOutputs(listOf(el("f1", "Recipe.Target")), mapOf("f1" to JsonPrimitive("55")), null)
        assertEquals("55", s.get("Recipe.Target"))
        assertEquals("55", local(s, "Recipe.Target"))
        assertEquals(none, dirty(s))
    }
}
