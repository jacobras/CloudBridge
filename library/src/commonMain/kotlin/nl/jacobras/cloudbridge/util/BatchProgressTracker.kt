package nl.jacobras.cloudbridge.util

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nl.jacobras.cloudbridge.batch.BatchUploadProgress

/**
 * Keeps track of the progress of all entries in a batch upload and reports it to [onProgress].
 *
 * @param sizes The size of each entry, if known.
 */
internal class BatchProgressTracker(
    sizes: List<Long?>,
    private val onProgress: ((BatchUploadProgress) -> Unit)?
) {
    private val mutex = Mutex()
    private val bytesSent = LongArray(sizes.size)
    private val totals = sizes.toMutableList()
    private var filesUploaded = 0

    /**
     * Reports that the server accepted the content of entry [index] up to [bytesSent].
     *
     * @param totalBytes The size of the entry, if known.
     */
    suspend fun onChunkSent(index: Int, bytesSent: Long, totalBytes: Long?) {
        if (onProgress == null) return
        mutex.withLock {
            this.bytesSent[index] = bytesSent
            if (totalBytes != null) {
                totals[index] = totalBytes
            }
            report(index)
        }
    }

    /**
     * Reports that entry [index] has been committed.
     */
    suspend fun onFileUploaded(index: Int) {
        if (onProgress == null) return
        mutex.withLock {
            filesUploaded++
            report(index)
        }
    }

    /**
     * Reports that all content of entry [index] has been accepted and committed at once.
     */
    suspend fun onFileSentAndUploaded(index: Int) {
        if (onProgress == null) return
        mutex.withLock {
            bytesSent[index] = totals[index] ?: bytesSent[index]
            filesUploaded++
            report(index)
        }
    }

    private fun report(index: Int) {
        val batchTotalBytes = if (totals.all { it != null }) {
            totals.sumOf { checkNotNull(it) }
        } else {
            null
        }
        onProgress?.invoke(
            BatchUploadProgress(
                entryIndex = index,
                entryBytesSent = bytesSent[index],
                entryTotalBytes = totals[index],
                batchBytesSent = bytesSent.sum(),
                batchTotalBytes = batchTotalBytes,
                filesUploaded = filesUploaded
            )
        )
    }
}