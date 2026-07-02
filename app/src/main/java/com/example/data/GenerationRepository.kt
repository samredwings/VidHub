package com.example.data

import kotlinx.coroutines.flow.Flow

class GenerationRepository(private val dao: GenerationRecordDao) {
    val allRecords: Flow<List<GenerationRecord>> = dao.getAllRecords()

    fun getRecordById(id: Int): Flow<GenerationRecord?> = dao.getRecordById(id)

    suspend fun insertRecord(record: GenerationRecord): Long {
        return dao.insertRecord(record)
    }

    suspend fun updateRecord(record: GenerationRecord) {
        dao.updateRecord(record)
    }

    suspend fun deleteRecord(record: GenerationRecord) {
        dao.deleteRecord(record)
    }

    suspend fun deleteRecordById(id: Int) {
        dao.deleteRecordById(id)
    }
}
