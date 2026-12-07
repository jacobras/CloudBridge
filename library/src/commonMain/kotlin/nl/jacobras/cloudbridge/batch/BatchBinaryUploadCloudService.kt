package nl.jacobras.cloudbridge.batch

import kotlinx.io.Source
import nl.jacobras.cloudbridge.model.CloudItemId
import nl.jacobras.cloudbridge.model.FilePath

/**
 * Cloud service with support for batch upload of binary files.
 *
 * @see BatchTextUploadCloudService
 */
public interface BatchBinaryUploadCloudService {

    /**
     * Creates or updates all [entries], using as few requests as the service allows.
     *
     * Failures are reported in the results instead of thrown; each entry gets its
     * own [BatchUploadResult].
     *
     * @param onProgress Called whenever the upload progressed. How often depends on the service.
     * @return One result per entry, in the same order as [entries].
     */
    public suspend fun uploadFiles(
        entries: List<BatchBinaryUploadEntry>,
        onProgress: ((BatchUploadProgress) -> Unit)? = null
    ): List<BatchUploadResult<BatchBinaryUploadEntry>>
}

/**
 * A file to upload with [BatchBinaryUploadCloudService.uploadFiles].
 *
 * @property source Must return a new [Source] because it may be retried during rate limiting.
 * Each returned source is read until its end and then closed.
 * @property sizeInBytes Size of the content, if known. Used for progress reporting.
 */
public sealed interface BatchBinaryUploadEntry {
    public val source: suspend () -> Source
    public val sizeInBytes: Long?

    /**
     * Creates a new file at [path].
     */
    public class Create(
        public val path: FilePath,
        override val source: suspend () -> Source,
        override val sizeInBytes: Long? = null
    ) : BatchBinaryUploadEntry {
        override fun toString(): String = "Create(path=$path, sizeInBytes=$sizeInBytes)"
    }

    /**
     * Replaces the content of the existing file [id].
     */
    public class Update(
        public val id: CloudItemId,
        override val source: suspend () -> Source,
        override val sizeInBytes: Long? = null
    ) : BatchBinaryUploadEntry {
        override fun toString(): String = "Update(id=$id, sizeInBytes=$sizeInBytes)"
    }
}