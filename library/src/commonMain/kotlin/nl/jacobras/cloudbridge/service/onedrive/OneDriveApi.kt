package nl.jacobras.cloudbridge.service.onedrive

import de.jensklingenberg.ktorfit.http.Body
import de.jensklingenberg.ktorfit.http.DELETE
import de.jensklingenberg.ktorfit.http.Field
import de.jensklingenberg.ktorfit.http.FormUrlEncoded
import de.jensklingenberg.ktorfit.http.GET
import de.jensklingenberg.ktorfit.http.Header
import de.jensklingenberg.ktorfit.http.Headers
import de.jensklingenberg.ktorfit.http.PATCH
import de.jensklingenberg.ktorfit.http.POST
import de.jensklingenberg.ktorfit.http.PUT
import de.jensklingenberg.ktorfit.http.Path
import de.jensklingenberg.ktorfit.http.QueryMap
import de.jensklingenberg.ktorfit.http.Streaming
import de.jensklingenberg.ktorfit.http.Url
import io.ktor.client.statement.HttpStatement
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import nl.jacobras.cloudbridge.auth.TokenResponse
import nl.jacobras.cloudbridge.service.LIST_PAGE_SIZE

/**
 * Docs: https://learn.microsoft.com/en-us/onedrive/developer/rest-api/resources/driveitem
 *
 * Note: paths must be surrounded by a :double colon: in the request URL.
 */
internal interface OneDriveApi {

    @POST("https://login.microsoftonline.com/common/oauth2/v2.0/token")
    @Headers("Content-Type: application/x-www-form-urlencoded")
    @FormUrlEncoded
    suspend fun getToken(
        @Field("client_id") clientId: String,
        @Field("redirect_uri") redirectUri: String,
        @Field("code") code: String,
        @Field("code_verifier") codeVerifier: String,
        @Field("grant_type") grantType: String = "authorization_code"
    ): TokenResponse

    @POST("https://login.microsoftonline.com/common/oauth2/v2.0/token")
    @Headers("Content-Type: application/x-www-form-urlencoded")
    @FormUrlEncoded
    suspend fun refreshToken(
        @Field("client_id") clientId: String,
        @Field("refresh_token") refreshToken: String,
        @Field("grant_type") grantType: String = "refresh_token"
    ): TokenResponse

    @GET("oidc/userinfo")
    suspend fun getUserInfo(): OneDriveUserInfo

    // Note: `$top` is passed through a @QueryMap, because Ktorfit copies a @Query name into the
    // generated code unescaped, which turns "$top" into a string template.
    @GET("v1.0/me/drive/special/approot/children")
    suspend fun listFiles(
        @QueryMap query: Map<String, String> = PAGE_SIZE_QUERY
    ): FileResponse

    @GET("v1.0/me/drive/special/approot:/{folderPath}:/children")
    suspend fun listFiles(
        @Path("folderPath", encoded = true) folderPath: String,
        @QueryMap query: Map<String, String> = PAGE_SIZE_QUERY
    ): FileResponse

    /**
     * Follows an `@odata.nextLink` from a previous [listFiles] call.
     */
    @GET
    suspend fun listFilesByUrl(@Url url: String): FileResponse

    @POST("v1.0/me/drive/special/approot/children")
    @Headers("Content-Type: application/json")
    suspend fun createFolder(@Body content: String): DriveItem

    @POST("v1.0/me/drive/special/approot:/{folderPath}:/children")
    @Headers("Content-Type: application/json")
    suspend fun createFolder(
        @Path("folderPath", encoded = true) folderPath: String,
        @Body content: String
    ): DriveItem

    @GET("v1.0/me/drive/special/approot:/{path}:/content")
    suspend fun downloadFileByPath(
        @Path("path") path: String
    ): String

    @GET("v1.0/me/drive/items/{itemId}/content")
    suspend fun downloadFileById(
        @Path("itemId") id: String
    ): String

    @Streaming
    @GET("v1.0/me/drive/items/{itemId}/content")
    suspend fun downloadFileByIdStreaming(
        @Path("itemId") id: String
    ): HttpStatement

    @PUT("v1.0/me/drive/special/approot:/{path}:/content")
    suspend fun createFile(
        @Path("path") path: String,
        @Header("Content-Type") contentType: String,
        @Body content: ByteArray
    ): DriveItem

    @PUT("v1.0/me/drive/items/{itemId}/content")
    suspend fun updateFile(
        @Path("itemId") id: String,
        @Header("Content-Type") contentType: String,
        @Body content: ByteArray
    ): DriveItem

    /**
     * Docs: https://learn.microsoft.com/en-us/graph/api/driveitem-createuploadsession
     */
    @POST("v1.0/me/drive/special/approot:/{path}:/createUploadSession")
    @Headers("Content-Type: application/json")
    suspend fun createUploadSession(
        @Path("path") path: String,
        @Body content: String
    ): UploadSession

    @POST("v1.0/me/drive/items/{itemId}/createUploadSession")
    @Headers("Content-Type: application/json")
    suspend fun createUploadSessionById(
        @Path("itemId") id: String,
        @Body content: String
    ): UploadSession

    @GET("v1.0/me/drive/special/approot:/{path}")
    suspend fun getItemByPath(
        @Path("path", encoded = true) path: String
    ): DriveItem

    @GET("v1.0/me/drive/items/{itemId}")
    suspend fun getItemById(
        @Path("itemId") id: String
    ): DriveItem

    @PATCH("v1.0/me/drive/items/{itemId}")
    @Headers("Content-Type: application/json")
    suspend fun move(
        @Path("itemId") id: String,
        @Body content: String
    ): DriveItem

    @DELETE("v1.0/me/drive/special/approot:/{path}")
    suspend fun delete(
        @Path("path", encoded = true) path: String
    )

    @DELETE("v1.0/me/drive/items/{itemId}")
    suspend fun deleteById(
        @Path("itemId") id: String
    )

    @GET("v1.0/me/drive/special/approot")
    suspend fun getAppRoot(): DriveItemId

    /**
     * Docs: https://learn.microsoft.com/en-us/graph/api/driveitem-delta
     */
    @GET("v1.0/me/drive/special/approot/delta")
    suspend fun getDelta(): DeltaResponse

    /**
     * Follows an `@odata.nextLink` or `@odata.deltaLink` from a previous [getDelta] call.
     */
    @GET("")
    suspend fun getDeltaByUrl(@Url url: String): DeltaResponse
}

@Suppress("CanConvertToMultiDollarString")
internal val PAGE_SIZE_QUERY = mapOf("\$top" to LIST_PAGE_SIZE.toString())

/**
 * Body of a `POST v1.0/$batch` request. Not in [OneDriveApi], because Ktorfit would turn
 * `$batch` into a string template.
 *
 * Docs: https://learn.microsoft.com/en-us/graph/json-batching
 */
@Serializable
internal data class GraphBatchRequest(
    @SerialName("requests")
    val requests: List<GraphBatchSubRequest>
)

@Serializable
internal data class GraphBatchSubRequest(

    /**
     * Unique within the batch, to match the response to the request.
     */
    @SerialName("id")
    val id: String,

    @SerialName("method")
    val method: String,

    /**
     * Relative to the API version, e.g. `/me/drive/items/{id}/content`.
     */
    @SerialName("url")
    val url: String,

    @SerialName("headers")
    val headers: Map<String, String>,

    /**
     * A JSON object for a JSON request, otherwise the Base64 encoded content as a string.
     */
    @SerialName("body")
    val body: JsonElement
)

@Serializable
internal data class GraphBatchResponse(

    /**
     * Not necessarily in the same order as the requests.
     */
    @SerialName("responses")
    val responses: List<GraphBatchSubResponse>
)

@Serializable
internal data class GraphBatchSubResponse(
    @SerialName("id")
    val id: String,

    @SerialName("status")
    val status: Int,

    @SerialName("headers")
    val headers: Map<String, String> = emptyMap(),

    @SerialName("body")
    val body: JsonElement? = null
)

@Serializable
internal data class OneDriveUserInfo(
    @SerialName("sub")
    val sub: String? = null,

    @SerialName("givenname")
    val givenName: String? = null,

    @SerialName("familyname")
    val familyName: String? = null,

    @SerialName("email")
    val email: String? = null
)

@Serializable
internal data class FileResponse(

    @SerialName("value")
    val files: List<DriveItem>,

    /**
     * URL of the next page, absent on the last page.
     */
    @SerialName("@odata.nextLink")
    val nextLink: String? = null
)

@Serializable
internal data class DriveItem(

    @SerialName("id")
    val id: String,

    @SerialName("name")
    val name: String,

    @SerialName("parentReference")
    val parent: ParentReference,

    @SerialName("size")
    val size: Long? = 0,

    @SerialName("lastModifiedDateTime")
    val lastModified: String,

    @SerialName("eTag")
    val eTag: String? = null,

    @SerialName("folder")
    val folder: Folder? = null
)

@Serializable
internal data class ParentReference(

    @SerialName("path")
    val path: String
)

@Serializable
internal data class CreateFolderArg(

    @SerialName("name")
    val name: String,

    @SerialName("folder")
    val folder: Folder = Folder(0)
)

@Serializable
internal data class Folder(

    @SerialName("childCount")
    val childCount: Int
)

@Serializable
internal data class MoveArg(

    @SerialName("name")
    val name: String,

    @SerialName("parentReference")
    val parent: MoveParentReference
)

@Serializable
internal data class MoveParentReference(

    @SerialName("id")
    val id: String
)

@Serializable
internal data class CreateUploadSessionArg(

    @SerialName("item")
    val item: UploadSessionItem = UploadSessionItem()
)

@Serializable
internal data class UploadSessionItem(

    @SerialName("@microsoft.graph.conflictBehavior")
    val conflictBehavior: String = "replace"
)

@Serializable
internal data class UploadSession(

    /**
     * Pre-authenticated URL to upload the chunks to.
     */
    @SerialName("uploadUrl")
    val uploadUrl: String
)

@Serializable
internal data class DriveItemId(

    @SerialName("id")
    val id: String,

    @SerialName("name")
    val name: String? = null,

    @SerialName("parentReference")
    val parent: ParentReference? = null
)

@Serializable
internal data class DeltaResponse(

    @SerialName("value")
    val items: List<DeltaDriveItem>,

    /**
     * Present if there are more pages.
     */
    @SerialName("@odata.nextLink")
    val nextLink: String? = null,

    /**
     * Present on the last page, instead of [nextLink].
     */
    @SerialName("@odata.deltaLink")
    val deltaLink: String? = null
)

/**
 * Like [DriveItem], but delta responses omit some fields: `parentReference.path` is never
 * returned and deleted items lack most fields.
 */
@Serializable
internal data class DeltaDriveItem(

    @SerialName("id")
    val id: String,

    @SerialName("name")
    val name: String? = null,

    @SerialName("parentReference")
    val parent: DeltaParentReference? = null,

    @SerialName("eTag")
    val eTag: String? = null,

    @SerialName("lastModifiedDateTime")
    val lastModified: String? = null,

    @SerialName("folder")
    val folder: Folder? = null,

    @SerialName("deleted")
    val deleted: Deleted? = null
)

@Serializable
internal data class DeltaParentReference(

    @SerialName("id")
    val id: String? = null
)

@Serializable
internal class Deleted