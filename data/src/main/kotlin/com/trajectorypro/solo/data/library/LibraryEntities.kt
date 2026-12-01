package com.trajectorypro.solo.data.library

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// The library's tables, in the same solo.db as the engine's (added in schema version 2). No foreign
// keys: RoomLibraryStore removes a version's images and an emptied lineage's category links itself,
// in the same transaction.

@Entity(
    tableName = "master_workflow",
    indices = [Index(value = ["oid", "version", "state"], unique = true)],
)
data class MasterEntity(
    @PrimaryKey(autoGenerate = true) val id: Long,
    val oid: String,
    val version: String,
    val state: String,
    val name: String,
    @ColumnInfo(name = "library_name") val libraryName: String?,
    val description: String?,
    @ColumnInfo(name = "spec_json") val specJson: String,
    @ColumnInfo(name = "content_hash") val contentHash: String,
    /** JSON array of strings. */
    @ColumnInfo(name = "needs_v2_reasons") val needsV2Reasons: String,
    /** JSON array of strings. */
    val warnings: String,
    @ColumnInfo(name = "imported_at") val importedAt: Long,
    @ColumnInfo(name = "source_name") val sourceName: String?,
)

/** [MasterEntity] without `spec_json` and `content_hash`: the listing projection. */
data class MasterSummaryRow(
    val id: Long,
    val oid: String,
    val version: String,
    val state: String,
    val name: String,
    @ColumnInfo(name = "library_name") val libraryName: String?,
    val description: String?,
    @ColumnInfo(name = "needs_v2_reasons") val needsV2Reasons: String,
    val warnings: String,
    @ColumnInfo(name = "imported_at") val importedAt: Long,
    @ColumnInfo(name = "source_name") val sourceName: String?,
)

@Entity(
    tableName = "master_image",
    primaryKeys = ["master_id", "filename"],
    indices = [Index(value = ["sha256"])],
)
data class MasterImageEntity(
    @ColumnInfo(name = "master_id") val masterId: Long,
    val filename: String,
    val mime: String,
    val sha256: String,
    val size: Long,
)

/** The unique index is on the column, which is declared COLLATE NOCASE (Room's `@Index` cannot carry a collation). */
@Entity(tableName = "category", indices = [Index(value = ["name"], unique = true)])
data class CategoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long,
    @ColumnInfo(collate = ColumnInfo.NOCASE) val name: String,
)

@Entity(
    tableName = "lineage_category",
    primaryKeys = ["oid", "category_id"],
    indices = [Index(value = ["category_id"])],
)
data class LineageCategoryEntity(
    val oid: String,
    @ColumnInfo(name = "category_id") val categoryId: Long,
)
