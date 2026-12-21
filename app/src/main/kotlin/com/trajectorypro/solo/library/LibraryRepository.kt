package com.trajectorypro.solo.library

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.formkit.ui.ImageResolver
import com.trajectorypro.solo.library.blob.BlobStore
import com.trajectorypro.solo.library.importing.DeleteOutcome
import com.trajectorypro.solo.library.importing.ImportFile
import com.trajectorypro.solo.library.importing.ImportPlan
import com.trajectorypro.solo.library.importing.ImportService
import com.trajectorypro.solo.library.importing.ImportSummary
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.pkg.keyOf
import com.trajectorypro.solo.library.search.fold
import com.trajectorypro.solo.library.store.Category
import com.trajectorypro.solo.library.store.LibraryStore
import com.trajectorypro.solo.library.store.LibraryTx
import com.trajectorypro.solo.library.store.MasterRecord
import com.trajectorypro.solo.library.store.MasterSummary
import com.trajectorypro.solo.library.versions.VersionInfo
import com.trajectorypro.solo.library.versions.compareVersions
import com.trajectorypro.solo.library.versions.defaultVersion
import com.trajectorypro.solo.runtime.EngineRuntime
import com.trajectorypro.solo.schedule.liveScheduleUsing
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** One Available row: the lineage's default version, how many other versions it has, and its categories. */
data class LineageView(
    val oid: String,
    val defaultVersion: MasterSummary,
    val otherVersions: Int,
    val categories: List<Category>,
)

/**
 * The app's library: [ImportService] over Room, app-private blobs and the real [EngineRuntime].
 * Delete is refused while a live Runtime Schedule uses the version (Plan 6, [liveScheduleUsing]).
 *
 * The start-up orphan sweep starts when this is constructed and is NOT serialized with the import
 * write lock, so [plan], [commit] and [delete] wait for it first ([awaitStartup]). Everything runs
 * on [Dispatchers.IO] or the engine thread; nothing here touches the main thread.
 * [lineages] is ordered by the folded name of each default version and re-emits after every
 * commit, delete and category change.
 */
class LibraryRepository(
    private val context: Context,
    private val runtime: EngineRuntime,
    private val store: LibraryStore,
    private val blobs: BlobStore,
    clock: () -> Long = System::currentTimeMillis,
) : LibraryGateway {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refresh = MutableStateFlow(0)

    private val service = ImportService(
        store, blobs,
        envs = { list -> runtime.write { list.map { importEnvironmentDefinition(SpecJson.parseEnvironment(it)) } } },
        live = {
            runtime.read { liveInstances() }
                .groupingBy { EntryKey(it.masterOid, it.masterVersion, it.masterState) }.eachCount()
        },
        clock = clock,
        scheduled = { masterId -> runtime.scheduleRead { liveScheduleUsing(masterId) } },
        workflowEnvs = { key, oids -> runtime.write { recordWorkflowEnvironments(key.oid, key.version, key.state, oids) } },
    )

    /** Completes (never fails) once the start-up sweep of orphaned and staged blobs is done. */
    private val startup: Deferred<Unit> = scope.async {
        try {
            service.sweepOrphans()
        } catch (e: Throwable) {
            Log.e(TAG, "start-up blob sweep failed", e)
        }
    }

    suspend fun awaitStartup() = startup.await()

    override val lineages: Flow<List<LineageView>> = refresh.map { readLineages() }.flowOn(Dispatchers.IO)

    private fun readLineages(): List<LineageView> = store.read {
        val cats = categories().associateBy { it.id }
        val links = lineageCategories()
        summaries().groupBy { it.key.oid }.mapNotNull { (oid, versions) ->
            val def = defaultVersion(versions.map { VersionInfo(it.id, it.key, it.importedAt) }) ?: return@mapNotNull null
            LineageView(
                oid, versions.first { it.id == def.id }, versions.size - 1,
                (links[oid] ?: emptySet()).mapNotNull { cats[it] }.sortedBy { fold(it.name) },
            )
        }.sortedBy { fold(it.defaultVersion.name) }
    }

    override suspend fun plan(uris: List<Uri>): ImportPlan {
        awaitStartup()
        val resolver = context.contentResolver
        val files = uris.map { uri ->
            ImportFile(displayName(uri)) { resolver.openInputStream(uri) ?: throw FileNotFoundException(uri.toString()) }
        }
        return service.plan(files)
    }

    private suspend fun displayName(uri: Uri): String? = withContext(Dispatchers.IO) {
        val fromProvider = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
            }
        }.getOrNull()
        fromProvider ?: uri.lastPathSegment
    }

    override suspend fun commit(plan: ImportPlan, replace: Set<EntryKey>, categories: Set<Long>): ImportSummary {
        awaitStartup()
        try {
            return service.commit(plan, replace, categories)
        } finally {
            refresh.update { it + 1 }
        }
    }

    override suspend fun cancel(plan: ImportPlan) {
        awaitStartup()
        withContext(Dispatchers.IO) { service.cancel(plan) }
    }

    override suspend fun versions(oid: String): List<MasterSummary> = withContext(Dispatchers.IO) {
        store.read { versionSummaries(oid) }
            .sortedWith(Comparator<MasterSummary> { a, b -> compareVersions(b.key.version, a.key.version) }.thenByDescending { it.importedAt })
    }

    override suspend fun record(id: Long): MasterRecord? = withContext(Dispatchers.IO) { store.read { byId(id) } }

    override suspend fun delete(id: Long): DeleteOutcome {
        awaitStartup()
        try {
            return service.delete(id)
        } finally {
            refresh.update { it + 1 }
        }
    }

    /** Preloads `filename -> File` for the stored version that [spec]'s `keyOf` names. */
    override suspend fun imageResolverFor(spec: JsonObject): ImageResolver = withContext(Dispatchers.IO) {
        val key = keyOf(spec)
        val files = HashMap<String, File>()
        store.transaction {
            byKey(key)?.let { m ->
                images(m.id).forEach { img -> (blobs.file(img.sha256) as? File)?.let { files[img.filename] = it } }
            }
        }
        LibraryImageResolver(files)
    }

    override suspend fun categories(): List<Category> = withContext(Dispatchers.IO) { store.transaction { categories() } }

    override suspend fun categoriesOf(oid: String): Set<Long> = withContext(Dispatchers.IO) { store.transaction { categoriesOf(oid) } }

    override suspend fun createCategory(name: String): Long = changing { createCategory(name) }

    override suspend fun renameCategory(id: Long, name: String) = changing { renameCategory(id, name) }

    override suspend fun deleteCategory(id: Long) = changing { deleteCategory(id) }

    override suspend fun setCategories(oid: String, ids: Set<Long>) = changing { setCategories(oid, ids) }

    private suspend fun <T> changing(block: LibraryTx.() -> T): T = withContext(Dispatchers.IO) {
        try { store.transaction(block) } finally { refresh.update { it + 1 } }
    }

    private companion object {
        const val TAG = "SoloLibrary"
    }
}
