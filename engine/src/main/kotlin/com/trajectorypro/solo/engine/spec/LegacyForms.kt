// Port of MissionFormKit packages/form-schema/src/convert/ (convert.ts, rescale.ts, cluster-rows.ts, spans.ts,
// blocks.ts, footer.ts) and MissionDesigner src/lib/import/form-layout-hydration.ts (Copyright 2026 Dennis L. Brandl,
// Apache License 2.0): the v1 per-device layout `form_layout_config` (schema <= 4.0) as a v2 `form_document`.
//
// Mission Designer converts a 4.0 package's layouts when it imports one (JSON_SCHEMA.md §1.12.2); Solo's FormKit
// renderer draws only `form_document`, so a 4.0 package showed blank forms. Solo converts when the spec is read
// ([SpecJson.parseElement]), so packages already in the library are fixed too. Solo differences: block ids are
// deterministic (`{stepOid}-v1-{n}`, the n-th element across layouts, as Designer shares one id per index) because
// the spec is re-read often; an element of unknown type is skipped instead of failing the whole form; the report is
// not kept. The engine still captures values from `form_layout_config` (its fieldName / outputParameter are kept).

package com.trajectorypro.solo.engine.spec

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/** The converted form and, when the v1 footer was a locked Yes/No pair, that pair's labels. */
class ConvertedForm(val document: JsonObject, val yesLabel: String?, val noLabel: String?)

object LegacyForms {
    private const val DESKTOP_W = 1024.0
    private const val DESKTOP_H = 768.0
    private const val TABLET_W = 1280.0
    private const val TABLET_H = 720.0
    private const val MIN_W = 20.0
    private const val MIN_H = 16.0
    private const val USABLE_W = 1024.0 - 77.0
    private const val SINGLE_FULL_THRESHOLD = 0.55
    private val SINGLE_CHOICES = listOf(3, 4, 6, 8)

    /** One v1 element: its JSON (hydrated) and its box. */
    private class El(val id: String, val o: JsonObject, val x: Double, val y: Double, val width: Double, val height: Double) {
        val type: String get() = o.text("type").orEmpty()
        fun moved(x: Double, y: Double, w: Double, h: Double) = El(id, o, x, y, w, h)
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.num(key: String): Double? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

    /** JS Math.round. */
    private fun jsRound(d: Double): Double = floor(d + 0.5)

    /**
     * The step's `form_layout_config` as a v2 document, or null when there is none to convert (absent, not an
     * array, or no elements on any device).
     */
    fun convert(formLayoutConfig: JsonElement?, stepOid: String): ConvertedForm? {
        val layouts = (formLayoutConfig as? JsonArray)?.mapNotNull { it as? JsonObject } ?: return null
        val desktop = hydrate(layouts, stepOid) ?: return null
        return convertElements(desktop)
    }

    // ------------------------------------------------------------------ hydration (form-layout-hydration.ts)

    /** The desktop elements, ids shared per index across devices; null when no device has an element. */
    private fun hydrate(layouts: List<JsonObject>, stepOid: String): List<El>? {
        fun elementsOf(device: String) = (layouts.firstOrNull { it.text("deviceType") == device }?.get("elements") as? JsonArray)
            ?.map { it as? JsonObject ?: JsonObject(emptyMap()) }.orEmpty()
        val phone = elementsOf("phone")
        val tablet = elementsOf("tablet")
        var desktop = elementsOf("desktop")
        if (phone.isEmpty() && tablet.isEmpty() && desktop.isEmpty()) return null
        // Legacy migration: an old 1280-wide desktop is replaced by the tablet layout.
        val desktopWidth = layouts.firstOrNull { it.text("deviceType") == "desktop" }?.num("canvasWidth") ?: 1024.0
        if (desktopWidth == 1280.0) desktop = tablet
        return desktop.mapIndexed { i, o ->
            val h = hydrateElement(o, stepOid)
            El("$stepOid-v1-$i", h, h.num("x") ?: 0.0, h.num("y") ?: 0.0, h.num("width") ?: 0.0, h.num("height") ?: 0.0)
        }
    }

    private fun hydrateElement(el: JsonObject, stepOid: String): JsonObject {
        val out = LinkedHashMap(el)
        val type = el.text("type")
        // Phase 15 export: text / header content as { content, plainText }.
        if (type == "text" || type == "header") {
            val raw = el["content"] as? JsonObject
            if (raw != null && "content" in raw) out["content"] = raw["content"]!!
        }
        if (type == "image") {
            val src = el.text("src")
            val prefix = el.text("imageOid")?.let { "$it-" } ?: "$stepOid-"
            if (src != null && src.startsWith(prefix)) out["src"] = JsonPrimitive(src.substring(prefix.length))
        }
        // defaultSource mode 'parameter' -> 'property'.
        (el["defaultSource"] as? JsonObject)?.let { ds ->
            if (ds.text("mode") == "parameter") out["defaultSource"] = JsonObject(LinkedHashMap(ds).apply { put("mode", JsonPrimitive("property")) })
        }
        // Legacy string[] options -> { label, value }.
        if (type == "checkbox" || type == "radio") {
            val opts = el["options"] as? JsonArray
            if (opts != null && opts.isNotEmpty() && (opts[0] as? JsonPrimitive)?.isString == true) {
                out["options"] = JsonArray(opts.map { p ->
                    val s = (p as? JsonPrimitive)?.content.orEmpty()
                    JsonObject(linkedMapOf("label" to JsonPrimitive(s), "value" to JsonPrimitive(s)))
                })
            }
        }
        return JsonObject(out)
    }

    // ------------------------------------------------------------------ convert.ts

    private fun convertElements(elements: List<El>): ConvertedForm {
        val els = rescaleLegacyDesktop(elements)
        val rows = clusterRows(els)
        var cut = rows.size
        while (cut > 0 && isButtonRow(rows[cut - 1])) cut--
        val contentRows = rows.subList(0, cut)
        val trailing = rows.subList(cut, rows.size).flatten()
        val footer = classifyFooter(trailing)

        val sections = ArrayList<JsonElement>()
        sections += JsonObject(linkedMapOf(
            "id" to JsonPrimitive("content"),
            "role" to JsonPrimitive("content"),
            "rows" to JsonArray(contentRows.mapIndexed { i, row -> rowJson("content-row-$i", row) }),
        ))
        if (footer.kept.isNotEmpty()) {
            sections += JsonObject(linkedMapOf(
                "id" to JsonPrimitive("footer"),
                "role" to JsonPrimitive("footer"),
                "rows" to JsonArray(listOf(rowJson("footer-row-0", footer.kept))),
            ))
        }
        val doc = JsonObject(linkedMapOf("version" to JsonPrimitive(2), "sections" to JsonArray(sections)))
        return ConvertedForm(doc, footer.yesLabel, footer.noLabel)
    }

    private fun rowJson(id: String, row: List<El>): JsonObject {
        val mapped = row.mapNotNull { el -> mapBlock(el)?.let { el to it } }
        val spans = quantizeSpans(mapped.map { it.first })
        val blocks = mapped.mapIndexed { i, (_, block) ->
            val layout = LinkedHashMap((block["layout"] as? JsonObject).orEmpty())
            layout["span"] = JsonObject(mapOf("base" to JsonPrimitive(spans[i])))
            JsonObject(LinkedHashMap(block).apply { put("layout", JsonObject(layout)) })
        }
        return JsonObject(linkedMapOf("id" to JsonPrimitive(id), "blocks" to JsonArray(blocks)))
    }

    // ------------------------------------------------------------------ rescale.ts

    private fun rescaleLegacyDesktop(elements: List<El>): List<El> {
        if (elements.none { it.x + it.width > DESKTOP_W }) return elements
        val sx = DESKTOP_W / TABLET_W
        val sy = DESKTOP_H / TABLET_H
        return elements.map {
            it.moved(jsRound(it.x * sx), jsRound(it.y * sy), max(MIN_W, jsRound(it.width * sx)), max(MIN_H, jsRound(it.height * sy)))
        }
    }

    // ------------------------------------------------------------------ cluster-rows.ts

    private fun clusterRows(elements: List<El>, threshold: Double = 0.3): List<List<El>> {
        val sorted = elements.sortedWith(compareBy<El>({ it.y }, { it.x }))
        val groups = ArrayList<MutableList<El>>()
        for (el in sorted) {
            val bot = el.y + el.height
            val minHEl = max(1.0, el.height)
            val match = groups.firstOrNull { row ->
                row.any { other ->
                    val oBot = other.y + other.height
                    val overlap = max(0.0, min(bot, oBot) - max(el.y, other.y))
                    overlap / min(minHEl, max(1.0, other.height)) >= threshold
                }
            }
            if (match != null) match += el else groups += mutableListOf(el)
        }
        return groups.map { g -> g.sortedBy { it.x } }
    }

    // ------------------------------------------------------------------ spans.ts

    private fun quantizeSpans(row: List<El>): List<Int> {
        if (row.isEmpty()) return emptyList()
        if (row.size == 1) {
            val width = row[0].width
            if (width >= SINGLE_FULL_THRESHOLD * USABLE_W) return listOf(12)
            val rawCols = width / USABLE_W * 12
            val cols = SINGLE_CHOICES.reduce { best, c -> if (abs(c - rawCols) < abs(best - rawCols)) c else best }
            return listOf(cols.coerceIn(1, 12))
        }
        val total = row.sumOf { max(1.0, it.width) }
        val raw = row.map { max(1.0, it.width) / total * 12 }
        val spans = raw.map { max(1, floor(it).toInt()) }.toMutableList()
        var sum = spans.sum()
        while (sum < 12) {
            var best = -1
            var bestRem = Double.NEGATIVE_INFINITY
            for (i in spans.indices) {
                val rem = raw[i] - spans[i]
                if (rem > bestRem) { bestRem = rem; best = i }
            }
            spans[best]++
            sum++
        }
        while (sum > 12) {
            var worst = -1
            var worstRem = Double.POSITIVE_INFINITY
            for (i in spans.indices) {
                if (spans[i] <= 1) continue
                val rem = raw[i] - floor(raw[i])
                if (rem <= worstRem) { worstRem = rem; worst = i }
            }
            if (worst == -1) break
            spans[worst]--
            sum--
        }
        return spans.map { it.coerceIn(1, 12) }
    }

    // ------------------------------------------------------------------ footer.ts

    private fun isButtonRow(row: List<El>) = row.isNotEmpty() && row.all { it.type == "button" }

    private class Footer(val kept: List<El>, val yesLabel: String?, val noLabel: String?)

    private fun classifyFooter(trailing: List<El>): Footer {
        if (trailing.size == 2 && trailing.all { it.o.bool("deletable") == false }) {
            val values = trailing.map { it.o.text("outputValue") }.toSet()
            if ("true" in values && "false" in values) {
                val yes = trailing.first { it.o.text("outputValue") == "true" }
                val no = trailing.first { it.o.text("outputValue") == "false" }
                return Footer(emptyList(), yes.o.text("label").orEmpty(), no.o.text("label").orEmpty())
            }
        }
        // The default Continue is the host's fixed row in v2.
        val kept = trailing.filterNot {
            it.o.bool("deletable") == false && it.o.text("outputValue") == "continue" && it.o.text("label") == "Continue"
        }
        return Footer(kept, null, null)
    }

    // ------------------------------------------------------------------ blocks.ts

    private fun sizeToken(px: Double): String = when {
        px <= 11 -> "xs"
        px <= 13 -> "sm"
        px <= 16 -> "md"
        px <= 20 -> "lg"
        px <= 26 -> "xl"
        px <= 34 -> "2xl"
        else -> "3xl"
    }

    private fun aspectLayout(el: El): JsonObject {
        val w = jsRound(el.width).roundToLong()
        val h = jsRound(el.height).roundToLong()
        return JsonObject(mapOf("aspectRatio" to JsonPrimitive(if (w > 0 && h > 0) "$w/$h" else "16/9")))
    }

    /** The v2 block for [el], or null for an element type v2 has no block for. */
    private fun mapBlock(el: El): JsonObject? {
        val o = el.o
        val out = LinkedHashMap<String, JsonElement>()
        out["id"] = JsonPrimitive(el.id)
        out["type"] = JsonPrimitive(el.type)
        fun copy(vararg keys: String) { for (k in keys) o[k]?.let { if (it !is kotlinx.serialization.json.JsonNull) out[k] = it } }
        fun copyTruthy(vararg keys: String) {
            for (k in keys) {
                val v = o[k] ?: continue
                if (v is JsonPrimitive && (v.content.isEmpty() || v.content == "false" || v.content == "null")) continue
                out[k] = v
            }
        }
        fun size() { o.num("fontSize")?.let { out["size"] = JsonPrimitive(sizeToken(it)) } }
        fun text(key: String, default: String = "") { out[key] = JsonPrimitive(o.text(key) ?: default) }
        when (el.type) {
            "text", "header" -> { text("content"); copyTruthy("fontWeight", "color", "align"); size() }
            "textInput" -> {
                text("fieldName"); copy("label", "placeholder", "required"); copyTruthy("inputMode")
                copyTruthy("listItems", "listSource", "outputParameter", "defaultSource", "placeholderSource"); size()
            }
            "textarea" -> {
                text("fieldName"); copy("label", "placeholder", "required", "rows")
                copyTruthy("outputParameter", "defaultSource", "placeholderSource")
                val natural = (o.num("rows") ?: 4.0) * 24 + 16
                if (el.height > natural) {
                    val rem = jsRound(el.height / 16 * 100) / 100
                    out["layout"] = JsonObject(mapOf("minHeight" to JsonObject(mapOf("rem" to JsonPrimitive(rem)))))
                }
            }
            "checkbox", "radio" -> {
                text("fieldName"); out["options"] = o["options"] as? JsonArray ?: JsonArray(emptyList())
                copy("label", "required"); copyTruthy("listSource", "outputParameter"); size()
            }
            "image" -> { text("src"); copyTruthy("imageOid", "objectFit"); out["layout"] = aspectLayout(el) }
            "video" -> { text("src"); copyTruthy("posterUrl"); out["layout"] = aspectLayout(el) }
            "divider" -> { out["weight"] = JsonPrimitive(if ((o.num("thickness") ?: 1.0) > 2) "thick" else "hairline"); copyTruthy("color") }
            "timer" -> {
                text("label"); text("fieldName"); out["durationSeconds"] = (o.num("durationSeconds") ?: 0.0).let { d -> if (d == floor(d)) JsonPrimitive(d.toLong()) else JsonPrimitive(d) }
                out["direction"] = JsonPrimitive(o.text("direction") ?: "countdown"); copy("blockDone")
                copyTruthy("outputParameter", "defaultSource")
            }
            "button" -> { text("label"); text("outputValue"); copyTruthy("color"); copy("deletable") }
            else -> return null
        }
        return JsonObject(out)
    }

    // ------------------------------------------------------------------ the spec

    /**
     * [spec] with a `form_document` derived on every step (and child-workflow step) that has a
     * `form_layout_config` but no `form_document`. A Yes/No pair dropped from the v1 footer fills in
     * `yes_no_config` labels the step does not set. The same instance when nothing changed.
     */
    fun withConvertedForms(spec: JsonObject): JsonObject {
        var changed = false
        fun step(s: JsonElement): JsonElement {
            val o = s as? JsonObject ?: return s
            if (o["form_document"] != null && o["form_document"] !is kotlinx.serialization.json.JsonNull) return s
            val converted = convert(o["form_layout_config"], o.text("oid").orEmpty()) ?: return s
            val next = LinkedHashMap(o)
            next["form_document"] = converted.document
            if (converted.yesLabel != null) {
                val ync = LinkedHashMap((o["yes_no_config"] as? JsonObject).orEmpty())
                if (ync["yes_label"] == null || ync["yes_label"] is kotlinx.serialization.json.JsonNull) ync["yes_label"] = JsonPrimitive(converted.yesLabel)
                if (ync["no_label"] == null || ync["no_label"] is kotlinx.serialization.json.JsonNull) ync["no_label"] = JsonPrimitive(converted.noLabel.orEmpty())
                next["yes_no_config"] = JsonObject(ync)
            }
            changed = true
            return JsonObject(next)
        }
        fun workflow(w: JsonObject): JsonObject {
            val out = LinkedHashMap(w)
            (w["steps"] as? JsonArray)?.let { out["steps"] = JsonArray(it.map(::step)) }
            (w["children"] as? JsonArray)?.let { kids -> out["children"] = JsonArray(kids.map { k -> (k as? JsonObject)?.let(::workflow) ?: k }) }
            return JsonObject(out)
        }
        val result = workflow(spec)
        return if (changed) result else spec
    }
}
