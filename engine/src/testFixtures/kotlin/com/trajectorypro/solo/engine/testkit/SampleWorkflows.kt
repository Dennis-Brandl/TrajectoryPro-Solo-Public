package com.trajectorypro.solo.engine.testkit

import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.engine.validation.Capability
import com.trajectorypro.solo.engine.validation.CapabilityCheck
import com.trajectorypro.solo.engine.validation.Validator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** A pinned validation warning: exact code and step, and a prefix of the message. */
data class ExpectedWarning(val code: String, val stepOid: String, val messagePrefix: String)

/** One vendored sample `.WFmaster` with its pinned validation warnings and v1 capability verdict. */
data class SampleCase(
    val file: String,
    val workflow: JsonElement,
    val expectedWarnings: List<ExpectedWarning>,
    val expectedCapability: Capability,
)

/**
 * Review Focus 1 (final review item 3): every vendored sample `.WFmaster` validates, with its
 * warnings pinned, and its v1 capability verdict pinned. A new sample must be added to [PINNED].
 * The samples are read through `samples/index.txt` from the classpath (works from an APK).
 */
object SampleWorkflows {
    private fun action(vararg names: String) = Capability.NeedsV2(names.map { "Step '$it' uses an environment action" })

    /** file -> (warnings, in order; capability verdict). */
    private val PINNED: Map<String, Pair<List<ExpectedWarning>, Capability>> = mapOf(
        "Pizza_-_Counter_Order_Screen(1.0.0).WFmaster" to (emptyList<ExpectedWarning>() to action("Create and Start Runtime Workflow")),
        "Pizza_-_Make_and_Cook(1.0.0).WFmaster" to (emptyList<ExpectedWarning>() to action("Make Crust", "Add Toppings", "Cook Pizza", "Box and Label", "Discard Pizza")),
        "Spaghetti_Bolognese_Dinner(1.0.0).WFmaster" to (emptyList<ExpectedWarning>() to Capability.Supported),
        "Test_Loops-Scripts-Resources(1.0.1).WFmaster" to (emptyList<ExpectedWarning>() to Capability.Supported),
        "Test_Of_User_Input_Elements(1.0.0).WFmaster" to (emptyList<ExpectedWarning>() to Capability.Supported),
        "Test_Sync_1(1.0.1).WFmaster" to (emptyList<ExpectedWarning>() to Capability.Supported),
        "Test_Sync_2(1.0.0).WFmaster" to (emptyList<ExpectedWarning>() to Capability.Supported),
        // Its e-signature blocks bind no output parameter: Solo raises no UNBOUND_FORM_INPUT (author's decision).
        "Test_of_E-Signatures(1.0.0).WFmaster" to (emptyList<ExpectedWarning>() to Capability.Supported),
        "Test_of_ISA88_Recipe(1.0.0).WFmaster" to (emptyList<ExpectedWarning>() to action("PreheatOven", "MeasureIngredient", "MixIngredients", "BakeItem", "PlateAndServe")),
        "Test_of_Kitchen_Actions(1.0.0).WFmaster" to (emptyList<ExpectedWarning>() to action("PreheatOven", "MeasureIngredient", "MixIngredients", "PlateAndServe", "BakeItem")),
        "Test_of_Select_Branches(1.0.0).WFmaster" to (emptyList<ExpectedWarning>() to Capability.Supported),
        "Test_of_TRY_CATCH(1.0.1).WFmaster" to (emptyList<ExpectedWarning>() to action("Action To Test TRY-CATCH", "Action To Test TRY-CATCH")),
    )

    /** The sample files this kit pins expectations for. */
    val pinnedFiles: Set<String> get() = PINNED.keys

    /** The sample files listed in `samples/index.txt`, sorted. */
    fun files(): List<String> = Resources.lines("samples/index.txt").sorted()

    /** Every indexed sample with its expectations; throws if a sample has none pinned. */
    fun all(): List<SampleCase> = files().map { file ->
        val (warnings, capability) = PINNED[file] ?: throw AssertionError("sample $file has no pinned expectations")
        SampleCase(file, Json.parseToJsonElement(Resources.text("samples/$file")), warnings, capability)
    }

    /** The sample validates, with exactly its pinned warnings in order. */
    fun checkValidation(c: SampleCase) {
        val r = Validator.validate(c.workflow)
        check(r.valid) { "${c.file}: ${r.errorCode} ${r.errorMessage}" }
        checkEquals(c.expectedWarnings.size, r.warnings.size, "${c.file} warning count (${r.warnings})")
        for ((w, e) in r.warnings.zip(c.expectedWarnings)) {
            checkEquals(e.code, w.code, "${c.file} warning code")
            checkEquals(e.stepOid, w.stepOid, "${c.file} warning step")
            check(w.message.startsWith(e.messagePrefix)) { "${c.file}: ${w.message}" }
        }
    }

    /** The sample has its pinned v1 capability verdict. */
    fun checkCapability(c: SampleCase) {
        checkEquals(c.expectedCapability, CapabilityCheck.check(SpecJson.parseElement(c.workflow)), "${c.file} capability")
    }
}
