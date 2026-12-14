@file:OptIn(InternalCloudBridgeApi::class)

package nl.jacobras.cloudbridge.service.onedrive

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
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.jacobras.cloudbridge.CloudBridgeException
import nl.jacobras.cloudbridge.auth.CloudAccessToken
import nl.jacobras.cloudbridge.auth.TokenRefreshEndpoint
import nl.jacobras.cloudbridge.auth.TokenRefresher
import nl.jacobras.cloudbridge.batch.BatchTextUploadEntry
import nl.jacobras.cloudbridge.batch.BatchUploadProgress
import nl.jacobras.cloudbridge.batch.BatchUploadResult
import nl.jacobras.cloudbridge.internal.CloudBridgeInternals.applyDefaults
import nl.jacobras.cloudbridge.internal.InternalCloudBridgeApi
import nl.jacobras.cloudbridge.model.CloudItemId
import nl.jacobras.cloudbridge.model.asFilePath
import nl.jacobras.cloudbridge.ratelimit.RateLimiter
import nl.jacobras.cloudbridge.util.testClientInfo
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class OneDriveBatchUploadTest {

    @Test
    fun `text files are uploaded in batches of 20`() = runTest {
        val engine = MockEngine { request -> respondToBatch(request) }
        val service = service(engine)
        val entries = List(25) {
            BatchTextUploadEntry.Create(
                "/Notes/note $it.txt".asFilePath(),
                "content $it"
            )
        }

        val results = service.uploadTextFiles(entries)

        assertThat(results.map { it.entry }).isEqualTo(entries)
        assertThat(results.map { (it as BatchUploadResult.Success).file.path.toString() })
            .isEqualTo(entries.map { it.path.toString() })
        assertThat(engine.requestHistory.map { "${it.method.value} ${it.url}" }).containsExactly(
            "POST https://graph.microsoft.com/v1.0/\$batch",
            "POST https://graph.microsoft.com/v1.0/\$batch"
        )
        assertThat(engine.requestHistory.map { it.subRequests().size }).containsExactly(20, 5)
        val first = engine.requestHistory.first().subRequests().first()
        assertThat(first["method"]!!.jsonPrimitive.content).isEqualTo("PUT")
        assertThat(first["url"]!!.jsonPrimitive.content)
            .isEqualTo("/me/drive/special/approot:/Notes/note%200.txt:/content")
        assertThat(first["headers"]!!.jsonObject["Content-Type"]!!.jsonPrimitive.content).isEqualTo(
            "text/plain"
        )
        assertThat(Base64.decode(first["body"]!!.jsonPrimitive.content).decodeToString()).isEqualTo(
            "content 0"
        )
    }

    @Test
    fun `progress is reported per file once its batch is done`() = runTest {
        val engine = MockEngine { request -> respondToBatch(request) }
        val service = service(engine)
        val entries =
            List(25) { BatchTextUploadEntry.Create("/Notes/note $it.txt".asFilePath(), "é$it") }
        val progress = mutableListOf<BatchUploadProgress>()

        service.uploadTextFiles(entries, onProgress = { progress += it })

        assertThat(progress.map { it.filesUploaded }).isEqualTo((1..25).toList())
        assertThat(progress.map { it.entryIndex }.sorted()).isEqualTo((0..24).toList())
        val totalBytes = entries.sumOf { it.content.encodeToByteArray().size.toLong() }
        assertThat(progress.map { it.batchTotalBytes }).each { it.isEqualTo(totalBytes) }
        assertThat(progress.last().batchBytesSent).isEqualTo(totalBytes)
        assertThat(progress.first().entryBytesSent).isEqualTo(3L) // "é0" is 3 bytes in UTF-8.
        assertThat(progress.first().entryTotalBytes).isEqualTo(3L)
    }

    @Test
    fun `lone surrogate is sent as U+FFFD and counted as 3 bytes`() = runTest {
        val engine = MockEngine { request -> respondToBatch(request) }
        val service = service(engine)
        val progress = mutableListOf<BatchUploadProgress>()

        service.uploadTextFiles(
            entries = listOf(BatchTextUploadEntry.Create("/a.txt".asFilePath(), "a\uD800é")),
            onProgress = { progress += it }
        )

        val body = engine.requestHistory.single().subRequests().single()["body"]!!.jsonPrimitive.content
        assertThat(Base64.decode(body).decodeToString()).isEqualTo("a�é")
        assertThat(progress.single().batchTotalBytes).isEqualTo(6L)
        assertThat(progress.single().batchBytesSent).isEqualTo(6L)
    }

    @Test
    fun `update resolves the path of the updated file`() = runTest {
        val engine = MockEngine { request ->
            if (request.method == HttpMethod.Get) {
                respondJson(APP_ROOT_JSON)
            } else {
                respondToBatch(request, parentPath = "/drive/root:/Apps/CloudBridge%20Demo/Notes")
            }
        }
        val service = service(engine)

        val results = service.uploadTextFiles(
            listOf(BatchTextUploadEntry.Update(CloudItemId("ABC!s123"), "updated"))
        )

        assertThat(results.single()).isInstanceOf<BatchUploadResult.Success<BatchTextUploadEntry>>()
            .prop(BatchUploadResult.Success<BatchTextUploadEntry>::file)
            .prop("path") { it.path.toString() }
            .isEqualTo("/Notes/0.txt")
        assertThat(
            engine.requestHistory.first().subRequests().single()["url"]!!.jsonPrimitive.content
        )
            .isEqualTo("/me/drive/items/ABC!s123/content")
    }

    @Test
    fun `batches are split by size and a too large entry is uploaded on its own`() = runTest {
        val engine = MockEngine { request ->
            if (request.url.encodedPath.endsWith("\$batch")) {
                respondToBatch(request)
            } else {
                respondJson(
                    driveItemJson(
                        id = "single",
                        name = "large.txt",
                        parentPath = ROOT_PATH
                    )
                )
            }
        }
        val service = service(engine)
        service.batchMaxBytes = 300

        val results = service.uploadTextFiles(
            listOf(
                BatchTextUploadEntry.Create("/a.txt".asFilePath(), "a".repeat(50)),
                BatchTextUploadEntry.Create("/large.txt".asFilePath(), "b".repeat(500)),
                BatchTextUploadEntry.Create("/c.txt".asFilePath(), "c".repeat(50))
            )
        )

        assertThat(results).each { it.isInstanceOf<BatchUploadResult.Success<BatchTextUploadEntry>>() }
        assertThat(engine.requestHistory.map { "${it.method.value} ${it.url.encodedPath}" }).containsExactly(
            "PUT /v1.0/me/drive/special/approot:/large.txt:/content",
            "POST /v1.0/\$batch",
            "POST /v1.0/\$batch"
        )
    }

    @Test
    fun `rate-limited requests are sent again in a new batch`() = runTest {
        var batchCount = 0
        val engine = MockEngine { request ->
            batchCount++
            respondToBatch(request) { id -> batchCount == 1 && id == "1" }
        }
        val service = service(engine)

        val results = service.uploadTextFiles(
            listOf("/a.txt", "/b.txt", "/c.txt").map {
                BatchTextUploadEntry.Create(
                    it.asFilePath(),
                    "x"
                )
            }
        )

        assertThat(results).each { it.isInstanceOf<BatchUploadResult.Success<BatchTextUploadEntry>>() }
        assertThat(engine.requestHistory.map {
            it.subRequests().map { r -> r["id"]!!.jsonPrimitive.content }
        })
            .containsExactly(listOf("0", "1", "2"), listOf("1"))
    }

    @Test
    fun `requests that stay rate-limited fail with RateLimitException`() = runTest {
        val engine = MockEngine { request -> respondToBatch(request) { true } }
        val service = service(engine)

        val results = service.uploadTextFiles(
            listOf(BatchTextUploadEntry.Create("/a.txt".asFilePath(), "x"))
        )

        assertThat(results.single()).isInstanceOf<BatchUploadResult.Failure<BatchTextUploadEntry>>()
            .prop(BatchUploadResult.Failure<BatchTextUploadEntry>::error)
            .isInstanceOf<CloudBridgeException.RateLimitException>()
        // First attempt and 3 retries.
        assertThat(engine.requestHistory.size).isEqualTo(4)
    }

    @Test
    fun `back-off of rate-limited requests gets up to 50 percent jitter`() = runTest {
        val batchTimes = mutableListOf<Long>()
        val engine = MockEngine { request ->
            batchTimes += testScheduler.currentTime
            respondToBatch(request, retryAfterSeconds = { 0 }) { true }
        }
        val service = service(engine).apply { batchRetryRandom = Random(seed = 42) }

        service.uploadTextFiles(listOf(BatchTextUploadEntry.Create("/a.txt".asFilePath(), "x")))

        val delays = batchTimes.zipWithNext { a, b -> b - a }
        assertThat(delays).hasSize(3)
        assertThat(delays[0]).isBetween(1_000L, 1_500L)
        assertThat(delays[1]).isBetween(2_000L, 3_000L)
        assertThat(delays[2]).isBetween(4_000L, 6_000L)
        assertThat(delays).isNotEqualTo(listOf(1_000L, 2_000L, 4_000L))
    }

    @Test
    fun `unauthorized requests are sent again once after refreshing the token`() = runTest {
        val refreshed = mutableListOf<CloudAccessToken>()
        val engine = MockEngine { request ->
            val token = request.headers[HttpHeaders.Authorization]
            respondToBatch(request, isUnauthorized = { id -> token == "Bearer old" && id == "1" })
        }
        val service = service(engine, refresh = { CloudAccessToken("new") }, onTokenRefreshed = { refreshed += it })

        val results = service.uploadTextFiles(
            listOf("/a.txt", "/b.txt", "/c.txt").map { BatchTextUploadEntry.Create(it.asFilePath(), "x") }
        )

        assertThat(results).each { it.isInstanceOf<BatchUploadResult.Success<BatchTextUploadEntry>>() }
        assertThat(refreshed).containsExactly(CloudAccessToken("new"))
        assertThat(engine.requestHistory.map { it.headers[HttpHeaders.Authorization] })
            .containsExactly("Bearer old", "Bearer new")
        assertThat(engine.requestHistory.map {
            it.subRequests().map { r -> r["id"]!!.jsonPrimitive.content }
        }).containsExactly(listOf("0", "1", "2"), listOf("1"))
    }

    @Test
    fun `token that was refreshed while sending the batch is refreshed again when it's rejected`() = runTest {
        val newTokens = ArrayDeque(listOf("new", "newer"))
        val engine = MockEngine { request ->
            val token = request.headers[HttpHeaders.Authorization]
            respondToBatch(request, isUnauthorized = { id -> token == "Bearer new" && id == "1" })
        }
        // Expired, so tryCall() refreshes it to "new" right before sending the first batch.
        val service = service(
            engine,
            token = CloudAccessToken("old", expiresAt = Instant.DISTANT_PAST),
            refresh = { CloudAccessToken(newTokens.removeFirst()) }
        )

        val results = service.uploadTextFiles(
            listOf("/a.txt", "/b.txt").map { BatchTextUploadEntry.Create(it.asFilePath(), "x") }
        )

        assertThat(results).each { it.isInstanceOf<BatchUploadResult.Success<BatchTextUploadEntry>>() }
        assertThat(engine.requestHistory.map { it.headers[HttpHeaders.Authorization] })
            .containsExactly("Bearer new", "Bearer newer")
    }

    @Test
    fun `each request has its own rate-limit retries`() = runTest {
        var batchCount = 0
        val engine = MockEngine { request ->
            batchCount++
            respondToBatch(
                request,
                isUnauthorized = { id -> batchCount == 1 && id == "1" },
                isRateLimited = { id -> (batchCount == 1 && id == "0") || (batchCount == 2 && id == "1") }
            )
        }
        val service = service(engine, maxRetries = 1, refresh = { CloudAccessToken("new") })

        val results = service.uploadTextFiles(
            listOf("/a.txt", "/b.txt").map { BatchTextUploadEntry.Create(it.asFilePath(), "x") }
        )

        // The retry of "0" after its 429 doesn't use up the single retry of "1".
        assertThat(results).each { it.isInstanceOf<BatchUploadResult.Success<BatchTextUploadEntry>>() }
        assertThat(engine.requestHistory.map {
            it.subRequests().map { r -> r["id"]!!.jsonPrimitive.content }.sorted()
        }).containsExactly(listOf("0", "1"), listOf("0", "1"), listOf("1"))
    }

    @Test
    fun `requests that stay unauthorized after refreshing fail without refreshing again`() = runTest {
        var refreshes = 0
        val engine = MockEngine { request -> respondToBatch(request, isUnauthorized = { it == "1" }) }
        val service = service(engine, refresh = { CloudAccessToken("new${++refreshes}") })

        val results = service.uploadTextFiles(
            listOf("/a.txt", "/b.txt").map { BatchTextUploadEntry.Create(it.asFilePath(), "x") }
        )

        assertThat(results[0]).isInstanceOf<BatchUploadResult.Success<BatchTextUploadEntry>>()
        assertThat(results[1]).isInstanceOf<BatchUploadResult.Failure<BatchTextUploadEntry>>()
            .prop(BatchUploadResult.Failure<BatchTextUploadEntry>::error)
            .isInstanceOf<CloudBridgeException.NotAuthenticatedException>()
        assertThat(refreshes).isEqualTo(1)
        assertThat(engine.requestHistory.size).isEqualTo(2)
    }

    @Test
    fun `unauthorized requests fail when the token can't be refreshed`() = runTest {
        val engine = MockEngine { request -> respondToBatch(request, isUnauthorized = { it == "1" }) }
        val service = service(engine, refresh = { null })

        val results = service.uploadTextFiles(
            listOf("/a.txt", "/b.txt").map { BatchTextUploadEntry.Create(it.asFilePath(), "x") }
        )

        assertThat(results[0]).isInstanceOf<BatchUploadResult.Success<BatchTextUploadEntry>>()
        assertThat(results[1]).isInstanceOf<BatchUploadResult.Failure<BatchTextUploadEntry>>()
            .prop(BatchUploadResult.Failure<BatchTextUploadEntry>::error)
            .isInstanceOf<CloudBridgeException.NotAuthenticatedException>()
        assertThat(engine.requestHistory.size).isEqualTo(1)
    }

    @Test
    fun `unauthorized requests fail with the refresh error when refreshing fails`() = runTest {
        val engine = MockEngine { request -> respondToBatch(request, isUnauthorized = { it == "1" }) }
        val service = service(engine, refresh = { throw CloudBridgeException.ConnectionException(IOException("Offline")) })

        val results = service.uploadTextFiles(
            listOf("/a.txt", "/b.txt").map { BatchTextUploadEntry.Create(it.asFilePath(), "x") }
        )

        assertThat(results[0]).isInstanceOf<BatchUploadResult.Success<BatchTextUploadEntry>>()
        assertThat(results[1]).isInstanceOf<BatchUploadResult.Failure<BatchTextUploadEntry>>()
            .prop(BatchUploadResult.Failure<BatchTextUploadEntry>::error)
            .isInstanceOf<CloudBridgeException.ConnectionException>()
        assertThat(engine.requestHistory.size).isEqualTo(1)
    }

    @Test
    fun `request asking to wait too long fails alone while others are retried`() = runTest {
        var batchCount = 0
        val engine = MockEngine { request ->
            batchCount++
            respondToBatch(
                request,
                retryAfterSeconds = { id -> if (id == "0") 60 else 1 }
            ) { batchCount == 1 }
        }
        val service = service(engine)

        val results = service.uploadTextFiles(
            listOf("/a.txt", "/b.txt").map { BatchTextUploadEntry.Create(it.asFilePath(), "x") }
        )

        assertThat(results[0]).isInstanceOf<BatchUploadResult.Failure<BatchTextUploadEntry>>()
            .prop(BatchUploadResult.Failure<BatchTextUploadEntry>::error)
            .isInstanceOf<CloudBridgeException.RateLimitException>()
            .prop(CloudBridgeException.RateLimitException::retryAfter)
            .isEqualTo(60.seconds)
        assertThat(results[1]).isInstanceOf<BatchUploadResult.Success<BatchTextUploadEntry>>()
        assertThat(engine.requestHistory.map {
            it.subRequests().map { r -> r["id"]!!.jsonPrimitive.content }
        })
            .containsExactly(listOf("0", "1"), listOf("1"))
    }

    @Test
    fun `failed requests are mapped per entry`() = runTest {
        val engine = MockEngine { request ->
            val ids = request.subRequests().map { it["id"]!!.jsonPrimitive.content }
            val responses = ids.map { id ->
                when (id) {
                    "0" -> """{"id":"0","status":404,"body":{"error":{"code":"itemNotFound"}}}"""
                    "1" -> """{"id":"1","status":409,"body":{"error":{"code":"nameAlreadyExists"}}}"""
                    else -> """{"id":"$id","status":201,"body":${
                        driveItemJson(
                            id,
                            "$id.txt",
                            ROOT_PATH
                        )
                    }}"""
                }
            }
            respondJson("""{"responses":[${responses.joinToString(",")}]}""")
        }
        val service = service(engine)

        val results = service.uploadTextFiles(
            listOf(
                BatchTextUploadEntry.Update(CloudItemId("missing"), "x"),
                BatchTextUploadEntry.Create("/b.txt".asFilePath(), "x"),
                BatchTextUploadEntry.Create("/c.txt".asFilePath(), "x")
            )
        )

        assertThat(results[0]).isInstanceOf<BatchUploadResult.Failure<BatchTextUploadEntry>>()
            .prop(BatchUploadResult.Failure<BatchTextUploadEntry>::error)
            .isInstanceOf<CloudBridgeException.NotFoundException>()
        assertThat(results[1]).isInstanceOf<BatchUploadResult.Failure<BatchTextUploadEntry>>()
            .prop(BatchUploadResult.Failure<BatchTextUploadEntry>::error)
            .isInstanceOf<CloudBridgeException.ConflictException>()
        assertThat(results[2]).isInstanceOf<BatchUploadResult.Success<BatchTextUploadEntry>>()
    }

    @Test
    fun `Base64 encoded response body is decoded`() = runTest {
        val engine = MockEngine { request ->
            val id = request.subRequests().single()["id"]!!.jsonPrimitive.content
            val body = Base64.encode(driveItemJson(id, "a.txt", ROOT_PATH).encodeToByteArray())
            respondJson("""{"responses":[{"id":"$id","status":201,"body":"$body"}]}""")
        }
        val service = service(engine)

        val results = service.uploadTextFiles(
            listOf(BatchTextUploadEntry.Create("/a.txt".asFilePath(), "x"))
        )

        assertThat(results.single()).isInstanceOf<BatchUploadResult.Success<BatchTextUploadEntry>>()
            .prop(BatchUploadResult.Success<BatchTextUploadEntry>::file)
            .prop("id") { it.id.value }
            .isEqualTo("0")
    }

    @Test
    fun `failing batch request fails all entries in it`() = runTest {
        val engine = MockEngine {
            respond(content = "", status = HttpStatusCode.InternalServerError)
        }
        val service = service(engine)

        val results = service.uploadTextFiles(
            listOf("/a.txt", "/b.txt").map { BatchTextUploadEntry.Create(it.asFilePath(), "x") }
        )

        assertThat(results).each {
            it.isInstanceOf<BatchUploadResult.Failure<BatchTextUploadEntry>>()
                .prop(BatchUploadResult.Failure<BatchTextUploadEntry>::error)
                .isInstanceOf<CloudBridgeException.Unknown>()
        }
    }

    @Test
    fun `empty batch sends no requests`() = runTest {
        val engine = MockEngine { error("No request expected") }
        val service = service(engine)

        assertThat(service.uploadTextFiles(emptyList())).isEmpty()
        assertThat(engine.requestHistory).isEmpty()
    }

    private fun TestScope.service(engine: MockEngine) = OneDriveService(
        clientInfo = testClientInfo,
        token = CloudAccessToken("valid"),
        httpClientOverride = HttpClient(engine) { applyDefaults() },
        rateLimiter = RateLimiter(
            maxConcurrent = 5,
            maxRatePerSecond = Double.POSITIVE_INFINITY,
            timeSource = testTimeSource
        )
    )

    /**
     * Service with [token], which [refresh] replaces.
     */
    private fun TestScope.service(
        engine: MockEngine,
        token: CloudAccessToken = CloudAccessToken("old"),
        maxRetries: Int = 3,
        refresh: suspend () -> CloudAccessToken?,
        onTokenRefreshed: ((CloudAccessToken) -> Unit)? = null
    ) = OneDriveService(
        clientInfo = testClientInfo,
        token = token,
        httpClientOverride = HttpClient(engine) { applyDefaults() },
        rateLimiter = RateLimiter(
            maxConcurrent = 5,
            maxRatePerSecond = Double.POSITIVE_INFINITY,
            maxRetries = maxRetries,
            timeSource = testTimeSource
        ),
        tokenRefresher = object : TokenRefresher {
            override suspend fun refresh(
                outdated: CloudAccessToken,
                endpoint: TokenRefreshEndpoint,
                clock: Clock
            ): CloudAccessToken? = refresh()
        },
        onTokenRefreshed = onTokenRefreshed
    )

    /**
     * Responds with a created item for each sub-request, or 429 if [isRateLimited], or 401 if
     * [isUnauthorized].
     */
    private suspend fun MockRequestHandleScope.respondToBatch(
        request: HttpRequestData,
        parentPath: String = ROOT_PATH,
        retryAfterSeconds: (id: String) -> Int = { 1 },
        isUnauthorized: (id: String) -> Boolean = { false },
        isRateLimited: (id: String) -> Boolean = { false }
    ): HttpResponseData {
        // Respond in reverse order, as Graph doesn't guarantee the order.
        val responses = request.subRequests().reversed().map {
            val id = it["id"]!!.jsonPrimitive.content
            if (isUnauthorized(id)) {
                """{"id":"$id","status":401,"body":{"error":{"code":"InvalidAuthenticationToken"}}}"""
            } else if (isRateLimited(id)) {
                val retryAfter = retryAfterSeconds(id)
                """{"id":"$id","status":429,"headers":{"Retry-After":"$retryAfter"},"body":{"error":{"code":"activityLimitReached"}}}"""
            } else {
                """{"id":"$id","status":201,"body":${driveItemJson(id, "$id.txt", parentPath)}}"""
            }
        }
        return respondJson("""{"responses":[${responses.joinToString(",")}]}""")
    }

    private fun MockRequestHandleScope.respondJson(content: String): HttpResponseData = respond(
        content = content,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "application/json")
    )

    private suspend fun HttpRequestData.subRequests(): List<JsonObject> {
        val json = Json.parseToJsonElement(body.toByteArray().decodeToString())
        return json.jsonObject.getValue("requests").jsonArray.map { it.jsonObject }
    }

    private fun driveItemJson(id: String, name: String, parentPath: String): String =
        """{"id":"$id","name":"$name","size":1,"eTag":"etag-$id","lastModifiedDateTime":"2025-10-11T16:13:38Z",""" +
                """"parentReference":{"path":"$parentPath"}}"""
}

private const val ROOT_PATH = "/drive/root:/Apps/CloudBridge%20Demo"

private const val APP_ROOT_JSON =
    """{"id":"root-id","name":"CloudBridge Demo","parentReference":{"path":"/drive/root:/Apps"}}"""
