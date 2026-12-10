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

    // Running aggregates, so each report takes constant time regardless of batch size.
    private var batchBytesSent = 0L
    private var knownTotalBytes = sizes.sumOf { it ?: 0L }
    private var unknownSizeCount = sizes.count { it == null }

    /**
     * Reports that the server accepted the content of entry [index] up to [bytesSent].
     *
     * @param totalBytes The size of the entry, if known.
     */
    suspend fun onChunkSent(index: Int, bytesSent: Long, totalBytes: Long?) {
        if (onProgress == null) return
        mutex.withLock {
            setBytesSent(index, bytesSent)
            if (totalBytes != null) {
                setTotal(index, totalBytes)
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
            totals[index]?.let { setBytesSent(index, it) }
            filesUploaded++
            report(index)
        }
    }

    private fun setBytesSent(index: Int, value: Long) {
        batchBytesSent += value - bytesSent[index]
        bytesSent[index] = value
    }

    private fun setTotal(index: Int, value: Long) {
        val previous = totals[index]
        if (previous == null) {
            unknownSizeCount--
            knownTotalBytes += value
        } else {
            knownTotalBytes += value - previous
        }
        totals[index] = value
    }

    private fun report(index: Int) {
        onProgress?.invoke(
            BatchUploadProgress(
                entryIndex = index,
                entryBytesSent = bytesSent[index],
                entryTotalBytes = totals[index],
                batchBytesSent = batchBytesSent,
                batchTotalBytes = if (unknownSizeCount == 0) knownTotalBytes else null,
                filesUploaded = filesUploaded
            )
        )
    }
}