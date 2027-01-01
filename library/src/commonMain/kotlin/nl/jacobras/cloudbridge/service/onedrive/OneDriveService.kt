package nl.jacobras.cloudbridge.service.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.plugins.ResponseException
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.contentType
import io.ktor.http.decodeURLPart
import io.ktor.http.encodeURLPath
import io.ktor.http.encodeURLPathPart
import kotlinx.io.Sink
import kotlinx.io.Source
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import nl.jacobras.cloudbridge.CloudBridge.logger
import nl.jacobras.cloudbridge.CloudBridgeException
import nl.jacobras.cloudbridge.auth.ClientInfo
import nl.jacobras.cloudbridge.auth.CloudAccessToken
import nl.jacobras.cloudbridge.auth.OAuthTokenRefresher
import nl.jacobras.cloudbridge.auth.TokenRefresher
import nl.jacobras.cloudbridge.auth.TokenResponse
import nl.jacobras.cloudbridge.batch.BatchMoveCloudService
import nl.jacobras.cloudbridge.batch.BatchMoveEntry
import nl.jacobras.cloudbridge.batch.BatchMoveResult
import nl.jacobras.cloudbridge.batch.BatchTextUploadCloudService
import nl.jacobras.cloudbridge.batch.BatchTextUploadEntry
import nl.jacobras.cloudbridge.batch.BatchUploadProgress
import nl.jacobras.cloudbridge.batch.BatchUploadResult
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
import nl.jacobras.cloudbridge.service.oauth.OAuthCloudService
import nl.jacobras.cloudbridge.util.BatchProgressTracker
import nl.jacobras.cloudbridge.util.base64Length
import nl.jacobras.cloudbridge.util.encodeUtf8
import nl.jacobras.cloudbridge.util.forEachChunk
import nl.jacobras.cloudbridge.util.mapUnknownErrors
import nl.jacobras.cloudbridge.util.parseRetryAfterHeader
import nl.jacobras.cloudbridge.util.reportChunkSent
import nl.jacobras.cloudbridge.util.retryAfter
import nl.jacobras.cloudbridge.util.transferTo
import nl.jacobras.cloudbridge.util.utf8Size
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

public class OneDriveService internal constructor(
    clientInfo: ClientInfo,
    token: CloudAccessToken?,
    httpClientOverride: HttpClient? = null,
    rateLimiter: RateLimiter? = RateLimiter(
        maxConcurrent = 5,
        maxRatePerSecond = 5.0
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
), DeltaCloudService, BatchTextUploadCloudService, BatchMoveCloudService {

    override val baseUrl: String = "https://graph.microsoft.com/"
    internal val api = ktorfit.createOneDriveApi()
    private val apiWithoutAuth = ktorfitWithoutAuth.createOneDriveApi()
    internal var uploadChunkSize = DEFAULT_CHUNK_SIZE
    private val appRoot = tokenScopedCache<DriveItemId>()
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    /**
     * Maximum size of the JSON of a single `$batch` request. Graph limits write requests
     * to 4 MB: https://learn.microsoft.com/en-us/graph/use-the-api
     */
    internal var batchMaxBytes = BATCH_MAX_BYTES

    override val errorMapper: ResponseException.(String) -> CloudBridgeException = { itemId ->
        mapStatus(
            status = response.status,
            itemId = itemId,
            retryAfter = response.retryAfter(),
            cause = this
        )
    }

    private fun mapStatus(
        status: HttpStatusCode,
        itemId: String,
        retryAfter: Duration?,
        cause: Throwable
    ): CloudBridgeException {
        return when (status) {
            HttpStatusCode.NotFound -> {
                CloudBridgeException.NotFoundException(itemId)
            }
            HttpStatusCode.Unauthorized -> {
                CloudBridgeException.NotAuthenticatedException(cause = cause)
            }
            HttpStatusCode.InsufficientStorage -> {
                CloudBridgeException.InsufficientSpaceException()
            }
            HttpStatusCode.Conflict -> {
                CloudBridgeException.ConflictException(itemId)
            }
            HttpStatusCode.TooManyRequests -> {
                CloudBridgeException.RateLimitException(retryAfter)
            }
            else -> {
                CloudBridgeException.Unknown(cause)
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
            name = listOf(response.givenName, response.familyName).joinToString(separator = " "),
            emailAddress = response.email,
            accountId = response.sub
        )
    }

    override suspend fun getFileInfo(path: FilePath): CloudFile = tryCall(path.toString()) {
        val item = api.getItemByPath(path.toString(withLeadingSlash = false))
        if (item.folder != null) {
            throw CloudBridgeException.NotFoundException(path.toString())
        }
        item.toCloudFile(path)
    }

    override suspend fun getFolderInfo(path: FolderPath): CloudFolder {
        require(!path.isRoot) { "Can't get info for the root folder" }

        return tryCall(path.toString()) {
            val item = api.getItemByPath(path.toString(withLeadingSlash = false))
            if (item.folder == null) {
                throw CloudBridgeException.NotFoundException(path.toString())
            }
            CloudFolder(id = CloudItemId(item.id), path = path, name = item.name)
        }
    }

    @Suppress("UseRequire")
    override suspend fun listFiles(path: FolderPath, cursor: ListCursor?): ListResult {
        if (cursor != null && !cursor.value.startsWith(baseUrl)) {
            throw CloudBridgeException.IllegalArgumentException("Invalid OneDrive list cursor")
        }
        return tryCall(path.toString()) {
            val response = when {
                cursor != null -> api.listFilesByUrl(cursor.value)
                path.isRoot -> api.listFiles()
                else -> api.listFiles(path.toString(withLeadingSlash = false))
            }
            ListResult(
                items = response.files.map { it.toCloudItem(parent = path) },
                nextCursor = response.nextLink?.let(::ListCursor)
            )
        }
    }

    private fun DriveItem.toCloudItem(parent: FolderPath): CloudItem {
        val childPath = if (parent.isRoot) "/$name" else "$parent/$name"
        return if (folder != null) {
            CloudFolder(
                id = CloudItemId(id),
                path = childPath.asFolderPath(),
                name = name,
            )
        } else {
            CloudFile(
                id = CloudItemId(id),
                path = childPath.asFilePath(),
                name = name,
                sizeInBytes = size ?: error("Missing size for folder"),
                modified = Instant.parse(lastModified),
                revision = eTag ?: error("Missing eTag for file")
            )
        }
    }

    override suspend fun createFolder(path: FolderPath): CloudFolder = tryCall {
        val content = json.encodeToString(CreateFolderArg(name = path.name))
        val response = if (path.parent.isRoot) {
            api.createFolder(content)
        } else {
            api.createFolder(path.parent.toString(withLeadingSlash = false), content)
        }
        CloudFolder(
            id = CloudItemId(response.id),
            path = path,
            name = response.name
        )
    }

    override suspend fun createFile(path: FilePath, content: String): CloudFile = tryCall {
        val response = api.createFile(
            path = path.toString(withLeadingSlash = false),
            contentType = "text/plain",
            content = content.encodeUtf8()
        )
        response.toCloudFile(path)
    }

    override suspend fun updateFile(id: CloudItemId, content: String): CloudFile {
        val response = tryCall(id.value) {
            api.updateFile(
                id = id.value,
                contentType = "text/plain",
                content = content.encodeUtf8()
            )
        }
        return response.toCloudFile(response.resolvePath())
    }

    override suspend fun createFile(
        path: FilePath,
        source: suspend () -> Source,
        sizeInBytes: Long?,
        mimeType: String,
        onProgress: ((bytesSent: Long, totalBytes: Long?) -> Unit)?
    ): CloudFile {
        return upload(
            itemId = path.toString(),
            source = source,
            sizeInBytes = sizeInBytes,
            onProgress = onProgress,
            uploadSingle = { content ->
                api.createFile(path.toString(withLeadingSlash = false), mimeType, content)
            },
            createSession = {
                api.createUploadSession(
                    path.toString(withLeadingSlash = false),
                    json.encodeToString(CreateUploadSessionArg())
                )
            }
        ).toCloudFile(path)
    }

    override suspend fun updateFile(
        id: CloudItemId,
        source: suspend () -> Source,
        sizeInBytes: Long?,
        mimeType: String,
        onProgress: ((bytesSent: Long, totalBytes: Long?) -> Unit)?
    ): CloudFile {
        val response = upload(
            itemId = id.value,
            source = source,
            sizeInBytes = sizeInBytes,
            onProgress = onProgress,
            uploadSingle = { content -> api.updateFile(id.value, mimeType, content) },
            createSession = {
                api.createUploadSessionById(id.value, json.encodeToString(CreateUploadSessionArg()))
            }
        )
        return response.toCloudFile(response.resolvePath())
    }

    override suspend fun uploadTextFiles(
        entries: List<BatchTextUploadEntry>,
        onProgress: ((BatchUploadProgress) -> Unit)?
    ): List<BatchUploadResult<BatchTextUploadEntry>> {
        val results = arrayOfNulls<BatchUploadResult<BatchTextUploadEntry>>(entries.size)
        val progress = BatchProgressTracker(
            sizes = entries.map { it.content.utf8Size() },
            onProgress = onProgress
        )

        suspend fun setResult(index: Int, result: BatchUploadResult<BatchTextUploadEntry>) {
            results[index] = result
            if (result is BatchUploadResult.Success) {
                progress.onFileSentAndUploaded(index)
            }
        }

        val requests = entries.mapIndexed { index, entry -> entry.toPendingBatchRequest(index) }
        val (fitting, tooLarge) = requests.partition { it.estimatedSize <= batchMaxBytes }
        for (request in tooLarge) {
            setResult(request.index, uploadOnItsOwn(entries[request.index]))
        }

        runGraphBatches(
            requests = fitting,
            onResponse = { index, response ->
                setResult(
                    index,
                    response.toBatchResult(entries[index])
                )
            },
            onFailure = { index, error ->
                results[index] = BatchUploadResult.Failure(entries[index], error)
            }
        )

        return results.map { checkNotNull(it) }
    }

    override suspend fun moveItems(entries: List<BatchMoveEntry>): List<BatchMoveResult> {
        val results = arrayOfNulls<BatchMoveResult>(entries.size)

        // Destinations are resolved to folder ids up front and Graph runs sub-requests in any
        // order. A destination inside a folder that's moved in the same call would resolve to an
        // id that then lives elsewhere, so the item would silently end up at the folder's new
        // location. Such entries are rejected instead.
        val movedFolders = mutableMapOf<Int, FolderPath>()
        entries.forEachIndexed { index, entry ->
            if (entry !is BatchMoveEntry.Folder) return@forEachIndexed
            try {
                movedFolders[index] = getFolderPath(entry.id)
            } catch (e: CloudBridgeException) {
                results[index] = BatchMoveResult.Failure(entry, e)
            }
        }
        entries.forEachIndexed { index, entry ->
            if (results[index] != null) return@forEachIndexed
            val movedAncestor = movedFolders.entries.firstOrNull { (folderIndex, folder) ->
                folderIndex != index && entry.newParent.isAtOrInside(folder)
            }?.value
            if (movedAncestor != null) {
                results[index] = BatchMoveResult.Failure(
                    entry,
                    CloudBridgeException.IllegalArgumentException(
                        "Destination '${entry.newParent}' is inside '$movedAncestor', which is moved in the same batch"
                    )
                )
            }
        }
        val remaining = entries.indices.filter { results[it] == null }

        val parentIds = remaining.map { entries[it].newParent }.distinct().associateWith { parent ->
            try {
                Result.success(resolveParentId(parent))
            } catch (e: CloudBridgeException) {
                Result.failure(e)
            }
        }

        val requests = remaining.mapNotNull { index ->
            val entry = entries[index]
            parentIds.getValue(entry.newParent).fold(
                onSuccess = { parentId ->
                    entry.toPendingMoveRequest(index, parentId)
                },
                onFailure = { error ->
                    results[index] = BatchMoveResult.Failure(entry, error as CloudBridgeException)
                    null
                }
            )
        }

        runGraphBatches(
            requests = requests,
            onResponse = { index, response ->
                results[index] = response.toMoveResult(entries[index])
            },
            onFailure = { index, error ->
                results[index] = BatchMoveResult.Failure(entries[index], error)
            }
        )

        return results.map { checkNotNull(it) }
    }

    private val BatchMoveEntry.newParent: FolderPath
        get() = when (this) {
            is BatchMoveEntry.File -> newPath.toFolderPath()
            is BatchMoveEntry.Folder -> newPath.parent
        }

    /**
     * Whether this path is [folder] or inside it. OneDrive paths are case-insensitive.
     */
    private fun FolderPath.isAtOrInside(folder: FolderPath): Boolean {
        val path = toString().lowercase()
        val folderPath = folder.toString().lowercase()
        return path == folderPath || path.startsWith("$folderPath/")
    }

    private suspend fun getFolderPath(id: CloudItemId): FolderPath {
        val item = tryCall(id.value) { api.getItemById(id.value) }
        return item.resolveRelativePath().asFolderPath()
    }

    private val BatchMoveEntry.newName: String
        get() = when (this) {
            is BatchMoveEntry.File -> newPath.name
            is BatchMoveEntry.Folder -> newPath.name
        }

    private fun BatchMoveEntry.toPendingMoveRequest(
        index: Int,
        parentId: String
    ): PendingBatchRequest {
        val url = "/me/drive/items/${id.value.encodeURLPathPart()}"
        val body = json.encodeToJsonElement(
            MoveArg(
                name = newName,
                parent = MoveParentReference(parentId)
            )
        )
        return PendingBatchRequest(index, url, body.toString().length.toLong()) { requestId ->
            GraphBatchSubRequest(
                id = requestId,
                method = "PATCH",
                url = url,
                headers = mapOf(HttpHeaders.ContentType to "application/json"),
                body = body
            )
        }
    }

    private fun GraphBatchSubResponse?.toMoveResult(entry: BatchMoveEntry): BatchMoveResult {
        val itemId = entry.id.value
        if (this == null) {
            return BatchMoveResult.Failure(
                entry,
                CloudBridgeException.Unknown(IllegalStateException("Missing batch response for '$itemId'"))
            )
        }
        if (status !in 200..299) {
            val error = mapStatus(
                status = HttpStatusCode.fromValue(status),
                itemId = itemId,
                retryAfter = retryAfter(),
                cause = IllegalStateException("Batch move of '$itemId' failed with HTTP $status: ${jsonBody()}")
            )
            return BatchMoveResult.Failure(entry, error)
        }
        return try {
            val item = mapUnknownErrors {
                json.decodeFromJsonElement<DriveItem>(checkNotNull(jsonBody()))
            }
            // Graph fails instead of renaming on a conflict, so the item is at the requested path.
            val movedItem = when (entry) {
                is BatchMoveEntry.File -> item.toCloudFile(entry.newPath)
                is BatchMoveEntry.Folder -> CloudFolder(
                    id = CloudItemId(item.id),
                    path = entry.newPath,
                    name = item.name
                )
            }
            BatchMoveResult.Success(entry, movedItem)
        } catch (e: CloudBridgeException) {
            BatchMoveResult.Failure(entry, e)
        }
    }

    /**
     * Sends [requests] in `$batch` requests. Sends rate-limited requests again in new batches, and
     * unauthorized requests once more after refreshing the token, as [tryCall] only sees the
     * batch request itself succeed. Calls [onResponse] for every request that got a final response
     * (or no response at all), and [onFailure] for requests of which the batch failed, that stayed
     * rate-limited, or of which the token couldn't be refreshed.
     */
    private suspend fun runGraphBatches(
        requests: List<PendingBatchRequest>,
        onResponse: suspend (index: Int, response: GraphBatchSubResponse?) -> Unit,
        onFailure: (index: Int, error: CloudBridgeException) -> Unit
    ) {
        var pending = requests
        // Per request, so retries of other requests don't use up its allowance.
        val rateLimitRetries = mutableMapOf<Int, Int>()
        var refreshedAfterUnauthorized = false
        while (pending.isNotEmpty()) {
            val round = sendGraphBatches(
                requests = pending,
                retryUnauthorized = !refreshedAfterUnauthorized,
                onResponse = onResponse,
                onFailure = onFailure
            )
            val unauthorizedToRetry = if (round.unauthorized.isEmpty()) {
                emptyList()
            } else {
                refreshedAfterUnauthorized = true
                refreshForUnauthorized(round, onResponse, onFailure)
            }
            val rateLimitedToRetry = if (round.rateLimited.isEmpty()) {
                emptyList()
            } else {
                backOffRateLimited(round.rateLimited, rateLimitRetries, onFailure)
            }
            pending = unauthorizedToRetry + rateLimitedToRetry
        }
    }

    /**
     * Sends [requests] once, in as many `$batch` requests as needed. Requests that were rate
     * limited, or unauthorized if [retryUnauthorized], are collected in the result to be retried;
     * the others go to [onResponse] or [onFailure].
     */
    private suspend fun sendGraphBatches(
        requests: List<PendingBatchRequest>,
        retryUnauthorized: Boolean,
        onResponse: suspend (index: Int, response: GraphBatchSubResponse?) -> Unit,
        onFailure: (index: Int, error: CloudBridgeException) -> Unit
    ): GraphBatchRound {
        val round = GraphBatchRound()
        for (batch in requests.toBatches()) {
            val (responses, usedToken) = try {
                val sent = sendBatch(GraphBatchRequest(batch.map { it.createRequest(it.id) }))
                sent.response.responses.associateBy { it.id } to sent.usedToken
            } catch (e: CloudBridgeException) {
                batch.forEach { onFailure(it.index, e) }
                continue
            }
            for (request in batch) {
                val response = responses[request.id]
                when (response?.status) {
                    HttpStatusCode.TooManyRequests.value -> {
                        round.rateLimited += request to response.retryAfter()
                    }
                    HttpStatusCode.Unauthorized.value if retryUnauthorized && usedToken != null -> {
                        round.unauthorized += request to response
                        round.unauthorizedToken = round.unauthorizedToken ?: usedToken
                    }
                    else -> onResponse(request.index, response)
                }
            }
        }
        return round
    }

    /**
     * Refreshes the token for the unauthorized requests of [round].
     *
     * @return The requests to send again, or none if the token couldn't be refreshed, in which
     * case their 401 response or the refresh error is reported instead.
     */
    private suspend fun refreshForUnauthorized(
        round: GraphBatchRound,
        onResponse: suspend (index: Int, response: GraphBatchSubResponse?) -> Unit,
        onFailure: (index: Int, error: CloudBridgeException) -> Unit
    ): List<PendingBatchRequest> {
        val refreshed = try {
            refreshAfterUnauthorized(checkNotNull(round.unauthorizedToken))
        } catch (e: CloudBridgeException) {
            round.unauthorized.forEach { (request, _) -> onFailure(request.index, e) }
            return emptyList()
        }
        if (!refreshed) {
            logger.warn(
                "${round.unauthorized.size} batch requests unauthorized and token can't be refreshed",
                null
            )
            round.unauthorized.forEach { (request, response) ->
                onResponse(
                    request.index,
                    response
                )
            }
            return emptyList()
        }
        logger.log("Token refreshed after ${round.unauthorized.size} unauthorized batch requests, retrying them")
        return round.unauthorized.map { it.first }
    }

    /**
     * Waits before rate-limited requests are sent again. Requests that asked to wait longer than
     * allowed, or that were retried too often themselves, fail on their own, so they don't make
     * the requests that can still be retried fail too.
     *
     * @param retries The number of rate-limit retries per request index so far, updated here.
     * @return The requests to send again.
     */
    private suspend fun backOffRateLimited(
        rateLimited: List<Pair<PendingBatchRequest, Duration?>>,
        retries: MutableMap<Int, Int>,
        onFailure: (index: Int, error: CloudBridgeException) -> Unit
    ): List<PendingBatchRequest> {
        val maxRetryDelay = rateLimiter?.maxRetryDelay ?: Duration.ZERO
        val retryable = mutableListOf<PendingBatchRequest>()
        var delay = Duration.ZERO
        for ((request, retryAfter) in rateLimited) {
            val attempt = retries[request.index] ?: 0
            val wait = batchRetryBackoff(attempt)?.let { maxOf(retryAfter ?: Duration.ZERO, it) }
            if (wait == null || wait > maxRetryDelay) {
                onFailure(request.index, CloudBridgeException.RateLimitException(retryAfter))
            } else {
                retries[request.index] = attempt + 1
                retryable += request
                delay = maxOf(delay, wait)
            }
        }
        if (retryable.isNotEmpty()) {
            rateLimiter?.pause(delay)
        }
        return retryable
    }

    /**
     * Sends [request]. [tryCall] can refresh the token before or between its attempts, so the
     * token is taken from the final attempt itself.
     */
    private suspend fun sendBatch(request: GraphBatchRequest): SentGraphBatch {
        val body = json.encodeToString(request)
        return tryCall {
            val tokenBeforeSending = currentToken
            val response = clientWithAuth.post("${baseUrl}v1.0/\$batch") {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            SentGraphBatch(
                response = json.decodeFromString<GraphBatchResponse>(response.bodyAsText()),
                usedToken = getUsedToken(
                    authHeader = response.request.headers[HttpHeaders.Authorization],
                    tokenBeforeSending = tokenBeforeSending
                )
            )
        }
    }

    private fun BatchTextUploadEntry.toPendingBatchRequest(index: Int): PendingBatchRequest {
        val url = when (this) {
            is BatchTextUploadEntry.Create -> {
                val pathPart = path.toString(withLeadingSlash = false).encodeURLPath()
                "/me/drive/special/approot:/$pathPart:/content"
            }
            is BatchTextUploadEntry.Update -> {
                val idPart = id.value.encodeURLPathPart()
                "/me/drive/items/$idPart/content"
            }
        }
        // The body is a JSON string of the Base64 encoded content, which needs no escaping.
        val bodySize = base64Length(content.utf8Size()) + 2
        return PendingBatchRequest(index, url, bodySize) { requestId ->
            GraphBatchSubRequest(
                id = requestId,
                method = "PUT",
                url = url,
                headers = mapOf(HttpHeaders.ContentType to "text/plain"),
                body = JsonPrimitive(Base64.encode(content.encodeUtf8()))
            )
        }
    }

    /**
     * Splits these requests into batches of up to [BATCH_MAX_REQUESTS] requests and [batchMaxBytes].
     */
    private fun List<PendingBatchRequest>.toBatches(): List<List<PendingBatchRequest>> {
        val batches = mutableListOf<List<PendingBatchRequest>>()
        var current = mutableListOf<PendingBatchRequest>()
        var currentSize = 0L
        for (request in this) {
            val isFull = current.size == BATCH_MAX_REQUESTS ||
                    currentSize + request.estimatedSize > batchMaxBytes
            if (current.isNotEmpty() && isFull) {
                batches += current
                current = mutableListOf()
                currentSize = 0L
            }
            current += request
            currentSize += request.estimatedSize
        }
        if (current.isNotEmpty()) {
            batches += current
        }
        return batches
    }

    private fun GraphBatchSubResponse.retryAfter(): Duration? {
        val value = headers.entries.firstOrNull {
            it.key.equals(
                HttpHeaders.RetryAfter,
                ignoreCase = true
            )
        }?.value
        return parseRetryAfterHeader(value, Clock.System.now())
    }

    /**
     * The JSON body of this response. Graph returns a body as a Base64 encoded string when the
     * request body was Base64 encoded (such as an upload), so we first need to decode it.
     */
    private fun GraphBatchSubResponse.jsonBody(): JsonElement? {
        val body = body
        if (body !is JsonPrimitive || !body.isString) return body
        return try {
            json.parseToJsonElement(Base64.decode(body.content).decodeToString())
        } catch (_: IllegalArgumentException) {
            // Not Base64 or not JSON (SerializationException is an IllegalArgumentException).
            body
        }
    }

    private suspend fun GraphBatchSubResponse?.toBatchResult(
        entry: BatchTextUploadEntry
    ): BatchUploadResult<BatchTextUploadEntry> {
        val itemId = entry.itemId
        if (this == null) {
            return BatchUploadResult.Failure(
                entry,
                CloudBridgeException.Unknown(IllegalStateException("Missing batch response for '$itemId'"))
            )
        }
        if (status !in 200..299) {
            val error = mapStatus(
                status = HttpStatusCode.fromValue(status),
                itemId = itemId,
                retryAfter = retryAfter(),
                cause = IllegalStateException("Batch request for '$itemId' failed with HTTP $status: ${jsonBody()}")
            )
            return BatchUploadResult.Failure(entry, error)
        }
        return try {
            val item =
                mapUnknownErrors { json.decodeFromJsonElement<DriveItem>(checkNotNull(jsonBody())) }
            val path = when (entry) {
                is BatchTextUploadEntry.Create -> entry.path
                is BatchTextUploadEntry.Update -> item.resolvePath()
            }
            BatchUploadResult.Success(entry, item.toCloudFile(path))
        } catch (e: CloudBridgeException) {
            BatchUploadResult.Failure(entry, e)
        }
    }

    private suspend fun uploadOnItsOwn(
        entry: BatchTextUploadEntry
    ): BatchUploadResult<BatchTextUploadEntry> {
        return try {
            val file = when (entry) {
                is BatchTextUploadEntry.Create -> createFile(entry.path, entry.content)
                is BatchTextUploadEntry.Update -> updateFile(entry.id, entry.content)
            }
            BatchUploadResult.Success(entry, file)
        } catch (e: CloudBridgeException) {
            BatchUploadResult.Failure(entry, e)
        }
    }

    /**
     * Resolves the path of this item relative to the app root (of which the path is fetched once
     * per account and then cached). Must not be called from within [tryCall], as the app root
     * lookup is a request of its own.
     */
    private suspend fun DriveItem.resolvePath(): FilePath = resolveRelativePath().asFilePath()

    private suspend fun DriveItem.resolveRelativePath(): String {
        val root = getAppRootId()
        return mapUnknownErrors {
            val parentPath = root.parent?.path ?: error("Missing parent path for app root")
            val rootName = root.name ?: error("Missing name for app root")
            val rootPath = "${parentPath.decodeURLPart()}/$rootName"

            // Graph returns e.g. "/drive/root:/Apps/My%20App/folder" for an item in "/folder".
            // Paths are percent-encoded, names aren't, so compare decoded.
            val relativeFolder = parent.path.decodeURLPart().removePrefix(rootPath)
            "$relativeFolder/$name"
        }
    }

    /**
     * The app root folder, fetched once per account and then cached.
     */
    private suspend fun getAppRootId(): DriveItemId {
        return appRoot.getOrFetch { tryCall { api.getAppRoot() } }
    }

    override suspend fun moveFile(id: CloudItemId, newPath: FilePath): CloudFile {
        val response = move(id, newPath.toFolderPath(), newPath.name)
        return response.toCloudFile(response.resolvePath())
    }

    override suspend fun moveFolder(id: CloudItemId, newPath: FolderPath): CloudFolder {
        require(!newPath.isRoot) { "Can't move a folder to the root folder itself" }

        val response = move(id, newPath.parent, newPath.name)
        return CloudFolder(
            id = CloudItemId(response.id),
            path = response.resolveRelativePath().asFolderPath(),
            name = response.name
        )
    }

    /**
     * Graph moves items by parent folder id, so that's looked up first.
     */
    private suspend fun move(id: CloudItemId, parent: FolderPath, name: String): DriveItem {
        val parentId = resolveParentId(parent)
        val arg = MoveArg(
            name = name,
            parent = MoveParentReference(parentId)
        )
        return tryCall(id.value) {
            api.move(
                id = id.value,
                content = json.encodeToString(arg)
            )
        }
    }

    /**
     * Looks up the id of [parent], which Graph needs to move an item into it.
     */
    private suspend fun resolveParentId(parent: FolderPath): String {
        return if (parent.isRoot) {
            getAppRootId().id
        } else {
            tryCall(parent.toString()) {
                api.getItemByPath(parent.toString(withLeadingSlash = false)).id
            }
        }
    }

    /**
     * Uploads the content opened by [source] with [uploadSingle] if it fits in one chunk, otherwise
     * in an upload session created by [createSession]. Upload sessions require [sizeInBytes].
     */
    @Suppress("UseRequire")
    private suspend fun upload(
        itemId: String,
        source: suspend () -> Source,
        sizeInBytes: Long?,
        onProgress: ((bytesSent: Long, totalBytes: Long?) -> Unit)?,
        uploadSingle: suspend (ByteArray) -> DriveItem,
        createSession: suspend () -> UploadSession
    ): DriveItem {
        var uploadUrl: String? = null
        var response: DriveItem? = null
        forEachChunk(source, uploadChunkSize) { chunk, offset, isLast ->
            if (offset == 0L && isLast) {
                response = tryCall(itemId) { uploadSingle(chunk) }
                onProgress?.reportChunkSent(sizeInBytes, offset, chunk.size, isLast)
                return@forEachChunk
            }

            val total = sizeInBytes ?: throw CloudBridgeException.IllegalArgumentException(
                "sizeInBytes is required for OneDrive uploads larger than $uploadChunkSize bytes, but it was null"
            )
            val end = offset + chunk.size - 1
            if (!isLast && end >= total) {
                throw CloudBridgeException.IllegalArgumentException(
                    "Content is larger than sizeInBytes ($total bytes)"
                )
            }
            if (isLast && end + 1 != total) {
                throw CloudBridgeException.IllegalArgumentException(
                    "Content size (${end + 1} bytes) doesn't match sizeInBytes ($total bytes)"
                )
            }
            val url = uploadUrl ?: tryCall(itemId) {
                createSession().uploadUrl
            }.also { uploadUrl = it }

            tryCall(itemId) {
                // The upload URL is pre-authenticated, so it needs to be sent without an Authorization header
                val chunkResponse = clientWithoutAuth.put(url) {
                    header(HttpHeaders.ContentRange, "bytes $offset-$end/$total")
                    setBody(ByteArrayContent(chunk, ContentType.Application.OctetStream))
                }
                if (isLast) {
                    response = json.decodeFromString<DriveItem>(chunkResponse.bodyAsText())
                }
            }
            onProgress?.reportChunkSent(total, offset, chunk.size, isLast)
        }
        return checkNotNull(response)
    }

    private fun DriveItem.toCloudFile(path: FilePath): CloudFile = mapUnknownErrors {
        CloudFile(
            id = CloudItemId(id),
            path = path,
            name = name,
            sizeInBytes = size ?: error("Missing size for file"),
            modified = Instant.parse(lastModified),
            revision = eTag ?: error("Missing eTag for file")
        )
    }

    override suspend fun downloadFile(id: CloudItemId): String = tryCall(id.value) {
        api.downloadFileById(id.value)
    }

    override suspend fun downloadFile(id: CloudItemId, sink: Sink): Unit = tryCall(id.value) {
        api.downloadFileByIdStreaming(id.value).execute { it.bodyAsChannel().transferTo(sink) }
    }

    override suspend fun delete(id: CloudItemId): Unit = tryCall(id.value) {
        api.deleteById(id.value)
    }

    override suspend fun getDelta(previousCursor: DeltaCursor): DeltaResult {
        val rootId = getAppRootId().id

        var response = tryCall {
            if (previousCursor == DeltaCursor.INITIAL) {
                api.getDelta()
            } else {
                api.getDeltaByUrl(previousCursor.value)
            }
        }
        val items = response.items.toMutableList()
        while (response.deltaLink == null) {
            val nextLink = response.nextLink
                ?: throw CloudBridgeException.Unknown(IllegalStateException("Missing next link"))
            response = tryCall { api.getDeltaByUrl(nextLink) }
            items += response.items
        }

        // The same item can appear more than once; the last occurrence is the latest.
        val itemsById = items.associateBy { it.id }
        val paths = mutableMapOf(rootId to "/")
        fun resolvePath(id: String): String? = paths.getOrPut(id) {
            val item = itemsById[id] ?: return null
            val name = item.name ?: return null
            val parentPath = resolvePath(item.parent?.id ?: return null) ?: return null
            if (parentPath == "/") "/$name" else "$parentPath/$name"
        }

        return mapUnknownErrors {
            DeltaResult(
                newCursor = DeltaCursor(response.deltaLink),
                changes = itemsById.values.filter { it.id != rootId }.map {
                    val path =
                        resolvePath(it.id) ?: it.name?.let { name -> "/$name" } ?: "/${it.id}"
                    val isFolder = it.folder != null
                    if (it.deleted != null) {
                        DeletedDeltaChange(
                            itemId = CloudItemId(it.id),
                            path = if (isFolder) path.asFolderPath() else path.asFilePath()
                        )
                    } else {
                        UpdatedDeltaChange(
                            itemId = CloudItemId(it.id),
                            path = if (isFolder) path.asFolderPath() else path.asFilePath(),
                            name = it.name ?: error("Missing name"),
                            revision = it.eTag,
                            modified = it.lastModified?.let(Instant::parse)
                        )
                    }
                }
            )
        }
    }
}

private val BatchTextUploadEntry.itemId: String
    get() = when (this) {
        is BatchTextUploadEntry.Create -> path.toString()
        is BatchTextUploadEntry.Update -> id.value
    }

private const val DEFAULT_CHUNK_SIZE = 10 * 1024 * 1024

/**
 * Maximum number of requests in a single `$batch` request:
 * https://learn.microsoft.com/en-us/graph/json-batching
 */
internal const val BATCH_MAX_REQUESTS = 20

/**
 * Graph limits write requests to 4 MB; this leaves room for the JSON around the requests.
 */
private const val BATCH_MAX_BYTES = 3_500_000L

/**
 * Estimate of the JSON around a single request in a batch, apart from its URL and body.
 */
private const val BATCH_REQUEST_OVERHEAD = 100

/**
 * The [response] to a `$batch` request, and the token it was sent with.
 */
private class SentGraphBatch(
    val response: GraphBatchResponse,
    val usedToken: CloudAccessToken?
)

/**
 * The requests of one round of [OneDriveService.runGraphBatches] that can be resent.
 */
private class GraphBatchRound {
    val rateLimited = mutableListOf<Pair<PendingBatchRequest, Duration?>>()
    val unauthorized = mutableListOf<Pair<PendingBatchRequest, GraphBatchSubResponse>>()

    /**
     * The token sent with the first batch of which a request was unauthorized.
     */
    var unauthorizedToken: CloudAccessToken? = null
}

/**
 * A request in a `$batch` request, for the entry at [index]. The request itself is only built by
 * [createRequest] when its batch is sent, so large bodies aren't all kept in memory at once.
 *
 * @param estimatedBodySize Size of the JSON-encoded request body.
 */
private class PendingBatchRequest(
    val index: Int,
    url: String,
    estimatedBodySize: Long,
    val createRequest: (id: String) -> GraphBatchSubRequest
) {
    val id: String = index.toString()
    val estimatedSize: Long = url.length + estimatedBodySize + BATCH_REQUEST_OVERHEAD
}