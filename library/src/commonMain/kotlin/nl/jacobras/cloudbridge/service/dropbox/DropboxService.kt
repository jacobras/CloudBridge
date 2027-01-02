package nl.jacobras.cloudbridge.service.dropbox

import io.ktor.client.HttpClient
import io.ktor.client.plugins.ResponseException
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.io.Buffer
import kotlinx.io.Sink
import kotlinx.io.Source
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import nl.jacobras.cloudbridge.CloudBridge.logger
import nl.jacobras.cloudbridge.CloudBridgeException
import nl.jacobras.cloudbridge.auth.ClientInfo
import nl.jacobras.cloudbridge.auth.CloudAccessToken
import nl.jacobras.cloudbridge.auth.OAuthTokenRefresher
import nl.jacobras.cloudbridge.auth.TokenRefresher
import nl.jacobras.cloudbridge.auth.TokenResponse
import nl.jacobras.cloudbridge.batch.BatchBinaryUploadCloudService
import nl.jacobras.cloudbridge.batch.BatchBinaryUploadEntry
import nl.jacobras.cloudbridge.batch.BatchMoveCloudService
import nl.jacobras.cloudbridge.batch.BatchMoveEntry
import nl.jacobras.cloudbridge.batch.BatchMoveResult
import nl.jacobras.cloudbridge.batch.BatchTextUploadCloudService
import nl.jacobras.cloudbridge.batch.BatchTextUploadEntry
import nl.jacobras.cloudbridge.batch.BatchUploadProgress
import nl.jacobras.cloudbridge.batch.BatchUploadResult
import nl.jacobras.cloudbridge.conditional.ConditionalUpdateCloudService
import nl.jacobras.cloudbridge.delta.DeletedDeltaChange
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
import nl.jacobras.cloudbridge.ratelimit.RateLimiter
import nl.jacobras.cloudbridge.service.LIST_PAGE_SIZE
import nl.jacobras.cloudbridge.service.oauth.OAuthCloudService
import nl.jacobras.cloudbridge.util.BatchProgressTracker
import nl.jacobras.cloudbridge.util.encodeUtf8
import nl.jacobras.cloudbridge.util.forEachChunk
import nl.jacobras.cloudbridge.util.isFatal
import nl.jacobras.cloudbridge.util.mapUnknownErrors
import nl.jacobras.cloudbridge.util.reportChunkSent
import nl.jacobras.cloudbridge.util.retryAfter
import nl.jacobras.cloudbridge.util.transferTo
import nl.jacobras.cloudbridge.util.utf8Size
import nl.jacobras.cloudbridge.util.writeUtf8Text
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Instance of the Dropbox API.
 */
public class DropboxService internal constructor(
    clientInfo: ClientInfo,
    token: CloudAccessToken?,
    httpClientOverride: HttpClient? = null,
    rateLimiter: RateLimiter? = RateLimiter(
        maxConcurrent = 5,
        maxRatePerSecond = 5.0,
        // Writes take a lock on the namespace, so concurrent writes cause too_many_write_operations.
        // See https://developers.dropbox.com/dbx-performance-guide
        maxConcurrentWrites = 1
    ),
    tokenRefresher: TokenRefresher = OAuthTokenRefresher(clientInfo),
    onTokenRefreshed: ((CloudAccessToken) -> Unit)? = null,
    clock: Clock = Clock.System
) : OAuthCloudService(
    clientInfo = clientInfo,
    startToken = token,
    httpClientOverride = httpClientOverride,
    rateLimiter = rateLimiter,
    tokenRefresher = tokenRefresher,
    onTokenRefreshed = onTokenRefreshed,
    clock = clock
), DeltaCloudService,
    ConditionalUpdateCloudService,
    BatchBinaryUploadCloudService,
    BatchTextUploadCloudService,
    BatchMoveCloudService {

    override val baseUrl: String = "https://api.dropboxapi.com/"
    internal val api = ktorfit.createDropboxApi()
    private val apiWithoutAuth = ktorfitWithoutAuth.createDropboxApi()
    internal var uploadChunkSize = DEFAULT_CHUNK_SIZE
    internal var moveBatchFirstPollDelay = DEFAULT_MOVE_BATCH_FIRST_POLL_DELAY
    internal var moveBatchPollInterval = DEFAULT_MOVE_BATCH_POLL_INTERVAL

    override val errorMapper: ResponseException.(String) -> CloudBridgeException = { itemId ->
        when (response.status) {
            HttpStatusCode.Conflict if message?.contains("not_found") == true -> {
                CloudBridgeException.NotFoundException(itemId)
            }
            HttpStatusCode.Conflict if message?.contains("insufficient_space") == true -> {
                CloudBridgeException.InsufficientSpaceException()
            }
            HttpStatusCode.Conflict if message?.contains("conflict") == true -> {
                CloudBridgeException.ConflictException(itemId)
            }
            HttpStatusCode.TooManyRequests -> {
                CloudBridgeException.RateLimitException(response.retryAfter())
            }
            HttpStatusCode.Unauthorized -> {
                CloudBridgeException.NotAuthenticatedException(cause = this)
            }
            else -> {
                CloudBridgeException.Unknown(this)
            }
        }
    }

    override suspend fun requestTokenRefresh(
        refreshToken: String,
        clientId: String,
        clientSecret: String?
    ): TokenResponse = apiWithoutAuth.refreshToken(
        clientId = clientId,
        refreshToken = refreshToken
    )

    override suspend fun getUserInfo(): UserInfo = tryCall {
        val response = api.getUserInfo()
        UserInfo(
            name = response.name?.displayName,
            emailAddress = response.emailAddress
        )
    }

    override suspend fun listFiles(
        path: FolderPath,
        cursor: ListCursor?
    ): ListResult = tryCall(path.toString()) {
        val response = if (cursor == null) {
            val arg = ListFolderArg(
                path = path.toString(withLeadingSlash = !path.isRoot),
                limit = LIST_PAGE_SIZE
            )
            api.listFiles(Json.encodeToString(arg))
        } else {
            api.listFilesContinue(Json.encodeToString(ListFolderContinueArg(cursor.value)))
        }
        ListResult(
            items = response.entries.map { it.toCloudItem() },
            nextCursor = if (response.hasMore) ListCursor(response.cursor) else null
        )
    }

    override suspend fun getFileInfo(path: FilePath): CloudFile = tryCall(path.toString()) {
        api.getMetadata(Json.encodeToString(GetMetadataArg(path.toString()))).toCloudItem()
                as? CloudFile ?: throw CloudBridgeException.NotFoundException(path.toString())
    }

    override suspend fun getFolderInfo(path: FolderPath): CloudFolder {
        require(!path.isRoot) { "Can't get info for the root folder" }

        return tryCall(path.toString()) {
            val arg = Json.encodeToString(GetMetadataArg(path.toString()))
            api.getMetadata(arg).toCloudItem() as? CloudFolder
                ?: throw CloudBridgeException.NotFoundException(path.toString())
        }
    }

    override suspend fun moveFile(id: CloudItemId, newPath: FilePath): CloudFile {
        return move(id, newPath.toString()) as CloudFile
    }

    override suspend fun moveFolder(id: CloudItemId, newPath: FolderPath): CloudFolder {
        require(!newPath.isRoot) { "Can't move a folder to the root folder itself" }
        return move(id, newPath.toString()) as CloudFolder
    }

    private suspend fun move(id: CloudItemId, newPath: String): CloudItem {
        return tryCall(id.value, isWrite = true) {
            val response = api.move(
                Json.encodeToString(MoveArg(fromPath = id.value, toPath = newPath))
            )
            response.metadata.toCloudItem()
        }
    }

    override suspend fun moveItems(entries: List<BatchMoveEntry>): List<BatchMoveResult> {
        val results = ArrayList<BatchMoveResult>(entries.size)
        for (group in entries.chunked(MOVE_BATCH_MAX_ENTRIES)) {
            results += moveGroup(group)
        }
        return results
    }

    /**
     * Moves [group] in one batch, then moves the entries that failed with
     * `too_many_write_operations` again in new batches, with back-off. Entries that were moved
     * aren't sent again, as their original location may no longer exist.
     *
     * @return The results, in the same order as [group].
     */
    private suspend fun moveGroup(group: List<BatchMoveEntry>): List<BatchMoveResult> {
        val results = arrayOfNulls<BatchMoveResult>(group.size)
        var pending = group.indices.toList()
        var attempt = 0
        while (pending.isNotEmpty()) {
            val resultEntries = try {
                moveBatch(pending.map { group[it] })
            } catch (e: CloudBridgeException) {
                pending.forEach { results[it] = BatchMoveResult.Failure(group[it], e) }
                break
            }
            val throttled = mutableListOf<Int>()
            pending.forEachIndexed { position, index ->
                val resultEntry = resultEntries.getOrNull(position)
                results[index] = resultEntry.toMoveResult(group[index])
                if (resultEntry.isTooManyWriteOperations()) {
                    throttled += index
                }
            }
            if (throttled.isEmpty()) {
                break
            }

            // Throttled entries keep their RateLimitException result if they can't be retried.
            val backoff = batchRetryBackoff(attempt++) ?: break
            logger.log("${throttled.size} batch moves rate limited, retry $attempt in $backoff")
            rateLimiter?.pause(backoff)
            pending = throttled
        }
        return results.map { checkNotNull(it) }
    }

    /**
     * Launches a move batch and waits for it to complete.
     *
     * @return The result entries, in the same order as [group].
     */
    private suspend fun moveBatch(group: List<BatchMoveEntry>): List<RelocationBatchResultEntry> {
        val arg = MoveBatchArg(
            entries = group.map { MoveArg(fromPath = it.id.value, toPath = it.newPathString) }
        )
        val launch = tryCall(isWrite = true) { api.moveBatch(Json.encodeToString(arg)) }
        if (launch.tag == "complete") return launch.entries.orEmpty()
        val jobId = launch.asyncJobId?.takeIf { launch.tag == "async_job_id" }
            ?: throw unexpectedMoveBatchStatus(launch.tag)

        val checkArg = Json.encodeToString(MoveBatchCheckArg(jobId))
        var pollDelay = moveBatchFirstPollDelay
        while (true) {
            delay(pollDelay)
            pollDelay = moveBatchPollInterval
            val status = tryCall { api.moveBatchCheck(checkArg) }
            when (status.tag) {
                "complete" -> return status.entries.orEmpty()
                "in_progress" -> continue
                else -> throw unexpectedMoveBatchStatus(status.tag)
            }
        }
    }

    private fun unexpectedMoveBatchStatus(tag: String) = CloudBridgeException.Unknown(
        IllegalStateException("Unexpected move batch status: $tag")
    )

    override suspend fun createFolder(path: FolderPath): CloudFolder {
        return tryCall(path.toString(), isWrite = true) {
            val response = api.createFolder(
                Json.encodeToString(
                    CreateFolderRequest(path = path.toString())
                )
            )
            CloudFolder(
                id = CloudItemId(response.metadata.id),
                path = response.metadata.pathDisplay.asFolderPath(),
                name = response.metadata.name
            )
        }
    }

    override suspend fun createFile(path: FilePath, content: String): CloudFile {
        return tryCall(path.toString(), isWrite = true) {
            val response = api.uploadFile(
                arguments = dropboxApiArg(
                    DropboxUploadArg(
                        path = path.toString(),
                        mode = Mode.Add
                    )
                ),
                content = content.encodeUtf8()
            )
            response.toCloudFile()
        }
    }

    override suspend fun updateFile(id: CloudItemId, content: String): CloudFile {
        return tryCall(id.value, isWrite = true) {
            val response = api.uploadFile(
                arguments = dropboxApiArg(
                    DropboxUploadArg(
                        path = id.value,
                        mode = Mode.Overwrite
                    )
                ),
                content = content.encodeUtf8()
            )
            response.toCloudFile()
        }
    }

    override suspend fun createFile(
        path: FilePath,
        source: suspend () -> Source,
        sizeInBytes: Long?,
        mimeType: String,
        onProgress: ((bytesSent: Long, totalBytes: Long?) -> Unit)?
    ): CloudFile {
        return upload(
            arg = DropboxUploadArg(path = path.toString(), mode = Mode.Add),
            source = source,
            sizeInBytes = sizeInBytes,
            onProgress = onProgress
        ).toCloudFile()
    }

    override suspend fun updateFile(
        id: CloudItemId,
        source: suspend () -> Source,
        sizeInBytes: Long?,
        mimeType: String,
        onProgress: ((bytesSent: Long, totalBytes: Long?) -> Unit)?
    ): CloudFile {
        return upload(
            arg = DropboxUploadArg(path = id.value, mode = Mode.Overwrite),
            source = source,
            sizeInBytes = sizeInBytes,
            onProgress = onProgress
        ).toCloudFile()
    }

    override suspend fun updateFileIfUnchanged(
        id: CloudItemId,
        content: String,
        expectedRevision: String
    ): CloudFile {
        return tryCall(id.value, isWrite = true) {
            val response = api.uploadFile(
                arguments = dropboxApiArg(conditionalUpdateArg(id, expectedRevision)),
                content = content.encodeUtf8()
            )
            response.toCloudFile()
        }
    }

    override suspend fun updateFileIfUnchanged(
        id: CloudItemId,
        source: suspend () -> Source,
        expectedRevision: String,
        sizeInBytes: Long?,
        mimeType: String,
        onProgress: ((bytesSent: Long, totalBytes: Long?) -> Unit)?
    ): CloudFile {
        return upload(
            arg = conditionalUpdateArg(id, expectedRevision),
            source = source,
            sizeInBytes = sizeInBytes,
            onProgress = onProgress
        ).toCloudFile()
    }

    private fun conditionalUpdateArg(id: CloudItemId, expectedRevision: String) = DropboxUploadArg(
        path = id.value,
        mode = Mode.Update(expectedRevision),
        // Otherwise Dropbox could save a "conflicted copy" instead of failing.
        autoRename = false,
        strictConflict = true
    )

    /**
     * Uploads [source] in a single request if it fits in one chunk, otherwise in an upload session.
     */
    private suspend fun upload(
        arg: DropboxUploadArg,
        source: suspend () -> Source,
        sizeInBytes: Long?,
        onProgress: ((bytesSent: Long, totalBytes: Long?) -> Unit)?
    ): UploadResponse {
        var sessionId: String? = null
        var response: UploadResponse? = null
        forEachChunk(source, uploadChunkSize) { chunk, offset, isLast ->
            // Only the last request commits the file, so only that one locks the namespace.
            tryCall(arg.path, isWrite = isLast) {
                when {
                    isLast && offset == 0L -> {
                        // Just one chunk: immediate upload.
                        response = api.uploadFile(
                            arguments = dropboxApiArg(arg),
                            content = chunk
                        )
                    }
                    offset == 0L -> {
                        // First chunk: start upload session.
                        sessionId = api.uploadSessionStart(
                            arguments = dropboxApiArg(UploadSessionStartArg()),
                            content = chunk
                        ).sessionId
                    }
                    isLast -> {
                        // Last chunk: finish upload session.
                        val cursor = UploadSessionCursor(
                            sessionId = checkNotNull(sessionId),
                            offset = offset
                        )
                        response = api.uploadSessionFinish(
                            arguments = dropboxApiArg(UploadSessionFinishArg(cursor, arg)),
                            content = chunk
                        )
                    }
                    else -> {
                        // Upload part within upload session...
                        val cursor = UploadSessionCursor(
                            sessionId = checkNotNull(sessionId),
                            offset = offset
                        )
                        api.uploadSessionAppend(
                            arguments = dropboxApiArg(UploadSessionAppendArg(cursor)),
                            content = chunk
                        )
                    }
                }
            }
            onProgress?.reportChunkSent(sizeInBytes, offset, chunk.size, isLast)
        }
        return checkNotNull(response)
    }

    override suspend fun uploadTextFiles(
        entries: List<BatchTextUploadEntry>,
        onProgress: ((BatchUploadProgress) -> Unit)?
    ): List<BatchUploadResult<BatchTextUploadEntry>> {
        val results = uploadFiles(entries.map { it.toBinaryEntry() }, onProgress)
        return results.mapIndexed { index, result ->
            when (result) {
                is BatchUploadResult.Success -> BatchUploadResult.Success(
                    entries[index],
                    result.file
                )
                is BatchUploadResult.Failure -> BatchUploadResult.Failure(
                    entries[index],
                    result.error
                )
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun uploadFiles(
        entries: List<BatchBinaryUploadEntry>,
        onProgress: ((BatchUploadProgress) -> Unit)?
    ): List<BatchUploadResult<BatchBinaryUploadEntry>> {
        if (entries.isEmpty()) return emptyList()

        val results = arrayOfNulls<BatchUploadResult<BatchBinaryUploadEntry>>(entries.size)
        val cursors = arrayOfNulls<UploadSessionCursor>(entries.size)
        val progress = BatchProgressTracker(entries.map { it.sizeInBytes }, onProgress)

        // Upload the contents. These requests don't lock the namespace, so they run concurrently
        // (the rate limiter still applies). The semaphore prevents opening all sources at once.
        val semaphore = Semaphore(BATCH_UPLOAD_PARALLELISM)
        coroutineScope {
            entries.forEachIndexed { index, entry ->
                launch {
                    semaphore.withPermit {
                        try {
                            cursors[index] = uploadToSession(entry) { bytesSent, totalBytes ->
                                progress.onChunkSent(index, bytesSent, totalBytes)
                            }
                        } catch (e: CloudBridgeException) {
                            results[index] = BatchUploadResult.Failure(entry, e)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            // Such as a SecurityException from the source. Failing only this entry
                            // keeps it from cancelling the others before they're committed.
                            if (e.isFatal()) {
                                throw e
                            }
                            results[index] = BatchUploadResult.Failure(
                                entry = entry,
                                error = CloudBridgeException.Unknown(e)
                            )
                        }
                    }
                }
            }
        }

        // Commit the uploaded sessions.
        val uploaded = entries.indices.filter { cursors[it] != null }
        for (group in uploaded.chunked(FINISH_BATCH_MAX_ENTRIES)) {
            commitSessions(group, entries, cursors, results, progress)
        }

        return results.map { checkNotNull(it) }
    }

    /**
     * Commits the upload sessions of the entries at [group] in one batch, then commits the
     * sessions that failed with `too_many_write_operations` again in new batches, with back-off.
     * Committed sessions aren't sent again. Writes the result of each entry to [results].
     */
    private suspend fun commitSessions(
        group: List<Int>,
        entries: List<BatchBinaryUploadEntry>,
        cursors: Array<UploadSessionCursor?>,
        results: Array<BatchUploadResult<BatchBinaryUploadEntry>?>,
        progress: BatchProgressTracker
    ) {
        var pending = group
        var attempt = 0
        while (pending.isNotEmpty()) {
            val arg = UploadSessionFinishBatchArg(
                entries = pending.map { index ->
                    UploadSessionFinishArg(
                        cursor = checkNotNull(cursors[index]),
                        commit = entries[index].toCommitArg()
                    )
                }
            )
            val response = try {
                tryCall(isWrite = true) {
                    api.uploadSessionFinishBatch(Json.encodeToString(arg))
                }
            } catch (e: CloudBridgeException) {
                pending.forEach { index ->
                    results[index] = BatchUploadResult.Failure(entries[index], e)
                }
                return
            }
            val throttled = mutableListOf<Int>()
            pending.forEachIndexed { position, index ->
                val resultEntry = response.entries.getOrNull(position)
                val result = resultEntry.toBatchResult(entries[index])
                results[index] = result
                if (result is BatchUploadResult.Success) {
                    progress.onFileUploaded(index)
                }
                if (resultEntry.isTooManyWriteOperations()) {
                    throttled += index
                }
            }
            if (throttled.isEmpty()) {
                return
            }

            // Throttled entries keep their RateLimitException result if they can't be retried.
            val backoff = batchRetryBackoff(attempt++) ?: return
            logger.log("${throttled.size} batch commits rate limited, retry $attempt in $backoff")
            rateLimiter?.pause(backoff)
            pending = throttled
        }
    }

    /**
     * Uploads the content of [entry] to a new upload session, which is closed after the last
     * chunk, so it can be committed with [DropboxApi.uploadSessionFinishBatch].
     */
    private suspend fun uploadToSession(
        entry: BatchBinaryUploadEntry,
        onChunkSent: suspend (bytesSent: Long, totalBytes: Long?) -> Unit
    ): UploadSessionCursor {
        val itemId = entry.itemId
        var sessionId: String? = null
        var cursor: UploadSessionCursor? = null
        forEachChunk(entry.source, uploadChunkSize) { chunk, offset, isLast ->
            tryCall(itemId) {
                if (offset == 0L) {
                    sessionId = api.uploadSessionStart(
                        arguments = dropboxApiArg(UploadSessionStartArg(close = isLast)),
                        content = chunk
                    ).sessionId
                } else {
                    val appendArg = UploadSessionAppendArg(
                        cursor = UploadSessionCursor(
                            sessionId = checkNotNull(sessionId),
                            offset = offset
                        ),
                        close = isLast
                    )
                    api.uploadSessionAppend(
                        arguments = dropboxApiArg(appendArg),
                        content = chunk
                    )
                }
            }
            val bytesSent = offset + chunk.size
            if (isLast) {
                cursor = UploadSessionCursor(
                    sessionId = checkNotNull(sessionId),
                    offset = bytesSent
                )
            }
            onChunkSent(bytesSent, entry.sizeInBytes ?: bytesSent.takeIf { isLast })
        }
        return checkNotNull(cursor)
    }

    private val BatchBinaryUploadEntry.itemId: String
        get() = when (this) {
            is BatchBinaryUploadEntry.Create -> path.toString()
            is BatchBinaryUploadEntry.Update -> id.value
        }

    private fun BatchBinaryUploadEntry.toCommitArg(): DropboxUploadArg = when (this) {
        is BatchBinaryUploadEntry.Create -> DropboxUploadArg(
            path = path.toString(),
            mode = Mode.Add
        )
        is BatchBinaryUploadEntry.Update -> DropboxUploadArg(path = id.value, mode = Mode.Overwrite)
    }

    private fun FinishBatchResultEntry?.toBatchResult(
        entry: BatchBinaryUploadEntry
    ): BatchUploadResult<BatchBinaryUploadEntry> {
        return when (this?.tag) {
            "success" -> {
                try {
                    BatchUploadResult.Success(entry, toCloudFile())
                } catch (e: CloudBridgeException) {
                    BatchUploadResult.Failure(entry, e)
                }
            }
            "failure" -> {
                BatchUploadResult.Failure(
                    entry = entry,
                    error = failure.toFinishException(entry.itemId)
                )
            }
            else -> {
                BatchUploadResult.Failure(
                    entry = entry,
                    error = CloudBridgeException.Unknown(IllegalStateException("Unexpected batch result: ${this?.tag}"))
                )
            }
        }
    }

    private fun FinishBatchResultEntry.toCloudFile(): CloudFile = mapUnknownErrors {
        CloudFile(
            id = CloudItemId(id ?: error("Missing id")),
            path = (pathDisplay ?: error("Missing path")).asFilePath(),
            name = name ?: error("Missing name"),
            sizeInBytes = size ?: error("Missing size"),
            modified = Instant.parse(clientModified ?: error("Missing modified time")),
            revision = rev ?: error("Missing revision")
        )
    }

    /**
     * Maps an UploadSessionFinishError, see
     * https://www.dropbox.com/developers/documentation/http/documentation#files-upload_session-finish_batch-check
     */
    private fun JsonObject?.toFinishException(itemId: String): CloudBridgeException {
        val tag = this?.tag
        val pathTag = (this?.get("path") as? JsonObject)?.tag
        return when {
            tag == "path" && pathTag == "conflict" -> CloudBridgeException.ConflictException(itemId)
            tag == "path" && pathTag == "insufficient_space" -> CloudBridgeException.InsufficientSpaceException()
            isFinishTooManyWriteOperations() -> CloudBridgeException.RateLimitException(retryAfter = null)
            else -> CloudBridgeException.Unknown(
                IllegalStateException("Failed to commit '$itemId': $this")
            )
        }
    }

    private fun UploadResponse.toCloudFile(): CloudFile {
        return CloudFile(
            id = CloudItemId(id),
            path = pathDisplay.asFilePath(),
            name = name,
            sizeInBytes = size,
            modified = Instant.parse(clientModified),
            revision = rev
        )
    }

    override suspend fun downloadFile(id: CloudItemId): String = tryCall(id.value) {
        api.downloadFile(
            arguments = dropboxApiArg(DropboxDownloadArg(path = id.value))
        )
    }

    override suspend fun downloadFile(id: CloudItemId, sink: Sink): Unit = tryCall(id.value) {
        val arg = dropboxApiArg(DropboxDownloadArg(path = id.value))
        api.downloadFileStreaming(arg).execute { it.bodyAsChannel().transferTo(sink) }
    }

    override suspend fun delete(id: CloudItemId): Unit = tryCall(id.value, isWrite = true) {
        api.deleteByPath(DeleteRequest(path = id.value))
    }

    /**
     * Dropbox specifics:
     * - Deleted items have no id, so [DeletedDeltaChange.itemId] is always `null`.
     * - Dropbox doesn't return whether a deleted item was a file or a folder, so
     *   [DeletedDeltaChange.path] is always a [FilePath]. A deleted folder implies
     *   all its children were deleted too.
     * - Folders have no revision or modified time, so those are `null`.
     */
    override suspend fun getDelta(previousCursor: DeltaCursor): DeltaResult {
        var response = tryCall {
            if (previousCursor == DeltaCursor.INITIAL) {
                api.listFiles(Json.encodeToString(ListFolderArg(path = "", recursive = true)))
            } else {
                api.listFilesContinue(Json.encodeToString(ListFolderContinueArg(previousCursor.value)))
            }
        }
        val entries = response.entries.toMutableList()
        while (response.hasMore) {
            response = tryCall {
                api.listFilesContinue(
                    Json.encodeToString(ListFolderContinueArg(response.cursor))
                )
            }
            entries += response.entries
        }

        return DeltaResult(
            newCursor = DeltaCursor(response.cursor),
            changes = entries.map {
                mapUnknownErrors {
                    when (it.tag) {
                        "file" -> {
                            UpdatedDeltaChange(
                                itemId = CloudItemId(it.id ?: error("Missing id for file")),
                                path = it.pathDisplay.asFilePath(),
                                name = it.name,
                                revision = it.rev,
                                modified = it.clientModified?.let(Instant::parse)
                            )
                        }
                        "folder" -> {
                            UpdatedDeltaChange(
                                itemId = CloudItemId(it.id ?: error("Missing id for folder")),
                                path = it.pathDisplay.asFolderPath(),
                                name = it.name,
                                revision = null,
                                modified = null
                            )
                        }
                        "deleted" -> {
                            DeletedDeltaChange(
                                itemId = null,
                                path = it.pathDisplay.asFilePath()
                            )
                        }
                        else -> error("Unsupported tag: ${it.tag}")
                    }
                }
            }
        )
    }
}

private fun BatchTextUploadEntry.toBinaryEntry(): BatchBinaryUploadEntry {
    val source = suspend { Buffer().apply { writeUtf8Text(content) } }
    val sizeInBytes = content.utf8Size()
    return when (this) {
        is BatchTextUploadEntry.Create -> BatchBinaryUploadEntry.Create(
            path = path,
            source = source,
            sizeInBytes = sizeInBytes
        )
        is BatchTextUploadEntry.Update -> BatchBinaryUploadEntry.Update(
            id = id,
            source = source,
            sizeInBytes = sizeInBytes
        )
    }
}

private val BatchMoveEntry.newPathString: String
    get() = when (this) {
        is BatchMoveEntry.File -> newPath.toString()
        is BatchMoveEntry.Folder -> newPath.toString()
    }

private fun RelocationBatchResultEntry?.toMoveResult(entry: BatchMoveEntry): BatchMoveResult {
    return when (this?.tag) {
        "success" -> try {
            val item = mapUnknownErrors {
                checkNotNull(success) { "Missing metadata for moved item" }.toCloudItem()
            }
            BatchMoveResult.Success(entry, item)
        } catch (e: CloudBridgeException) {
            BatchMoveResult.Failure(entry, e)
        }
        "failure" -> BatchMoveResult.Failure(
            entry,
            failure.toRelocationException(entry.id.value)
        )
        else -> BatchMoveResult.Failure(
            entry = entry,
            error = CloudBridgeException.Unknown(IllegalStateException("Unexpected move batch result: ${this?.tag}"))
        )
    }
}

/**
 * Whether this entry failed because of too many concurrent writes, so it can be retried.
 */
private fun FinishBatchResultEntry?.isTooManyWriteOperations(): Boolean {
    return this?.tag == "failure" && failure.isFinishTooManyWriteOperations()
}

/**
 * Whether this UploadSessionFinishError is `too_many_write_operations`, at the top level or as
 * the WriteError of `path`.
 */
private fun JsonObject?.isFinishTooManyWriteOperations(): Boolean {
    val pathError = this?.get("path") as? JsonObject
    return this?.tag == "too_many_write_operations" ||
            pathError?.tag == "too_many_write_operations"
}

private fun RelocationBatchResultEntry?.isTooManyWriteOperations(): Boolean {
    return this?.tag == "failure" && failure.isTooManyWriteOperations()
}

private fun JsonObject?.isTooManyWriteOperations(): Boolean {
    val relocationError = this?.get("relocation_error") as? JsonObject
    return this?.tag == "too_many_write_operations" ||
            relocationError?.tag == "too_many_write_operations"
}

/**
 * Maps a RelocationBatchErrorEntry, see
 * https://www.dropbox.com/developers/documentation/http/documentation#files-move_batch-check
 */
private fun JsonObject?.toRelocationException(itemId: String): CloudBridgeException {
    val relocationError = this?.get("relocation_error") as? JsonObject
    val relocationTag = relocationError?.tag
    val detailTag = (relocationTag?.let { relocationError[it] } as? JsonObject)?.tag
    return when {
        relocationTag == "to" && detailTag == "conflict" -> CloudBridgeException.ConflictException(
            itemId
        )
        relocationTag == "from_lookup" && detailTag == "not_found" -> {
            CloudBridgeException.NotFoundException(itemId)
        }
        relocationTag == "to" && detailTag == "insufficient_space" -> {
            CloudBridgeException.InsufficientSpaceException()
        }
        isTooManyWriteOperations() -> CloudBridgeException.RateLimitException(retryAfter = null)
        else -> CloudBridgeException.Unknown(
            IllegalStateException("Failed to move '$itemId': $this")
        )
    }
}

private val JsonObject.tag: String?
    get() = (get(".tag") as? JsonPrimitive)?.contentOrNull

private const val DEFAULT_CHUNK_SIZE = 8 * 1024 * 1024

/**
 * Maximum number of entries Dropbox accepts in one `finish_batch_v2` request.
 */
internal const val FINISH_BATCH_MAX_ENTRIES = 1000

/**
 * Maximum number of batch entries of which the content is uploaded at the same time.
 */
private const val BATCH_UPLOAD_PARALLELISM = 5

/**
 * Maximum number of entries Dropbox accepts in one `move_batch_v2` request.
 */
internal const val MOVE_BATCH_MAX_ENTRIES = 1000

/**
 * How long to wait before the first check of an asynchronous `move_batch_v2` job, so small
 * batches return quickly.
 */
private val DEFAULT_MOVE_BATCH_FIRST_POLL_DELAY = 500.milliseconds

/**
 * How long to wait between later checks of an asynchronous `move_batch_v2` job. Dropbox moves
 * about one entry per second, so larger batches take minutes and polling more often only costs
 * requests that count towards the rate limit.
 */
private val DEFAULT_MOVE_BATCH_POLL_INTERVAL = 2.seconds