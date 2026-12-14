@file:OptIn(InternalCloudBridgeApi::class)

package nl.jacobras.cloudbridge.service.dropbox

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.each
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.prop
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.jacobras.cloudbridge.CloudBridgeException
import nl.jacobras.cloudbridge.auth.CloudAccessToken
import nl.jacobras.cloudbridge.batch.BatchMoveEntry
import nl.jacobras.cloudbridge.batch.BatchMoveResult
import nl.jacobras.cloudbridge.internal.CloudBridgeInternals.applyDefaults
import nl.jacobras.cloudbridge.internal.InternalCloudBridgeApi
import nl.jacobras.cloudbridge.model.CloudFile
import nl.jacobras.cloudbridge.model.CloudFolder
import nl.jacobras.cloudbridge.model.CloudItemId
import nl.jacobras.cloudbridge.model.asFilePath
import nl.jacobras.cloudbridge.model.asFolderPath
import nl.jacobras.cloudbridge.ratelimit.RateLimiter
import nl.jacobras.cloudbridge.util.AlwaysZeroRandom
import nl.jacobras.cloudbridge.util.testClientInfo
import kotlin.test.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DropboxBatchMoveTest {

    @Test
    fun `items are moved in one request when the batch completes immediately`() = runTest {
        val engine = MockEngine { request ->
            respondJson(
                """{".tag":"complete","entries":[${
                    request.moveEntries().joinToString(",") { successJson(it) }
                }]}"""
            )
        }
        val service = service(engine)

        val results = service.moveItems(
            listOf(
                BatchMoveEntry.File(CloudItemId("id:a"), "/Archive/a.txt".asFilePath()),
                BatchMoveEntry.File(CloudItemId("id:b"), "/Archive/b.txt".asFilePath())
            )
        )

        assertThat(results.map { (it as BatchMoveResult.Success).item.path.toString() })
            .containsExactly("/Archive/a.txt", "/Archive/b.txt")
        assertThat(engine.requestHistory.map { it.url.encodedPath }).containsExactly("/2/files/move_batch_v2")
        assertThat(
            engine.requestHistory.single().moveEntries().map { it.toString() }).containsExactly(
            """{"from_path":"id:a","to_path":"/Archive/a.txt"}""",
            """{"from_path":"id:b","to_path":"/Archive/b.txt"}"""
        )
    }

    @Test
    fun `async job is polled until complete`() = runTest {
        var checks = 0
        lateinit var entries: List<JsonObject>
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/2/files/move_batch_v2" -> {
                    entries = request.moveEntries()
                    respondJson("""{".tag":"async_job_id","async_job_id":"job1"}""")
                }
                else -> {
                    checks++
                    if (checks < 2) {
                        respondJson("""{".tag":"in_progress"}""")
                    } else {
                        respondJson(
                            """{".tag":"complete","entries":[${
                                entries.joinToString(",") {
                                    successJson(
                                        it
                                    )
                                }
                            }]}"""
                        )
                    }
                }
            }
        }
        val service = service(engine)

        val results = service.moveItems(
            listOf(BatchMoveEntry.File(CloudItemId("id:a"), "/b.txt".asFilePath()))
        )

        assertThat(results.single()).isInstanceOf<BatchMoveResult.Success>()
        assertThat(engine.requestHistory.map { it.url.encodedPath }).containsExactly(
            "/2/files/move_batch_v2",
            "/2/files/move_batch/check_v2",
            "/2/files/move_batch/check_v2"
        )
        assertThat(engine.requestHistory.last().body.toByteArray().decodeToString())
            .isEqualTo("""{"async_job_id":"job1"}""")
    }

    @Test
    fun `async job is first checked after 500 ms and then every 2 seconds`() = runTest {
        val checkTimes = mutableListOf<Long>()
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/2/files/move_batch_v2" -> respondJson("""{".tag":"async_job_id","async_job_id":"job1"}""")
                else -> {
                    checkTimes += testScheduler.currentTime
                    if (checkTimes.size < 3) {
                        respondJson("""{".tag":"in_progress"}""")
                    } else {
                        respondJson("""{".tag":"complete","entries":[]}""")
                    }
                }
            }
        }
        val service = service(engine)

        service.moveItems(listOf(BatchMoveEntry.File(CloudItemId("id:a"), "/b.txt".asFilePath())))

        assertThat(checkTimes).containsExactly(500L, 2_500L, 4_500L)
    }

    @Test
    fun `failures are mapped per entry`() = runTest {
        val engine = MockEngine { request ->
            respondJson(
                """{".tag":"complete","entries":[${
                    request.moveEntries().joinToString(",") { entry ->
                        when (entry.fromPath) {
                            "id:0" -> """{".tag":"failure","failure":{".tag":"relocation_error","relocation_error":{".tag":"to","to":{".tag":"conflict","conflict":{".tag":"file"}}}}}"""
                            "id:1" -> """{".tag":"failure","failure":{".tag":"relocation_error","relocation_error":{".tag":"from_lookup","from_lookup":{".tag":"not_found"}}}}"""
                            "id:2" -> TOO_MANY_WRITES_JSON
                            else -> successJson(entry)
                        }
                    }
                }]}"""
            )
        }
        val service = service(engine)

        val results = service.moveItems(
            List(4) { BatchMoveEntry.File(CloudItemId("id:$it"), "/$it.txt".asFilePath()) }
        )

        assertThat(results[0]).isInstanceOf<BatchMoveResult.Failure>()
            .prop(BatchMoveResult.Failure::error)
            .isInstanceOf<CloudBridgeException.ConflictException>()
        assertThat(results[1]).isInstanceOf<BatchMoveResult.Failure>()
            .prop(BatchMoveResult.Failure::error)
            .isInstanceOf<CloudBridgeException.NotFoundException>()
        assertThat(results[2]).isInstanceOf<BatchMoveResult.Failure>()
            .prop(BatchMoveResult.Failure::error)
            .isInstanceOf<CloudBridgeException.RateLimitException>()
        assertThat(results[3]).isInstanceOf<BatchMoveResult.Success>()
    }

    @Test
    fun `only entries that failed with too_many_write_operations are moved again`() = runTest {
        var batches = 0
        val engine = MockEngine { request ->
            batches++
            respondJson(
                """{".tag":"complete","entries":[${
                    request.moveEntries().joinToString(",") { entry ->
                        when {
                            batches == 1 && entry.fromPath == "id:1" -> TOO_MANY_WRITES_JSON
                            batches == 1 && entry.fromPath == "id:2" -> TOO_MANY_WRITES_RELOCATION_JSON
                            batches == 1 && entry.fromPath == "id:3" -> NOT_FOUND_JSON
                            else -> successJson(entry)
                        }
                    }
                }]}"""
            )
        }
        val service = service(engine)

        val results = service.moveItems(
            List(4) { BatchMoveEntry.File(CloudItemId("id:$it"), "/$it.txt".asFilePath()) }
        )

        assertThat(results.map { it.entry.id.value }).containsExactly("id:0", "id:1", "id:2", "id:3")
        assertThat(results[0]).isInstanceOf<BatchMoveResult.Success>()
        assertThat(results[1]).isInstanceOf<BatchMoveResult.Success>()
        assertThat(results[2]).isInstanceOf<BatchMoveResult.Success>()
        assertThat(results[3]).isInstanceOf<BatchMoveResult.Failure>()
            .prop(BatchMoveResult.Failure::error)
            .isInstanceOf<CloudBridgeException.NotFoundException>()
        assertThat(engine.requestHistory.map { request -> request.moveEntries().map { it.fromPath } })
            .containsExactly(listOf("id:0", "id:1", "id:2", "id:3"), listOf("id:1", "id:2"))
    }

    @Test
    fun `entries stay rate limited after the configured retries with back-off`() = runTest {
        val batchTimes = mutableListOf<Long>()
        val engine = MockEngine { request ->
            batchTimes += testScheduler.currentTime
            respondJson(
                """{".tag":"complete","entries":[${
                    request.moveEntries().joinToString(",") { entry ->
                        if (entry.fromPath == "id:1") TOO_MANY_WRITES_JSON else successJson(entry)
                    }
                }]}"""
            )
        }
        val service = service(engine)

        val results = service.moveItems(
            List(2) { BatchMoveEntry.File(CloudItemId("id:$it"), "/$it.txt".asFilePath()) }
        )

        assertThat(results[0]).isInstanceOf<BatchMoveResult.Success>()
        assertThat(results[1]).isInstanceOf<BatchMoveResult.Failure>()
            .prop(BatchMoveResult.Failure::error)
            .isInstanceOf<CloudBridgeException.RateLimitException>()
        // One attempt plus 3 retries, after 1, 2 and 4 seconds.
        assertThat(batchTimes).containsExactly(0L, 1_000L, 3_000L, 7_000L)
        assertThat(engine.requestHistory.map { request -> request.moveEntries().map { it.fromPath } })
            .containsExactly(listOf("id:0", "id:1"), listOf("id:1"), listOf("id:1"), listOf("id:1"))
    }

    @Test
    fun `failing retry fails only the retried entries`() = runTest {
        var batches = 0
        val engine = MockEngine { request ->
            batches++
            if (batches > 1) {
                respond(content = "", status = HttpStatusCode.InternalServerError)
            } else {
                respondJson(
                    """{".tag":"complete","entries":[${
                        request.moveEntries().joinToString(",") { entry ->
                            if (entry.fromPath == "id:1") TOO_MANY_WRITES_JSON else successJson(entry)
                        }
                    }]}"""
                )
            }
        }
        val service = service(engine)

        val results = service.moveItems(
            List(2) { BatchMoveEntry.File(CloudItemId("id:$it"), "/$it.txt".asFilePath()) }
        )

        assertThat(results[0]).isInstanceOf<BatchMoveResult.Success>()
        assertThat(results[1]).isInstanceOf<BatchMoveResult.Failure>()
            .prop(BatchMoveResult.Failure::error)
            .isInstanceOf<CloudBridgeException.Unknown>()
    }

    @Test
    fun `failing launch fails all entries of the batch`() = runTest {
        val engine =
            MockEngine { respond(content = "", status = HttpStatusCode.InternalServerError) }
        val service = service(engine)

        val results = service.moveItems(
            listOf("/a.txt", "/b.txt").map {
                BatchMoveEntry.File(
                    CloudItemId("id:$it"),
                    it.asFilePath()
                )
            }
        )

        assertThat(results).each {
            it.isInstanceOf<BatchMoveResult.Failure>()
                .prop(BatchMoveResult.Failure::error)
                .isInstanceOf<CloudBridgeException.Unknown>()
        }
    }

    @Test
    fun `more than 1000 entries are split over multiple batches`() = runTest {
        val engine = MockEngine { request ->
            respondJson(
                """{".tag":"complete","entries":[${
                    request.moveEntries().joinToString(",") { successJson(it) }
                }]}"""
            )
        }
        val service = service(engine)
        val entries = List(MOVE_BATCH_MAX_ENTRIES + 1) {
            BatchMoveEntry.File(CloudItemId("id:$it"), "/$it.txt".asFilePath())
        }

        val results = service.moveItems(entries)

        assertThat(results.map { it.entry }).isEqualTo(entries)
        assertThat(results).each { it.isInstanceOf<BatchMoveResult.Success>() }
        assertThat(engine.requestHistory.map { it.moveEntries().size })
            .containsExactly(MOVE_BATCH_MAX_ENTRIES, 1)
    }

    @Test
    fun `moved folder is returned as folder`() = runTest {
        val engine = MockEngine {
            respondJson(
                """{".tag":"complete","entries":[{".tag":"success","success":""" +
                        """{".tag":"folder","id":"id:f","name":"New","path_display":"/Work/New"}}]}"""
            )
        }
        val service = service(engine)

        val results = service.moveItems(
            listOf(BatchMoveEntry.Folder(CloudItemId("id:f"), "/Work/New".asFolderPath()))
        )

        assertThat(results.single()).isInstanceOf<BatchMoveResult.Success>()
            .prop(BatchMoveResult.Success::item)
            .isInstanceOf<CloudFolder>()
            .prop("path") { it.path.toString() }
            .isEqualTo("/Work/New")
    }

    @Test
    fun `moved file is returned as file`() = runTest {
        val engine = MockEngine { request ->
            respondJson(
                """{".tag":"complete","entries":[${
                    successJson(
                        request.moveEntries().single()
                    )
                }]}"""
            )
        }
        val service = service(engine)

        val results = service.moveItems(
            listOf(BatchMoveEntry.File(CloudItemId("id:a"), "/b.txt".asFilePath()))
        )

        assertThat(results.single()).isInstanceOf<BatchMoveResult.Success>()
            .prop(BatchMoveResult.Success::item)
            .isInstanceOf<CloudFile>()
    }

    @Test
    fun `empty batch sends no requests`() = runTest {
        val engine = MockEngine { error("No request expected") }
        val service = service(engine)

        assertThat(service.moveItems(emptyList())).isEmpty()
        assertThat(engine.requestHistory).isEmpty()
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

    private fun MockRequestHandleScope.respondJson(content: String): HttpResponseData = respond(
        content = content,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "application/json")
    )

    private suspend fun HttpRequestData.moveEntries(): List<JsonObject> {
        val json = Json.parseToJsonElement(body.toByteArray().decodeToString())
        return json.jsonObject.getValue("entries").jsonArray.map { it.jsonObject }
    }

    private val JsonObject.fromPath: String
        get() = getValue("from_path").jsonPrimitive.content

    /**
     * A success entry for the file moved to the `to_path` of [entry].
     */
    private fun successJson(entry: JsonObject): String {
        val path = entry.getValue("to_path").jsonPrimitive.content
        val id = entry.getValue("from_path").jsonPrimitive.content
        return """{".tag":"success","success":{".tag":"file","id":"$id","name":"${
            path.substringAfterLast(
                '/'
            )
        }",""" +
                """"path_display":"$path","size":1,"client_modified":"2025-10-11T16:13:38Z","rev":"rev1"}}"""
    }

    private companion object {
        const val TOO_MANY_WRITES_JSON = """{".tag":"failure","failure":{".tag":"too_many_write_operations"}}"""
        const val TOO_MANY_WRITES_RELOCATION_JSON =
            """{".tag":"failure","failure":{".tag":"relocation_error","relocation_error":{".tag":"too_many_write_operations"}}}"""
        const val NOT_FOUND_JSON =
            """{".tag":"failure","failure":{".tag":"relocation_error","relocation_error":{".tag":"from_lookup","from_lookup":{".tag":"not_found"}}}}"""
    }
}