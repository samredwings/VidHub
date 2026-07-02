package com.example.network

import android.content.Context
import android.net.Uri
import android.util.Log
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

object GradioClient {
    private const val TAG = "GradioClient"

    private val client = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.MINUTES) // Long timeout for video generation
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    /**
     * Normalizes a Hugging Face Space URL or raw string to a direct Gradio endpoint.
     */
    fun normalizeUrl(inputUrl: String): String {
        var url = inputUrl.trim()
        if (url.isEmpty()) return ""

        // Protocol handling
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://$url"
        }

        // Parse huggingface.co spaces URLs
        // Format: https://huggingface.co/spaces/org-name/space-name
        val hfSpaceRegex = Regex("https?://(www\\.)?huggingface\\.co/spaces/([^/]+)/([^/]+)/?")
        val matchResult = hfSpaceRegex.find(url)
        if (matchResult != null) {
            val org = matchResult.groupValues[2]
            val name = matchResult.groupValues[3]
            return "https://$org-$name.hf.space".lowercase()
        }

        // Parse org/name format directly, e.g. stabilityai/stable-video-diffusion
        val cleanUrl = url.substringAfter("https://").substringAfter("http://")
        if (!cleanUrl.contains(".") && cleanUrl.contains("/")) {
            val parts = cleanUrl.split("/")
            if (parts.size == 2) {
                return "https://${parts[0]}-${parts[1]}.hf.space".lowercase()
            }
        }

        // Clean trailing slashes
        if (url.endsWith("/")) {
            url = url.substring(0, url.length - 1)
        }

        return url
    }

    /**
     * Uploads a local file to the Gradio /upload endpoint.
     * Returns the remote temp path of the file on the Gradio server.
     */
    suspend fun uploadFile(spaceUrl: String, file: File): String? {
        val normalizedBase = normalizeUrl(spaceUrl)
        val uploadUrl = "$normalizedBase/upload"
        Log.d(TAG, "Uploading file ${file.name} to $uploadUrl")

        val requestBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "files",
                file.name,
                file.asRequestBody("application/octet-stream".toMediaTypeOrNull())
            )
            .build()

        val request = Request.Builder()
            .url(uploadUrl)
            .post(requestBody)
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.e(TAG, "Upload failed with status code: ${response.code}")
                    return null
                }
                val bodyStr = response.body?.string() ?: return null
                Log.d(TAG, "Upload response: $bodyStr")
                val jsonArray = JSONArray(bodyStr)
                if (jsonArray.length() > 0) {
                    val firstItem = jsonArray.get(0)
                    if (firstItem is String) {
                        firstItem
                    } else if (firstItem is JSONObject) {
                        firstItem.optString("path", firstItem.optString("name", ""))
                    } else {
                        null
                    }
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error uploading file", e)
            null
        }
    }

    /**
     * Executes the /api/predict call synchronously or via SSE/queue if required.
     * Maps user inputs (prompt, uploaded inputs) to the appropriate payload structure.
     */
    suspend fun predict(
        spaceUrl: String,
        prompt: String,
        uploadedFilePath: String?,
        mediaType: String,
        strength: Float? = null,
        fnIndex: Int = 0
    ): PredictionResult {
        val normalizedBase = normalizeUrl(spaceUrl)
        
        // Let's first try direct /api/predict
        val predictUrl = "$normalizedBase/api/predict"
        Log.d(TAG, "Sending predict request to $predictUrl")

        // Build request payload data
        // For video generator spaces, there is usually:
        // - A text prompt (String)
        // - An input image/video object (Gradio file structure if uploaded)
        // - Some optional parameter sliders (which we can leave out or default, or let users customize)
        val dataArray = JSONArray()
        
        // Detect and build file structure if there is an uploaded file
        val fileObject = if (uploadedFilePath != null) {
            JSONObject().apply {
                put("path", uploadedFilePath)
                put("meta", JSONObject().apply {
                    put("_type", "gradio.FileData")
                })
            }
        } else {
            null
        }

        // We construct a flexible payload that is highly compatible.
        // We will put the prompt and the file in both popular orderings (e.g. Prompt first, File second; or File first, Prompt second)
        // Or we let the UI configure the ordering. Let's make it highly adaptable.
        // Usually, the Gradio spaces take:
        // Case A (Image-to-Video): [Image File, Prompt, optional params...]
        // Case B (Text-to-Video): [Prompt, optional params...]
        // Case C (Generic): We append both!
        // To be safe, we can construct the data array based on the scenario:
        if (fileObject != null) {
            // Put file first, then prompt
            dataArray.put(fileObject)
            dataArray.put(prompt)
            if (strength != null) {
                dataArray.put(strength.toDouble())
            }
        } else {
            dataArray.put(prompt)
        }

        val requestBodyObj = JSONObject().apply {
            put("data", dataArray)
            put("fn_index", fnIndex)
        }

        val requestBody = requestBodyObj.toString().toRequestBody("application/json".toMediaTypeOrNull())
        val request = Request.Builder()
            .url(predictUrl)
            .post(requestBody)
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string() ?: ""
                Log.d(TAG, "Predict response status: ${response.code}, body: $bodyStr")
                
                if (response.isSuccessful && bodyStr.isNotEmpty()) {
                    val resObj = JSONObject(bodyStr)
                    val resultMediaUrl = findMediaUrlInJson(resObj, normalizedBase)
                    if (resultMediaUrl != null) {
                        return PredictionResult.Success(resultMediaUrl)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Direct predict request failed, trying queue protocol...", e)
        }

        // Fallback: Hugging Face Spaces often require queue system (using SSE)
        // 1. POST /api/queue/join
        // 2. Poll/SSE /api/queue/data
        return tryJoinQueueAndPoll(normalizedBase, requestBodyObj, fnIndex)
    }

    private fun tryJoinQueueAndPoll(normalizedBase: String, requestBodyObj: JSONObject, fnIndex: Int): PredictionResult {
        val queueJoinUrl = "$normalizedBase/api/queue/join"
        Log.d(TAG, "Joining queue at $queueJoinUrl")

        val sessionHash = UUID.randomUUID().toString().substring(0, 10)
        val queuePayload = JSONObject(requestBodyObj.toString()).apply {
            put("session_hash", sessionHash)
            put("fn_index", fnIndex)
            put("trigger_id", 0)
        }

        val requestBody = queuePayload.toString().toRequestBody("application/json".toMediaTypeOrNull())
        val request = Request.Builder()
            .url(queueJoinUrl)
            .post(requestBody)
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string() ?: ""
                Log.d(TAG, "Queue Join response: $bodyStr")
                if (!response.isSuccessful || bodyStr.isEmpty()) {
                    return PredictionResult.Error("Failed to join generation queue: Code ${response.code}")
                }
            }
        } catch (e: Exception) {
            return PredictionResult.Error("Failed to connect to queue: ${e.localizedMessage}")
        }

        // Start polling or reading the SSE stream from /api/queue/data
        val queueDataUrl = "$normalizedBase/api/queue/data?session_hash=$sessionHash"
        Log.d(TAG, "Reading queue updates from $queueDataUrl")

        val sseRequest = Request.Builder()
            .url(queueDataUrl)
            .get()
            .build()

        try {
            client.newCall(sseRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    return PredictionResult.Error("Failed to read queue updates: Code ${response.code}")
                }
                
                val reader = response.body?.charStream()?.buffered() ?: return PredictionResult.Error("Empty response stream")
                var line: String?
                
                // Read lines from SSE stream
                while (reader.readLine().also { line = it } != null) {
                    val cleanLine = line?.trim() ?: continue
                    Log.d(TAG, "SSE: $cleanLine")
                    if (cleanLine.startsWith("data:")) {
                        val dataStr = cleanLine.substringAfter("data:").trim()
                        if (dataStr.isEmpty()) continue
                        
                        val dataObj = JSONObject(dataStr)
                        val msgType = dataObj.optString("msg")
                        
                        if (msgType == "process_completed") {
                            val success = dataObj.optBoolean("success", true)
                            if (success) {
                                val outputObj = dataObj.optJSONObject("output")
                                if (outputObj != null) {
                                    val mediaUrl = findMediaUrlInJson(outputObj, normalizedBase)
                                    if (mediaUrl != null) {
                                        return PredictionResult.Success(mediaUrl)
                                    }
                                }
                            } else {
                                val errorMsg = dataObj.optJSONObject("output")?.optString("error") ?: "Unknown Gradio error"
                                return PredictionResult.Error(errorMsg)
                            }
                        } else if (msgType == "process_generating") {
                            // Can be parsed for progress if available
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in queue poll", e)
            return PredictionResult.Error("Connection aborted: ${e.localizedMessage}")
        }

        return PredictionResult.Error("Stream completed without output media")
    }

    /**
     * Recursively traverses a JSON structure to find any media urls or paths.
     */
    private fun findMediaUrlInJson(jsonObj: JSONObject, baseHost: String): String? {
        // Look at the direct keys first
        val keys = jsonObj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = jsonObj.get(key)
            
            if (value is String) {
                if (isMediaFile(value)) {
                    return formatMediaUrl(value, baseHost)
                }
            } else if (value is JSONObject) {
                // If it's a Gradio FileData object
                val path = value.optString("path")
                val url = value.optString("url")
                if (path.isNotEmpty() && isMediaFile(path)) {
                    return formatMediaUrl(path, baseHost)
                }
                if (url.isNotEmpty() && isMediaFile(url)) {
                    return formatMediaUrl(url, baseHost)
                }
                // Recurse
                val found = findMediaUrlInJson(value, baseHost)
                if (found != null) return found
            } else if (value is JSONArray) {
                val found = findMediaUrlInArray(value, baseHost)
                if (found != null) return found
            }
        }
        return null
    }

    private fun findMediaUrlInArray(jsonArray: JSONArray, baseHost: String): String? {
        for (i in 0 until jsonArray.length()) {
            val item = jsonArray.get(i)
            if (item is String) {
                if (isMediaFile(item)) {
                    return formatMediaUrl(item, baseHost)
                }
            } else if (item is JSONObject) {
                val found = findMediaUrlInJson(item, baseHost)
                if (found != null) return found
            } else if (item is JSONArray) {
                val found = findMediaUrlInArray(item, baseHost)
                if (found != null) return found
            }
        }
        return null
    }

    private fun isMediaFile(path: String): Boolean {
        val lower = path.lowercase()
        return lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".gif") ||
               lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
               lower.endsWith(".webp") || lower.contains("/file=") || lower.contains("gradio.FileData")
    }

    private fun formatMediaUrl(path: String, baseHost: String): String {
        if (path.startsWith("http://") || path.startsWith("https://")) {
            return path
        }
        // If it starts with file/ or tmp/, it is a relative file endpoint in Gradio
        // File url should be: https://host/file=tmp/xxx
        val cleanPath = if (path.startsWith("/")) path.substring(1) else path
        return "$baseHost/file=$cleanPath"
    }

    /**
     * Downloads a file from a URL to a local destination.
     */
    suspend fun downloadFile(url: String, outputFile: File, onProgress: (Float) -> Unit = {}): Boolean {
        Log.d(TAG, "Downloading $url to ${outputFile.absolutePath}")
        val request = Request.Builder().url(url).build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.e(TAG, "Download failed with status: ${response.code}")
                    return false
                }
                val body = response.body ?: return false
                val totalBytes = body.contentLength()
                
                body.byteStream().use { inputStream ->
                    FileOutputStream(outputFile).use { outputStream ->
                        val buffer = ByteArray(8192)
                        var bytesRead: Int
                        var totalRead = 0L
                        
                        while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                            outputStream.write(buffer, 0, bytesRead)
                            totalRead += bytesRead
                            if (totalBytes > 0) {
                                onProgress(totalRead.toFloat() / totalBytes)
                            }
                        }
                    }
                }
                Log.d(TAG, "Download completed: ${outputFile.length()} bytes saved")
                true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error downloading file", e)
            false
        }
    }

    /**
     * Copies a Uri content from context resolver to a local cache file.
     */
    fun copyUriToCache(context: Context, uri: Uri): File? {
        return try {
            val contentResolver = context.contentResolver
            val mimeType = contentResolver.getType(uri) ?: "application/octet-stream"
            val ext = when {
                mimeType.contains("video/mp4") -> "mp4"
                mimeType.contains("image/png") -> "png"
                mimeType.contains("image/jpeg") -> "jpg"
                mimeType.contains("image/webp") -> "webp"
                else -> "bin"
            }
            
            val tempFile = File(context.cacheDir, "input_media_${System.currentTimeMillis()}.$ext")
            contentResolver.openInputStream(uri)?.use { inputStream ->
                FileOutputStream(tempFile).use { outputStream ->
                    inputStream.copyTo(outputStream)
                }
            }
            tempFile
        } catch (e: Exception) {
            Log.e(TAG, "Error copying Uri to cache", e)
            null
        }
    }
}

sealed class PredictionResult {
    data class Success(val mediaUrl: String) : PredictionResult()
    data class Error(val message: String) : PredictionResult()
}
