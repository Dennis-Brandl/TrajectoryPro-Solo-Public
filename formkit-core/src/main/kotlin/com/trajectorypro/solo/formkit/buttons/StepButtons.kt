package com.trajectorypro.solo.formkit.buttons

import com.trajectorypro.solo.formkit.model.ButtonJob
import com.trajectorypro.solo.formkit.model.FormDocument
import com.trajectorypro.solo.formkit.model.FormDocumentParser
import com.trajectorypro.solo.formkit.model.StepKind
import com.trajectorypro.solo.formkit.model.TypeToken
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

val JOB_DEFAULT_LABEL: Map<ButtonJob, String> =
    mapOf(ButtonJob.CONTINUE to "Continue", ButtonJob.YES to "Yes", ButtonJob.NO to "No")

/** The v1 convention. */
val JOB_OUTPUT_VALUE: Map<ButtonJob, String> =
    mapOf(ButtonJob.CONTINUE to "continue", ButtonJob.YES to "true", ButtonJob.NO to "false")

private val SIGN_WORD = Regex("""^\s*sign\b""", RegexOption.IGNORE_CASE)

/** "Sign & <label>", unless the label already starts with the word Sign; blank gives "Sign". */
fun signedLabel(label: String): String {
    if (label.isBlank()) return "Sign"
    return if (SIGN_WORD.containsMatchIn(label)) label else "Sign & $label"
}

/** Section K.2 rules 1-2. The fixed row passes `authorLabel = null`. */
fun jobButtonLabel(authorLabel: String?, hostLabel: String?, job: ButtonJob, signed: Boolean): String {
    val label = authorLabel?.takeIf { it.isNotBlank() }
        ?: hostLabel?.takeIf { it.isNotBlank() }
        ?: JOB_DEFAULT_LABEL.getValue(job)
    return if (signed && job != ButtonJob.NO) signedLabel(label) else label
}

/** Style of a step's fixed button row (spec JSON `button_bar`, camelCased). */
data class ButtonBarStyle(val size: TypeToken?, val color: String?, val yesColor: String?, val noColor: String?)

/** The fixed bar's style; null unless `format == "fixed"`. [buttonBar] is the `button_bar` value itself. */
fun barStyleOf(buttonBar: JsonElement?): ButtonBarStyle? {
    val bar = buttonBar as? JsonObject ?: return null
    fun s(key: String) = (bar[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (s("format") != "fixed") return null
    return ButtonBarStyle(TypeToken.fromKey(s("size")), s("color"), s("yes_color"), s("no_color"))
}

private fun emptyDoc() = JsonObject(linkedMapOf("version" to JsonPrimitive(2), "sections" to JsonArray(emptyList())))

/** Section K.3: the document a host draws for a step. */
fun prepareStepDocument(raw: JsonElement?, kind: StepKind, fixedRow: Boolean): FormDocument {
    val accepted = FormDocumentParser.accept(raw)
    val prepared = if (fixedRow) {
        StepButtons.stripButtonBlocks(accepted ?: emptyDoc())
    } else {
        StepButtons.withStepButtons(accepted, kind)
    }
    return FormDocumentParser.parse(prepared)
}

/**
 * Port of reference step-buttons.ts + convert-buttons.ts on kotlinx JSON. Map `plus` on a
 * LinkedHashMap-backed map keeps an existing key's position and appends a new one, exactly like
 * a JS object spread, so the output is byte-for-byte the reference's.
 */
object StepButtons {
    private val BPS = listOf("base", "tablet", "phone")

    fun withStepButtons(doc: JsonObject?, kind: StepKind): JsonObject {
        var n = 0
        val newId = { "pilot-step-button-${++n}" }
        val converted = convert(doc ?: emptyDoc(), kind, newId)
        val buttons = sectionsOf(converted).flatMap { rowsOf(it) }.flatMap { blocksOf(it) }.filter { isJobButton(it) }

        val hiddenOn = LinkedHashMap<ButtonJob, Set<String>>()
        for (job in required(kind)) {
            val bps = BPS.filter { bp -> buttons.none { b -> jobOf(b) == job.key && visibleAt(b, bp) } }
            if (bps.isNotEmpty()) hiddenOn[job] = bps.toSet()
        }
        if (hiddenOn.isEmpty()) return converted

        val jobs = hiddenOn.keys.toList()
        val span = 12 / jobs.size
        val rowId = newId()
        val blocks = jobs.map { job ->
            val on = hiddenOn.getValue(job)
            obj(
                "id" to JsonPrimitive(newId()),
                "type" to JsonPrimitive("button"),
                "layout" to obj(
                    "span" to obj("base" to JsonPrimitive(span)),
                    "align" to JsonPrimitive("center"),
                    "visible" to obj(
                        "base" to JsonPrimitive("base" in on),
                        "tablet" to JsonPrimitive("tablet" in on),
                        "phone" to JsonPrimitive("phone" in on),
                    ),
                ),
                "job" to JsonPrimitive(job.key),
                "label" to JsonPrimitive(""),
                "outputValue" to JsonPrimitive(JOB_OUTPUT_VALUE.getValue(job)),
                "emphasis" to JsonPrimitive("primary"),
            )
        }
        return appendFooterRow(converted, obj("id" to JsonPrimitive(rowId), "blocks" to JsonArray(blocks)), newId)
    }

    /** The form without any button block; emptied rows, and emptied footer sections, are dropped. */
    fun stripButtonBlocks(doc: JsonObject): JsonObject {
        val sections = sectionsOf(doc).mapNotNull { s ->
            val rows = rowsOf(s)
                .map { r -> r + ("blocks" to JsonArray(blocksOf(r).filter { !isButton(it) })) }
                .filter { blocksOf(it).isNotEmpty() }
            if (rows.isNotEmpty() || str(s, "role") != "footer") s + ("rows" to JsonArray(rows)) else null
        }
        return doc + ("sections" to JsonArray(sections))
    }

    // ---- convertButtons (only what withStepButtons uses) ----

    private fun convert(doc: JsonObject, kind: StepKind, newId: () -> String): JsonObject {
        var mapped = false
        val sections = sectionsOf(doc).map { section ->
            var sectionChanged = false
            val rows = rowsOf(section).map { row ->
                var rowChanged = false
                val blocks = blocksOf(row).map { block ->
                    if (!isButton(block) || isJobButton(block)) return@map block
                    val job = jobFor(block, kind) ?: return@map block
                    var next = block + ("job" to JsonPrimitive(job.key)) +
                        ("outputValue" to JsonPrimitive(JOB_OUTPUT_VALUE.getValue(job)))
                    if (str(block, "label") == JOB_DEFAULT_LABEL.getValue(job)) next = next + ("label" to JsonPrimitive(""))
                    rowChanged = true
                    next
                }
                if (!rowChanged) row else { sectionChanged = true; row + ("blocks" to JsonArray(blocks)) }
            }
            if (!sectionChanged) section else { mapped = true; section + ("rows" to JsonArray(rows)) }
        }
        var result = if (mapped) doc + ("sections" to JsonArray(sections)) else doc

        val present = sectionsOf(result).flatMap { rowsOf(it) }.flatMap { blocksOf(it) }
            .filter { isJobButton(it) }.map { jobOf(it) }.toSet()
        val missing = required(kind).filter { it.key !in present }
        if (missing.isNotEmpty()) {
            val span = 12 / missing.size
            // Reference id order: a footer section created here takes its id first, then row, then buttons.
            val footerAt = sectionsOf(result).indexOfFirst { str(it, "role") == "footer" }
            val footerId = if (footerAt < 0) newId() else null
            val rowId = newId()
            val blocks = missing.map { job ->
                obj(
                    "id" to JsonPrimitive(newId()),
                    "type" to JsonPrimitive("button"),
                    "layout" to obj("span" to obj("base" to JsonPrimitive(span)), "align" to JsonPrimitive("center")),
                    "job" to JsonPrimitive(job.key),
                    "label" to JsonPrimitive(""),
                    "outputValue" to JsonPrimitive(JOB_OUTPUT_VALUE.getValue(job)),
                    "emphasis" to JsonPrimitive("primary"),
                )
            }
            result = appendFooterRow(result, obj("id" to JsonPrimitive(rowId), "blocks" to JsonArray(blocks))) { footerId!! }
        }
        return result
    }

    /** Adds [row] at the end of the first footer section; a missing footer is created last (id from [footerId]). */
    private fun appendFooterRow(doc: JsonObject, row: JsonObject, footerId: () -> String): JsonObject {
        val sections = sectionsOf(doc)
        val at = sections.indexOfFirst { str(it, "role") == "footer" }
        return if (at >= 0) {
            val next = sections[at] + ("rows" to JsonArray(rowsOf(sections[at]) + row))
            doc + ("sections" to JsonArray(sections.mapIndexed { i, s -> if (i == at) next else s }))
        } else {
            val next = obj("id" to JsonPrimitive(footerId()), "role" to JsonPrimitive("footer"), "rows" to JsonArray(listOf(row)))
            doc + ("sections" to JsonArray(sections + next))
        }
    }

    // ---- helpers ----

    private fun required(kind: StepKind) =
        if (kind == StepKind.CONTINUE) listOf(ButtonJob.CONTINUE) else listOf(ButtonJob.YES, ButtonJob.NO)

    private fun jobFor(button: JsonObject, kind: StepKind): ButtonJob? {
        if (kind == StepKind.CONTINUE) return ButtonJob.CONTINUE
        return when (str(button, "outputValue")) {
            JOB_OUTPUT_VALUE.getValue(ButtonJob.YES) -> ButtonJob.YES
            JOB_OUTPUT_VALUE.getValue(ButtonJob.NO) -> ButtonJob.NO
            else -> null
        }
    }

    private fun obj(vararg pairs: Pair<String, JsonElement>) = JsonObject(linkedMapOf(*pairs))

    private fun str(o: JsonObject, key: String): String? =
        (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun isButton(o: JsonObject) = str(o, "type") == "button"

    /** JS truthiness of `job`: a non-empty string. */
    private fun jobOf(o: JsonObject): String? = str(o, "job")?.takeIf { it.isNotEmpty() }

    private fun isJobButton(o: JsonObject) = isButton(o) && jobOf(o) != null

    /** resolveAt(b.layout?.visible, bp, true), read as JS truthiness. */
    private fun visibleAt(b: JsonObject, bp: String): Boolean {
        val vis = (b["layout"] as? JsonObject)?.get("visible") as? JsonObject ?: return true
        fun v(k: String): JsonElement? = vis[k]?.takeIf { it !is JsonNull }
        val e = when (bp) {
            "base" -> v("base")
            "tablet" -> v("tablet") ?: v("base")
            else -> v("phone") ?: v("tablet") ?: v("base")
        }
        return (e as? JsonPrimitive)?.booleanOrNull ?: false
    }

    private fun sectionsOf(o: JsonObject): List<JsonObject> = (o["sections"] as? JsonArray).objs()
    private fun rowsOf(o: JsonObject): List<JsonObject> = (o["rows"] as? JsonArray).objs()
    private fun blocksOf(o: JsonObject): List<JsonObject> = (o["blocks"] as? JsonArray).objs()
    private fun JsonArray?.objs(): List<JsonObject> = this.orEmpty().filterIsInstance<JsonObject>()
}

/** JS-spread semantics: an existing key keeps its position, a new key is appended. */
private operator fun JsonObject.plus(entry: Pair<String, JsonElement>): JsonObject =
    JsonObject(LinkedHashMap(this).also { it[entry.first] = entry.second })
