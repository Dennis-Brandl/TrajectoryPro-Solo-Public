package com.trajectorypro.solo.library

import android.net.Uri
import com.trajectorypro.solo.formkit.ui.ImageResolver
import com.trajectorypro.solo.library.importing.DeleteOutcome
import com.trajectorypro.solo.library.importing.ImportPlan
import com.trajectorypro.solo.library.importing.ImportSummary
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.Category
import com.trajectorypro.solo.library.store.MasterRecord
import com.trajectorypro.solo.library.store.MasterSummary
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/** What the library UI calls. [LibraryRepository] implements it; UI tests use a fake. */
interface LibraryGateway {
    val lineages: Flow<List<LineageView>>
    suspend fun plan(uris: List<Uri>): ImportPlan
    suspend fun commit(plan: ImportPlan, replace: Set<EntryKey>, categories: Set<Long>): ImportSummary
    suspend fun cancel(plan: ImportPlan)
    /** Every stored version of lineage [oid], newest first (version descending, then import time). */
    suspend fun versions(oid: String): List<MasterSummary>
    /** The full stored version [id] (with its spec JSON), or null when it is gone. For Start. */
    suspend fun record(id: Long): MasterRecord?
    suspend fun delete(id: Long): DeleteOutcome
    suspend fun imageResolverFor(spec: JsonObject): ImageResolver
    suspend fun categories(): List<Category>
    suspend fun categoriesOf(oid: String): Set<Long>
    suspend fun createCategory(name: String): Long
    suspend fun renameCategory(id: Long, name: String)
    suspend fun deleteCategory(id: Long)
    suspend fun setCategories(oid: String, ids: Set<Long>)
}
