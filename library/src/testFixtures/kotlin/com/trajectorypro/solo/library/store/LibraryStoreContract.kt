package com.trajectorypro.solo.library.store

import com.trajectorypro.solo.library.pkg.EntryKey

/**
 * The contract every [LibraryStore] meets (in-memory on the JVM, Room on the device). JUnit-free:
 * each case is a named `() -> Unit` that throws [AssertionError] on failure and builds its own
 * fresh store through `newStore`.
 */
object LibraryStoreContract {
    fun cases(newStore: () -> LibraryStore): List<Pair<String, () -> Unit>> = listOf(
        "insertThenByKey" to { insertThenByKey(newStore()) },
        "duplicateKeyThrows" to { duplicateKeyThrows(newStore()) },
        "replaceKeepsId" to { replaceKeepsId(newStore()) },
        "deleteRemovesRecordAndImages" to { deleteRemovesRecordAndImages(newStore()) },
        "referencedBlobsIsTheUnion" to { referencedBlobsIsTheUnion(newStore()) },
        "categoryNameRules" to { categoryNameRules(newStore()) },
        "categoriesSurviveReplacingAVersion" to { categoriesSurviveReplacingAVersion(newStore()) },
        "deletingTheLastVersionDropsCategoryLinks" to { deletingTheLastVersionDropsCategoryLinks(newStore()) },
        "deleteCategoryDropsLinks" to { deleteCategoryDropsLinks(newStore()) },
        "versionsAndAllMasters" to { versionsAndAllMasters(newStore()) },
        "summariesAreRecordsMinusSpecs" to { summariesAreRecordsMinusSpecs(newStore()) },
        "readSeesCommittedRows" to { readSeesCommittedRows(newStore()) },
        "throwInsideTransactionRollsBackEverything" to { throwInsideTransactionRollsBackEverything(newStore()) },
        "deleteThenThrowIsUndone" to { deleteThenThrowIsUndone(newStore()) },
    )

    fun record(oid: String = "wf-1", version: String = "1.0.0", state: String = "Draft", hash: String = "h-$oid-$version-$state", at: Long = 1L) =
        MasterRecord(
            id = 0, key = EntryKey(oid, version, state), name = "Name $oid", libraryName = "Lib", description = "Desc",
            specJson = """{"oid":"$oid"}""", contentHash = hash, needsV2Reasons = listOf("Step 'A' uses an environment action"),
            warnings = listOf("w1"), importedAt = at, sourceName = "$oid.WFmasterX",
        )

    private fun image(name: String, sha: String) = ImageRecord(0, name, "image/png", sha, 10)

    private fun fail(msg: String): Nothing = throw AssertionError(msg)
    private fun <T> eq(expected: T, actual: T, what: String) { if (expected != actual) fail("$what: expected <$expected>, got <$actual>") }
    private inline fun <reified E : Throwable> throws(what: String, block: () -> Unit): E {
        try { block() } catch (e: Throwable) { if (e is E) return e; fail("$what: expected ${E::class.simpleName}, got $e") }
        fail("$what: expected ${E::class.simpleName}, nothing thrown")
    }

    private fun insertThenByKey(s: LibraryStore) {
        val r = record()
        val id = s.transaction { insert(r) }
        val got = s.transaction { byKey(r.key) } ?: fail("byKey after insert")
        eq(r.copy(id = id), got, "stored record")
        eq(got, s.transaction { byId(id) }, "byId")
        eq(null, s.transaction { byKey(EntryKey("wf-1", "1.0.0", "Approved")) }, "other state")
        eq(null, s.transaction { byId(id + 1000) }, "unknown id")
    }

    private fun duplicateKeyThrows(s: LibraryStore) {
        s.transaction { insert(record()) }
        throws<DuplicateEntryException>("second insert of the same key") { s.transaction { insert(record(hash = "other")) } }
        eq(1, s.transaction { allMasters() }.size, "rows after duplicate")
        val other = s.transaction { insert(record(version = "2.0.0")) }
        throws<DuplicateEntryException>("replace onto another row's key") { s.transaction { replace(other, record()) } }
    }

    private fun replaceKeepsId(s: LibraryStore) {
        val id = s.transaction { insert(record()) }
        s.transaction { setImages(id, listOf(image("a.png", "sha-a"))) }
        val changed = record(hash = "new", at = 5).copy(name = "Renamed", specJson = """{"oid":"wf-1","x":1}""")
        s.transaction { replace(id, changed) }
        eq(changed.copy(id = id), s.transaction { byKey(changed.key) }, "replaced row")
        eq(1, s.transaction { allMasters() }.size, "row count")
        eq(listOf("a.png"), s.transaction { images(id) }.map { it.filename }, "images untouched by replace")
        s.transaction { setImages(id, listOf(image("b.png", "sha-b"), image("c.png", "sha-c"))) }
        eq(
            listOf(ImageRecord(id, "b.png", "image/png", "sha-b", 10), ImageRecord(id, "c.png", "image/png", "sha-c", 10)),
            s.transaction { images(id) }.sortedBy { it.filename }, "images after setImages",
        )
        throws<NoSuchElementException>("replace unknown id") { s.transaction { replace(id + 1000, record(version = "9")) } }
    }

    private fun deleteRemovesRecordAndImages(s: LibraryStore) {
        val a = s.transaction { insert(record()) }
        val b = s.transaction { insert(record(version = "2.0.0")) }
        s.transaction { setImages(a, listOf(image("a.png", "sha-a"))); setImages(b, listOf(image("b.png", "sha-b"))) }
        s.transaction { delete(a) }
        eq(null, s.transaction { byId(a) }, "deleted row")
        eq(emptyList<ImageRecord>(), s.transaction { images(a) }, "deleted images")
        eq(setOf("sha-b"), s.transaction { referencedBlobs() }, "remaining blobs")
        s.transaction { delete(a) } // unknown id: no-op
    }

    private fun referencedBlobsIsTheUnion(s: LibraryStore) {
        eq(emptySet<String>(), s.transaction { referencedBlobs() }, "empty store")
        val a = s.transaction { insert(record()) }
        val b = s.transaction { insert(record(oid = "wf-2")) }
        s.transaction {
            setImages(a, listOf(image("a.png", "sha-a"), image("shared.png", "sha-s")))
            setImages(b, listOf(image("b.png", "sha-b"), image("shared.png", "sha-s")))
        }
        eq(setOf("sha-a", "sha-b", "sha-s"), s.transaction { referencedBlobs() }, "union")
    }

    private fun categoryNameRules(s: LibraryStore) {
        val pizza = s.transaction { createCategory("  Pizza  ") }
        eq(listOf(Category(pizza, "Pizza")), s.transaction { categories() }, "trimmed name")
        throws<CategoryNameException>("case-insensitive duplicate") { s.transaction { createCategory("pIZZA") } }
        throws<CategoryNameException>("reserved") { s.transaction { createCategory("Uncategorized") } }
        throws<CategoryNameException>("reserved any case") { s.transaction { createCategory(" uncategorized ") } }
        throws<CategoryNameException>("blank") { s.transaction { createCategory("   ") } }
        throws<CategoryNameException>("61 chars") { s.transaction { createCategory("x".repeat(61)) } }
        val sixty = s.transaction { createCategory("y".repeat(60)) }
        val bread = s.transaction { createCategory("Bread") }
        eq(listOf("Bread", "Pizza", "y".repeat(60)), s.transaction { categories() }.map { it.name }, "ordered by name")
        throws<CategoryNameException>("rename onto another") { s.transaction { renameCategory(bread, "PIZZA") } }
        throws<CategoryNameException>("rename to reserved") { s.transaction { renameCategory(bread, "UNCATEGORIZED") } }
        s.transaction { renameCategory(pizza, "PIZZA") } // its own name in another case
        s.transaction { renameCategory(sixty, " Soup ") }
        eq(setOf("Bread", "PIZZA", "Soup"), s.transaction { categories() }.map { it.name }.toSet(), "after renames")
        throws<NoSuchElementException>("rename unknown") { s.transaction { renameCategory(pizza + bread + sixty + 1000, "Zed") } }
    }

    private fun categoriesSurviveReplacingAVersion(s: LibraryStore) {
        val c1 = s.transaction { createCategory("One") }
        val c2 = s.transaction { createCategory("Two") }
        val id = s.transaction { insert(record()) }
        s.transaction { setCategories("wf-1", setOf(c1, c2)) }
        s.transaction { replace(id, record(hash = "changed")) }
        eq(setOf(c1, c2), s.transaction { categoriesOf("wf-1") }, "after replace")
        s.transaction { insert(record(version = "2.0.0")) }
        eq(setOf(c1, c2), s.transaction { categoriesOf("wf-1") }, "after a new version")
        eq(mapOf("wf-1" to setOf(c1, c2)), s.transaction { lineageCategories() }, "lineageCategories")
        throws<IllegalArgumentException>("unknown category id") { s.transaction { setCategories("wf-1", setOf(c1 + c2 + 1000)) } }
        eq(setOf(c1, c2), s.transaction { categoriesOf("wf-1") }, "unchanged after refused set")
    }

    private fun deletingTheLastVersionDropsCategoryLinks(s: LibraryStore) {
        val c = s.transaction { createCategory("One") }
        val a = s.transaction { insert(record()) }
        val b = s.transaction { insert(record(version = "2.0.0")) }
        s.transaction { setCategories("wf-1", setOf(c)) }
        s.transaction { delete(a) }
        eq(setOf(c), s.transaction { categoriesOf("wf-1") }, "one version left")
        s.transaction { delete(b) }
        eq(emptySet<Long>(), s.transaction { categoriesOf("wf-1") }, "no version left")
        eq(emptyMap<String, Set<Long>>(), s.transaction { lineageCategories() }, "no lineage links")
        eq(listOf(Category(c, "One")), s.transaction { categories() }, "the category itself stays")
    }

    private fun deleteCategoryDropsLinks(s: LibraryStore) {
        val c1 = s.transaction { createCategory("One") }
        val c2 = s.transaction { createCategory("Two") }
        s.transaction { insert(record()) }
        s.transaction { setCategories("wf-1", setOf(c1, c2)) }
        s.transaction { deleteCategory(c1) }
        eq(setOf(c2), s.transaction { categoriesOf("wf-1") }, "after deleteCategory")
        eq(listOf(Category(c2, "Two")), s.transaction { categories() }, "categories")
        s.transaction { createCategory("One") } // the name is free again
    }

    private fun versionsAndAllMasters(s: LibraryStore) {
        val b = s.transaction { insert(record(version = "2.0.0", at = 2)) }
        val a = s.transaction { insert(record(version = "1.0.0", at = 1)) }
        val other = s.transaction { insert(record(oid = "wf-2", at = 3)) }
        eq(listOf(a, b), s.transaction { versions("wf-1") }.map { it.id }, "versions by import time")
        eq(emptyList<MasterRecord>(), s.transaction { versions("none") }, "unknown lineage")
        eq(listOf(b, a, other).sorted(), s.transaction { allMasters() }.map { it.id }, "allMasters by id")
    }

    private fun summariesAreRecordsMinusSpecs(s: LibraryStore) {
        s.transaction { insert(record(version = "2.0.0", at = 2)); insert(record(version = "1.0.0", at = 1)); insert(record(oid = "wf-2", at = 3)) }
        val all = s.transaction { allMasters() }
        eq(all.map { it.toSummary() }, s.transaction { summaries() }, "summaries")
        eq(all.map { it.toSummary() }, s.read { summaries() }, "summaries on the read path")
        val versions = s.transaction { versions("wf-1") }
        eq(listOf("1.0.0", "2.0.0"), versions.map { it.key.version }, "versions order")
        eq(versions.map { it.toSummary() }, s.transaction { versionSummaries("wf-1") }, "versionSummaries orders like versions")
        eq(versions.map { it.toSummary() }, s.read { versionSummaries("wf-1") }, "versionSummaries on the read path")
        eq(emptyList<MasterSummary>(), s.read { versionSummaries("none") }, "unknown lineage")
    }

    private fun readSeesCommittedRows(s: LibraryStore) {
        val id = s.transaction { insert(record()); createCategory("Dinner") }
        eq(1, s.read { allMasters() }.size, "read allMasters")
        eq(listOf(id), s.read { categories() }.map { it.id }, "read categories")
    }

    private fun throwInsideTransactionRollsBackEverything(s: LibraryStore) {
        val keep = s.transaction { insert(record(oid = "keep")) }
        val c0 = s.transaction { createCategory("Zero") }
        val boom = IllegalStateException("boom")
        val thrown = throws<IllegalStateException>("transaction rethrows") {
            s.transaction {
                val id = insert(record())
                setImages(id, listOf(image("a.png", "sha-a")))
                val c = createCategory("One")
                setCategories("wf-1", setOf(c, c0))
                replace(keep, record(oid = "keep", hash = "changed"))
                setImages(keep, listOf(image("k.png", "sha-k")))
                deleteCategory(c0)
                throw boom
            }
        }
        eq(boom, thrown, "the block's exception")
        eq(null, s.transaction { byKey(record().key) }, "inserted row rolled back")
        eq("h-keep-1.0.0-Draft", s.transaction { byId(keep) }?.contentHash, "replace rolled back")
        eq(emptySet<String>(), s.transaction { referencedBlobs() }, "images rolled back")
        eq(listOf(Category(c0, "Zero")), s.transaction { categories() }, "categories rolled back")
        eq(emptyMap<String, Set<Long>>(), s.transaction { lineageCategories() }, "links rolled back")
        s.transaction { insert(record()) } // the key is free
    }

    private fun deleteThenThrowIsUndone(s: LibraryStore) {
        val c = s.transaction { createCategory("One") }
        val id = s.transaction { insert(record()) }
        s.transaction { setImages(id, listOf(image("a.png", "sha-a"))); setCategories("wf-1", setOf(c)) }
        val before = s.transaction { byId(id) }
        throws<IllegalStateException>("transaction rethrows") { s.transaction { delete(id); throw IllegalStateException("boom") } }
        eq(before, s.transaction { byId(id) }, "record back after a delete that threw")
        eq(listOf("a.png"), s.transaction { images(id) }.map { it.filename }, "images back")
        eq(setOf(c), s.transaction { categoriesOf("wf-1") }, "the lineage's category links back")
        eq(mapOf("wf-1" to setOf(c)), s.transaction { lineageCategories() }, "lineageCategories back")
    }
}
