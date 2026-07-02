package com.example.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "generation_records")
data class GenerationRecord(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val spaceUrl: String,
    val prompt: String,
    val inputImagePath: String? = null,
    val inputVideoPath: String? = null,
    val dateCreated: Long = System.currentTimeMillis(),
    val status: String = "PENDING", // PENDING, GENERATING, COMPLETED, FAILED
    val mediaType: String = "VIDEO", // IMAGE, VIDEO
    val outputPath: String? = null,
    val fileSize: Long = 0,
    val progress: Float = 0f,
    val errorMessage: String? = null
)
