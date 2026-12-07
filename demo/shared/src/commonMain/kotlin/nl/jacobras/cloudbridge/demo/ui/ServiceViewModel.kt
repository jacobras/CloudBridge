package nl.jacobras.cloudbridge.demo.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import co.touchlab.kermit.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.buffered
import kotlinx.io.readByteArray
import kotlinx.io.readString
import nl.jacobras.cloudbridge.CloudBridgeException
import nl.jacobras.cloudbridge.CloudService
import nl.jacobras.cloudbridge.batch.BatchBinaryUploadCloudService
import nl.jacobras.cloudbridge.batch.BatchBinaryUploadEntry
import nl.jacobras.cloudbridge.batch.BatchTextUploadCloudService
import nl.jacobras.cloudbridge.batch.BatchTextUploadEntry
import nl.jacobras.cloudbridge.batch.BatchUploadProgress
import nl.jacobras.cloudbridge.batch.BatchUploadResult
import nl.jacobras.cloudbridge.delta.DeltaCloudService
import nl.jacobras.cloudbridge.delta.DeltaCursor
import nl.jacobras.cloudbridge.delta.DeltaResult
import nl.jacobras.cloudbridge.model.CloudFile
import nl.jacobras.cloudbridge.model.CloudFolder
import nl.jacobras.cloudbridge.model.CloudItem
import nl.jacobras.cloudbridge.model.CloudItemId
import nl.jacobras.cloudbridge.model.FolderPath
import nl.jacobras.cloudbridge.model.ListCursor
import nl.jacobras.cloudbridge.model.asFilePath
import nl.jacobras.cloudbridge.model.asFolderPath
import org.jetbrains.compose.resources.decodeToImageBitmap

internal class ServiceViewModel(
    private val service: CloudService
) : ViewModel() {
    val path: StateFlow<FolderPath>
        field = MutableStateFlow("".asFolderPath())
    val files: StateFlow<List<CloudItem>>
        field = MutableStateFlow(emptyList())
    val error: StateFlow<String>
        field = MutableStateFlow("")

    val selectedItem: StateFlow<CloudItem?>
        field = MutableStateFlow(null)
    val content: StateFlow<FileContent>
        field = MutableStateFlow<FileContent>(FileContent.None)
    val isDownloading: StateFlow<Boolean>
        field = MutableStateFlow(false)

    val uploadProgress: StateFlow<UploadProgress?>
        field = MutableStateFlow(null)

    val deltaCursor: StateFlow<DeltaCursor>
        field = MutableStateFlow(DeltaCursor.INITIAL)
    val deltaResult: StateFlow<DeltaResult?>
        field = MutableStateFlow(null)

    init {
        refresh()
    }

    /**
     * Reloads the current folder.
     */
    private fun refresh(clearError: Boolean = true) = viewModelScope.launch {
        val folder = path.value
        try {
            val items = mutableListOf<CloudItem>()
            var cursor: ListCursor? = null
            do {
                val page = service.listFiles(folder, cursor)
                if (path.value != folder) {
                    return@launch
                }
                items += page.items
                cursor = page.nextCursor
            } while (cursor != null)
            files.update { items }
            if (clearError) {
                error.update { "" }
            }
        } catch (e: CloudBridgeException) {
            if (path.value == folder) {
                error.update { e.toString() }
            }
        }
    }

    fun selectItem(item: CloudItem) {
        when (item) {
            is CloudFile -> selectFile(item)
            is CloudFolder -> selectFolder(item)
        }
    }

    private fun selectFile(file: CloudFile) {
        selectedItem.update { file }
        val type = FileType.of(file.name)
        if (type == FileType.Other) {
            // Only downloaded when requested, see [downloadSelectedFile].
            content.update { FileContent.None }
            return
        }

        content.update { FileContent.Loading }
        viewModelScope.launch {
            try {
                val loaded = when (type) {
                    FileType.Text -> FileContent.Text(service.downloadFile(file.id))
                    else -> {
                        val bytes = downloadBytes(file)
                        val bitmap = runCatching { bytes.decodeToImageBitmap() }.getOrNull()
                        if (bitmap != null) FileContent.Image(bitmap, bytes) else FileContent.None
                    }
                }
                if (selectedItem.value == file) {
                    content.update { loaded }
                }
                error.update { "" }
            } catch (e: CloudBridgeException) {
                if (selectedItem.value == file) {
                    content.update { FileContent.None }
                    error.update { e.toString() }
                }
            }
        }
    }

    /**
     * Downloads the selected file and lets the user save it locally.
     */
    fun downloadSelectedFile() = viewModelScope.launch {
        val file = selectedItem.value as? CloudFile ?: return@launch
        if (isDownloading.value) return@launch

        isDownloading.update { true }
        try {
            val bytes = (content.value as? FileContent.Image)?.bytes ?: downloadBytes(file)
            saveFile(file.name, bytes)
            error.update { "" }
        } catch (e: CloudBridgeException) {
            error.update { e.toString() }
        } catch (e: IOException) {
            error.update { e.toString() }
        } finally {
            isDownloading.update { false }
        }
    }

    private suspend fun downloadBytes(file: CloudFile): ByteArray {
        val buffer = Buffer()
        service.downloadFile(file.id, buffer)
        return buffer.readByteArray()
    }

    private fun selectFolder(folder: CloudFolder) {
        selectedItem.update { null }
        path.update { folder.path }
        refresh()
    }

    internal fun navigatePathUp() {
        path.update { it.parent }
        refresh()
    }

    fun deselectItem() {
        selectedItem.update { null }
        content.update { FileContent.None }
    }

    fun createFolder(name: String) = viewModelScope.launch {
        try {
            service.createFolder(childPath(name).asFolderPath())
            refresh()
        } catch (e: CloudBridgeException) {
            error.update { e.toString() }
        }
    }

    fun createFile(name: String, content: String) = viewModelScope.launch {
        try {
            service.createFile(childPath(name).asFilePath(), content)
            refresh()
        } catch (e: CloudBridgeException) {
            error.update { e.toString() }
        }
    }

    /**
     * Uploads [files] into the current folder: multiple files in a batch if the service supports
     * it (a text batch if all files are .txt), otherwise concurrently, each in its own coroutine.
     */
    fun uploadFiles(files: List<LocalFile>) {
        if (files.isEmpty() || uploadProgress.value != null) return
        val targetFolder = path.value

        uploadProgress.update {
            UploadProgress(
                bytesSentPerFile = List(files.size) { 0L },
                totalBytesPerFile = files.map { it.sizeInBytes },
                filesDone = 0
            )
        }
        error.update { "" }

        // A single file goes through the regular upload, which needs fewer requests.
        val isMultiple = files.size > 1
        val allText = files.all { it.name.endsWith(".txt", ignoreCase = true) }
        val textBatchService = service as? BatchTextUploadCloudService
        val batchService = service as? BatchBinaryUploadCloudService
        when {
            isMultiple && allText && textBatchService != null -> {
                Logger.i { "Uploading ${files.size} files in a text batch" }
                uploadTextBatch(textBatchService, files, targetFolder)
            }
            isMultiple && batchService != null -> {
                Logger.i { "Uploading ${files.size} files in a batch" }
                uploadBatch(batchService, files, targetFolder)
            }
            else -> {
                Logger.i { "Uploading ${files.size} file(s) individually" }
                uploadConcurrently(files, targetFolder)
            }
        }
    }

    private fun uploadTextBatch(
        textBatchService: BatchTextUploadCloudService,
        files: List<LocalFile>,
        targetFolder: FolderPath
    ) = viewModelScope.launch {
        try {
            val entries = files.map { file ->
                BatchTextUploadEntry.Create(
                    path = "${targetFolder.toString().trimEnd('/')}/${file.name}".asFilePath(),
                    content = file.open().buffered().use { it.readString() }
                )
            }
            val results = textBatchService.uploadTextFiles(entries, onProgress = ::onBatchProgress)
            showFailures(files, results)
        } catch (e: IOException) {
            error.update { e.toString() }
        } finally {
            uploadProgress.update { null }
            refresh(clearError = false)
        }
    }

    private fun showFailures(files: List<LocalFile>, results: List<BatchUploadResult<*>>) {
        val failures = results.mapIndexedNotNull { index, result ->
            (result as? BatchUploadResult.Failure)?.let { "${files[index].name}: ${it.error}" }
        }
        if (failures.isNotEmpty()) {
            error.update { failures.joinToString(separator = "\n") }
        }
    }

    private fun uploadBatch(
        batchService: BatchBinaryUploadCloudService,
        files: List<LocalFile>,
        targetFolder: FolderPath
    ) = viewModelScope.launch {
        try {
            val results = batchService.uploadFiles(
                entries = files.map { file ->
                    BatchBinaryUploadEntry.Create(
                        path = "${targetFolder.toString().trimEnd('/')}/${file.name}".asFilePath(),
                        source = { file.open().buffered() },
                        sizeInBytes = file.sizeInBytes
                    )
                },
                onProgress = ::onBatchProgress
            )
            showFailures(files, results)
        } finally {
            uploadProgress.update { null }
            refresh(clearError = false)
        }
    }

    private fun onBatchProgress(batchProgress: BatchUploadProgress) {
        uploadProgress.update { progress ->
            val index = batchProgress.entryIndex
            progress?.copy(
                bytesSentPerFile = progress.bytesSentPerFile.toMutableList()
                    .also { it[index] = batchProgress.entryBytesSent },
                totalBytesPerFile = progress.totalBytesPerFile.toMutableList()
                    .also { it[index] = batchProgress.entryTotalBytes ?: it[index] },
                filesDone = batchProgress.filesUploaded
            )
        }
    }

    private fun uploadConcurrently(files: List<LocalFile>, targetFolder: FolderPath) {
        val jobs = files.mapIndexed { index, file ->
            viewModelScope.launch {
                try {
                    service.createFile(
                        path = "${targetFolder.toString().trimEnd('/')}/${file.name}".asFilePath(),
                        source = { file.open().buffered() },
                        sizeInBytes = file.sizeInBytes,
                        mimeType = file.mimeType ?: "application/octet-stream",
                        onProgress = { bytesSent, totalBytes ->
                            uploadProgress.update { progress ->
                                progress?.copy(
                                    bytesSentPerFile = progress.bytesSentPerFile.toMutableList()
                                        .also { it[index] = bytesSent },
                                    totalBytesPerFile = progress.totalBytesPerFile.toMutableList()
                                        .also { it[index] = totalBytes ?: it[index] }
                                )
                            }
                        }
                    )
                    uploadProgress.update { it?.copy(filesDone = it.filesDone + 1) }
                } catch (e: CloudBridgeException) {
                    error.update { "${file.name}: $e" }
                } catch (e: IllegalArgumentException) {
                    error.update { "${file.name}: $e" }
                } catch (e: IOException) {
                    error.update { "${file.name}: $e" }
                }
            }
        }

        viewModelScope.launch {
            try {
                jobs.joinAll()
            } finally {
                uploadProgress.update { null }
                // Some files may have been uploaded even if others failed, so refresh to show them.
                refresh(clearError = false)
            }
        }
    }

    fun updateFile(id: CloudItemId, content: String) = viewModelScope.launch {
        try {
            service.updateFile(id, content)
            deselectItem()
            refresh()
        } catch (e: CloudBridgeException) {
            error.update { e.toString() }
        }
    }

    /**
     * Renames [item], which is in the current folder, to [newName].
     */
    fun rename(item: CloudItem, newName: String) = viewModelScope.launch {
        try {
            when (item) {
                is CloudFile -> service.moveFile(item.id, childPath(newName).asFilePath())
                is CloudFolder -> service.moveFolder(item.id, childPath(newName).asFolderPath())
            }
            refresh()
        } catch (e: CloudBridgeException) {
            error.update { e.toString() }
        }
    }

    fun delete(item: CloudItem) = viewModelScope.launch {
        try {
            service.delete(item.id)
            deselectItem()
            refresh()
        } catch (e: CloudBridgeException) {
            error.update { e.toString() }
        }
    }

    /**
     * Fetches the changes since [deltaCursor] without moving the cursor forward.
     */
    fun fetchDelta() = viewModelScope.launch {
        val deltaService = service as? DeltaCloudService ?: return@launch
        try {
            val result = deltaService.getDelta(deltaCursor.value)
            deltaResult.update { result }
            error.update { "" }
        } catch (e: CloudBridgeException) {
            error.update { e.toString() }
        }
    }

    fun advanceDeltaCursor() {
        val result = deltaResult.value ?: return
        deltaCursor.update { result.newCursor }
        deltaResult.update { null }
    }

    fun resetDeltaCursor() {
        deltaCursor.update { DeltaCursor.INITIAL }
        deltaResult.update { null }
    }

    private fun childPath(name: String): String {
        return if (path.value.isRoot) "/$name" else "${path.value}/$name"
    }
}