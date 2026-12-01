package com.trajectorypro.solo.data

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import com.trajectorypro.solo.data.library.CategoryEntity
import com.trajectorypro.solo.data.library.LibraryDao
import com.trajectorypro.solo.data.library.LineageCategoryEntity
import com.trajectorypro.solo.data.library.MasterEntity
import com.trajectorypro.solo.data.library.MasterImageEntity
import com.trajectorypro.solo.data.schedule.MasterScheduleChangeEntity
import com.trajectorypro.solo.data.schedule.MasterScheduleEntity
import com.trajectorypro.solo.data.schedule.MasterScheduleItemEntity
import com.trajectorypro.solo.data.schedule.RuntimeScheduleEntity
import com.trajectorypro.solo.data.schedule.RuntimeScheduleItemEntity
import com.trajectorypro.solo.data.schedule.ScheduleDao
import com.trajectorypro.solo.data.schedule.ScheduleEventEntity
import com.trajectorypro.solo.data.schedule.ScheduleHistoryEntity
import com.trajectorypro.solo.data.schedule.ScheduleItemRunEntity
import com.trajectorypro.solo.data.schedule.ScheduleOccurrenceEntity

/** The on-device engine store schema (Room; version 2 adds the library tables, version 3 the History indexes on `runtime_history`, version 4 the scheduling tables, version 5 `step_run.form_values`). [RoomEngineStore] writes the engine tables, [com.trajectorypro.solo.data.library.RoomLibraryStore] the library ones, [com.trajectorypro.solo.data.schedule.RoomScheduleStore] the scheduling ones. */
@Database(
    version = 5,
    entities = [
        InstanceEntity::class, StepEntity::class, TraceEntity::class, HistoryEntity::class, StepRunEntity::class,
        SignatureEntity::class, ControlEventEntity::class, EnvRegistryEntity::class, RuntimeCountersEntity::class,
        StoreCountersEntity::class,
        MasterEntity::class, MasterImageEntity::class, CategoryEntity::class, LineageCategoryEntity::class,
        MasterScheduleEntity::class, MasterScheduleItemEntity::class, MasterScheduleChangeEntity::class,
        RuntimeScheduleEntity::class, RuntimeScheduleItemEntity::class, ScheduleOccurrenceEntity::class,
        ScheduleItemRunEntity::class, ScheduleEventEntity::class, ScheduleHistoryEntity::class,
    ],
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4), AutoMigration(from = 4, to = 5)],
)
@TypeConverters(Converters::class)
abstract class SoloDatabase : RoomDatabase() {
    abstract fun store(): StoreDao
    abstract fun library(): LibraryDao
    abstract fun schedule(): ScheduleDao

    companion object
}

/**
 * Open the database file [name] in the app's database directory, in WAL mode (readers do not wait
 * for the writer). `name = null` builds an in-memory database (tests; SQLite ignores WAL there).
 */
fun SoloDatabase.Companion.open(context: Context, name: String? = "solo.db"): SoloDatabase {
    val builder = if (name == null) {
        Room.inMemoryDatabaseBuilder(context, SoloDatabase::class.java)
    } else {
        Room.databaseBuilder(context, SoloDatabase::class.java, name)
    }
    return builder.setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING).build()
}
