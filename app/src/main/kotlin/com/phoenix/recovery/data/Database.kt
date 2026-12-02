package com.phoenix.recovery.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.Update
import com.phoenix.recovery.core.model.ConfidenceCategory
import com.phoenix.recovery.core.model.Existence
import com.phoenix.recovery.core.model.Integrity
import com.phoenix.recovery.core.model.MediaFormat
import com.phoenix.recovery.core.model.RecoverySource
import kotlinx.coroutines.flow.Flow

class Converters {
    @TypeConverter fun scanType(v: ScanType) = v.name
    @TypeConverter fun scanType(v: String) = ScanType.valueOf(v)
    @TypeConverter fun status(v: SessionStatus) = v.name
    @TypeConverter fun status(v: String) = SessionStatus.valueOf(v)
    @TypeConverter fun location(v: LocationType) = v.name
    @TypeConverter fun location(v: String) = LocationType.valueOf(v)
    @TypeConverter fun source(v: RecoverySource) = v.name
    @TypeConverter fun source(v: String) = RecoverySource.valueOf(v)
    @TypeConverter fun existence(v: Existence) = v.name
    @TypeConverter fun existence(v: String) = Existence.valueOf(v)
    @TypeConverter fun category(v: ConfidenceCategory) = v.name
    @TypeConverter fun category(v: String) = ConfidenceCategory.valueOf(v)
    @TypeConverter fun integrity(v: Integrity) = v.name
    @TypeConverter fun integrity(v: String) = Integrity.valueOf(v)
    @TypeConverter fun format(v: MediaFormat) = v.name
    @TypeConverter fun format(v: String) = MediaFormat.valueOf(v)
}

@Dao
interface SessionDao {
    @Insert suspend fun insert(s: ScanSession): Long
    @Update suspend fun update(s: ScanSession)
    @Query("SELECT * FROM sessions WHERE id = :id") suspend fun get(id: Long): ScanSession?
    @Query("SELECT * FROM sessions WHERE id = :id") fun observe(id: Long): Flow<ScanSession?>
    @Query("SELECT * FROM sessions ORDER BY startedAt DESC") fun observeAll(): Flow<List<ScanSession>>
    @Query("UPDATE sessions SET status = :status, message = :message WHERE id = :id")
    suspend fun setStatus(id: Long, status: SessionStatus, message: String = "")
    @Query("UPDATE sessions SET bytesDone = :done, bytesTotal = :total, filesExamined = :files, checkpoint = :checkpoint, phase = :phase WHERE id = :id")
    suspend fun progress(id: Long, done: Long, total: Long, files: Long, checkpoint: Long, phase: String)
    @Query("UPDATE sessions SET phaseIndex = :phase, checkpoint = 0 WHERE id = :id") suspend fun phaseDone(id: Long, phase: Int)
    /** Sessions whose process died: resumable from their checkpoint. */
    @Query("UPDATE sessions SET status = 'PAUSED', message = 'Interrupted — resume to continue' WHERE status IN ('RUNNING','QUEUED','PAUSE_REQUESTED') AND id NOT IN (:keep)")
    suspend fun markInterrupted(keep: List<Long>)
    @Query("DELETE FROM sessions WHERE id = :id") suspend fun delete(id: Long)
}

@Dao
interface ItemDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertAll(items: List<RecoveredItem>): List<Long>
    @Update suspend fun update(item: RecoveredItem)
    @Query("SELECT * FROM items WHERE id = :id") suspend fun get(id: Long): RecoveredItem?
    @Query("SELECT * FROM items WHERE id = :id") fun observe(id: Long): Flow<RecoveredItem?>
    @Query("SELECT * FROM items WHERE id IN (:ids)") suspend fun getAll(ids: List<Long>): List<RecoveredItem>
    @Query("SELECT * FROM items WHERE sessionId = :sessionId ORDER BY category, length DESC")
    fun observeSession(sessionId: Long): Flow<List<RecoveredItem>>
    @Query("SELECT * FROM items WHERE sessionId = :sessionId") suspend fun forSession(sessionId: Long): List<RecoveredItem>
    @Query("SELECT * FROM items ORDER BY foundAt DESC") fun observeAll(): Flow<List<RecoveredItem>>
    @Query("SELECT COUNT(*) FROM items WHERE sessionId = :sessionId") fun countFlow(sessionId: Long): Flow<Int>
    @Query("SELECT category, COUNT(*) AS n FROM items WHERE sessionId = :sessionId GROUP BY category")
    fun categoryCounts(sessionId: Long): Flow<List<CategoryCount>>
    @Query("SELECT source, COUNT(*) AS n FROM items WHERE sessionId = :sessionId GROUP BY source")
    fun sourceCounts(sessionId: Long): Flow<List<SourceCount>>
    @Query("SELECT existence, COUNT(*) AS n FROM items GROUP BY existence") fun existenceCountsAll(): Flow<List<ExistenceCount>>
    @Query("SELECT category, COUNT(*) AS n FROM items GROUP BY category") fun categoryCountsAll(): Flow<List<CategoryCount>>
    @Query("SELECT * FROM items WHERE sessionId = :sessionId AND locationType = 'IMAGE_RANGE' ORDER BY offset")
    suspend fun rangesBySession(sessionId: Long): List<RecoveredItem>
    @Query("DELETE FROM items WHERE id IN (:ids)") suspend fun delete(ids: List<Long>)
    @Query("UPDATE items SET duplicateGroup = :group WHERE id IN (:ids)") suspend fun setDuplicateGroup(ids: List<Long>, group: Long)
    @Query("UPDATE items SET restoredUri = :uri, restoredAt = :at, restoreVerified = :verified WHERE id = :id")
    suspend fun markRestored(id: Long, uri: String, at: Long, verified: Boolean)
}

@Database(entities = [ScanSession::class, RecoveredItem::class], version = 1, exportSchema = true)
@TypeConverters(Converters::class)
abstract class PhoenixDatabase : RoomDatabase() {
    abstract fun sessions(): SessionDao
    abstract fun items(): ItemDao

    companion object {
        fun create(context: Context): PhoenixDatabase =
            Room.databaseBuilder(context, PhoenixDatabase::class.java, "phoenix.db").build()
    }
}
