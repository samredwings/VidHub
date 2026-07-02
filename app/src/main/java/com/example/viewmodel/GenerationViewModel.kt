package com.example.viewmodel

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.GenerationRecord
import com.example.data.GenerationRepository
import com.example.network.GradioClient
import com.example.network.PredictionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class GenerationViewModel(private val repository: GenerationRepository) : ViewModel() {

    private val _spaceUrl = MutableStateFlow("https://huggingface.co/spaces/Kijai/HunyuanVideo-wrapper")
    val spaceUrl: StateFlow<String> = _spaceUrl.asStateFlow()

    private val _prompt = MutableStateFlow("An elegant running horse, highly detailed, slow motion")
    val prompt: StateFlow<String> = _prompt.asStateFlow()

    private val _selectedMediaUri = MutableStateFlow<Uri?>(null)
    val selectedMediaUri: StateFlow<Uri?> = _selectedMediaUri.asStateFlow()

    private val _selectedMediaType = MutableStateFlow("IMAGE") // IMAGE, VIDEO
    val selectedMediaType: StateFlow<String> = _selectedMediaType.asStateFlow()

    private val _generating = MutableStateFlow(false)
    val generating: StateFlow<Boolean> = _generating.asStateFlow()

    private val _currentProgress = MutableStateFlow(0f)
    val currentProgress: StateFlow<Float> = _currentProgress.asStateFlow()

    private val _strength = MutableStateFlow(0.75f)
    val strength: StateFlow<Float> = _strength.asStateFlow()

    private val _currentStatusText = MutableStateFlow("Idle")
    val currentStatusText: StateFlow<String> = _currentStatusText.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    val historyList: StateFlow<List<GenerationRecord>> = repository.allRecords
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    fun setSpaceUrl(url: String) {
        _spaceUrl.value = url
    }

    fun setPrompt(text: String) {
        _prompt.value = text
    }

    fun setStrength(value: Float) {
        _strength.value = value
    }

    fun setSelectedMedia(uri: Uri?, type: String) {
        _selectedMediaUri.value = uri
        _selectedMediaType.value = type
    }

    fun clearError() {
        _errorMessage.value = null
    }

    fun generateVideo(context: Context) {
        val currentUrl = _spaceUrl.value.trim()
        val currentPrompt = _prompt.value.trim()
        val currentUri = _selectedMediaUri.value
        val mediaType = _selectedMediaType.value
        val currentStrength = _strength.value

        if (currentUrl.isEmpty()) {
            _errorMessage.value = "Space URL cannot be empty"
            return
        }

        viewModelScope.launch {
            _generating.value = true
            _currentProgress.value = 0.1f
            _errorMessage.value = null
            _currentStatusText.value = "Preparing inputs..."

            // 1. Create DB entry for tracking progress
            var recordId = 0L
            val initialRecord = GenerationRecord(
                spaceUrl = currentUrl,
                prompt = currentPrompt,
                status = "GENERATING",
                mediaType = mediaType,
                progress = 0.1f
            )

            withContext(Dispatchers.IO) {
                recordId = repository.insertRecord(initialRecord)
            }

            try {
                var uploadedPath: String? = null
                
                // 2. Upload file if selected
                if (currentUri != null) {
                    _currentStatusText.value = "Processing & uploading input media..."
                    _currentProgress.value = 0.2f
                    
                    val cachedFile = withContext(Dispatchers.IO) {
                        GradioClient.copyUriToCache(context, currentUri)
                    }

                    if (cachedFile != null && cachedFile.exists()) {
                        uploadedPath = withContext(Dispatchers.IO) {
                            GradioClient.uploadFile(currentUrl, cachedFile)
                        }
                        
                        // Delete cached file since upload finished
                        try {
                            cachedFile.delete()
                        } catch (e: Exception) {
                            Log.e("GenerationViewModel", "Failed to delete temp file", e)
                        }

                        if (uploadedPath == null) {
                            throw Exception("Failed to upload local file to Gradio server.")
                        }
                        
                        // Update record in database to store local input path (optional/info)
                        val updatedInputRecord = initialRecord.copy(
                            id = recordId.toInt(),
                            inputImagePath = if (mediaType == "IMAGE") currentUri.toString() else null,
                            inputVideoPath = if (mediaType == "VIDEO") currentUri.toString() else null,
                            progress = 0.3f
                        )
                        withContext(Dispatchers.IO) {
                            repository.updateRecord(updatedInputRecord)
                        }
                    }
                }

                _currentStatusText.value = "Submitting to Space & generating video (this might take a few minutes)..."
                _currentProgress.value = 0.4f

                // 3. Trigger Gradio predict (supports fallback queue poll)
                val result = withContext(Dispatchers.IO) {
                    GradioClient.predict(
                        spaceUrl = currentUrl,
                        prompt = currentPrompt,
                        uploadedFilePath = uploadedPath,
                        mediaType = mediaType,
                        strength = currentStrength
                    )
                }

                when (result) {
                    is PredictionResult.Success -> {
                        _currentStatusText.value = "Downloading generated video/image..."
                        _currentProgress.value = 0.8f

                        // Prepare local destination directory
                        val galleryDir = File(context.getExternalFilesDir(null), "gradio_gallery")
                        if (!galleryDir.exists()) {
                            galleryDir.mkdirs()
                        }

                        // Extract file format from url
                        val fileExt = if (result.mediaUrl.lowercase().contains(".mp4")) "mp4" 
                                      else if (result.mediaUrl.lowercase().contains(".png")) "png"
                                      else if (result.mediaUrl.lowercase().contains(".gif")) "gif"
                                      else "mp4"

                        val localFile = File(galleryDir, "gradio_output_${System.currentTimeMillis()}.$fileExt")

                        val downloadSuccess = withContext(Dispatchers.IO) {
                            GradioClient.downloadFile(result.mediaUrl, localFile) { progress ->
                                _currentProgress.value = 0.8f + (progress * 0.15f)
                            }
                        }

                        if (downloadSuccess && localFile.exists()) {
                            val finalRecord = GenerationRecord(
                                id = recordId.toInt(),
                                spaceUrl = currentUrl,
                                prompt = currentPrompt,
                                inputImagePath = if (mediaType == "IMAGE") currentUri?.toString() else null,
                                inputVideoPath = if (mediaType == "VIDEO") currentUri?.toString() else null,
                                status = "COMPLETED",
                                mediaType = if (fileExt == "mp4" || fileExt == "gif") "VIDEO" else "IMAGE",
                                outputPath = localFile.absolutePath,
                                fileSize = localFile.length(),
                                progress = 1.0f
                            )

                            withContext(Dispatchers.IO) {
                                repository.updateRecord(finalRecord)
                            }
                            _currentProgress.value = 1.0f
                            _currentStatusText.value = "Generation completed successfully!"
                        } else {
                            throw Exception("Failed to download result file.")
                        }
                    }
                    is PredictionResult.Error -> {
                        throw Exception(result.message)
                    }
                }

            } catch (e: Exception) {
                val errorMsg = e.localizedMessage ?: "Unknown error occurred"
                Log.e("GenerationViewModel", "Generation failed", e)
                _errorMessage.value = errorMsg
                _currentStatusText.value = "Failed"

                val failedRecord = GenerationRecord(
                    id = recordId.toInt(),
                    spaceUrl = currentUrl,
                    prompt = currentPrompt,
                    inputImagePath = if (mediaType == "IMAGE") currentUri?.toString() else null,
                    inputVideoPath = if (mediaType == "VIDEO") currentUri?.toString() else null,
                    status = "FAILED",
                    mediaType = mediaType,
                    errorMessage = errorMsg,
                    progress = 0f
                )

                withContext(Dispatchers.IO) {
                    repository.updateRecord(failedRecord)
                }
            } finally {
                _generating.value = false
            }
        }
    }

    fun deleteRecord(record: GenerationRecord) {
        viewModelScope.launch(Dispatchers.IO) {
            // Delete output file if exists
            record.outputPath?.let { path ->
                val file = File(path)
                if (file.exists()) {
                    file.delete()
                }
            }
            repository.deleteRecord(record)
        }
    }
}

class GenerationViewModelFactory(private val repository: GenerationRepository) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(GenerationViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return GenerationViewModel(repository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
