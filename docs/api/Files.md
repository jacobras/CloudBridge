# Files

Files and folders are addressed with `FilePath` and `FolderPath`, both of which always start with a
slash. Create them with the `asFilePath()` / `asFolderPath()` extension functions:

```kotlin
val file = "/Projects/welcome.txt".asFilePath()
val folder = "/Projects".asFolderPath()
val root = "/".asFolderPath()
```

## Listing files

Lists files and folders one level deep; nested content is not fetched. Results are paged: each
call returns one page of up to about 200 items, plus a `nextCursor` to fetch the next page with.
`nextCursor` is `null` when there are no more pages.

```kotlin
try {
    val result = service.listFiles("/".asFolderPath())
    val items = result.items
    val nextCursor = result.nextCursor // null if this was the last page
} catch (e: CloudBridgeException) {
    // Handle...
}
```

To fetch all items, keep calling `listFiles()` with the same path and the previous `nextCursor`:

```kotlin
val items = mutableListOf<CloudItem>()
var cursor: ListCursor? = null
do {
    val page = service.listFiles(path, cursor)
    items += page.items
    cursor = page.nextCursor
} while (cursor != null)
```

* A page can hold fewer items than the page size. Google Drive can
  even [return an empty page](https://developers.google.com/workspace/drive/api/reference/rest/v2/files/list#query-parameters)
  that still has a `nextCursor`, so always check `nextCursor` instead of the number of items.
* WebDAV has no paging, so it returns all items at once with a `null` cursor.

## Listing delta changes

Lists all file/folder changes since the last time this was called. Not supported by all services,
see [Cloud services](../services/Overview.md) for the support matrix.

```kotlin
try {
    val result = service.getDelta(previousCursor)
    val previousCursor = result.newCursor
    val changes = result.changes
} catch (e: CloudBridgeException) {
    // Handle...
}
```

Unlike `listFiles()`, `getDelta()` isn't paged: all pages of changes are fetched internally and
returned in one result. On large accounts, the first call (with `DeltaCursor.INITIAL`) can
therefore take a while.

## Getting file or folder info

Fetches the metadata of a single file or folder. If nothing exists at the path, or the item has the
other type (a folder when asking for a file or the other way round), a `NotFoundException` is
thrown.

```kotlin
try {
    val file: CloudFile = service.getFileInfo("/Projects/Welcome.txt".asFilePath())
    val folder: CloudFolder = service.getFolderInfo("/Projects".asFolderPath())
} catch (e: CloudBridgeException) {
    // Handle...
}
```

Calling `getFolderInfo()` for the root folder (`/`) throws an `IllegalArgumentException`.

## Creating a folder

```kotlin
try {
    service.createFolder("/Projects".asFolderPath())
} catch (e: CloudBridgeException) {
    // Handle...
}
```

## Creating a text file

```kotlin
try {
    val file: CloudFile = service.createFile("/Projects/Welcome.txt".asFilePath(), "Hello world!")
    println("Created ${file.id} at revision ${file.revision}")
} catch (e: CloudBridgeException) {
    // Handle...
}
```

## Updating a text file

```kotlin
try {
    val file: CloudFile = service.updateFile(fileId, "Updated content")
    println("Updated ${file.id} to revision ${file.revision}")
} catch (e: CloudBridgeException) {
    // Handle...
}
```

## Updating a file only if unchanged

`updateFile()` overwrites the file, even if it was changed elsewhere in the meantime. To prevent
that, pass the revision your content is based on to `updateFileIfUnchanged()`. A
`CloudBridgeException.ConflictException` is thrown if the file has changed. Only Dropbox supports
this for now, so check for support with a cast:

```kotlin
val conditionalService = service as? ConditionalUpdateCloudService
if (conditionalService != null) {
    try {
        val updated = conditionalService.updateFileIfUnchanged(
            id = file.id,
            content = "Updated content",
            expectedRevision = file.revision
        )
    } catch (e: CloudBridgeException.ConflictException) {
        // Download the file again and merge, or ask the user which version to keep.
    }
}
```

Repeating an update that already succeeded, for example after a lost connection, also throws a
`ConflictException`.

## Uploading binary or large files

For images, archives and other binary content, pass a function that opens a `kotlinx.io.Source`.
Files larger than 10 MB are automatically uploaded in chunks[^1].

```kotlin
try {
    val localPath = Path("photo.jpg")
    service.createFile(
        path = localPath.name.asFilePath(),
        source = { SystemFileSystem.source(localPath).buffered() },
        sizeInBytes = SystemFileSystem.metadataOrNull(localPath)?.size,
        mimeType = "image/jpeg",
        onProgress = { bytesSent, totalBytes -> println("Sent $bytesSent of $totalBytes bytes") }
    )
} catch (e: CloudBridgeException) {
    // Handle...
}
```

* The function is called once per attempt, so an upload can be [retried](RateLimiting.md#retries)
  after rate limiting. It must return a **new** `Source` at the start of the content each time. A
  `CloudBridgeException.SourceReadException` is thrown if it returns a source that was already
  read.
* Each source is read until its end and then closed by the library.
* `sizeInBytes` is optional, except for OneDrive files larger than 10 MB (throws a
  `CloudBridgeException.IllegalArgumentException` if missing or not matching the content size in
  that case).
* `mimeType` defaults to `application/octet-stream`. Dropbox doesn't store MIME types and ignores
  it.
* `onProgress` is optional and useful to track how far uploads are progressing.
  `entryTotalBytes` is `sizeInBytes` if given, otherwise only known after the last chunk.
* WebDAV has no chunked uploads, so the content is streamed in a single request and `onProgress`
  is called once, when done.
* `updateFile()` has as similar signature as `createFile()`.

### Using an `InputStream`

Here's an example on how to use an `InputStream` on Android and desktop:

```kotlin
try {
    val file = File("photo.jpg")
    service.createFile(
        path = file.name.asFilePath(),
        source = { file.inputStream().asSource().buffered() },
        sizeInBytes = file.length(),
        mimeType = "image/jpeg"
    )
} catch (e: CloudBridgeException) {
    // Handle...
}
```

## Batch uploads

Some services can upload many files at once through a batch API. This saves requests and improves
performance. Check for support with a cast:

| Interface                       | Content             | Services          |
|---------------------------------|---------------------|-------------------|
| `BatchTextUploadCloudService`   | `String`            | Dropbox, OneDrive |
| `BatchBinaryUploadCloudService` | `kotlinx.io.Source` | Dropbox           |

### Text example

```kotlin
val batchService = service as? BatchTextUploadCloudService
if (batchService != null) {
    val results = batchService.uploadTextFiles(
        listOf(
            BatchTextUploadEntry.Create("/Notes/a.txt".asFilePath(), content = "First"),
            BatchTextUploadEntry.Update(existingFileId, content = "Second")
        )
    )
    for (result in results) {
        when (result) {
            is BatchUploadResult.Success -> println("Uploaded ${result.file.path}")
            is BatchUploadResult.Failure -> println("Failed ${result.entry}: ${result.error}")
        }
    }
}
```

### Binary example

```kotlin
val batchService = service as? BatchBinaryUploadCloudService
if (batchService != null) {
    val results = batchService.uploadFiles(
        entries = listOf(
            BatchBinaryUploadEntry.Create(
                path = "/Photos/a.jpg".asFilePath(),
                source = { SystemFileSystem.source(Path("a.jpg")).buffered() },
                sizeInBytes = SystemFileSystem.metadataOrNull(Path("a.jpg"))?.size
            ),
            BatchBinaryUploadEntry.Update(
                id = existingFileId,
                source = { SystemFileSystem.source(Path("b.jpg")).buffered() },
                sizeInBytes = SystemFileSystem.metadataOrNull(Path("b.jpg"))?.size
            )
        ),
        onProgress = { println("Sent ${it.batchBytesSent} of ${it.batchTotalBytes} bytes") }
    )
}
```

* Results are in the same order as the entries. One failing entry doesn't stop the others, and
  errors are returned in `BatchUploadResult.Failure` instead of thrown.
* Services without a batch API don't implement these interfaces. Upload files concurrently with
  `createFile()` there. The usual [rate limits](RateLimiting.md) are automatically enforced.
* `onProgress` reports per file (`entryBytesSent`, `entryTotalBytes`) and for the whole batch
  (`batchBytesSent`, `batchTotalBytes`, `filesUploaded`).
* **Dropbox** uploads the content of every file in an upload session, then commits up to 1000
  files in one request.
* **OneDrive** sends up to 20 files per request
  ([Graph limit](https://learn.microsoft.com/en-us/graph/json-batching)), and at most about 3.5 MB
  per request, as Graph limits write requests to
  [4 MB](https://learn.microsoft.com/en-us/graph/use-the-api). A file that doesn't fit in a batch
  on its own is uploaded in a separate request. Rate-limited files are retried in a new batch.

## Downloading a file

```kotlin
try {
    val content: String = service.downloadFile(fileId)
} catch (e: CloudBridgeException) {
    // Handle...
}
```

### Downloading binary or large files

For images, archives and other binary content, pass a `kotlinx.io.Sink`. The content is streamed
into it, so large files aren't held in memory. The sink is flushed, but not closed.

```kotlin
try {
    SystemFileSystem.sink(Path("photo.jpg")).buffered().use { sink ->
        service.downloadFile(fileId, sink)
    }
} catch (e: CloudBridgeException) {
    // Handle...
}
```

To get the content in memory instead, use a `Buffer`:

```kotlin
val buffer = Buffer()
service.downloadFile(fileId, buffer)
val bytes = buffer.readByteArray()
```

## Moving or renaming a file or folder

To rename an item, move it within the same folder. If an item already exists at the new path, a
`CloudBridgeException.ConflictException` is thrown.

```kotlin
try {
    // Rename/move a file
    service.moveFile(fileId, "/Projects/New name.txt".asFilePath())

    // Or a folder
    service.moveFolder(folderId, "/Projects2".asFolderPath())
} catch (e: CloudBridgeException) {
    // Handle...
}
```

On WebDAV, the id of an item is its path, so the returned item has a new id.

### Batch moves

Dropbox and OneDrive can move multiple files and folders at once with `BatchMoveCloudService`. Check
for support with a cast:

```kotlin
val batchService = service as? BatchMoveCloudService
if (batchService != null) {
    val results = batchService.moveItems(
        listOf(
            BatchMoveEntry.File(fileId, "/Archive/a.txt".asFilePath()),
            BatchMoveEntry.Folder(folderId, "/Archive/Photos".asFolderPath())
        )
    )
    for (result in results) {
        when (result) {
            is BatchMoveResult.Success -> println("Moved to ${result.item.path}")
            is BatchMoveResult.Failure -> println("Failed ${result.entry}: ${result.error}")
        }
    }
}
```

* Results are in the same order as the entries. One failing entry doesn't stop the others, and
  errors are returned in `BatchMoveResult.Failure` instead of thrown.
* **Dropbox** moves up to 1000 items per request, so the namespace is locked once per batch
  instead of once per item. Dropbox rejects the whole batch if the paths of entries are the same
  or nested.
* **OneDrive** sends up to 20 moves per request
  ([Graph limit](https://learn.microsoft.com/en-us/graph/json-batching)), and rate-limited moves
  are retried in a new batch. Each target folder is looked up once.

## Deleting a file or folder

```kotlin
try {
    service.delete(itemId)
} catch (e: CloudBridgeException) {
    // Handle...
}
```

[^1]: Chunk size is around 10 MB, which is "optimal for stable high speed connections"
(<https://learn.microsoft.com/en-us/graph/api/driveitem-createuploadsession?view=graph-rest-1.0#best-practices)>.
See the [support matrix](../services/Overview.md) for details.