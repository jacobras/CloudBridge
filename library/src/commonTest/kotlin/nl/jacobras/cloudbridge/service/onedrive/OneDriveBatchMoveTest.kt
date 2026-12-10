@file:OptIn(InternalCloudBridgeApi::class)

package nl.jacobras.cloudbridge.service.onedrive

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
import io.ktor.http.HttpMethod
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
import nl.jacobras.cloudbridge.util.testClientInfo
import kotlin.test.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OneDriveBatchMoveTest {

    @Test
    fun `items are moved in batches of 20 and each target folder is looked up once`() = runTest {
        val engine = MockEngine { request -> respondToMove(request) }
        val service = service(engine)
        val entries = List(25) {
            BatchMoveEntry.File(CloudItemId("item$it"), "/Archive/$it.txt".asFilePath())
        }

        val results = service.moveItems(entries)

        assertThat(results.map { it.entry }).isEqualTo(entries)
        assertThat(results.map { (it as BatchMoveResult.Success).item.path.toString() })
            .isEqualTo(entries.map { it.newPath.toString() })
        assertThat(engine.requestHistory.map { "${it.method.value} ${it.url.encodedPath}" }).containsExactly(
            "GET /v1.0/me/drive/special/approot:/Archive",
            "POST /v1.0/\$batch",
            "POST /v1.0/\$batch"
        )
        assertThat(engine.requestHistory.drop(1).map { it.subRequests().size }).containsExactly(
            20,
            5
        )
        val first = engine.requestHistory[1].subRequests().first()
        assertThat(first["method"]!!.jsonPrimitive.content).isEqualTo("PATCH")
        assertThat(first["url"]!!.jsonPrimitive.content).isEqualTo("/me/drive/items/item0")
        assertThat(first["headers"]!!.jsonObject["Content-Type"]!!.jsonPrimitive.content)
            .isEqualTo("application/json")
        assertThat(first["body"].toString())
            .isEqualTo("""{"name":"0.txt","parentReference":{"id":"id-Archive"}}""")
    }

    @Test
    fun `move to the root folder uses the app root id`() = runTest {
        val engine = MockEngine { request -> respondToMove(request) }
        val service = service(engine)

        service.moveItems(listOf(BatchMoveEntry.File(CloudItemId("item"), "/a.txt".asFilePath())))

        assertThat(engine.requestHistory.map { "${it.method.value} ${it.url.encodedPath}" }).containsExactly(
            "GET /v1.0/me/drive/special/approot",
            "POST /v1.0/\$batch"
        )
        assertThat(engine.requestHistory[1].subRequests().single()["body"].toString())
            .isEqualTo("""{"name":"a.txt","parentReference":{"id":"root-id"}}""")
    }

    @Test
    fun `moved folder is returned as folder at its new path`() = runTest {
        val engine = MockEngine { request -> respondToMove(request) }
        val service = service(engine)

        val results = service.moveItems(
            listOf(
                BatchMoveEntry.Folder(
                    CloudItemId("folder"),
                    "/Archive/Old notes".asFolderPath()
                )
            )
        )

        assertThat(results.single()).isInstanceOf<BatchMoveResult.Success>()
            .prop(BatchMoveResult.Success::item)
            .isInstanceOf<CloudFolder>()
            .prop("path") { it.path.toString() }
            .isEqualTo("/Archive/Old notes")
    }

    @Test
    fun `moved file is returned as file`() = runTest {
        val engine = MockEngine { request -> respondToMove(request) }
        val service = service(engine)

        val results = service.moveItems(
            listOf(BatchMoveEntry.File(CloudItemId("item"), "/Archive/a.txt".asFilePath()))
        )

        assertThat(results.single()).isInstanceOf<BatchMoveResult.Success>()
            .prop(BatchMoveResult.Success::item)
            .isInstanceOf<CloudFile>()
    }

    @Test
    fun `rate-limited moves are sent again in a new batch`() = runTest {
        var batchCount = 0
        val engine = MockEngine { request ->
            if (request.method == HttpMethod.Post) batchCount++
            respondToMove(request) { id -> batchCount == 1 && id == "1" }
        }
        val service = service(engine)

        val results = service.moveItems(
            List(3) { BatchMoveEntry.File(CloudItemId("item$it"), "/Archive/$it.txt".asFilePath()) }
        )

        assertThat(results).each { it.isInstanceOf<BatchMoveResult.Success>() }
        assertThat(engine.requestHistory.drop(1).map {
            it.subRequests().map { r -> r["id"]!!.jsonPrimitive.content }
        }).containsExactly(listOf("0", "1", "2"), listOf("1"))
    }

    @Test
    fun `failed moves are mapped per entry`() = runTest {
        val engine = MockEngine { request ->
            if (request.method == HttpMethod.Get) return@MockEngine respondJson(folderJson("Archive"))
            val responses = request.subRequests().map {
                val id = it["id"]!!.jsonPrimitive.content
                when (id) {
                    "0" -> """{"id":"0","status":404,"body":{"error":{"code":"itemNotFound"}}}"""
                    "1" -> """{"id":"1","status":409,"body":{"error":{"code":"nameAlreadyExists"}}}"""
                    else -> """{"id":"$id","status":200,"body":${
                        driveItemJson(
                            "item$id",
                            "$id.txt"
                        )
                    }}"""
                }
            }
            respondJson("""{"responses":[${responses.joinToString(",")}]}""")
        }
        val service = service(engine)

        val results = service.moveItems(
            List(3) { BatchMoveEntry.File(CloudItemId("item$it"), "/Archive/$it.txt".asFilePath()) }
        )

        assertThat(results[0]).isInstanceOf<BatchMoveResult.Failure>()
            .prop(BatchMoveResult.Failure::error)
            .isInstanceOf<CloudBridgeException.NotFoundException>()
        assertThat(results[1]).isInstanceOf<BatchMoveResult.Failure>()
            .prop(BatchMoveResult.Failure::error)
            .isInstanceOf<CloudBridgeException.ConflictException>()
        assertThat(results[2]).isInstanceOf<BatchMoveResult.Success>()
    }

    @Test
    fun `missing target folder fails only the entries moving into it`() = runTest {
        val engine = MockEngine { request ->
            if (request.method == HttpMethod.Get && request.url.encodedPath.endsWith("/Missing")) {
                respond(content = "", status = HttpStatusCode.NotFound)
            } else {
                respondToMove(request)
            }
        }
        val service = service(engine)

        val results = service.moveItems(
            listOf(
                BatchMoveEntry.File(CloudItemId("a"), "/Missing/a.txt".asFilePath()),
                BatchMoveEntry.File(CloudItemId("b"), "/Archive/b.txt".asFilePath())
            )
        )

        assertThat(results[0]).isInstanceOf<BatchMoveResult.Failure>()
            .prop(BatchMoveResult.Failure::error)
            .isInstanceOf<CloudBridgeException.NotFoundException>()
        assertThat(results[1]).isInstanceOf<BatchMoveResult.Success>()
        assertThat(
            engine.requestHistory.last().subRequests().map { it["id"]!!.jsonPrimitive.content })
            .containsExactly("1")
    }

    @Test
    fun `entry moving into a folder that is moved in the same batch is rejected`() = runTest {
        // The folder lookup responds with a folder named "old" in the root, so this also checks
        // that paths are compared case-insensitively.
        val engine = MockEngine { request -> respondToMove(request) }
        val service = service(engine)

        val results = service.moveItems(
            listOf(
                BatchMoveEntry.Folder(CloudItemId("old"), "/Renamed".asFolderPath()),
                BatchMoveEntry.File(CloudItemId("a"), "/Old/a.txt".asFilePath()),
                BatchMoveEntry.Folder(CloudItemId("b"), "/Old/Sub/b".asFolderPath()),
                BatchMoveEntry.File(CloudItemId("c"), "/Archive/c.txt".asFilePath())
            )
        )

        assertThat(results[0]).isInstanceOf<BatchMoveResult.Success>()
        assertThat(results[1]).isInstanceOf<BatchMoveResult.Failure>()
            .prop(BatchMoveResult.Failure::error)
            .isInstanceOf<CloudBridgeException.IllegalArgumentException>()
        assertThat(results[2]).isInstanceOf<BatchMoveResult.Failure>()
            .prop(BatchMoveResult.Failure::error)
            .isInstanceOf<CloudBridgeException.IllegalArgumentException>()
        assertThat(results[3]).isInstanceOf<BatchMoveResult.Success>()
        assertThat(
            engine.requestHistory.last().subRequests().map { it["id"]!!.jsonPrimitive.content })
            .containsExactly("0", "3")
    }

    @Test
    fun `empty batch sends no requests`() = runTest {
        val engine = MockEngine { error("No request expected") }
        val service = service(engine)

        assertThat(service.moveItems(emptyList())).isEmpty()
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
     * Responds to folder lookups with a folder whose id is `id-<name>`, and to batches with the
     * moved item for each sub-request, or 429 if [isRateLimited].
     */
    private suspend fun MockRequestHandleScope.respondToMove(
        request: HttpRequestData,
        isRateLimited: (id: String) -> Boolean = { false }
    ): HttpResponseData {
        if (request.method == HttpMethod.Get) {
            val path = request.url.encodedPath
            return if (path.endsWith("/approot")) {
                respondJson(MOVE_APP_ROOT_JSON)
            } else {
                respondJson(folderJson(path.substringAfterLast('/')))
            }
        }
        // Respond in reverse order, as Graph doesn't guarantee the order.
        val responses = request.subRequests().reversed().map {
            val id = it["id"]!!.jsonPrimitive.content
            if (isRateLimited(id)) {
                """{"id":"$id","status":429,"headers":{"Retry-After":"1"},"body":{"error":{"code":"activityLimitReached"}}}"""
            } else {
                val itemId = it["url"]!!.jsonPrimitive.content.substringAfterLast('/')
                val name = it["body"]!!.jsonObject["name"]!!.jsonPrimitive.content
                """{"id":"$id","status":200,"body":${driveItemJson(itemId, name)}}"""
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

    private fun folderJson(name: String): String =
        """{"id":"id-$name","name":"$name","folder":{"childCount":0},"lastModifiedDateTime":"2025-10-11T16:13:38Z",""" +
                """"parentReference":{"path":"/drive/root:/Apps/CloudBridge%20Demo"}}"""

    private fun driveItemJson(id: String, name: String): String =
        """{"id":"$id","name":"$name","size":1,"eTag":"etag-$id","lastModifiedDateTime":"2025-10-11T16:13:38Z",""" +
                """"parentReference":{"path":"/drive/root:/Apps/CloudBridge%20Demo/Archive"}}"""
}

private const val MOVE_APP_ROOT_JSON =
    """{"id":"root-id","name":"CloudBridge Demo","parentReference":{"path":"/drive/root:/Apps"}}"""