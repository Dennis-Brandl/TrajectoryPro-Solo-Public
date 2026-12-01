package com.trajectorypro.solo.data.library

import android.database.sqlite.SQLiteConstraintException
import com.trajectorypro.solo.data.SoloDatabase
import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.store.Category
import com.trajectorypro.solo.library.store.CategoryNameException
import com.trajectorypro.solo.library.store.DuplicateEntryException
import com.trajectorypro.solo.library.store.ImageRecord
import com.trajectorypro.solo.library.store.LibraryStore
import com.trajectorypro.solo.library.store.LibraryTx
import com.trajectorypro.solo.library.store.MasterRecord
import com.trajectorypro.solo.library.store.MasterSummary
import com.trajectorypro.solo.library.store.checkCategoryName
import java.util.Locale
import java.util.concurrent.Callable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * [LibraryStore] on a [SoloDatabase]. [transaction] is one `runInTransaction` (one SQLite
 * transaction; a throw from the block rolls every write back and propagates). Nested calls join the
 * outer transaction. Deliberately independent of `RoomEngineStore`: the library has its own
 * transactions and shares nothing with the engine's per-thread depth or poison state.
 *
 * Name and key rules are checked in code first (so messages match the in-memory store); the
 * database's unique indexes are the backstop, and their `SQLiteConstraintException` maps to the same
 * exceptions.
 */
class RoomLibraryStore(private val db: SoloDatabase) : LibraryStore {
    private val dao = db.library()

    override fun <T> transaction(block: LibraryTx.() -> T): T = db.runInTransaction(Callable { Tx(dao).block() })

    /**
     * No `runInTransaction`: Room sends these queries to a WAL reader connection, so the read never
     * waits on (or holds) the writer. [block] must not write; a write here throws.
     */
    override fun <T> read(block: LibraryTx.() -> T): T = Tx(dao).block()

    private class Tx(private val dao: LibraryDao) : LibraryTx {
        override fun byKey(key: EntryKey) = dao.masterByKey(key.oid, key.version, key.state)?.toRecord()
        override fun byId(id: Long) = dao.masterById(id)?.toRecord()
        override fun versions(oid: String) = dao.versions(oid).map { it.toRecord() }
        override fun versionSummaries(oid: String) = dao.versionSummaries(oid).map { it.toSummary() }
        override fun summaries() = dao.summaries().map { it.toSummary() }
        override fun allMasters() = dao.allMasters().map { it.toRecord() }

        override fun insert(record: MasterRecord): Long {
            if (dao.masterByKey(record.key.oid, record.key.version, record.key.state) != null) throw DuplicateEntryException(record.key)
            try {
                return dao.insertMaster(record.toEntity(0))
            } catch (e: SQLiteConstraintException) {
                throw DuplicateEntryException(record.key).also { it.initCause(e) }
            }
        }

        override fun replace(id: Long, record: MasterRecord) {
            if (dao.masterById(id) == null) throw NoSuchElementException("no library entry $id")
            val other = dao.masterByKey(record.key.oid, record.key.version, record.key.state)
            if (other != null && other.id != id) throw DuplicateEntryException(record.key)
            try {
                dao.updateMaster(record.toEntity(id))
            } catch (e: SQLiteConstraintException) {
                throw DuplicateEntryException(record.key).also { it.initCause(e) }
            }
        }

        override fun delete(id: Long) {
            val gone = dao.masterById(id) ?: return
            dao.deleteImages(id)
            dao.deleteMaster(id)
            if (dao.versionCount(gone.oid) == 0) dao.deleteLinksOfLineage(gone.oid)
        }

        override fun images(masterId: Long) =
            dao.images(masterId).map { ImageRecord(it.masterId, it.filename, it.mime, it.sha256, it.size) }

        override fun setImages(masterId: Long, images: List<ImageRecord>) {
            if (dao.masterById(masterId) == null) throw NoSuchElementException("no library entry $masterId")
            dao.deleteImages(masterId)
            dao.insertImages(images.map { MasterImageEntity(masterId, it.filename, it.mime, it.sha256, it.size) })
        }

        override fun referencedBlobs() = dao.referencedBlobs().toSet()

        override fun categories() =
            dao.categories().map { Category(it.id, it.name) }.sortedWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.id }))

        override fun createCategory(name: String): Long {
            val n = checkCategoryName(name, dao.categories().map { it.name })
            try {
                return dao.insertCategory(CategoryEntity(0, n))
            } catch (e: SQLiteConstraintException) {
                throw CategoryNameException(name, "A category named $n already exists.").also { it.initCause(e) }
            }
        }

        override fun renameCategory(id: Long, name: String) {
            val all = dao.categories()
            if (all.none { it.id == id }) throw NoSuchElementException("no category $id")
            val n = checkCategoryName(name, all.filter { it.id != id }.map { it.name })
            try {
                dao.renameCategory(id, n)
            } catch (e: SQLiteConstraintException) {
                throw CategoryNameException(name, "A category named $n already exists.").also { it.initCause(e) }
            }
        }

        override fun deleteCategory(id: Long) {
            dao.deleteLinksOfCategory(id)
            dao.deleteCategory(id)
        }

        override fun categoriesOf(oid: String) = dao.categoriesOf(oid).toSet()

        override fun setCategories(oid: String, ids: Set<Long>) {
            val known = dao.categories().map { it.id }.toSet()
            val unknown = ids.filter { it !in known }
            require(unknown.isEmpty()) { "unknown category ids $unknown" }
            dao.deleteLinksOfLineage(oid)
            dao.insertLinks(ids.map { LineageCategoryEntity(oid, it) })
        }

        override fun lineageCategories(): Map<String, Set<Long>> =
            dao.allLinks().groupBy({ it.oid }, { it.categoryId }).mapValues { it.value.toSet() }
    }

    private companion object {
        val JSON = Json
        val STRINGS = ListSerializer(String.serializer())

        /**
         * The stored warnings, less the unbound-form-input ones an import before 2026-11-23 recorded: Solo no longer
         * raises them (binding a form input is the author's decision).
         */
        fun storedWarnings(json: String): List<String> =
            JSON.decodeFromString(STRINGS, json).filterNot { it.contains(" has no outputParameter binding") }

        fun MasterEntity.toRecord() = MasterRecord(
            id = id, key = EntryKey(oid, version, state), name = name, libraryName = libraryName, description = description,
            specJson = specJson, contentHash = contentHash,
            needsV2Reasons = JSON.decodeFromString(STRINGS, needsV2Reasons), warnings = storedWarnings(warnings),
            importedAt = importedAt, sourceName = sourceName,
        )

        fun MasterSummaryRow.toSummary() = MasterSummary(
            id = id, key = EntryKey(oid, version, state), name = name, libraryName = libraryName, description = description,
            needsV2Reasons = JSON.decodeFromString(STRINGS, needsV2Reasons), warnings = storedWarnings(warnings),
            importedAt = importedAt, sourceName = sourceName,
        )

        fun MasterRecord.toEntity(id: Long) = MasterEntity(
            id = id, oid = key.oid, version = key.version, state = key.state, name = name, libraryName = libraryName,
            description = description, specJson = specJson, contentHash = contentHash,
            needsV2Reasons = JSON.encodeToString(STRINGS, needsV2Reasons), warnings = JSON.encodeToString(STRINGS, warnings),
            importedAt = importedAt, sourceName = sourceName,
        )
    }
}
