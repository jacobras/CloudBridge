package nl.jacobras.cloudbridge.demo

import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlinx.io.Sink
import kotlinx.io.Source
import kotlinx.io.readByteArray
import nl.jacobras.cloudbridge.CloudBridgeException
import nl.jacobras.cloudbridge.CloudService
import nl.jacobras.cloudbridge.auth.CloudAccessToken
import nl.jacobras.cloudbridge.batch.BatchBinaryUploadCloudService
import nl.jacobras.cloudbridge.batch.BatchBinaryUploadEntry
import nl.jacobras.cloudbridge.batch.BatchTextUploadCloudService
import nl.jacobras.cloudbridge.batch.BatchTextUploadEntry
import nl.jacobras.cloudbridge.batch.BatchUploadProgress
import nl.jacobras.cloudbridge.batch.BatchUploadResult
import nl.jacobras.cloudbridge.delta.DeletedDeltaChange
import nl.jacobras.cloudbridge.delta.DeltaChange
import nl.jacobras.cloudbridge.delta.DeltaCloudService
import nl.jacobras.cloudbridge.delta.DeltaCursor
import nl.jacobras.cloudbridge.delta.DeltaResult
import nl.jacobras.cloudbridge.delta.UpdatedDeltaChange
import nl.jacobras.cloudbridge.model.CloudFile
import nl.jacobras.cloudbridge.model.CloudFolder
import nl.jacobras.cloudbridge.model.CloudItem
import nl.jacobras.cloudbridge.model.CloudItemId
import nl.jacobras.cloudbridge.model.FilePath
import nl.jacobras.cloudbridge.model.FolderPath
import nl.jacobras.cloudbridge.model.ListCursor
import nl.jacobras.cloudbridge.model.ListResult
import nl.jacobras.cloudbridge.model.UserInfo
import nl.jacobras.cloudbridge.model.asFilePath
import nl.jacobras.cloudbridge.model.asFolderPath
import kotlin.time.Clock
import kotlin.time.Instant

class DummyCloudService(
    private val token: CloudAccessToken?
) : CloudService, DeltaCloudService, BatchBinaryUploadCloudService, BatchTextUploadCloudService {

    override fun isAuthenticated(): Boolean = token != null

    private var cloudItems = mutableListOf(
        CloudFolder(id = CloudItemId("123"), path = "/Cats".asFolderPath(), name = "Cats"),
        CloudFolder(id = CloudItemId("234"), path = "/Goats".asFolderPath(), name = "Goats"),
        CloudFolder(id = CloudItemId("345"), path = "/Birds".asFolderPath(), name = "Birds"),
        CloudFile(
            id = CloudItemId("456"),
            path = "/Welcome.txt".asFilePath(),
            name = "Welcome.txt",
            sizeInBytes = 12L,
            modified = Clock.System.now(),
            revision = "rev-0"
        )
    )
    private var cloudItemContents = mutableMapOf(
        CloudItemId("456") to "Hello world!".encodeToByteArray()
    )

    /**
     * All file/folder changes in chronological order. A cursor is an index into this list.
     */
    private val changeLog = mutableListOf<DeltaChange>()
    private val revisions = mutableMapOf<CloudItemId, Int>()

    /**
     * [CloudFolder] has no modified date, so track it here. Folders that existed
     * from the start fall back to [startTime].
     */
    private val folderModified = mutableMapOf<CloudItemId, Instant>()
    private val startTime = Clock.System.now()

    override suspend fun getUserInfo(): UserInfo {
        if (!isAuthenticated()) {
            throw CloudBridgeException.NotAuthenticatedException()
        }

        return UserInfo(name = "Dummy", emailAddress = "dummy@example.com", accountId = "dummy")
    }

    override suspend fun listFiles(path: FolderPath, cursor: ListCursor?): ListResult {
        if (!isAuthenticated()) {
            throw CloudBridgeException.NotAuthenticatedException()
        }

        return ListResult(
            items = cloudItems.filter { it.path.startsWith(path) },
            nextCursor = null
        )
    }

    override suspend fun getFileInfo(path: FilePath): CloudFile {
        if (!isAuthenticated()) {
            throw CloudBridgeException.NotAuthenticatedException()
        }

        return cloudItems.firstOrNull { it is CloudFile && it.path.toString() == path.toString() }
                as? CloudFile ?: throw CloudBridgeException.NotFoundException(path.toString())
    }

    override suspend fun getFolderInfo(path: FolderPath): CloudFolder {
        if (!isAuthenticated()) {
            throw CloudBridgeException.NotAuthenticatedException()
        }

        require(!path.isRoot) { "Can't get info for the root folder" }
        return cloudItems.firstOrNull { it is CloudFolder && it.path.toString() == path.toString() }
                as? CloudFolder ?: throw CloudBridgeException.NotFoundException(path.toString())
    }

    override suspend fun createFolder(path: FolderPath): CloudFolder {
        if (!isAuthenticated()) {
            throw CloudBridgeException.NotAuthenticatedException()
        }

        val folder = CloudFolder(
            id = CloudItemId(path.hashCode().toString()),
            path = path,
            name = path.name
        )
        cloudItems += folder
        folderModified[folder.id] = Clock.System.now()
        recordUpdate(folder)
        return folder
    }

    override suspend fun createFile(
        path: FilePath,
        content: String
    ): CloudFile = createFile(path, content.encodeToByteArray())

    private fun createFile(path: FilePath, content: ByteArray): CloudFile {
        if (!isAuthenticated()) {
            throw CloudBridgeException.NotAuthenticatedException()
        }

        val id = CloudItemId(path.hashCode().toString())
        val file = CloudFile(
            id = id,
            path = path,
            name = path.name,
            sizeInBytes = content.size.toLong(),
            modified = Clock.System.now(),
            revision = nextRevision(id)
        )
        cloudItems += file
        cloudItemContents[id] = content
        recordUpdate(file)
        return file
    }

    override suspend fun updateFile(
        id: CloudItemId,
        content: String
    ): CloudFile = updateFile(id, content.encodeToByteArray())

    private fun updateFile(id: CloudItemId, content: ByteArray): CloudFile {
        if (!isAuthenticated()) {
            throw CloudBridgeException.NotAuthenticatedException()
        }

        val existing = cloudItems.firstOrNull { it.id == id }
                as? CloudFile ?: throw CloudBridgeException.NotFoundException(id.value)
        val updated = existing.copy(
            sizeInBytes = content.size.toLong(),
            modified = Clock.System.now(),
            revision = nextRevision(id)
        )
        cloudItems -= existing
        cloudItems += updated
        cloudItemContents[id] = content
        recordUpdate(updated)
        return updated
    }

    override suspend fun createFile(
        path: FilePath,
        source: suspend () -> Source,
        sizeInBytes: Long?,
        mimeType: String,
        onProgress: ((bytesSent: Long, totalBytes: Long?) -> Unit)?
    ): CloudFile {
        val bytes = source().use { it.readByteArray() }
        val file = createFile(path, bytes)
        onProgress?.invoke(bytes.size.toLong(), bytes.size.toLong())
        return file
    }

    override suspend fun updateFile(
        id: CloudItemId,
        source: suspend () -> Source,
        sizeInBytes: Long?,
        mimeType: String,
        onProgress: ((bytesSent: Long, totalBytes: Long?) -> Unit)?
    ): CloudFile {
        val bytes = source().use { it.readByteArray() }
        val file = updateFile(id, bytes)
        onProgress?.invoke(bytes.size.toLong(), bytes.size.toLong())
        return file
    }

    override suspend fun uploadFiles(
        entries: List<BatchBinaryUploadEntry>,
        onProgress: ((BatchUploadProgress) -> Unit)?
    ): List<BatchUploadResult<BatchBinaryUploadEntry>> {
        val contents = entries.map { entry ->
            try {
                Result.success(entry.source().use { it.readByteArray() })
            } catch (e: IOException) {
                Result.failure(CloudBridgeException.SourceReadException(e))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Such as a SecurityException from Android's content resolver. Failing only this
                // entry keeps it from aborting the whole batch. Errors aren't caught: they're fatal.
                Result.failure(CloudBridgeException.Unknown(e))
            }
        }
        val totalBytes = contents.sumOf { it.getOrNull()?.size?.toLong() ?: 0L }
        var bytesSent = 0L
        var filesUploaded = 0
        return entries.mapIndexed { index, entry ->
            try {
                val content = contents[index].getOrThrow()
                val file = when (entry) {
                    is BatchBinaryUploadEntry.Create -> createFile(entry.path, content)
                    is BatchBinaryUploadEntry.Update -> updateFile(entry.id, content)
                }
                bytesSent += content.size
                filesUploaded++
                onProgress?.invoke(
                    BatchUploadProgress(
                        entryIndex = index,
                        entryBytesSent = content.size.toLong(),
                        entryTotalBytes = content.size.toLong(),
                        batchBytesSent = bytesSent,
                        batchTotalBytes = totalBytes,
                        filesUploaded = filesUploaded
                    )
                )
                BatchUploadResult.Success(entry, file)
            } catch (e: CloudBridgeException) {
                BatchUploadResult.Failure(entry, e)
            }
        }
    }

    override suspend fun uploadTextFiles(
        entries: List<BatchTextUploadEntry>,
        onProgress: ((BatchUploadProgress) -> Unit)?
    ): List<BatchUploadResult<BatchTextUploadEntry>> {
        val sizes = entries.map { it.content.encodeToByteArray().size.toLong() }
        var bytesSent = 0L
        var filesUploaded = 0
        return entries.mapIndexed { index, entry ->
            try {
                val file = when (entry) {
                    is BatchTextUploadEntry.Create -> createFile(entry.path, entry.content)
                    is BatchTextUploadEntry.Update -> updateFile(entry.id, entry.content)
                }
                bytesSent += sizes[index]
                filesUploaded++
                onProgress?.invoke(
                    BatchUploadProgress(
                        entryIndex = index,
                        entryBytesSent = sizes[index],
                        entryTotalBytes = sizes[index],
                        batchBytesSent = bytesSent,
                        batchTotalBytes = sizes.sum(),
                        filesUploaded = filesUploaded
                    )
                )
                BatchUploadResult.Success(entry, file)
            } catch (e: CloudBridgeException) {
                BatchUploadResult.Failure(entry, e)
            }
        }
    }

    override suspend fun downloadFile(id: CloudItemId): String {
        return downloadBytes(id).decodeToString()
    }

    override suspend fun downloadFile(id: CloudItemId, sink: Sink) {
        sink.write(downloadBytes(id))
        sink.flush()
    }

    private fun downloadBytes(id: CloudItemId): ByteArray {
        if (!isAuthenticated()) {
            throw CloudBridgeException.NotAuthenticatedException()
        }

        return cloudItemContents[id] ?: throw CloudBridgeException.NotFoundException(id.value)
    }

    override suspend fun moveFile(id: CloudItemId, newPath: FilePath): CloudFile {
        if (!isAuthenticated()) {
            throw CloudBridgeException.NotAuthenticatedException()
        }

        val existing = cloudItems.firstOrNull { it.id == id }
                as? CloudFile ?: throw CloudBridgeException.NotFoundException(id.value)
        val renamed = existing.copy(
            name = newPath.name,
            path = newPath,
            revision = nextRevision(id)
        )
        if (cloudItems.any { it.path.toString() == newPath.toString() }) {
            throw CloudBridgeException.ConflictException(newPath.toString())
        }
        cloudItems -= existing
        cloudItems += renamed
        recordUpdate(renamed)
        return renamed
    }

    override suspend fun moveFolder(id: CloudItemId, newPath: FolderPath): CloudFolder {
        require(!newPath.isRoot) { "Can't move a folder to the root folder itself" }

        if (!isAuthenticated()) {
            throw CloudBridgeException.NotAuthenticatedException()
        }

        val existing = cloudItems.firstOrNull { it.id == id }
                as? CloudFolder ?: throw CloudBridgeException.NotFoundException(id.value)
        require(!newPath.startsWith(existing.path)) { "Can't move a folder into itself" }
        val renamed = existing.copy(
            name = newPath.name,
            path = newPath
        )
        if (cloudItems.any { it.path.toString() == newPath.toString() }) {
            throw CloudBridgeException.ConflictException(newPath.toString())
        }
        cloudItems -= existing
        cloudItems += renamed
        folderModified[id] = Clock.System.now()
        recordUpdate(renamed)

        // Move the folder's contents.
        val oldPrefix = existing.path.toString()
        val descendants = cloudItems.filter { it.path.startsWith(existing.path) }
        for (descendant in descendants) {
            val movedPath = newPath.toString() + descendant.path.toString().removePrefix(oldPrefix)
            val moved = when (descendant) {
                is CloudFile -> descendant.copy(
                    path = movedPath.asFilePath(),
                    revision = nextRevision(descendant.id)
                )
                is CloudFolder -> descendant.copy(path = movedPath.asFolderPath())
            }
            cloudItems -= descendant
            cloudItems += moved
            recordUpdate(moved)
        }
        return renamed
    }

    override suspend fun delete(id: CloudItemId) {
        if (!isAuthenticated()) {
            throw CloudBridgeException.NotAuthenticatedException()
        }

        val existing = cloudItems.firstOrNull { it.id == id }
                as? CloudFile ?: throw CloudBridgeException.NotFoundException(id.value)
        cloudItems -= existing
        cloudItemContents.remove(id)
        changeLog += DeletedDeltaChange(itemId = id, path = existing.path)
    }

    override suspend fun getDelta(previousCursor: DeltaCursor): DeltaResult {
        if (!isAuthenticated()) {
            throw CloudBridgeException.NotAuthenticatedException()
        }

        val changes = if (previousCursor == DeltaCursor.INITIAL) {
            cloudItems.map { it.toUpdatedChange() }
        } else {
            val index = previousCursor.value.toIntOrNull()
                ?.takeIf { it in 0..changeLog.size }
                ?: throw CloudBridgeException.NotFoundException(previousCursor.value)

            // Only report the latest change per item, like real services do.
            changeLog.drop(index).associateBy { it.itemId }.values.toList()
        }

        return DeltaResult(
            newCursor = DeltaCursor(changeLog.size.toString()),
            changes = changes
        )
    }

    private fun recordUpdate(item: CloudItem) {
        revisions[item.id] = (revisions[item.id] ?: 0) + 1
        changeLog += item.toUpdatedChange()
    }

    /**
     * The revision [id] will have after the next [recordUpdate].
     */
    private fun nextRevision(id: CloudItemId): String = "rev-${(revisions[id] ?: 0) + 1}"

    private fun CloudItem.toUpdatedChange(): UpdatedDeltaChange {
        return UpdatedDeltaChange(
            itemId = id,
            path = path,
            name = name,
            revision = "rev-${revisions[id] ?: 0}",
            modified = when (this) {
                is CloudFile -> modified
                is CloudFolder -> folderModified[id] ?: startTime
            }
        )
    }
}
