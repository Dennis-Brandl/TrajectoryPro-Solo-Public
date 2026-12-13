package com.trajectorypro.solo.formkit.model

import com.trajectorypro.solo.formkit.layout.PerTier
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * Lenient reader of a form document. [accept] is the section H.3 gate; [parse] never throws on
 * a document that passed it: an optional field of the wrong type reads as absent, and a block
 * missing a required field (or of an unknown type) becomes [UnknownBlock].
 */
object FormDocumentParser {

    /** An object with an array `sections`, else null (section H.3). */
    fun accept(element: JsonElement?): JsonObject? {
        val obj = element as? JsonObject ?: return null
        return if (obj["sections"] is JsonArray) obj else null
    }

    /** `version` is not checked. */
    fun parse(doc: JsonObject): FormDocument =
        FormDocument(
            (doc["sections"] as? JsonArray).objects().map(::section),
        )

    private fun section(o: JsonObject) = Section(
        id = o.str("id") ?: "",
        role = when (o.str("role")) {
            "footer" -> SectionRole.FOOTER
            "note" -> SectionRole.NOTE
            else -> SectionRole.CONTENT
        },
        title = o.str("title"),
        rows = (o["rows"] as? JsonArray).objects().map(::row),
        rowsAt = (o["rowsAt"] as? JsonObject)?.let(::rowsAt),
    )

    private fun row(o: JsonObject) = Row(
        id = o.str("id") ?: "",
        gap = SpaceToken.fromKey(o.str("gap")),
        blocks = (o["blocks"] as? JsonArray).objects().map(::block),
    )

    private fun rowsAt(o: JsonObject) = RowsAt(
        tablet = layoutRows(o["tablet"]),
        phone = layoutRows(o["phone"]),
    )

    private fun layoutRows(e: JsonElement?): List<LayoutRow>? {
        val arr = e as? JsonArray ?: return null
        return arr.objects().map { r ->
            LayoutRow(
                id = r.str("id") ?: "",
                gap = SpaceToken.fromKey(r.str("gap")),
                blockIds = (r["blockIds"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content },
            )
        }
    }

    private fun block(o: JsonObject): Block {
        val id = o.str("id")
        val type = o.str("type")
        val layout = (o["layout"] as? JsonObject)?.let(::layout)
        val size = TypeToken.fromKey(o.str("size"))
        val sizeAt = (o["sizeAt"] as? JsonObject)?.let(::sizeAt)
        val unknown = UnknownBlock(id ?: "", type)
        if (id == null) return unknown
        return when (type) {
            "text" -> TextBlock(
                id, layout, o.str("content") ?: return unknown, size, sizeAt,
                FontWeight.fromKey(o.str("fontWeight")), o.str("color"), TextAlign.fromKey(o.str("align")),
            )
            "header" -> HeaderBlock(
                id, layout, o.str("content") ?: return unknown, size, sizeAt,
                FontWeight.fromKey(o.str("fontWeight")), o.str("color"), TextAlign.fromKey(o.str("align")),
            )
            "textInput" -> TextInputBlock(
                id, layout, o.str("fieldName") ?: return unknown,
                label = o.str("label"), placeholder = o.str("placeholder"), required = o.bool("required"),
                inputMode = TextInputMode.fromKey(o.str("inputMode")),
                listItems = (o["listItems"] as? JsonArray)?.let(::options),
                listSource = listSource(o["listSource"]),
                outputParameter = o.str("outputParameter"),
                defaultSource = defaultSource(o["defaultSource"]),
                placeholderSource = defaultSource(o["placeholderSource"]),
                size = size, sizeAt = sizeAt,
            )
            "textarea" -> TextareaBlock(
                id, layout, o.str("fieldName") ?: return unknown,
                label = o.str("label"), placeholder = o.str("placeholder"), required = o.bool("required"),
                rows = o.int("rows"), outputParameter = o.str("outputParameter"),
                defaultSource = defaultSource(o["defaultSource"]),
                placeholderSource = defaultSource(o["placeholderSource"]),
                size = size, sizeAt = sizeAt,
            )
            "checkbox" -> CheckboxBlock(
                id, layout, o.str("fieldName") ?: return unknown,
                options = (o["options"] as? JsonArray)?.let(::options) ?: return unknown,
                label = o.str("label"), required = o.bool("required"),
                listSource = listSource(o["listSource"]), outputParameter = o.str("outputParameter"),
                size = size, sizeAt = sizeAt,
            )
            "radio" -> RadioBlock(
                id, layout, o.str("fieldName") ?: return unknown,
                options = (o["options"] as? JsonArray)?.let(::options) ?: return unknown,
                label = o.str("label"), required = o.bool("required"),
                listSource = listSource(o["listSource"]), outputParameter = o.str("outputParameter"),
                size = size, sizeAt = sizeAt,
            )
            "image" -> ImageBlock(
                id, layout, o.str("src") ?: return unknown,
                imageOid = o.str("imageOid"), objectFit = ObjectFit.fromKey(o.str("objectFit")),
                scalePercent = o.int("scalePercent"),
                scalePercentAt = (o["scalePercentAt"] as? JsonObject)?.let {
                    ScalePercentAt(it.int("tablet"), it.int("phone"))
                },
            )
            "video" -> VideoBlock(id, layout, o.str("src") ?: return unknown, o.str("posterUrl"))
            "divider" -> DividerBlock(id, layout, DividerWeight.fromKey(o.str("weight")), o.str("color"))
            "timer" -> TimerBlock(
                id, layout,
                label = o.str("label") ?: return unknown,
                fieldName = o.str("fieldName") ?: return unknown,
                durationSeconds = o.int("durationSeconds") ?: return unknown,
                direction = TimerDirection.fromKey(o.str("direction")) ?: return unknown,
                blockDone = o.bool("blockDone"), outputParameter = o.str("outputParameter"),
                defaultSource = defaultSource(o["defaultSource"]), size = size, sizeAt = sizeAt,
            )
            "button" -> ButtonBlock(
                id, layout,
                label = o.str("label") ?: return unknown,
                outputValue = o.str("outputValue") ?: return unknown,
                color = o.str("color"), emphasis = Emphasis.fromKey(o.str("emphasis")),
                deletable = o.bool("deletable"), job = ButtonJob.fromKey(o.str("job")),
                size = size, sizeAt = sizeAt,
            )
            "esignature" -> ESignatureBlock(
                id, layout, o.str("fieldName") ?: return unknown,
                label = o.str("label"), meaning = o.str("meaning"), roleName = o.str("roleName"),
                requireDifferentUser = o.bool("requireDifferentUser"),
                outputParameter = o.str("outputParameter"),
            )
            else -> unknown
        }
    }

    private fun layout(o: JsonObject) = BlockLayout(
        span = perTier(o["span"]) { (it as? JsonPrimitive)?.intValue()?.takeIf { n -> n in 1..12 } },
        order = perTier(o["order"]) { (it as? JsonPrimitive)?.intValue() },
        visible = perTier(o["visible"]) { (it as? JsonPrimitive)?.takeIf { p -> !p.isString }?.booleanOrNull },
        align = CellAlign.fromKey(o.str("align")),
        aspectRatio = o.str("aspectRatio"),
        minHeight = minHeight(o["minHeight"]),
        maxWidth = maxWidth(o["maxWidth"]),
    )

    private fun <T : Any> perTier(e: JsonElement?, read: (JsonElement?) -> T?): PerTier<T>? {
        val o = e as? JsonObject ?: return null
        val base = read(o["base"]) ?: return null
        return PerTier(base, read(o["tablet"]), read(o["phone"]))
    }

    private fun minHeight(e: JsonElement?): MinHeight? = when (e) {
        is JsonPrimitive -> if (e.isString) SpaceToken.fromKey(e.content)?.let { MinHeight.Token(it) } else null
        is JsonObject -> e.dbl("rem")?.let { MinHeight.Rem(it) }
        else -> null
    }

    private fun maxWidth(e: JsonElement?): MaxWidth? {
        val o = e as? JsonObject ?: return null
        o.dbl("ch")?.let { return MaxWidth.Ch(it) }
        return o.dbl("rem")?.let { MaxWidth.Rem(it) }
    }

    private fun sizeAt(o: JsonObject) =
        SizeAt(TypeToken.fromKey(o.str("tablet")), TypeToken.fromKey(o.str("phone")))

    private fun options(arr: JsonArray): List<OptionEntry> =
        arr.objects().mapNotNull { OptionEntry(it.str("label") ?: return@mapNotNull null, it.str("value") ?: return@mapNotNull null) }

    private fun listSource(e: JsonElement?): ListItemSource? {
        val o = e as? JsonObject ?: return null
        return when (o.str("mode")) {
            "static" -> ListItemSource.Static
            "input" -> ListItemSource.Input(o.str("value") ?: return null)
            else -> null
        }
    }

    private fun defaultSource(e: JsonElement?): ParameterDefaultSource? {
        val o = e as? JsonObject ?: return null
        val mode = DefaultSourceMode.fromKey(o.str("mode")) ?: return null
        return ParameterDefaultSource(mode, o.str("value") ?: return null)
    }

    // --- primitive readers: a value of the wrong type reads as absent ---

    private fun JsonArray?.objects(): List<JsonObject> = this.orEmpty().filterIsInstance<JsonObject>()

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.booleanOrNull

    private fun JsonObject.dbl(key: String): Double? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.doubleOrNull

    private fun JsonObject.int(key: String): Int? = dbl(key)?.toInt()

    private fun JsonPrimitive.intValue(): Int? =
        takeIf { !it.isString && it !is JsonNull }?.doubleOrNull?.toInt()
}
