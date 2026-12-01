package com.trajectorypro.solo.library.store

import com.trajectorypro.solo.library.pkg.EntryKey

/**
 * One stored workflow version. [specJson] is the root workflow JSON exactly as stored (compact),
 * [contentHash] the SHA-256 of its canonical form (`contentHash(root)`), used for the identical check.
 * [needsV2Reasons] is `CapabilityCheck`'s reasons (empty when v1 can run it); [warnings] holds the
 * parse and validation warnings shown on import. [importedAt] is epoch ms.
 */
data class MasterRecord(
    val id: Long,
    val key: EntryKey,
    val name: String,
    val libraryName: String?,
    val description: String?,
    val specJson: String,
    val contentHash: String,
    val needsV2Reasons: List<String>,
    val warnings: List<String>,
    val importedAt: Long,
    val sourceName: String?,
)

/**
 * [MasterRecord] without [MasterRecord.specJson] (up to 768 KiB) and [MasterRecord.contentHash]: what listings
 * need. Loaded through [LibraryTx.summaries] / [LibraryTx.versionSummaries].
 */
data class MasterSummary(
    val id: Long,
    val key: EntryKey,
    val name: String,
    val libraryName: String?,
    val description: String?,
    val needsV2Reasons: List<String>,
    val warnings: List<String>,
    val importedAt: Long,
    val sourceName: String?,
)

fun MasterRecord.toSummary() = MasterSummary(id, key, name, libraryName, description, needsV2Reasons, warnings, importedAt, sourceName)

/** One image a stored version uses: its bare [filename] maps to the content-addressed blob [sha256]. */
data class ImageRecord(val masterId: Long, val filename: String, val mime: String, val sha256: String, val size: Long)

/** A user category; categories attach to a lineage (`oid`), not to one version (L9). */
data class Category(val id: Long, val name: String)

/** [LibraryTx.insert] of a key that is already stored. */
class DuplicateEntryException(val key: EntryKey) : RuntimeException("duplicate library entry $key")

/** A category name that is empty, longer than 60, reserved (`Uncategorized`) or already taken case-insensitively. */
class CategoryNameException(val name: String, message: String) : IllegalArgumentException(message)
