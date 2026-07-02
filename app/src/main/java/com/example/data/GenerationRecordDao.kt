package com.example.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface GenerationRecordDao {
    @Query("SELECT * FROM generation_records ORDER BY dateCreated DESC")
    fun getAllRecords(): Flow<List<GenerationRecord>>

    @Query("SELECT * FROM generation_records WHERE id = :id")
    fun getRecordById(id: Int): Flow<GenerationRecord?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRecord(record: GenerationRecord): Long

    @Update
    suspend fun updateRecord(record: GenerationRecord)

    @Delete
    suspend fun deleteRecord(record: GenerationRecord)

    @Query("DELETE FROM generation_records WHERE id = :id")
    suspend fun deleteRecordById(id: Int)
}
