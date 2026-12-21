package com.example.data

import android.content.Context
import android.util.Log
import com.example.data.tdlib.TdlibAuthManager
import com.example.model.DownloadStatus
import com.example.model.DownloadTask
import com.example.model.LocalDownloadedFile
import com.example.model.TelegramMediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import org.drinkless.tdlib.TdApi
import java.util.UUID

class BatchDownloadManager(
    private val context: Context,
    private val td: TdlibAuthManager? = null
) {

    private val scope = CoroutineScope(Dispatchers.IO + Job())

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    private val _completedFiles = MutableStateFlow<List<LocalDownloadedFile>>(emptyList())
    val completedFiles: StateFlow<List<LocalDownloadedFile>> = _completedFiles.asStateFlow()

    private val activeJobs = mutableMapOf<String, Job>()
    private val downloadFolder = File(context.filesDir, "telegram_downloads").apply {
        if (!exists()) mkdirs()
    }

    init {
        // Load any existing files in folder
        loadExistingFiles()
    }

    private fun loadExistingFiles() {
        val files = downloadFolder.listFiles() ?: return
        val list = files.map { f ->
            val ext = f.extension.lowercase()
            val type = when (ext) {
                "mp4", "mkv" -> com.example.model.MediaType.VIDEO
                "jpg", "jpeg", "png", "webp" -> com.example.model.MediaType.PHOTO
                "mp3", "wav", "flac" -> com.example.model.MediaType.AUDIO
                "apk" -> com.example.model.MediaType.APK
                "zip", "rar", "7z" -> com.example.model.MediaType.ARCHIVE
                else -> com.example.model.MediaType.DOCUMENT
            }
            LocalDownloadedFile(
                id = f.name,
                fileName = f.name,
                originalGroupName = "Telegram Vault",
                mediaType = type,
                sizeBytes = f.length().coerceAtLeast(1024L),
                downloadedAt = f.lastModified(),
                filePath = f.absolutePath,
                mimeType = when (type) {
                    com.example.model.MediaType.VIDEO -> "video/mp4"
                    com.example.model.MediaType.PHOTO -> "image/jpeg"
                    com.example.model.MediaType.AUDIO -> "audio/mpeg"
                    com.example.model.MediaType.APK -> "application/vnd.android.package-archive"
                    com.example.model.MediaType.ARCHIVE -> "application/zip"
                    com.example.model.MediaType.DOCUMENT -> "application/pdf"
                    else -> "*/*"
                }
            )
        }
        _completedFiles.value = list
    }

    fun enqueueDownloads(items: List<TelegramMediaItem>) {
        val newTasks = items.map { item ->
            DownloadTask(
                id = UUID.randomUUID().toString(),
                mediaItem = item,
                progress = 0f,
                downloadedBytes = 0L,
                totalBytes = item.sizeBytes,
                status = DownloadStatus.PENDING
            )
        }
        _tasks.value = _tasks.value + newTasks

        processNextPendingTasks()
    }

    private fun processNextPendingTasks() {
        val currentTasks = _tasks.value
        val downloadingCount = currentTasks.count { it.status == DownloadStatus.DOWNLOADING }
        val maxConcurrent = 3

        if (downloadingCount >= maxConcurrent) return

        val slotsAvailable = maxConcurrent - downloadingCount
        val pending = currentTasks.filter { it.status == DownloadStatus.PENDING }.take(slotsAvailable)

        pending.forEach { task ->
            startDownloadJob(task.id)
        }
    }

    private fun startDownloadJob(taskId: String) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        if (task.status == DownloadStatus.DOWNLOADING) return

        updateTask(taskId) { it.copy(status = DownloadStatus.DOWNLOADING) }

        val job = scope.launch {
            try {
                val media = task.mediaItem
                val manager = td
                val fileId = media.tdFileId
                if (manager == null || fileId == null) {
                    throw IllegalStateException("This file has no Telegram source. Sign in with your phone to download real files.")
                }
                val targetFile = downloadFromTelegram(taskId, media, manager, fileId)
                val size = targetFile.length()

                updateTask(taskId) {
                    it.copy(
                        progress = 1f,
                        downloadedBytes = size,
                        totalBytes = size,
                        speedBytesPerSec = 0L,
                        status = DownloadStatus.COMPLETED,
                        completedAt = System.currentTimeMillis(),
                        localFilePath = targetFile.absolutePath
                    )
                }

                val localFile = LocalDownloadedFile(
                    id = targetFile.name,
                    fileName = targetFile.name,
                    originalGroupName = media.groupName,
                    mediaType = media.mediaType,
                    sizeBytes = size,
                    downloadedAt = System.currentTimeMillis(),
                    filePath = targetFile.absolutePath,
                    mimeType = media.mimeType
                )
                _completedFiles.value = listOf(localFile) + _completedFiles.value.filterNot { it.id == localFile.id }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("BatchDownloadManager", "Download error", e)
                updateTask(taskId) {
                    it.copy(
                        status = DownloadStatus.FAILED,
                        speedBytesPerSec = 0L,
                        error = e.localizedMessage ?: "Download failed"
                    )
                }
            } finally {
                activeJobs.remove(taskId)
                processNextPendingTasks()
            }
        }

        activeJobs[taskId] = job
    }

    /** Downloads through TDLib (resuming a partial download if there is one) and moves the result into the downloads folder. */
    private suspend fun downloadFromTelegram(
        taskId: String,
        media: TelegramMediaItem,
        manager: TdlibAuthManager,
        fileId: Int
    ): File = kotlinx.coroutines.coroutineScope {
        var lastTime = System.currentTimeMillis()
        var lastBytes = 0L
        val progressJob = launch {
            manager.fileUpdates.filter { it.id == fileId }.collect { f ->
                val total = if (f.size > 0) f.size else f.expectedSize
                val done = f.local?.downloadedSize ?: 0L
                val now = System.currentTimeMillis()
                if (now - lastTime >= 400 && total > 0) {
                    val speed = ((done - lastBytes).coerceAtLeast(0L) * 1000L) / (now - lastTime).coerceAtLeast(1L)
                    lastTime = now
                    lastBytes = done
                    updateTask(taskId) {
                        it.copy(
                            progress = (done.toFloat() / total.toFloat()).coerceIn(0f, 1f),
                            downloadedBytes = done,
                            totalBytes = total,
                            speedBytesPerSec = speed
                        )
                    }
                }
            }
        }
        try {
            val request = TdApi.DownloadFile()
            request.fileId = fileId
            request.priority = 16
            request.offset = 0L
            request.limit = 0L
            request.synchronous = true
            val result = try {
                manager.call(request)
            } catch (e: CancellationException) {
                // Paused or cancelled: tell TDLib to stop, keeping the partial file for resuming.
                scope.launch {
                    try {
                        val cancel = TdApi.CancelDownloadFile()
                        cancel.fileId = fileId
                        cancel.onlyIfPending = false
                        manager.call(cancel)
                    } catch (_: Exception) {
                    }
                }
                throw e
            }
            val path = result.local?.path.orEmpty()
            if (result.local?.isDownloadingCompleted != true || path.isEmpty()) {
                throw IllegalStateException("Telegram didn't finish sending this file.")
            }
            val source = File(path)
            val target = uniqueTarget(media.fileName)
            source.copyTo(target, overwrite = false)
            try {
                val delete = TdApi.DeleteFile()
                delete.fileId = fileId
                manager.call(delete) // don't keep two copies on the phone
            } catch (_: Exception) {
            }
            target
        } finally {
            progressJob.cancel()
        }
    }

    private fun uniqueTarget(rawName: String): File {
        val safe = rawName.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().ifBlank { "file" }
        var candidate = File(downloadFolder, safe)
        if (!candidate.exists()) return candidate
        val dot = safe.lastIndexOf('.')
        val base = if (dot > 0) safe.substring(0, dot) else safe
        val ext = if (dot > 0) safe.substring(dot) else ""
        var n = 1
        while (candidate.exists()) {
            candidate = File(downloadFolder, "$base ($n)$ext")
            n++
        }
        return candidate
    }

    fun pauseTask(taskId: String) {
        activeJobs[taskId]?.cancel()
        activeJobs.remove(taskId)
        updateTask(taskId) { it.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L) }
        processNextPendingTasks()
    }

    fun resumeTask(taskId: String) {
        val task = _tasks.value.find { it.id == taskId } ?: return
        if (task.status == DownloadStatus.PAUSED || task.status == DownloadStatus.FAILED) {
            updateTask(taskId) { it.copy(status = DownloadStatus.PENDING) }
            processNextPendingTasks()
        }
    }

    fun cancelTask(taskId: String) {
        activeJobs[taskId]?.cancel()
        activeJobs.remove(taskId)
        _tasks.value = _tasks.value.filterNot { it.id == taskId }
        processNextPendingTasks()
    }

    fun pauseAll() {
        _tasks.value.filter { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.PENDING }
            .forEach { pauseTask(it.id) }
    }

    fun resumeAll() {
        _tasks.value.filter { it.status == DownloadStatus.PAUSED }
            .forEach { resumeTask(it.id) }
    }

    fun clearCompleted() {
        _tasks.value = _tasks.value.filterNot { it.status == DownloadStatus.COMPLETED }
    }

    fun deleteDownloadedFile(fileId: String) {
        val file = _completedFiles.value.find { it.id == fileId }
        if (file != null) {
            try {
                File(file.filePath).delete()
            } catch (_: Exception) {}
            _completedFiles.value = _completedFiles.value.filterNot { it.id == fileId }
        }
    }

    private fun updateTask(taskId: String, transform: (DownloadTask) -> DownloadTask) {
        _tasks.value = _tasks.value.map {
            if (it.id == taskId) transform(it) else it
        }
    }
}
