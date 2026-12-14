package nl.jacobras.cloudbridge.batch

import nl.jacobras.cloudbridge.model.CloudItemId
import nl.jacobras.cloudbridge.model.FilePath

/**
 * Cloud service with support for batch upload of text files.
 *
 * @see BatchBinaryUploadCloudService
 */
public interface BatchTextUploadCloudService {

    /**
     * Creates or updates all [entries], using as few requests as the service allows.
     *
     * Failures are reported in the results instead of thrown; each entry gets its
     * own [BatchUploadResult].
     *
     * @param onProgress Called whenever the upload progressed. How often depends on the service.
     * @return One result per entry, in the same order as [entries].
     */
    public suspend fun uploadTextFiles(
        entries: List<BatchTextUploadEntry>,
        onProgress: ((BatchUploadProgress) -> Unit)? = null
    ): List<BatchUploadResult<BatchTextUploadEntry>>
}

/**
 * A text file to upload with [BatchTextUploadCloudService.uploadTextFiles].
 */
public sealed interface BatchTextUploadEntry {
    public val content: String

    /**
     * Creates a new file at [path].
     */
    public data class Create(
        val path: FilePath,
        override val content: String
    ) : BatchTextUploadEntry

    /**
     * Replaces the content of the existing file [id].
     */
    public data class Update(
        val id: CloudItemId,
        override val content: String
    ) : BatchTextUploadEntry
}