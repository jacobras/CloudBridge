package nl.jacobras.cloudbridge.conditional

import kotlinx.io.Source
import nl.jacobras.cloudbridge.CloudBridgeException
import nl.jacobras.cloudbridge.CloudService
import nl.jacobras.cloudbridge.model.CloudFile
import nl.jacobras.cloudbridge.model.CloudItemId

/**
 * Cloud service with support for updating a file only if it hasn't changed.
 */
public interface ConditionalUpdateCloudService {

    /**
     * Like [CloudService.updateFile], but only if the file's revision still is [expectedRevision].
     *
     * @throws CloudBridgeException.ConflictException when the file has changed.
     * @throws CloudBridgeException
     */
    public suspend fun updateFileIfUnchanged(
        id: CloudItemId,
        content: String,
        expectedRevision: String
    ): CloudFile

    /**
     * Like [CloudService.updateFile], but only if the file's revision still is [expectedRevision].
     *
     * @throws CloudBridgeException.ConflictException when the file has changed.
     * @throws CloudBridgeException
     */
    public suspend fun updateFileIfUnchanged(
        id: CloudItemId,
        source: suspend () -> Source,
        expectedRevision: String,
        sizeInBytes: Long? = null,
        mimeType: String = "application/octet-stream",
        onProgress: ((bytesSent: Long, totalBytes: Long?) -> Unit)? = null
    ): CloudFile
}
