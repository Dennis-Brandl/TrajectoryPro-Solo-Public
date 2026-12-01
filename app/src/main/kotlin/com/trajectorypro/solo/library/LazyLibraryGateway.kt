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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * A [LibraryGateway] that reaches the real one only on an IO thread, the first time something is asked. The first
 * touch of the library opens the database, which must not happen on the main thread, and the UI needs a gateway
 * object synchronously.
 */
class LazyLibraryGateway(private val real: () -> LibraryGateway) : LibraryGateway {
    private suspend fun gw(): LibraryGateway = withContext(Dispatchers.IO) { real() }

    override val lineages: Flow<List<LineageView>> = flow { emitAll(gw().lineages) }.flowOn(Dispatchers.Default)
    override suspend fun plan(uris: List<Uri>): ImportPlan = gw().plan(uris)
    override suspend fun commit(plan: ImportPlan, replace: Set<EntryKey>, categories: Set<Long>): ImportSummary =
        gw().commit(plan, replace, categories)
    override suspend fun cancel(plan: ImportPlan) = gw().cancel(plan)
    override suspend fun versions(oid: String): List<MasterSummary> = gw().versions(oid)
    override suspend fun record(id: Long): MasterRecord? = gw().record(id)
    override suspend fun delete(id: Long): DeleteOutcome = gw().delete(id)
    override suspend fun imageResolverFor(spec: JsonObject): ImageResolver = gw().imageResolverFor(spec)
    override suspend fun categories(): List<Category> = gw().categories()
    override suspend fun categoriesOf(oid: String): Set<Long> = gw().categoriesOf(oid)
    override suspend fun createCategory(name: String): Long = gw().createCategory(name)
    override suspend fun renameCategory(id: Long, name: String) = gw().renameCategory(id, name)
    override suspend fun deleteCategory(id: Long) = gw().deleteCategory(id)
    override suspend fun setCategories(oid: String, ids: Set<Long>) = gw().setCategories(oid, ids)
}
