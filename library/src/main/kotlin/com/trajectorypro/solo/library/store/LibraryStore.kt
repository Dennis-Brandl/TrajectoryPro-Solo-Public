package com.trajectorypro.solo.library.store

import com.trajectorypro.solo.library.pkg.EntryKey
import java.util.Locale

/**
 * The library's persistence port (mirrors `EngineStore`). Every method is blocking: call it off the
 * main thread. [transaction] runs [block] as ONE all-or-nothing transaction; an exception thrown
 * inside it rolls back every write the block made and propagates. Implementations: the in-memory
 * test store and the Room store; both run `LibraryStoreContract`.
 */
interface LibraryStore {
    fun <T> transaction(block: LibraryTx.() -> T): T

    /**
     * Runs [block] as a read: it must not write (the Room store runs it on a reader connection that
     * never waits on, or holds, the writer, and a write there throws). Defaults to [transaction].
     */
    fun <T> read(block: LibraryTx.() -> T): T = transaction(block)
}

interface LibraryTx {
    fun byKey(key: EntryKey): MasterRecord?
    fun byId(id: Long): MasterRecord?

    /** Every stored version of lineage [oid], ordered by import time then id. */
    fun versions(oid: String): List<MasterRecord>

    /** [versions] without the spec JSON, in the same order. */
    fun versionSummaries(oid: String): List<MasterSummary>

    /** Every stored version without the spec JSON, ordered by id. */
    fun summaries(): List<MasterSummary>

    /** Every stored version, ordered by id. */
    fun allMasters(): List<MasterRecord>

    /** Stores [record] (its `id` is ignored) and returns the new id. Throws [DuplicateEntryException] when its key is stored. */
    fun insert(record: MasterRecord): Long

    /**
     * Overwrites version [id] with [record]'s fields (its `id` is ignored; the stored id is kept,
     * so lineage categories and references survive). Images are untouched: call [setImages].
     * Throws [NoSuchElementException] for an unknown id and [DuplicateEntryException] when the new
     * key belongs to another row.
     */
    fun replace(id: Long, record: MasterRecord)

    /**
     * Removes version [id] and its image rows (no-op for an unknown id). When it was the lineage's
     * last version, the lineage's category links are dropped too (L12). Blobs are not touched.
     */
    fun delete(id: Long)

    fun images(masterId: Long): List<ImageRecord>

    /** Replaces every image row of [masterId] with [images] (their `masterId` is ignored). */
    fun setImages(masterId: Long, images: List<ImageRecord>)

    /** The union of every stored image row's `sha256`. */
    fun referencedBlobs(): Set<String>

    /** Every category, ordered by name case-insensitively. */
    fun categories(): List<Category>

    /** Throws [CategoryNameException] (see [checkCategoryName]). The name is stored trimmed. */
    fun createCategory(name: String): Long

    /** Throws [CategoryNameException]; renaming to a different case of its own name is allowed. Unknown id: [NoSuchElementException]. */
    fun renameCategory(id: Long, name: String)

    /** Deletes the category and every lineage link to it (no-op for an unknown id). */
    fun deleteCategory(id: Long)

    fun categoriesOf(oid: String): Set<Long>

    /** Replaces lineage [oid]'s categories. Throws [IllegalArgumentException] for an unknown category id. */
    fun setCategories(oid: String, ids: Set<Long>)

    /** Every lineage that has at least one category: oid to category ids. */
    fun lineageCategories(): Map<String, Set<Long>>
}

const val UNCATEGORIZED = "Uncategorized"
const val MAX_CATEGORY_NAME = 60

/**
 * L9 name rules, shared by every store: trimmed, 1 to 60 characters, not `Uncategorized` (any case),
 * and not equal case-insensitively to any of [taken]. Returns the trimmed name.
 */
fun checkCategoryName(name: String, taken: Collection<String>): String {
    val t = name.trim()
    if (t.isEmpty() || t.length > MAX_CATEGORY_NAME) throw CategoryNameException(name, "A category name has 1 to $MAX_CATEGORY_NAME characters.")
    val folded = t.lowercase(Locale.ROOT)
    if (folded == UNCATEGORIZED.lowercase(Locale.ROOT)) throw CategoryNameException(name, "$UNCATEGORIZED is reserved.")
    if (taken.any { it.trim().lowercase(Locale.ROOT) == folded }) throw CategoryNameException(name, "A category named $t already exists.")
    return t
}
