package nl.jacobras.cloudbridge.service.dropbox

import de.jensklingenberg.ktorfit.http.Body
import de.jensklingenberg.ktorfit.http.Field
import de.jensklingenberg.ktorfit.http.FormUrlEncoded
import de.jensklingenberg.ktorfit.http.Header
import de.jensklingenberg.ktorfit.http.Headers
import de.jensklingenberg.ktorfit.http.POST
import de.jensklingenberg.ktorfit.http.Streaming
import io.ktor.client.statement.HttpStatement
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import nl.jacobras.cloudbridge.auth.TokenResponse

/**
 * Docs: https://www.dropbox.com/developers/documentation/http/documentation
 */
internal interface DropboxApi {

    @FormUrlEncoded
    @POST("oauth2/token")
    suspend fun getToken(
        @Field("client_id") clientId: String,
        @Field("code") code: String,
        @Field("grant_type") grantType: String = "authorization_code",
        @Field("redirect_uri") redirectUri: String,
        @Field("code_verifier") codeVerifier: String,
        @Field("scope") scope: String = "files.metadata.write files.content.write files.content.read"
    ): TokenResponse

    @FormUrlEncoded
    @POST("oauth2/token")
    suspend fun refreshToken(
        @Field("client_id") clientId: String,
        @Field("refresh_token") refreshToken: String,
        @Field("grant_type") grantType: String = "refresh_token"
    ): TokenResponse

    @POST("2/users/get_current_account")
    suspend fun getUserInfo(): DropboxUserInfo

    @POST("2/files/list_folder")
    @Headers("Content-Type: application/json")
    suspend fun listFiles(
        @Body arg: String
    ): FileResponse

    @POST("2/files/list_folder/continue")
    @Headers("Content-Type: application/json")
    suspend fun listFilesContinue(
        @Body arg: String
    ): FileResponse

    @POST("2/files/create_folder_v2")
    @Headers("Content-Type: application/json")
    suspend fun createFolder(@Body content: String): CreateFolderResponse

    @POST("https://content.dropboxapi.com/2/files/download")
    suspend fun downloadFile(
        @Header("Dropbox-API-Arg") arguments: String,
    ): String

    @Streaming
    @POST("https://content.dropboxapi.com/2/files/download")
    suspend fun downloadFileStreaming(
        @Header("Dropbox-API-Arg") arguments: String,
    ): HttpStatement

    @POST("https://content.dropboxapi.com/2/files/upload")
    @Headers("Content-Type: application/octet-stream")
    suspend fun uploadFile(
        @Header("Dropbox-API-Arg") arguments: String,
        @Body content: ByteArray
    ): UploadResponse

    @POST("https://content.dropboxapi.com/2/files/upload_session/start")
    @Headers("Content-Type: application/octet-stream")
    suspend fun uploadSessionStart(
        @Header("Dropbox-API-Arg") arguments: String,
        @Body content: ByteArray
    ): UploadSessionStartResponse

    @POST("https://content.dropboxapi.com/2/files/upload_session/append_v2")
    @Headers("Content-Type: application/octet-stream")
    suspend fun uploadSessionAppend(
        @Header("Dropbox-API-Arg") arguments: String,
        @Body content: ByteArray
    )

    @POST("https://content.dropboxapi.com/2/files/upload_session/finish")
    @Headers("Content-Type: application/octet-stream")
    suspend fun uploadSessionFinish(
        @Header("Dropbox-API-Arg") arguments: String,
        @Body content: ByteArray
    ): UploadResponse

    @POST("2/files/upload_session/finish_batch_v2")
    @Headers("Content-Type: application/json")
    suspend fun uploadSessionFinishBatch(@Body arg: String): UploadSessionFinishBatchResult

    @POST("2/files/get_metadata")
    @Headers("Content-Type: application/json")
    suspend fun getMetadata(@Body arg: String): FileEntry

    @POST("2/files/move_v2")
    @Headers("Content-Type: application/json")
    suspend fun move(@Body arg: String): MoveResponse

    @POST("2/files/move_batch_v2")
    @Headers("Content-Type: application/json")
    suspend fun moveBatch(@Body arg: String): MoveBatchJobStatus

    @POST("2/files/move_batch/check_v2")
    @Headers("Content-Type: application/json")
    suspend fun moveBatchCheck(@Body arg: String): MoveBatchJobStatus

    @POST("2/files/delete_v2")
    @Headers("Content-Type: application/json")
    suspend fun deleteByPath(@Body body: DeleteRequest)
}

@Serializable
internal data class DropboxUserInfo(
    @SerialName("name")
    val name: DropboxUserInfoName? = null,

    @SerialName("email")
    val emailAddress: String? = null
)

@Serializable
internal data class DropboxUserInfoName(
    @SerialName("display_name")
    val displayName: String
)

@Serializable
internal data class FileResponse(

    @SerialName("entries")
    val entries: List<FileEntry>,

    @SerialName("cursor")
    val cursor: String,

    @SerialName("has_more")
    val hasMore: Boolean
)

@Serializable
internal data class FileEntry(

    /**
     * "file", "folder" or "deleted".
     */
    @SerialName(".tag")
    val tag: String,

    /**
     * Absent for "deleted" entries.
     */
    @SerialName("id")
    val id: String? = null,

    @SerialName("name")
    val name: String,

    @SerialName("path_display")
    val pathDisplay: String,

    @SerialName("size")
    val size: Long? = null,

    @SerialName("client_modified")
    val clientModified: String? = null,

    @SerialName("rev")
    val rev: String? = null
)

@Serializable
internal data class ListFolderArg(
    @SerialName("path")
    val path: String,

    @SerialName("include_deleted")
    val includeDeleted: Boolean = false,

    @SerialName("recursive")
    val recursive: Boolean = false,

    @SerialName("limit")
    val limit: Int? = null
)

@Serializable
internal data class ListFolderContinueArg(
    @SerialName("cursor")
    val cursor: String
)

@Serializable
internal data class DropboxUploadArg(
    @SerialName("path")
    val path: String,

    @SerialName("mode")
    val mode: Mode,

    @SerialName("autorename")
    val autoRename: Boolean = true,

    @SerialName("mute")
    val mute: Boolean = false,

    @SerialName("strict_conflict")
    val strictConflict: Boolean = false
)

@Serializable
internal data class UploadSessionStartArg(
    @SerialName("close")
    val close: Boolean = false
)

@Serializable
internal data class UploadSessionStartResponse(
    @SerialName("session_id")
    val sessionId: String
)

@Serializable
internal data class UploadSessionCursor(
    @SerialName("session_id")
    val sessionId: String,

    /**
     * Amount of bytes uploaded so far.
     */
    @SerialName("offset")
    val offset: Long
)

@Serializable
internal data class UploadSessionAppendArg(
    @SerialName("cursor")
    val cursor: UploadSessionCursor,

    /**
     * Closes the session, required for the last append before
     * [DropboxApi.uploadSessionFinishBatch].
     */
    @SerialName("close")
    val close: Boolean = false
)

@Serializable
internal data class UploadSessionFinishArg(
    @SerialName("cursor")
    val cursor: UploadSessionCursor,

    @SerialName("commit")
    val commit: DropboxUploadArg
)

@Serializable
internal data class UploadSessionFinishBatchArg(
    @SerialName("entries")
    val entries: List<UploadSessionFinishArg>
)

@Serializable
internal data class UploadSessionFinishBatchResult(
    /**
     * One entry per [UploadSessionFinishBatchArg.entries], in the same order.
     */
    @SerialName("entries")
    val entries: List<FinishBatchResultEntry>
)

/**
 * Either "success" with the fields of the file metadata, or "failure" with [failure].
 */
@Serializable
internal data class FinishBatchResultEntry(
    @SerialName(".tag")
    val tag: String,

    @SerialName("id")
    val id: String? = null,

    @SerialName("name")
    val name: String? = null,

    @SerialName("path_display")
    val pathDisplay: String? = null,

    @SerialName("size")
    val size: Long? = null,

    @SerialName("client_modified")
    val clientModified: String? = null,

    @SerialName("rev")
    val rev: String? = null,

    /**
     * An UploadSessionFinishError, e.g. `{".tag":"path","path":{".tag":"conflict",...}}`.
     */
    @SerialName("failure")
    val failure: JsonObject? = null
)

@Serializable(with = ModeSerializer::class)
internal sealed interface Mode {
    data object Add : Mode

    data object Overwrite : Mode

    data class Update(val rev: String) : Mode
}

internal object ModeSerializer : KSerializer<Mode> {
    override val descriptor: SerialDescriptor = JsonElement.serializer().descriptor

    override fun serialize(encoder: Encoder, value: Mode) {
        val json = when (value) {
            Mode.Add -> JsonPrimitive("add")
            Mode.Overwrite -> JsonPrimitive("overwrite")
            is Mode.Update -> buildJsonObject {
                put(".tag", "update")
                put("update", value.rev)
            }
        }
        encoder.encodeSerializableValue(JsonElement.serializer(), json)
    }

    override fun deserialize(decoder: Decoder): Mode = error("Mode is never received")
}

@Serializable
internal data class DropboxDownloadArg(
    @SerialName("path")
    val path: String
)

@Serializable
internal data class CreateFolderRequest(
    @SerialName("path")
    val path: String
)

@Serializable
internal data class CreateFolderResponse(
    @SerialName("metadata")
    val metadata: FolderMetadata
)

@Serializable
internal data class FolderMetadata(
    @SerialName("id")
    val id: String,

    @SerialName("name")
    val name: String,

    @SerialName("path_display")
    val pathDisplay: String
)

@Serializable
internal data class UploadResponse(
    @SerialName("id")
    val id: String,

    @SerialName("name")
    val name: String,

    @SerialName("path_display")
    val pathDisplay: String,

    @SerialName("size")
    val size: Long,

    @SerialName("client_modified")
    val clientModified: String,

    @SerialName("rev")
    val rev: String
)

@Serializable
internal data class GetMetadataArg(
    @SerialName("path")
    val path: String
)

@Serializable
internal data class MoveArg(
    @SerialName("from_path")
    val fromPath: String,

    @SerialName("to_path")
    val toPath: String
)

@Serializable
internal data class MoveResponse(
    @SerialName("metadata")
    val metadata: FileEntry
)

@Serializable
internal data class MoveBatchArg(
    @SerialName("entries")
    val entries: List<MoveArg>
)

@Serializable
internal data class MoveBatchCheckArg(
    @SerialName("async_job_id")
    val asyncJobId: String
)

/**
 * Response of both [DropboxApi.moveBatch] (`RelocationBatchV2Launch`) and
 * [DropboxApi.moveBatchCheck] (`RelocationBatchV2JobStatus`): "async_job_id" with
 * [asyncJobId], "in_progress", or "complete" with [entries].
 */
@Serializable
internal data class MoveBatchJobStatus(
    @SerialName(".tag")
    val tag: String,

    @SerialName("async_job_id")
    val asyncJobId: String? = null,

    /**
     * One entry per [MoveBatchArg.entries], in the same order.
     */
    @SerialName("entries")
    val entries: List<RelocationBatchResultEntry>? = null
)

/**
 * Either "success" with [success], or "failure" with [failure].
 */
@Serializable
internal data class RelocationBatchResultEntry(
    @SerialName(".tag")
    val tag: String,

    @SerialName("success")
    val success: FileEntry? = null,

    /**
     * A RelocationBatchErrorEntry, e.g.
     * `{".tag":"relocation_error","relocation_error":{".tag":"to","to":{".tag":"conflict",...}}}`.
     */
    @SerialName("failure")
    val failure: JsonObject? = null
)

@Serializable
internal data class DeleteRequest(
    @SerialName("path")
    val path: String
)