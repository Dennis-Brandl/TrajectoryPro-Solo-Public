package com.trajectorypro.solo.engine.ported

import com.trajectorypro.solo.engine.core.PropertyStore
import com.trajectorypro.solo.engine.spec.FormElement
import com.trajectorypro.solo.engine.spec.MasterWorkflowSpecification
import com.trajectorypro.solo.engine.spec.OutputParameter
import com.trajectorypro.solo.engine.spec.ParameterDefaultSource
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Port of MissionEngine/test/properties.test.ts. Same scenarios and assertions; `applyInputOverlay`
 * (Action-Property binding overlay, spec 2026-09-04 D3) is not ported: it exists only for the
 * action-server bound-input path, which is v2.
 */
class PropertiesTest {
    @Test fun initializeFromWorkflowSeedsDottedKeysFromValuePropertySpecifications() {
        val s = PropertyStore()
        s.initializeFromWorkflow(wfWith("DataToSend" to listOf("X" to "1", "Y" to "2")))
        assertEquals("1", s.get("DataToSend.X"))
        assertEquals("2", s.get("DataToSend.Y"))
    }

    @Test fun initializeFromWorkflowIsNoOpWhenValuePropertySpecificationsAbsent() {
        val s = PropertyStore()
        s.initializeFromWorkflow(MasterWorkflowSpecification())
        assertEquals(emptyMap<String, String>(), s.toFlatMap())
    }

    @Test fun initializeFromSetupSeedsBareKeysFromAFlatRecord() {
        val s = PropertyStore()
        s.initializeFromSetup(mapOf("Foo" to "bar", "Group.X" to "1"))
        assertEquals("bar", s.get("Foo"))
        assertEquals("1", s.get("Group.X"))
    }

    @Test fun startingParametersCallerValueTakesPrecedenceOverSpecDefault() {
        val s = PropertyStore()
        s.initializeStartingParameters(listOf(input("p1", "defaultVal")), mapOf("p1" to "callerVal"))
        assertEquals("callerVal", s.get("p1"))
        assertEquals(mapOf<String, String?>("p1" to "callerVal"), s.getInputParameters())
    }

    @Test fun startingParametersNoCallerValueFallsBackToLiteralDefault() {
        val s = PropertyStore()
        s.initializeStartingParameters(listOf(input("p1", "literalDefault")), null)
        assertEquals("literalDefault", s.get("p1"))
    }

    @Test fun startingParametersPropertyTypeResolvesDefaultThroughTheStore() {
        val s = PropertyStore()
        s.initializeFromSetup(mapOf("SourceProp" to "resolvedFromProperty"))
        s.initializeStartingParameters(listOf(input("p1", "SourceProp", "property")), null)
        assertEquals("resolvedFromProperty", s.get("p1"))
    }

    @Test fun startingParametersIsNoOpWhenSpecsIsNull() {
        val s = PropertyStore()
        s.initializeStartingParameters(null, mapOf("p1" to "x"))
        assertNull(s.get("p1"))
    }

    @Test fun resolveInputParametersResolvesLiteralAndPropertyModeDefaults() {
        val s = PropertyStore()
        s.initializeFromSetup(mapOf("SourceProp" to "fromProp"))
        s.resolveInputParameters(listOf(input("lit", "literal"), input("prop", "SourceProp", "property")))
        assertEquals(mapOf<String, String?>("lit" to "literal", "prop" to "fromProp"), s.getInputParameters())
    }

    @Test fun getInputParametersFallsBackToStartingParameters() {
        val s = PropertyStore()
        s.initializeStartingParameters(listOf(input("sp", "startingVal")), null)
        s.resolveInputParameters(listOf(input("ip", "inputVal")))
        assertEquals(mapOf<String, String?>("ip" to "inputVal", "sp" to "startingVal"), s.getInputParameters())
    }

    @Test fun resolveInputParametersClearsPriorInputsBeforeRepopulating() {
        val s = PropertyStore()
        s.resolveInputParameters(listOf(input("a", "1")))
        s.resolveInputParameters(listOf(input("b", "2")))
        assertEquals(mapOf<String, String?>("b" to "2"), s.getInputParameters())
    }

    @Test fun resolveInputParametersNullClearsAPreviousStepsInputs() {
        val s = PropertyStore()
        s.resolveInputParameters(listOf(input("level", "150", "literal")))
        s.resolveInputParameters(null)
        assertEquals(emptyMap<String, String?>(), s.getInputParameters())
    }

    @Test fun resolveKeyReturnsExactValueWhenPresent() {
        val s = PropertyStore()
        s.set("Foo", "bar")
        assertEquals("bar", s.resolveKey("Foo"))
    }

    @Test fun resolveKeyFallsBackToGroupPrefixSerialization() {
        val s = PropertyStore()
        s.set("DataToSend.X", "1")
        s.set("DataToSend.Y", "2")
        val g = groupOf(s.resolveKey("DataToSend")!!)
        assertEquals(setOf("X" to "1", "Y" to "2"), g.toSet())
        assertEquals(2, g.size)
    }

    @Test fun resolveKeyGroupFallbackExcludesDescriptionCaseInsensitive() {
        val s = PropertyStore()
        s.set("Group.X", "1")
        s.set("Group.Description", "human readable note")
        s.set("Group2.Y", "2")
        s.set("Group2.description", "lowercase variant")
        assertEquals(listOf("X" to "1"), groupOf(s.resolveKey("Group")!!))
        assertEquals(listOf("Y" to "2"), groupOf(s.resolveKey("Group2")!!))
    }

    @Test fun resolveKeyReturnsEmptyStringWhenNothingMatches() {
        assertEquals("", PropertyStore().resolveKey("Missing"))
    }

    @Test fun setSyncTargetExplodesAJsonNameValueArrayIntoDottedChildren() {
        val s = PropertyStore()
        val data = """[{"name":"A","value":"10"},{"name":"B","value":"20"}]"""
        s.setSyncTarget("Incoming", data)
        assertEquals(data, s.get("Incoming"))
        assertEquals("10", s.get("Incoming.A"))
        assertEquals("20", s.get("Incoming.B"))
    }

    @Test fun setSyncTargetWithNonJsonArrayOnlySetsTheBareTarget() {
        val s = PropertyStore()
        s.setSyncTarget("Incoming", "plain string value")
        assertEquals("plain string value", s.get("Incoming"))
        assertNull(s.get("Incoming.A"))
    }

    @Test fun resolveDefaultHandlesStaticPropertyParameterAndInputModes() {
        val s = PropertyStore()
        s.set("Prop1", "propVal")
        s.resolveInputParameters(listOf(input("In1", "inputVal")))
        assertEquals("staticVal", s.resolveDefault(ParameterDefaultSource("static", "staticVal")))
        assertEquals("propVal", s.resolveDefault(ParameterDefaultSource("property", "Prop1")))
        assertEquals("propVal", s.resolveDefault(ParameterDefaultSource("parameter", "Prop1")))
        assertEquals("inputVal", s.resolveDefault(ParameterDefaultSource("input", "In1")))
        assertEquals("", s.resolveDefault(null))
    }

    @Test fun resolveDefaultValuePureFunctionMirrorsResolveDefaultAgainstFlatMaps() {
        val p = mapOf("Prop1" to "propVal")
        val i = mapOf("In1" to "inputVal")
        assertEquals("staticVal", PropertyStore.resolveDefaultValue(ParameterDefaultSource("static", "staticVal"), p, i))
        assertEquals("propVal", PropertyStore.resolveDefaultValue(ParameterDefaultSource("property", "Prop1"), p, i))
        assertEquals("inputVal", PropertyStore.resolveDefaultValue(ParameterDefaultSource("input", "In1"), p, i))
        assertEquals("", PropertyStore.resolveDefaultValue(ParameterDefaultSource("input", "Missing"), p, i))
        assertEquals("", PropertyStore.resolveDefaultValue(null, p, i))
    }

    @Test fun captureFormOutputsPrefersOutputSpecTargetOverRawOutputParameter() {
        val s = PropertyStore()
        s.captureFormOutputs(
            listOf(el("f1", "Bound")),
            mapOf("f1" to JsonPrimitive("value1")),
            listOf(OutputParameter(id = "Bound", target = "Resolved.Target")),
        )
        assertEquals("value1", s.get("Resolved.Target"))
        assertNull(s.get("Bound"))
    }

    @Test fun captureFormOutputsFallsBackToElOutputParameterWhenNoSpecTarget() {
        val s = PropertyStore()
        s.captureFormOutputs(listOf(el("f1", "Direct.Key")), mapOf("f1" to JsonPrimitive("value1")), null)
        assertEquals("value1", s.get("Direct.Key"))
    }

    @Test fun captureFormOutputsSkipsElementsWithoutOutputParameterOrFieldNameAndMissingValues() {
        val s = PropertyStore()
        s.captureFormOutputs(listOf(FormElement(type = "header"), el("missing", "Should.NotSet")), emptyMap(), null)
        assertNull(s.get("Should.NotSet"))
    }

    @Test fun captureFormOutputsJsonStringifiesArrayValues() {
        val s = PropertyStore()
        s.captureFormOutputs(
            listOf(el("f1", "Checked", "checkbox")),
            mapOf("f1" to JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b")))),
            null,
        )
        assertEquals("""["a","b"]""", s.get("Checked"))
    }

    @Test fun toJsonFromJsonRoundTripsTheBarePropertyStore() {
        val s = PropertyStore()
        s.set("Foo", "bar")
        s.set("Group.X", "1")
        val json = s.toJson()
        assertEquals(jobj("Foo" to "bar", "Group.X" to "1"), json)
        val r = PropertyStore(json)
        assertEquals("bar", r.get("Foo"))
        assertEquals("1", r.get("Group.X"))
        assertEquals(json, r.toJson())
        assertEquals(mapOf("Foo" to "bar", "Group.X" to "1"), r.toFlatMap())
    }

    @Test fun fromJsonDoesNotCarryOverStartingOrInputParameters() {
        assertEquals(emptyMap<String, String?>(), PropertyStore(jobj("Foo" to "bar")).getInputParameters())
    }
}
