package com.trajectorypro.solo.data.library

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

/** Blocking queries behind [RoomLibraryStore]. Callers run them off the main thread. */
@Dao
interface LibraryDao {
    /** ABORT: a duplicate (oid, version, state) throws SQLiteConstraintException. Returns the new row id. */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertMaster(e: MasterEntity): Long

    @Update(onConflict = OnConflictStrategy.ABORT)
    fun updateMaster(e: MasterEntity): Int

    @Query("SELECT * FROM master_workflow WHERE oid = :oid AND version = :version AND state = :state")
    fun masterByKey(oid: String, version: String, state: String): MasterEntity?

    @Query("SELECT * FROM master_workflow WHERE id = :id")
    fun masterById(id: Long): MasterEntity?

    @Query("SELECT * FROM master_workflow WHERE oid = :oid ORDER BY imported_at, id")
    fun versions(oid: String): List<MasterEntity>

    @Query(
        "SELECT id, oid, version, state, name, library_name, description, needs_v2_reasons, warnings, imported_at, source_name " +
            "FROM master_workflow WHERE oid = :oid ORDER BY imported_at, id",
    )
    fun versionSummaries(oid: String): List<MasterSummaryRow>

    @Query(
        "SELECT id, oid, version, state, name, library_name, description, needs_v2_reasons, warnings, imported_at, source_name " +
            "FROM master_workflow ORDER BY id",
    )
    fun summaries(): List<MasterSummaryRow>

    @Query("SELECT * FROM master_workflow ORDER BY id")
    fun allMasters(): List<MasterEntity>

    @Query("DELETE FROM master_workflow WHERE id = :id")
    fun deleteMaster(id: Long)

    @Query("SELECT COUNT(*) FROM master_workflow WHERE oid = :oid")
    fun versionCount(oid: String): Int

    @Query("SELECT * FROM master_image WHERE master_id = :masterId ORDER BY filename")
    fun images(masterId: Long): List<MasterImageEntity>

    @Query("DELETE FROM master_image WHERE master_id = :masterId")
    fun deleteImages(masterId: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertImages(images: List<MasterImageEntity>)

    @Query("SELECT DISTINCT sha256 FROM master_image")
    fun referencedBlobs(): List<String>

    @Query("SELECT * FROM category")
    fun categories(): List<CategoryEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertCategory(e: CategoryEntity): Long

    @Query("UPDATE category SET name = :name WHERE id = :id")
    fun renameCategory(id: Long, name: String): Int

    @Query("DELETE FROM category WHERE id = :id")
    fun deleteCategory(id: Long)

    @Query("DELETE FROM lineage_category WHERE category_id = :categoryId")
    fun deleteLinksOfCategory(categoryId: Long)

    @Query("SELECT category_id FROM lineage_category WHERE oid = :oid")
    fun categoriesOf(oid: String): List<Long>

    @Query("DELETE FROM lineage_category WHERE oid = :oid")
    fun deleteLinksOfLineage(oid: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertLinks(links: List<LineageCategoryEntity>)

    @Query("SELECT * FROM lineage_category")
    fun allLinks(): List<LineageCategoryEntity>
}
