@file:OptIn(InternalCloudBridgeApi::class)

package nl.jacobras.cloudbridge.service.dropbox

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.each
import assertk.assertions.hasSize
import assertk.assertions.isBetween
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEqualTo
import assertk.assertions.prop
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.jacobras.cloudbridge.CloudBridgeException
import nl.jacobras.cloudbridge.auth.CloudAccessToken
import nl.jacobras.cloudbridge.batch.BatchBinaryUploadEntry
import nl.jacobras.cloudbridge.batch.BatchTextUploadEntry
import nl.jacobras.cloudbridge.batch.BatchUploadProgress
import nl.jacobras.cloudbridge.batch.BatchUploadResult
import nl.jacobras.cloudbridge.internal.CloudBridgeInternals.applyDefaults
import nl.jacobras.cloudbridge.internal.InternalCloudBridgeApi
import nl.jacobras.cloudbridge.model.CloudItemId
import nl.jacobras.cloudbridge.model.asFilePath
import nl.jacobras.cloudbridge.ratelimit.RateLimiter
import nl.jacobras.cloudbridge.util.AlwaysZeroRandom
import nl.jacobras.cloudbridge.util.bufferOf
import nl.jacobras.cloudbridge.util.failingSource
import nl.jacobras.cloudbridge.util.testClientInfo
import kotlin.random.Random
import kotlin.test.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DropboxBatchUploadTest {

    @Test
    fun `small files are uploaded in sessions and committed at once`() = runTest {
        val engine = batchEngine()
        val service = service(engine)

        val results = service.uploadFiles(
            listOf("/a.txt", "/b.txt", "/c.txt").map {
                BatchBinaryUploadEntry.Create(it.asFilePath(), source = { bufferOf(3) })
            }
        )

        assertThat(results.map { (it as BatchUploadResult.Success).file.path.toString() })
            .containsExactly("/a.txt", "/b.txt", "/c.txt")
        assertThat(engine.requestHistory.map { it.endpoint }).containsExactly(
            "start",
            "start",
            "start",
            "finish_batch_v2"
        )
        assertThat(engine.requestHistory.take(3).map { it.headers["Dropbox-API-Arg"] })
            .each { it.isEqualTo("""{"close":true}""") }
        assertThat(engine.requestHistory.last().bodyText()).isEqualTo(
            """{"entries":[""" +
                    """{"cursor":{"session_id":"session1","offset":3},"commit":{"path":"/a.txt","mode":"add"}},""" +
                    """{"cursor":{"session_id":"session1","offset":3},"commit":{"path":"/b.txt","mode":"add"}},""" +
                    """{"cursor":{"session_id":"session1","offset":3},"commit":{"path":"/c.txt","mode":"add"}}""" +
                    """]}"""
        )
    }

    @Test
    fun `large file is uploaded in chunks and the session is closed with the last chunk`() =
        runTest {
            val engine = batchEngine()
            val service = service(engine)
            service.uploadChunkSize = 4
            val progress = mutableListOf<BatchUploadProgress>()

            val results = service.uploadFiles(
                entries = listOf(
                    BatchBinaryUploadEntry.Create(
                        "/archive.zip".asFilePath(),
                        source = { bufferOf(10) },
                        sizeInBytes = 10
                    )
                ),
                onProgress = { progress += it }
            )

            assertThat(results.single()).isInstanceOf<BatchUploadResult.Success<BatchBinaryUploadEntry>>()
            assertThat(engine.requestHistory.map { it.endpoint }).containsExactly(
                "start",
                "append_v2",
                "append_v2",
                "finish_batch_v2"
            )
            assertThat(
                engine.requestHistory.dropLast(1)
                    .map { it.headers["Dropbox-API-Arg"] }).containsExactly(
                """{}""",
                """{"cursor":{"session_id":"session1","offset":4}}""",
                """{"cursor":{"session_id":"session1","offset":8},"close":true}"""
            )
            assertThat(engine.requestHistory.last().bodyText()).isEqualTo(
                """{"entries":[{"cursor":{"session_id":"session1","offset":10},"commit":{"path":"/archive.zip","mode":"add"}}]}"""
            )
            assertThat(progress).containsExactly(
                BatchUploadProgress(
                    0,
                    entryBytesSent = 4,
                    entryTotalBytes = 10,
                    batchBytesSent = 4,
                    batchTotalBytes = 10,
                    filesUploaded = 0
                ),
                BatchUploadProgress(
                    0,
                    entryBytesSent = 8,
                    entryTotalBytes = 10,
                    batchBytesSent = 8,
                    batchTotalBytes = 10,
                    filesUploaded = 0
                ),
                BatchUploadProgress(
                    0,
                    entryBytesSent = 10,
                    entryTotalBytes = 10,
                    batchBytesSent = 10,
                    batchTotalBytes = 10,
                    filesUploaded = 0
                ),
                BatchUploadProgress(
                    0,
                    entryBytesSent = 10,
                    entryTotalBytes = 10,
                    batchBytesSent = 10,
                    batchTotalBytes = 10,
                    filesUploaded = 1
                )
            )
        }

    @Test
    fun `batch total is unknown until the size of every file is known`() = runTest {
        val service = service(batchEngine())
        val progress = mutableListOf<BatchUploadProgress>()

        service.uploadFiles(
            entries = listOf(
                BatchBinaryUploadEntry.Create("/a.txt".asFilePath(), source = { bufferOf(3) }),
                BatchBinaryUploadEntry.Create("/b.txt".asFilePath(), source = { bufferOf(5) })
            ),
            onProgress = { progress += it }
        )

        assertThat(progress.first().batchTotalBytes).isEqualTo(null)
        val last = progress.last()
        assertThat(last.batchBytesSent).isEqualTo(8L)
        assertThat(last.batchTotalBytes).isEqualTo(8L)
        assertThat(last.filesUploaded).isEqualTo(2)
    }

    @Test
    fun `failure of one entry doesn't fail the others`() = runTest {
        val engine = batchEngine(
            failures = mapOf(
                "/b.txt" to """{".tag":"failure","failure":{".tag":"path","path":{".tag":"conflict","conflict":{".tag":"file"}}}}""",
                "/c.txt" to """{".tag":"failure","failure":{".tag":"path","path":{".tag":"insufficient_space"}}}"""
            )
        )
        val service = service(engine)

        val results = service.uploadFiles(
            listOf("/a.txt", "/b.txt", "/c.txt").map {
                BatchBinaryUploadEntry.Create(it.asFilePath(), source = { bufferOf(3) })
            }
        )

        assertThat(results[0]).isInstanceOf<BatchUploadResult.Success<BatchBinaryUploadEntry>>()
        assertThat(results[1]).isInstanceOf<BatchUploadResult.Failure<BatchBinaryUploadEntry>>()
            .prop(BatchUploadResult.Failure<BatchBinaryUploadEntry>::error)
            .isInstanceOf<CloudBridgeException.ConflictException>()
        assertThat(results[2]).isInstanceOf<BatchUploadResult.Failure<BatchBinaryUploadEntry>>()
            .prop(BatchUploadResult.Failure<BatchBinaryUploadEntry>::error)
            .isInstanceOf<CloudBridgeException.InsufficientSpaceException>()
    }

    @Test
    fun `failing source fails only that entry and isn't committed`() = runTest {
        val engine = batchEngine()
        val service = service(engine)

        val results = service.uploadFiles(
            listOf(
                BatchBinaryUploadEntry.Create("/a.txt".asFilePath(), source = { bufferOf(3) }),
                BatchBinaryUploadEntry.Create("/b.txt".asFilePath(), source = { failingSource() })
            )
        )

        assertThat(results[0]).isInstanceOf<BatchUploadResult.Success<BatchBinaryUploadEntry>>()
        assertThat(results[1]).isInstanceOf<BatchUploadResult.Failure<BatchBinaryUploadEntry>>()
            .prop(BatchUploadResult.Failure<BatchBinaryUploadEntry>::error)
            .isInstanceOf<CloudBridgeException.SourceReadException>()
        assertThat(engine.finishBatchSizes()).containsExactly(1)
    }

    @Test
    fun `source throwing a non-IO exception fails only that entry`() = runTest {
        val engine = batchEngine()
        val service = service(engine)

        val results = service.uploadFiles(
            listOf(
                BatchBinaryUploadEntry.Create("/a.txt".asFilePath(), source = { bufferOf(3) }),
                BatchBinaryUploadEntry.Create(
                    "/b.txt".asFilePath(),
                    source = { throw IllegalStateException("No permission") }
                )
            )
        )

        assertThat(results[0]).isInstanceOf<BatchUploadResult.Success<BatchBinaryUploadEntry>>()
        assertThat(results[1]).isInstanceOf<BatchUploadResult.Failure<BatchBinaryUploadEntry>>()
            .prop(BatchUploadResult.Failure<BatchBinaryUploadEntry>::error)
            .isInstanceOf<CloudBridgeException.Unknown>()
        assertThat(engine.finishBatchSizes()).containsExactly(1)
    }

    @Test
    fun `more than 1000 entries are committed in multiple batches`() = runTest {
        val engine = batchEngine()
        val service = service(engine)

        val results = service.uploadFiles(
            List(FINISH_BATCH_MAX_ENTRIES + 1) {
                BatchBinaryUploadEntry.Create("/$it.txt".asFilePath(), source = { bufferOf(1) })
            }
        )

        assertThat(results.map { it::class }).each { it.isEqualTo(BatchUploadResult.Success::class) }
        assertThat(engine.finishBatchSizes()).containsExactly(FINISH_BATCH_MAX_ENTRIES, 1)
    }

    @Test
    fun `rate-limited commit is retried`() = runTest {
        var finishAttempts = 0
        val handler = batchHandler()
        val engine = MockEngine { request ->
            if (request.endpoint == "finish_batch_v2" && finishAttempts++ == 0) {
                respond(
                    content = """{"error":{"reason":{".tag":"too_many_write_operations"},"retry_after":1},"error_summary":""}""",
                    status = HttpStatusCode.TooManyRequests,
                    headers = headersOf(
                        HttpHeaders.ContentType to listOf("application/json"),
                        HttpHeaders.RetryAfter to listOf("1")
                    )
                )
            } else {
                handler(request)
            }
        }
        val service = service(engine)

        val results = service.uploadFiles(
            listOf(BatchBinaryUploadEntry.Create("/a.txt".asFilePath(), source = { bufferOf(3) }))
        )

        assertThat(results.single()).isInstanceOf<BatchUploadResult.Success<BatchBinaryUploadEntry>>()
        assertThat(engine.requestHistory.map { it.endpoint }).containsExactly(
            "start",
            "finish_batch_v2",
            "finish_batch_v2"
        )
    }

    @Test
    fun `only sessions that failed with too_many_write_operations are committed again`() = runTest {
        var finishAttempts = 0
        val throttling = batchHandler(
            failures = mapOf(
                "/b.txt" to TOO_MANY_WRITES_ENTRY,
                "/c.txt" to TOO_MANY_WRITES_PATH_ENTRY,
                "/d.txt" to """{".tag":"failure","failure":{".tag":"path","path":{".tag":"conflict","conflict":{".tag":"file"}}}}"""
            )
        )
        val handler = batchHandler()
        val engine = MockEngine { request ->
            if (request.endpoint == "finish_batch_v2" && finishAttempts++ == 0) {
                throttling(request)
            } else {
                handler(request)
            }
        }
        val service = service(engine)
        val progress = mutableListOf<BatchUploadProgress>()

        val results = service.uploadFiles(
            entries = listOf("/a.txt", "/b.txt", "/c.txt", "/d.txt").map {
                BatchBinaryUploadEntry.Create(it.asFilePath(), source = { bufferOf(3) })
            },
            onProgress = { progress += it }
        )

        assertThat(results[0]).isInstanceOf<BatchUploadResult.Success<BatchBinaryUploadEntry>>()
        assertThat(results[1]).isInstanceOf<BatchUploadResult.Success<BatchBinaryUploadEntry>>()
        assertThat(results[2]).isInstanceOf<BatchUploadResult.Success<BatchBinaryUploadEntry>>()
        assertThat(results[3]).isInstanceOf<BatchUploadResult.Failure<BatchBinaryUploadEntry>>()
            .prop(BatchUploadResult.Failure<BatchBinaryUploadEntry>::error)
            .isInstanceOf<CloudBridgeException.ConflictException>()
        assertThat(engine.committedPaths()).containsExactly(
            listOf("/a.txt", "/b.txt", "/c.txt", "/d.txt"),
            listOf("/b.txt", "/c.txt")
        )
        assertThat(progress.last().filesUploaded).isEqualTo(3)
    }

    @Test
    fun `sessions stay rate limited after the configured retries with back-off`() = runTest {
        val finishTimes = mutableListOf<Long>()
        val handler = batchHandler(failures = mapOf("/b.txt" to TOO_MANY_WRITES_ENTRY))
        val engine = MockEngine { request ->
            if (request.endpoint == "finish_batch_v2") {
                finishTimes += testScheduler.currentTime
            }
            handler(request)
        }
        val service = service(engine)

        val results = service.uploadFiles(
            listOf("/a.txt", "/b.txt").map {
                BatchBinaryUploadEntry.Create(it.asFilePath(), source = { bufferOf(3) })
            }
        )

        assertThat(results[0]).isInstanceOf<BatchUploadResult.Success<BatchBinaryUploadEntry>>()
        assertThat(results[1]).isInstanceOf<BatchUploadResult.Failure<BatchBinaryUploadEntry>>()
            .prop(BatchUploadResult.Failure<BatchBinaryUploadEntry>::error)
            .isInstanceOf<CloudBridgeException.RateLimitException>()
        // One attempt plus 3 retries, after 1, 2 and 4 seconds.
        assertThat(finishTimes).containsExactly(0L, 1_000L, 3_000L, 7_000L)
        assertThat(engine.committedPaths()).containsExactly(
            listOf("/a.txt", "/b.txt"),
            listOf("/b.txt"),
            listOf("/b.txt"),
            listOf("/b.txt")
        )
    }

    @Test
    fun `back-off of throttled commits gets up to 50 percent jitter`() = runTest {
        val finishTimes = mutableListOf<Long>()
        val handler = batchHandler(failures = mapOf("/a.txt" to TOO_MANY_WRITES_ENTRY))
        val engine = MockEngine { request ->
            if (request.endpoint == "finish_batch_v2") {
                finishTimes += testScheduler.currentTime
            }
            handler(request)
        }
        val service = service(engine).apply { batchRetryRandom = Random(seed = 42) }

        service.uploadFiles(
            listOf(BatchBinaryUploadEntry.Create("/a.txt".asFilePath(), source = { bufferOf(3) }))
        )

        val delays = finishTimes.zipWithNext { a, b -> b - a }
        assertThat(delays).hasSize(3)
        assertThat(delays[0]).isBetween(1_000L, 1_500L)
        assertThat(delays[1]).isBetween(2_000L, 3_000L)
        assertThat(delays[2]).isBetween(4_000L, 6_000L)
        assertThat(delays).isNotEqualTo(listOf(1_000L, 2_000L, 4_000L))
    }

    @Test
    fun `failing retry commit fails only the retried sessions`() = runTest {
        var finishAttempts = 0
        val handler = batchHandler(failures = mapOf("/b.txt" to TOO_MANY_WRITES_ENTRY))
        val engine = MockEngine { request ->
            if (request.endpoint == "finish_batch_v2" && finishAttempts++ > 0) {
                respond(content = "Internal error", status = HttpStatusCode.InternalServerError)
            } else {
                handler(request)
            }
        }
        val service = service(engine)

        val results = service.uploadFiles(
            listOf("/a.txt", "/b.txt").map {
                BatchBinaryUploadEntry.Create(it.asFilePath(), source = { bufferOf(3) })
            }
        )

        assertThat(results[0]).isInstanceOf<BatchUploadResult.Success<BatchBinaryUploadEntry>>()
        assertThat(results[1]).isInstanceOf<BatchUploadResult.Failure<BatchBinaryUploadEntry>>()
            .prop(BatchUploadResult.Failure<BatchBinaryUploadEntry>::error)
            .isInstanceOf<CloudBridgeException.Unknown>()
    }

    @Test
    fun `failing commit fails all entries in it`() = runTest {
        val handler = batchHandler()
        val engine = MockEngine { request ->
            if (request.endpoint == "finish_batch_v2") {
                respond(content = "Internal error", status = HttpStatusCode.InternalServerError)
            } else {
                handler(request)
            }
        }
        val service = service(engine)

        val results = service.uploadFiles(
            listOf("/a.txt", "/b.txt").map {
                BatchBinaryUploadEntry.Create(it.asFilePath(), source = { bufferOf(3) })
            }
        )

        assertThat(results).each {
            it.isInstanceOf<BatchUploadResult.Failure<BatchBinaryUploadEntry>>()
                .prop(BatchUploadResult.Failure<BatchBinaryUploadEntry>::error)
                .isInstanceOf<CloudBridgeException.Unknown>()
        }
    }

    @Test
    fun `empty batch sends no requests`() = runTest {
        val engine = batchEngine()
        val service = service(engine)

        assertThat(service.uploadFiles(emptyList())).isEmpty()
        assertThat(service.uploadTextFiles(emptyList())).isEmpty()
        assertThat(engine.requestHistory).isEmpty()
    }

    @Test
    fun `text files are created and updated in a batch`() = runTest {
        val engine = batchEngine()
        val service = service(engine)
        val entries = listOf(
            BatchTextUploadEntry.Create("/new.txt".asFilePath(), content = "new"),
            BatchTextUploadEntry.Update(CloudItemId("id:existing"), content = "updated")
        )

        val results = service.uploadTextFiles(entries)

        assertThat(results.map { it.entry }).isEqualTo(entries)
        assertThat(results).each { it.isInstanceOf<BatchUploadResult.Success<BatchTextUploadEntry>>() }
        val starts = engine.requestHistory.filter { it.endpoint == "start" }
        assertThat(starts.map { it.bodyText() }.sorted()).containsExactly("new", "updated")
        assertThat(engine.requestHistory.last().bodyText()).isEqualTo(
            """{"entries":[""" +
                    """{"cursor":{"session_id":"session1","offset":3},"commit":{"path":"/new.txt","mode":"add"}},""" +
                    """{"cursor":{"session_id":"session1","offset":7},"commit":{"path":"id:existing","mode":"overwrite"}}""" +
                    """]}"""
        )
    }

    @Test
    fun `text sizes match the UTF-8 bytes that are sent`() = runTest {
        val engine = batchEngine()
        val service = service(engine)
        // 2 + 3 + 4 bytes, and a lone surrogate that's written as '?' on every platform.
        val contents = listOf("é€😀", "a\uD800b")
        val progress = mutableListOf<BatchUploadProgress>()

        service.uploadTextFiles(
            entries = contents.mapIndexed { index, content ->
                BatchTextUploadEntry.Create("/$index.txt".asFilePath(), content)
            },
            onProgress = { progress += it }
        )

        val sentBodies = engine.requestHistory.filter { it.endpoint == "start" }
            .map { it.body.toByteArray().toList() }
        assertThat(sentBodies.sortedBy { it.size }).containsExactly(
            "a?b".encodeToByteArray().toList(),
            "é€😀".encodeToByteArray().toList()
        )
        assertThat(progress).each { it.prop(BatchUploadProgress::batchTotalBytes).isEqualTo(12L) }
        assertThat(progress.last().batchBytesSent).isEqualTo(12L)
    }

    @Test
    fun `text upload reports progress`() = runTest {
        val service = service(batchEngine())
        val entries = listOf(
            BatchTextUploadEntry.Create("/a.txt".asFilePath(), content = "aaa"),
            BatchTextUploadEntry.Create("/b.txt".asFilePath(), content = "bbbbb")
        )
        val progress = mutableListOf<BatchUploadProgress>()

        service.uploadTextFiles(entries, onProgress = { progress += it })

        assertThat(progress).each { it.prop(BatchUploadProgress::batchTotalBytes).isEqualTo(8L) }
        assertThat(progress.last().batchBytesSent).isEqualTo(8L)
        assertThat(progress.last().filesUploaded).isEqualTo(2)
    }

    private fun TestScope.service(engine: MockEngine) = DropboxService(
        clientInfo = testClientInfo,
        token = CloudAccessToken("valid"),
        httpClientOverride = HttpClient(engine) { applyDefaults() },
        rateLimiter = RateLimiter(
            maxConcurrent = 5,
            maxRatePerSecond = Double.POSITIVE_INFINITY,
            maxConcurrentWrites = 1,
            timeSource = testTimeSource
        )
    ).apply { batchRetryRandom = AlwaysZeroRandom }

    /**
     * Responds to upload session requests, and to `finish_batch_v2` with a success entry for
     * every committed path, unless it has a failure in [failures].
     */
    private fun batchEngine(failures: Map<String, String> = emptyMap()) =
        MockEngine(batchHandler(failures))

    private fun batchHandler(failures: Map<String, String> = emptyMap()): MockRequestHandler =
        { request ->
            when (request.endpoint) {
                "start" -> respondJson("""{"session_id":"session1"}""")
                "append_v2" -> respondJson("null")
                "finish_batch_v2" -> {
                    val entries =
                        Json.parseToJsonElement(request.bodyText()).jsonObject.getValue("entries")
                            .jsonArray.map { entry ->
                                val path =
                                    entry.jsonObject.getValue("commit").jsonObject.getValue("path").jsonPrimitive.content
                                failures[path] ?: successEntry(path)
                            }
                    respondJson("""{"entries":[${entries.joinToString(",")}]}""")
                }
                else -> error("Unexpected request: ${request.url}")
            }
        }

    private fun MockRequestHandleScope.respondJson(content: String): HttpResponseData = respond(
        content = content,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "application/json")
    )

    private fun successEntry(path: String): String {
        val displayPath = if (path.startsWith("id:")) "/existing.txt" else path
        val name = displayPath.substringAfterLast('/')
        return """{".tag":"success","name":"$name","path_display":"$displayPath","id":"id:$name",""" +
                """"client_modified":"2025-10-11T16:30:47Z","rev":"0164","size":3}"""
    }

    private suspend fun MockEngine.finishBatchSizes(): List<Int> {
        return requestHistory.filter { it.endpoint == "finish_batch_v2" }.map {
            Json.parseToJsonElement(it.bodyText()).jsonObject.getValue("entries").jsonArray.size
        }
    }

    /**
     * The commit paths of each `finish_batch_v2` request.
     */
    private suspend fun MockEngine.committedPaths(): List<List<String>> {
        return requestHistory.filter { it.endpoint == "finish_batch_v2" }.map { request ->
            Json.parseToJsonElement(request.bodyText()).jsonObject.getValue("entries").jsonArray.map {
                it.jsonObject.getValue("commit").jsonObject.getValue("path").jsonPrimitive.content
            }
        }
    }

    private val HttpRequestData.endpoint: String
        get() = url.encodedPath.substringAfterLast('/')

    private suspend fun HttpRequestData.bodyText(): String = body.toByteArray().decodeToString()

    private companion object {
        const val TOO_MANY_WRITES_ENTRY =
            """{".tag":"failure","failure":{".tag":"too_many_write_operations"}}"""
        const val TOO_MANY_WRITES_PATH_ENTRY =
            """{".tag":"failure","failure":{".tag":"path","path":{".tag":"too_many_write_operations"}}}"""
    }
}