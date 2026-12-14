package nl.jacobras.cloudbridge.batch

import nl.jacobras.cloudbridge.CloudBridgeException
import nl.jacobras.cloudbridge.model.CloudFile

/**
 * The outcome of uploading a single [entry] in a batch.
 */
public sealed interface BatchUploadResult<out E> {
    public val entry: E

    /**
     * The [entry] was uploaded as [file].
     */
    public data class Success<out E>(
        override val entry: E,
        val file: CloudFile
    ) : BatchUploadResult<E>

    /**
     * The [entry] wasn't uploaded because of [error].
     */
    public data class Failure<out E>(
        override val entry: E,
        val error: CloudBridgeException
    ) : BatchUploadResult<E>
}