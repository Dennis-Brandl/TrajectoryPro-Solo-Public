package com.trajectorypro.solo.resources

import com.trajectorypro.solo.engine.core.CapacityKind
import com.trajectorypro.solo.engine.core.MAX_POOL_NAMES
import com.trajectorypro.solo.engine.core.MAX_POOL_NAME_LENGTH
import com.trajectorypro.solo.engine.core.capacityKind
import com.trajectorypro.solo.engine.store.EnvResourceRegistry
import com.trajectorypro.solo.engine.store.EnvResourceRow
import com.trajectorypro.solo.run.RegistryVerb
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

// Port of MissionCommander's CapacityDialog (reference e43f7b4d): a resource's shares, count or names are this
// device's own. Mission Designer's value is shown for reference only; loading the environment again never changes
// what is saved here.

/** What the Change… button and dialog of one resource show. [heldNames]: the names in use now (named pool). */
data class CapacityView(
    val kind: CapacityKind,
    /** "Shares" (binary shared) or "Count" (countable); "Names" for a named pool. */
    val word: String,
    val useLimit: Int,
    val inUse: Int,
    val poolNames: List<String>,
    val heldNames: List<String>,
    /** Mission Designer's value, from the latest imported definition; null when it is not known. */
    val designerLimit: Int?,
    val designerNames: List<String>?,
    /** When the value was last changed on this device; null while it is still the imported one. */
    val setAt: Long?,
) {
    val buttonLabel: String get() = "Change ${word.lowercase()}…"
    val title: String get() = "Change ${word.lowercase()}"
}

/** The Change… data of [row], or null for a type with no shares, count or names (binary exclusive, sync). */
fun capacityView(reg: EnvResourceRegistry, row: EnvResourceRow): CapacityView? {
    val kind = capacityKind(row.resourceType)
    if (kind == CapacityKind.NONE) return null
    val designer = reg.definitions[row.envOid]?.resources?.firstOrNull { (it["name"] as? JsonPrimitive)?.content == row.name }
    val held = row.poolNames.filter { it !in row.availableNames }
    return CapacityView(
        kind = kind,
        word = when {
            kind == CapacityKind.NAMES -> "Names"
            row.resourceType == "binary shared use with pool limits" -> "Shares"
            else -> "Count"
        },
        useLimit = row.useLimit ?: 1,
        inUse = if (kind == CapacityKind.NAMES) held.size else row.inUse,
        poolNames = row.poolNames,
        heldNames = held,
        designerLimit = designer?.let { d -> (d["use_limit"] as? JsonPrimitive)?.doubleOrNull?.toInt() ?: 1 },
        designerNames = designer?.let { d -> (d["names"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList() },
        setAt = row.capacitySetAt,
    )
}

/** The dialog's state for what is typed: the verb Save sends (null: Save is off), why not ([problem]), and a [note]. */
data class CapacityCheck(val verb: RegistryVerb.SetCapacity?, val problem: String?, val note: String?)

/**
 * CapacityDialog's checks, the same as the engine's: a whole number of at least 1, or names one per line (trimmed,
 * blank lines dropped, at least one, at most [MAX_POOL_NAMES], each at most [MAX_POOL_NAME_LENGTH] characters, none
 * twice). The note says what happens to what is in use.
 */
fun checkCapacity(key: String, cap: CapacityView, text: String): CapacityCheck {
    if (cap.kind == CapacityKind.NAMES) {
        val list = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val problem = when {
            list.isEmpty() -> "Enter at least one name."
            list.size > MAX_POOL_NAMES -> "At most $MAX_POOL_NAMES names."
            else -> list.firstOrNull { it.length > MAX_POOL_NAME_LENGTH }?.let { "\"${it.take(20)}…\" is longer than $MAX_POOL_NAME_LENGTH characters." }
                ?: list.groupingBy { it }.eachCount().entries.firstOrNull { it.value > 1 }?.let { "\"${it.key}\" is listed twice." }
        }
        if (problem != null) return CapacityCheck(null, problem, null)
        val dropped = cap.heldNames.filter { it !in list }
        val note = when (dropped.size) {
            0 -> null
            1 -> "${dropped[0]} is in use; it finishes, then is not handed out again."
            else -> "${dropped.joinToString(", ")} are in use; they finish, then are not handed out again."
        }
        return CapacityCheck(RegistryVerb.SetCapacity(key, null, list), null, note)
    }
    val n = text.trim().toIntOrNull()?.takeIf { it >= 1 } ?: return CapacityCheck(null, "Enter a whole number of at least 1.", null)
    val note = if (n < cap.inUse) "${cap.inUse} are in use; they finish, and nothing new starts until there is room." else null
    return CapacityCheck(RegistryVerb.SetCapacity(key, n, null), null, note)
}

/** The text the dialog opens with: the current number, or the names one per line. */
fun capacityStartText(cap: CapacityView): String =
    if (cap.kind == CapacityKind.NAMES) cap.poolNames.joinToString("\n") else cap.useLimit.toString()
