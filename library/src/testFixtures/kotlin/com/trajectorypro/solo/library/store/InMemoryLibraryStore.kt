package com.trajectorypro.solo.library.store

import com.trajectorypro.solo.library.pkg.EntryKey
import java.util.Locale

/**
 * [LibraryStore] in memory. Transactions are serialized on one lock; each works on a copy of the
 * tables that replaces the live ones only when the block returns, so a throw rolls everything back.
 */
class InMemoryLibraryStore : LibraryStore {
    private class Tables(
        val masters: LinkedHashMap<Long, MasterRecord> = LinkedHashMap(),
        val images: LinkedHashMap<Long, List<ImageRecord>> = LinkedHashMap(),
        val categories: LinkedHashMap<Long, Category> = LinkedHashMap(),
        val links: LinkedHashMap<String, Set<Long>> = LinkedHashMap(),
        var nextMasterId: Long = 1,
        var nextCategoryId: Long = 1,
    ) {
        fun snapshot() = Tables(
            LinkedHashMap(masters), LinkedHashMap(images), LinkedHashMap(categories), LinkedHashMap(links), nextMasterId, nextCategoryId,
        )
    }

    private val lock = Any()
    private var tables = Tables()

    override fun <T> transaction(block: LibraryTx.() -> T): T = synchronized(lock) {
        val work = tables.snapshot()
        val result = Tx(work).block()
        tables = work
        result
    }

    private class Tx(private val t: Tables) : LibraryTx {
        override fun byKey(key: EntryKey) = t.masters.values.firstOrNull { it.key == key }
        override fun byId(id: Long) = t.masters[id]
        override fun versions(oid: String) = t.masters.values.filter { it.key.oid == oid }.sortedWith(compareBy({ it.importedAt }, { it.id }))
        override fun versionSummaries(oid: String) = versions(oid).map { it.toSummary() }
        override fun summaries() = allMasters().map { it.toSummary() }
        override fun allMasters() = t.masters.values.sortedBy { it.id }

        override fun insert(record: MasterRecord): Long {
            if (byKey(record.key) != null) throw DuplicateEntryException(record.key)
            val id = t.nextMasterId++
            t.masters[id] = record.copy(id = id)
            return id
        }

        override fun replace(id: Long, record: MasterRecord) {
            if (id !in t.masters) throw NoSuchElementException("no library entry $id")
            val other = byKey(record.key)
            if (other != null && other.id != id) throw DuplicateEntryException(record.key)
            t.masters[id] = record.copy(id = id)
        }

        override fun delete(id: Long) {
            val gone = t.masters.remove(id) ?: return
            t.images.remove(id)
            if (t.masters.values.none { it.key.oid == gone.key.oid }) t.links.remove(gone.key.oid)
        }

        override fun images(masterId: Long) = t.images[masterId].orEmpty()

        override fun setImages(masterId: Long, images: List<ImageRecord>) {
            if (masterId !in t.masters) throw NoSuchElementException("no library entry $masterId")
            t.images[masterId] = images.map { it.copy(masterId = masterId) }
        }

        override fun referencedBlobs() = t.images.values.flatten().map { it.sha256 }.toSet()

        override fun categories() = t.categories.values.sortedWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.id }))

        override fun createCategory(name: String): Long {
            val n = checkCategoryName(name, t.categories.values.map { it.name })
            val id = t.nextCategoryId++
            t.categories[id] = Category(id, n)
            return id
        }

        override fun renameCategory(id: Long, name: String) {
            if (id !in t.categories) throw NoSuchElementException("no category $id")
            val n = checkCategoryName(name, t.categories.values.filter { it.id != id }.map { it.name })
            t.categories[id] = Category(id, n)
        }

        override fun deleteCategory(id: Long) {
            if (t.categories.remove(id) == null) return
            for ((oid, ids) in t.links.entries.toList()) {
                val left = ids - id
                if (left.isEmpty()) t.links.remove(oid) else t.links[oid] = left
            }
        }

        override fun categoriesOf(oid: String) = t.links[oid].orEmpty()

        override fun setCategories(oid: String, ids: Set<Long>) {
            val unknown = ids.filter { it !in t.categories }
            require(unknown.isEmpty()) { "unknown category ids $unknown" }
            if (ids.isEmpty()) t.links.remove(oid) else t.links[oid] = ids.toSet()
        }

        override fun lineageCategories(): Map<String, Set<Long>> = LinkedHashMap(t.links)
    }
}
