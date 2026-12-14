package nl.jacobras.cloudbridge.service.dropbox

import kotlinx.serialization.json.Json

/**
 * Encodes [value] as JSON for the `Dropbox-API-Arg` header. HTTP header values must be ASCII,
 * so U+007F and all non-ASCII characters are escaped as `\uXXXX`, as Dropbox requires.
 */
internal inline fun <reified T> dropboxApiArg(value: T): String {
    return Json.encodeToString(value).escapeNonAscii()
}

internal fun String.escapeNonAscii(): String = buildString(length) {
    for (c in this@escapeNonAscii) {
        if (c.code < 0x7F) {
            append(c)
        } else {
            append("\\u").append(c.code.toString(16).padStart(4, '0'))
        }
    }
}