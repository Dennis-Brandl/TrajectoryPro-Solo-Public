package com.trajectorypro.solo.schedule

import android.util.Log
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.library.search.fold
import com.trajectorypro.solo.library.store.LibraryStore
import com.trajectorypro.solo.library.store.MasterRecord
import com.trajectorypro.solo.scheduling.enable.s1Pick
import com.trajectorypro.solo.scheduling.ports.CatalogParam
import com.trajectorypro.solo.scheduling.ports.CatalogWorkflow
import com.trajectorypro.solo.scheduling.ports.ScheduleCatalog
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * The scheduler's [ScheduleCatalog] over the library store (S1). [versions] is every stored version of
 * a lineage in the order they were stored (import time, then id), so the S1 "newest" tie-break
 * (stored last) holds. Starting parameters come from the spec (`value_type == "property"` marks a
 * property key), outputs are the output parameter ids, and `needsV2` is the library's capability
 * flag (the version has Needs-v2 reasons). A stored spec that cannot be read is left out (logged).
 *
 * [options] is the editor's picker: one workflow per lineage, the one Enable would pick ([s1Pick]),
 * Needs-v2 included so the editor can show it; a lineage with only Superseded / Obsolete versions is
 * left out. Name order (folded). Blocking reads: call it on the engine thread or IO.
 */
class LibraryScheduleCatalog(private val store: LibraryStore) : ScheduleCatalog {
    override fun versions(oid: String): List<CatalogWorkflow> =
        store.read { versions(oid) }
            .sortedWith(compareBy<MasterRecord>({ it.importedAt }, { it.id }))
            .mapNotNull(::toCatalog)

    override fun options(): List<CatalogWorkflow> =
        store.read { summaries() }.map { it.key.oid }.distinct()
            .mapNotNull { oid -> s1Pick(versions(oid)) }
            .sortedBy { fold(it.name) }

    private fun toCatalog(rec: MasterRecord): CatalogWorkflow? = try {
        val obj: JsonObject = SpecJson.json.parseToJsonElement(rec.specJson).jsonObject
        val parsed = SpecJson.parseElement(obj)
        CatalogWorkflow(
            libraryMasterId = rec.id,
            oid = rec.key.oid,
            name = rec.name,
            version = rec.key.version,
            state = rec.key.state,
            spec = obj,
            needsV2 = rec.needsV2Reasons.isNotEmpty(),
            startingParams = parsed.startingParameterSpecifications.orEmpty()
                .map { CatalogParam(it.id, it.defaultValue, isProperty = it.valueType == "property") },
            outputs = parsed.outputParameterSpecifications.orEmpty().map { it.id },
        )
    } catch (e: Exception) {
        Log.e(TAG, "library version ${rec.id} (${rec.key}) has an unreadable spec; not offered to schedules", e)
        null
    }

    private companion object {
        const val TAG = "SoloSchedule"
    }
}
