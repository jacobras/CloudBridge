package nl.jacobras.cloudbridge.batch

import nl.jacobras.cloudbridge.CloudBridgeException
import nl.jacobras.cloudbridge.model.CloudFile
import nl.jacobras.cloudbridge.model.CloudFolder
import nl.jacobras.cloudbridge.model.CloudItem
import nl.jacobras.cloudbridge.model.CloudItemId
import nl.jacobras.cloudbridge.model.FilePath
import nl.jacobras.cloudbridge.model.FolderPath

/**
 * Cloud service with support for batch moving of files and folders.
 */
public interface BatchMoveCloudService {

    /**
     * Moves all [entries], using as few requests as the service allows.
     *
     * Failures are reported in the results instead of thrown; each entry gets its
     * own [BatchMoveResult].
     *
     * @return One result per entry, in the same order as [entries].
     */
    public suspend fun moveItems(entries: List<BatchMoveEntry>): List<BatchMoveResult>
}

/**
 * An item to move with [BatchMoveCloudService.moveItems].
 */
public sealed interface BatchMoveEntry {
    public val id: CloudItemId

    /**
     * Moves the file with [id] to [newPath].
     */
    public class File(
        override val id: CloudItemId,
        public val newPath: FilePath
    ) : BatchMoveEntry {
        override fun toString(): String = "File(id=$id, newPath=$newPath)"
    }

    /**
     * Moves the folder with [id] to [newPath].
     *
     * @throws IllegalArgumentException when [newPath] is the root folder.
     */
    public class Folder(
        override val id: CloudItemId,
        public val newPath: FolderPath
    ) : BatchMoveEntry {
        init {
            require(!newPath.isRoot) { "Can't move a folder to the root folder itself" }
        }

        override fun toString(): String = "Folder(id=$id, newPath=$newPath)"
    }
}

/**
 * The outcome of moving a single [entry] in a batch.
 */
public sealed interface BatchMoveResult {
    public val entry: BatchMoveEntry

    /**
     * The [entry] was moved. [item] is a [CloudFile] for [BatchMoveEntry.File] and a
     * [CloudFolder] for [BatchMoveEntry.Folder].
     */
    public data class Success(
        override val entry: BatchMoveEntry,
        val item: CloudItem
    ) : BatchMoveResult

    /**
     * The [entry] wasn't moved because of [error].
     */
    public data class Failure(
        override val entry: BatchMoveEntry,
        val error: CloudBridgeException
    ) : BatchMoveResult
}