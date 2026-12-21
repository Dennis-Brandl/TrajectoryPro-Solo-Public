package com.trajectorypro.solo.library.importing

import com.trajectorypro.solo.engine.core.EnvImportResult
import com.trajectorypro.solo.engine.spec.SpecJson
import com.trajectorypro.solo.engine.validation.Capability
import com.trajectorypro.solo.engine.validation.CapabilityCheck
import com.trajectorypro.solo.engine.validation.ValidationResult
import com.trajectorypro.solo.engine.validation.Validator
import com.trajectorypro.solo.library.blob.BlobStore
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.pkg.PackageParser
import com.trajectorypro.solo.library.pkg.ParsedPackage
import com.trajectorypro.solo.library.pkg.ParsedWorkflow
import com.trajectorypro.solo.library.pkg.canonicalJson
import com.trajectorypro.solo.library.pkg.contentHash
import com.trajectorypro.solo.library.pkg.runKeyOf
import com.trajectorypro.solo.library.store.ImageRecord
import com.trajectorypro.solo.library.store.LibraryStore
import com.trajectorypro.solo.library.store.MasterRecord
import com.trajectorypro.solo.library.zip.PackageRefused
import com.trajectorypro.solo.library.zip.Refusal
import com.trajectorypro.solo.library.zip.StagedBlob
import com.trajectorypro.solo.library.zip.ZipLimits
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Imports environment definitions into the engine (L8); returns one result per input, in order.
 * The app backs it with `importEnvironmentDefinition` through `EngineRuntime.write`.
 */
fun interface EnvironmentPort {
    suspend fun import(envs: List<JsonObject>): List<EnvImportResult>
}

/**
 * Told, for each workflow version a load stored, the oids of the environments that came with it (inline ones and
 * those from the package's environment files, in order). The stored workflow keeps only the inline ones, so this is
 * how the engine knows which environments' value properties a run of that version sees. The key is `runKeyOf` of
 * the stored workflow: what the engine stores on a run of it.
 */
fun interface WorkflowEnvironmentsPort {
    suspend fun record(key: EntryKey, envOids: List<String>)
}

/** Live (non-terminal) run counts keyed by `runKeyOf` of the run's spec (engine row master oid/version/state). */
fun interface LiveRunsPort {
    suspend fun liveRunKeys(): Map<EntryKey, Int>
}

/**
 * The schedules that use a stored version (Plan 6): the label (`RS-n`) of the first active or paused
 * Runtime Schedule with an item on library master [masterId], or null when none does.
 */
fun interface ScheduledVersionsPort {
    suspend fun scheduleUsing(masterId: Long): String?
}

/**
 * The two-phase import: [plan] parses and decides (nothing is stored), the operator confirms, then
 * [commit] stores what the plan and the confirmations allow; or [cancel] drops the plan.
 *
 * Decisions (L2): a new key loads; the same canonical content is a no-op; a reloadable state
 * (Draft/InTest/InReview) with other content is offered for replacement, refused while that version
 * has live runs; a released state with other content is refused. Invalid (A.8), too large, a
 * repeated key in one package and a refused file import nothing.
 *
 * Live runs are matched by `runKeyOf` of the STORED spec (engine defaults, state verbatim), never by
 * the library key. [commit] and [delete] are serialized with each other. [sweepOrphans] is for
 * start-up, before any plan or commit runs.
 */
class ImportService(
    private val store: LibraryStore,
    private val blobs: BlobStore,
    private val envs: EnvironmentPort,
    private val live: LiveRunsPort,
    private val clock: () -> Long,
    /** Delete is refused while a live schedule uses the version ([Messages.deleteScheduled]). */
    private val scheduled: ScheduledVersionsPort = ScheduledVersionsPort { null },
    private val validate: (JsonElement) -> ValidationResult = Validator::validate,
    private val limits: ZipLimits = ZipLimits(),
    /** Where blocking store, blob and parse work runs. */
    private val io: CoroutineContext = Dispatchers.IO,
    private val workflowEnvs: WorkflowEnvironmentsPort = WorkflowEnvironmentsPort { _, _ -> },
) {
    private val writeLock = Mutex()

    /**
     * Parses every file and decides each workflow. Image entries are staged in [blobs]; the plan
     * holds them until [commit] or [cancel]. A file refused while parsing becomes one
     * [Decision.FileRefused] item: a [PackageRefused] with its reason, an [IOException] or
     * [SecurityException] while reading it (the provider failed) as DAMAGED. Blobs it had already
     * staged cannot be reached (the parser returns no handles on a refusal) and are removed by
     * `sweepStaging()` at the next start.
     *
     * Backstop for hostile input that passes the caps: a [StackOverflowError] anywhere in one file's
     * parse or decisions refuses that file as BAD_JSON, an [OutOfMemoryError] as TOO_LARGE. The
     * file's items are dropped, its staged blobs discarded and its parsed tree released before the
     * next file, so the other files are still planned.
     */
    suspend fun plan(files: List<ImportFile>): ImportPlan = withContext(io) {
        val liveKeys = live.liveRunKeys()
        val items = ArrayList<PlanItem>()
        val unused = ArrayList<StagedBlob>()
        val firstByKey = HashMap<EntryKey, PlanItem>() // across files: the first item per key that passed the intrinsic checks
        var pending: ParsedPackage? = null // parsed but not yet merged into items/unused
        try { files.forEachIndexed { index, f ->
            fun refuse(reason: Refusal) {
                items += PlanItem(f.displayName, index, f.displayName ?: "", null, Decision.FileRefused(reason), null, null, null, emptyList(), emptyList())
            }
            val refusal: Refusal? = try {
                val pkg = try {
                    PackageParser.parse(f.displayName, f.open, limits, blobs)
                } catch (e: PackageRefused) {
                    throw FileRefusal(e.reason)
                } catch (e: IOException) {
                    throw FileRefusal(Refusal.DAMAGED)
                } catch (e: SecurityException) {
                    throw FileRefusal(Refusal.DAMAGED)
                }
                pending = pkg
                val fileItems = ArrayList<PlanItem>()
                val fileFirst = HashMap<EntryKey, PlanItem>()
                planFile(pkg, index, f.displayName, liveKeys, firstByKey, fileFirst, fileItems)
                items += fileItems
                firstByKey += fileFirst
                unused += pkg.unusedStaged
                pending = null
                null
            } catch (e: FileRefusal) {
                e.reason
            } catch (e: StackOverflowError) {
                Refusal.BAD_JSON
            } catch (e: OutOfMemoryError) {
                Refusal.TOO_LARGE
            }
            if (refusal != null) {
                pending?.let(::discardStaged)
                pending = null
                refuse(refusal)
            }
        } } catch (e: Throwable) {
            pending?.let(::discardStaged)
            ImportPlan(items, unused).let(::cancel) // an unexpected failure: drop what was staged so far
            throw e
        }
        ImportPlan(items, unused)
    }

    /** A parse-time refusal of one file, carried out of the nested try. */
    private class FileRefusal(val reason: Refusal) : Exception(null, null, false, false)

    private fun discardStaged(pkg: ParsedPackage) {
        for (w in pkg.workflows) for (b in w.images.values) runCatching { blobs.discard(b) }
        for (b in pkg.unusedStaged) runCatching { blobs.discard(b) }
    }

    /** Decides every workflow of one parsed file; adds to [out] and [fileFirst] only (merged by the caller). */
    private fun planFile(
        pkg: ParsedPackage, index: Int, file: String?, liveKeys: Map<EntryKey, Int>,
        firstByKey: Map<EntryKey, PlanItem>, fileFirst: MutableMap<EntryKey, PlanItem>, out: MutableList<PlanItem>,
    ) {
        val keysInFile = HashSet<EntryKey>()
        for (w in pkg.workflows) {
            val base = PlanItem(file, index, w.name, w.key, Decision.New, w, null, null, emptyList(), pkg.warnings + w.warnings)
            if (!keysInFile.add(w.key)) { out += base.copy(decision = Decision.DuplicateInPackage); continue }
            val item = prepare(base, w)
            if (item.contentHash == null) { out += item; continue } // intrinsic refusal
            val earlier = firstByKey[w.key]
            out += if (earlier == null) {
                item.copy(decision = decide(store.transaction { byKey(w.key) }, item.contentHash, liveKeys)).also { fileFirst[w.key] = it }
            } else when {
                earlier.contentHash != item.contentHash -> item.copy(decision = Decision.DuplicateInPackage)
                earlier.decision == Decision.RefusedReleased -> item.copy(decision = Decision.RefusedReleased)
                else -> item.copy(decision = Decision.Identical)
            }
        }
    }

    /** Size, validation and capability; a refused item comes back with a null contentHash. */
    private fun prepare(base: PlanItem, w: ParsedWorkflow): PlanItem {
        val specJson = Json.encodeToString(JsonObject.serializer(), w.root)
        if (specJson.toByteArray(Charsets.UTF_8).size > limits.maxSpecJsonBytes) return base.copy(decision = Decision.TooLarge)
        val v = validate(w.root)
        if (!v.valid) return base.copy(decision = Decision.Invalid(v.errorMessage ?: v.errorCode ?: ""))
        val reasons = try {
            when (val c = CapabilityCheck.check(SpecJson.parseElement(w.root))) {
                is Capability.NeedsV2 -> c.reasons
                Capability.Supported -> emptyList()
            }
        } catch (e: Exception) {
            return base.copy(decision = Decision.Invalid(e.message ?: e.javaClass.simpleName))
        }
        return base.copy(specJson = specJson, contentHash = contentHash(w.root), needsV2Reasons = reasons, warnings = base.warnings + v.warnings.map { it.message })
    }

    /** The store-dependent decision (L2), shared by [plan] and the re-decision in [commit]. */
    private fun decide(stored: MasterRecord?, hash: String, liveKeys: Map<EntryKey, Int>): Decision = when {
        stored == null -> Decision.New
        stored.contentHash == hash -> Decision.Identical
        stored.key.state in RELOADABLE -> Decision.ReplaceOffered(liveRunsOf(stored, liveKeys))
        else -> Decision.RefusedReleased
    }

    private fun liveRunsOf(stored: MasterRecord, liveKeys: Map<EntryKey, Int>): Int =
        liveKeys[runKeyOf(Json.parseToJsonElement(stored.specJson) as JsonObject)] ?: 0

    private class Write(val index: Int, val item: PlanItem, val existing: MasterRecord?)

    /**
     * Stores the plan. Each key is re-read and re-decided with the same rules, so a row (or a live
     * run) that changed since [plan] is honoured. Written: every [Decision.New], and every
     * [Decision.ReplaceOffered] whose key is in [replace] and still has no live runs.
     *
     * Order: environments of every workflow that will be written, and of every one that is already stored unchanged
     * (so loading a file again brings in what an older app version did not keep), are imported first, in ONE
     * [EnvironmentPort.import] call (deduplicated by canonical JSON), before any library transaction
     * (L8; a later library failure leaves them imported, which is harmless). Then, per workflow, its
     * image blobs are committed and ONE store transaction writes the row, its images and, for a new
     * lineage only, [categories] (unknown ids ignored). An interrupted run so leaves orphan blobs at
     * worst, never a row pointing at a missing blob. Staged blobs nobody used are discarded.
     */
    suspend fun commit(plan: ImportPlan, replace: Set<EntryKey>, categories: Set<Long>): ImportSummary = writeLock.withLock {
        withContext(io) {
            val committed = HashSet<StagedBlob>()
            try {
                commitLocked(plan, replace, categories, committed)
            } finally {
                for (b in plan.stagedBlobs()) if (b !in committed) runCatching { blobs.discard(b) }
            }
        }
    }

    private suspend fun commitLocked(plan: ImportPlan, replace: Set<EntryKey>, categories: Set<Long>, committed: MutableSet<StagedBlob>): ImportSummary {
        val liveKeys = live.liveRunKeys()
        val out = arrayOfNulls<SummaryItem>(plan.items.size)
        val writes = ArrayList<Write>()
        val identical = ArrayList<ParsedWorkflow>() // already stored, unchanged: their environments are still (re)loaded
        val selected = HashMap<EntryKey, String>() // key -> content hash of the item written for it
        plan.items.forEachIndexed { i, item ->
            val hash = item.contentHash
            val key = item.key
            if (hash == null || key == null || item.decision == Decision.DuplicateInPackage) {
                out[i] = summary(item, ImportStatus.REFUSED, intrinsicMessage(item.decision)); return@forEachIndexed
            }
            selected[key]?.let { s ->
                out[i] = if (s == hash) summary(item, ImportStatus.ALREADY_PRESENT, Messages.IDENTICAL)
                else summary(item, ImportStatus.REFUSED, Messages.DUPLICATE_IN_PACKAGE)
                return@forEachIndexed
            }
            val stored = store.transaction { byKey(key) }
            when (val d = decide(stored, hash, liveKeys)) {
                Decision.New -> { writes += Write(i, item, null); selected[key] = hash }
                Decision.Identical -> {
                    out[i] = summary(item, ImportStatus.ALREADY_PRESENT, Messages.IDENTICAL)
                    item.workflow?.let { identical += it }
                }
                is Decision.ReplaceOffered -> when {
                    d.liveRuns > 0 -> out[i] = summary(item, ImportStatus.REFUSED, Messages.replaceBlocked(d.liveRuns))
                    key in replace -> { writes += Write(i, item, stored); selected[key] = hash }
                    else -> out[i] = summary(item, ImportStatus.ALREADY_PRESENT, null)
                }
                else -> out[i] = summary(item, ImportStatus.REFUSED, Messages.released(key.version, key.state))
            }
        }

        val envResults = importEnvironments(writes.map { it.item.workflow!! } + identical)
        if (envResults != null) for (wf in identical) recordEnvironments(wf)
        for (w in writes) {
            val wf = w.item.workflow!!
            val results = envResults?.let { r -> wf.environments.map { r.getValue(canonicalJson(it)) } }
            if (results == null && wf.environments.isNotEmpty()) {
                out[w.index] = summary(w.item, ImportStatus.FAILED, Messages.SAVE_FAILED); continue
            }
            out[w.index] = try {
                for (b in wf.images.values) { blobs.commit(b); committed += b }
                writeRow(w, categories)
                recordEnvironments(wf)
                summary(w.item, if (w.existing == null) ImportStatus.LOADED else ImportStatus.REPLACED, null).copy(
                    envWarnings = results.orEmpty().flatMap { it.warnings },
                    envConflicts = results.orEmpty().flatMap { it.conflicts },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                summary(w.item, ImportStatus.FAILED, Messages.SAVE_FAILED)
            }
        }
        return ImportSummary(out.map { it!! })
    }

    /** Best effort: the workflow is stored either way, and a failure only leaves its run with the inline environments. */
    private suspend fun recordEnvironments(wf: ParsedWorkflow) {
        val key = runKeyOf(wf.root) // the identity the engine gives a run of it, not the library key
        val oids = wf.environments.mapNotNull { (it["oid"] as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.distinct()
        try {
            workflowEnvs.record(key, oids)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // nothing to undo
        }
    }

    /** Canonical env JSON -> result, or null when the port failed (those workflows are FAILED, nothing else is). */
    private suspend fun importEnvironments(workflows: List<ParsedWorkflow>): Map<String, EnvImportResult>? {
        val unique = LinkedHashMap<String, JsonObject>()
        for (wf in workflows) for (e in wf.environments) unique.putIfAbsent(canonicalJson(e), e)
        if (unique.isEmpty()) return emptyMap()
        return try {
            val results = envs.import(unique.values.toList())
            check(results.size == unique.size) { "environment port returned ${results.size} results for ${unique.size}" }
            unique.keys.zip(results).toMap()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun writeRow(w: Write, categories: Set<Long>) {
        val item = w.item
        val wf = item.workflow!!
        val record = MasterRecord(
            id = 0, key = item.key!!, name = wf.name, libraryName = wf.libraryName, description = wf.description,
            specJson = item.specJson!!, contentHash = item.contentHash!!, needsV2Reasons = item.needsV2Reasons,
            warnings = item.warnings, importedAt = clock(), sourceName = item.file,
        )
        val images = wf.images.map { (name, b) -> ImageRecord(0, name, mimeOf(name), b.sha256, b.size) }
        store.transaction {
            if (w.existing == null) {
                val newLineage = versions(record.key.oid).isEmpty()
                val id = insert(record)
                setImages(id, images)
                if (newLineage) {
                    val known = categories().map { it.id }.toSet()
                    val ids = categories.filterTo(HashSet()) { it in known }
                    if (ids.isNotEmpty()) setCategories(record.key.oid, ids)
                }
            } else {
                replace(w.existing.id, record)
                setImages(w.existing.id, images)
            }
        }
    }

    /** Discards every staged blob [plan] holds (the Review dialog's Cancel). */
    fun cancel(plan: ImportPlan) {
        for (b in plan.stagedBlobs()) runCatching { blobs.discard(b) }
    }

    /**
     * L12: deletes one version, refused while it has live runs or an active or paused Runtime
     * Schedule uses it (Plan 6; the Runtime keeps its own frozen spec, but the guard keeps the
     * library and the schedule saying the same thing). History survives (the engine keeps
     * its own spec copy). Blobs only this version used are deleted; deleting a lineage's last
     * version drops its category links (the store does that).
     */
    suspend fun delete(masterId: Long): DeleteOutcome = writeLock.withLock {
        withContext(io) {
            val rec = store.transaction { byId(masterId) } ?: return@withContext DeleteOutcome.Deleted
            if (liveRunsOf(rec, live.liveRunKeys()) > 0) return@withContext DeleteOutcome.Refused(Messages.DELETE_BLOCKED)
            scheduled.scheduleUsing(masterId)?.let { return@withContext DeleteOutcome.Refused(Messages.deleteScheduled(it)) }
            val freed = store.transaction {
                val used = images(masterId).map { it.sha256 }.toSet()
                delete(masterId)
                used - referencedBlobs()
            }
            for (sha in freed) runCatching { blobs.delete(sha) }
            DeleteOutcome.Deleted
        }
    }

    /** Deletes every committed blob no row references, then every staged copy. Start-up only (blocking). */
    fun sweepOrphans() {
        val referenced = store.transaction { referencedBlobs() }
        for (sha in blobs.all() - referenced) blobs.delete(sha)
        blobs.sweepStaging()
    }

    private fun summary(item: PlanItem, status: ImportStatus, message: String?) = SummaryItem(
        name = item.workflowName, key = item.key, status = status, message = message,
        needsV2Reasons = item.needsV2Reasons, warnings = item.warnings, envWarnings = emptyList(), envConflicts = emptyList(),
    )

    private fun intrinsicMessage(d: Decision): String = when (d) {
        is Decision.Invalid -> Messages.invalid(d.message)
        Decision.TooLarge -> Messages.SPEC_TOO_LARGE
        Decision.DuplicateInPackage -> Messages.DUPLICATE_IN_PACKAGE
        is Decision.FileRefused -> Messages.refusal(d.reason)
        else -> error("not an intrinsic refusal: $d")
    }

    private companion object {
        val RELOADABLE = setOf("Draft", "InTest", "InReview")

        fun mimeOf(filename: String): String = when (filename.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "svg" -> "image/svg+xml"
            "heic" -> "image/heic"
            else -> "application/octet-stream"
        }
    }
}
