package nl.jacobras.cloudbridge.util

import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.io.writeString

internal fun String.ensurePrefix(prefix: String): String {
    return if (startsWith(prefix)) {
        this
    } else {
        prefix + this
    }
}

/**
 * This string encoded as UTF-8 by kotlinx-io, which replaces a lone surrogate by `?` on every
 * platform (unlike [encodeToByteArray]), so its size can be computed with [utf8Size].
 */
internal fun String.encodeUtf8(): ByteArray = Buffer().apply { writeString(this@encodeUtf8) }.readByteArray()

/**
 * Number of bytes of this string encoded as UTF-8 by [encodeUtf8] or kotlinx-io's `writeString`,
 * without encoding it. A lone surrogate counts as the 1 byte of its `?` replacement.
 */
internal fun String.utf8Size(): Long {
    var size = 0L
    var i = 0
    while (i < length) {
        val c = this[i]
        size += when {
            c.code < 0x80 -> 1
            c.code < 0x800 -> 2
            c.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate() -> {
                i++
                4
            }
            c.isSurrogate() -> 1
            else -> 3
        }
        i++
    }
    return size
}

/**
 * Length of [byteCount] bytes encoded as padded Base64.
 */
internal fun base64Length(byteCount: Long): Long = (byteCount + 2) / 3 * 4

internal fun String.ensureSuffix(suffix: String): String {
    return if (endsWith(suffix)) {
        this
    } else {
        this + suffix
    }
}