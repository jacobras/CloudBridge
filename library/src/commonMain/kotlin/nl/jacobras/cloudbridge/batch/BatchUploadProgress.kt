package nl.jacobras.cloudbridge.batch

/**
 * Progress update of [BatchBinaryUploadCloudService.uploadFiles] and
 * [BatchTextUploadCloudService.uploadTextFiles].
 *
 * @param entryIndex Index of the entry this update is about.
 * @param entryBytesSent Bytes of that entry accepted by the server so far.
 * @param entryTotalBytes Size of that entry: its [BatchBinaryUploadEntry.sizeInBytes], or known once its
 * last part has been sent.
 * @param batchBytesSent Bytes of all entries accepted by the server so far.
 * @param batchTotalBytes Size of all entries together, or `null` while the size of any entry
 * isn't known yet.
 * @param filesUploaded Number of entries that have been committed. Files are only committed
 * after all their content has been sent, so this can stay 0 until the very end of a batch.
 */
public data class BatchUploadProgress(
    val entryIndex: Int,
    val entryBytesSent: Long,
    val entryTotalBytes: Long?,
    val batchBytesSent: Long,
    val batchTotalBytes: Long?,
    val filesUploaded: Int
)