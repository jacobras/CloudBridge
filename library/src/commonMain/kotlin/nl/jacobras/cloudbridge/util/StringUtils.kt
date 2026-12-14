package nl.jacobras.cloudbridge.util

import kotlinx.io.Buffer
import kotlinx.io.Sink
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
 * This string with every lone surrogate (half of a surrogate pair without its other half, such as
 * an emoji cut in half) replaced by the replacement character U+FFFD. Returns this string itself
 * if it has none, which is almost always.
 */
internal fun String.replaceLoneSurrogates(): String {
    var builder: StringBuilder? = null
    var i = 0
    while (i < length) {
        val c = this[i]
        if (c.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()) {
            builder?.append(c)?.append(this[i + 1])
            i += 2
            continue
        }
        if (c.isSurrogate()) {
            if (builder == null) {
                builder = StringBuilder(length).appendRange(this, 0, i)
            }
            builder.append(REPLACEMENT_CHARACTER)
        } else {
            builder?.append(c)
        }
        i++
    }
    return builder?.toString() ?: this
}

/**
 * Writes [text] as UTF-8, with lone surrogates as U+FFFD. Use this for all text content rather
 * than [encodeToByteArray] or kotlinx-io's [writeString] directly, which replace them by `?` on
 * some or all platforms, so the bytes are the same everywhere and match [utf8Size].
 */
internal fun Sink.writeUtf8Text(text: String) {
    writeString(text.replaceLoneSurrogates())
}

/**
 * This string encoded as UTF-8 by [writeUtf8Text], so its size is [utf8Size].
 */
internal fun String.encodeUtf8(): ByteArray =
    Buffer().apply { writeUtf8Text(this@encodeUtf8) }.readByteArray()

/**
 * Number of bytes of this string encoded as UTF-8 by [writeUtf8Text] or [encodeUtf8], without
 * encoding it. A lone surrogate counts as the 3 bytes of its U+FFFD replacement.
 */
@Suppress("MagicNumber")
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
            // Lone surrogate: U+FFFD, or any other character of 3 bytes.
            else -> 3
        }
        i++
    }
    return size
}

/**
 * Length of [byteCount] bytes encoded as padded Base64.
 */
@Suppress("MagicNumber")
internal fun base64Length(byteCount: Long): Long = (byteCount + 2) / 3 * 4

internal fun String.ensureSuffix(suffix: String): String {
    return if (endsWith(suffix)) {
        this
    } else {
        this + suffix
    }
}

private const val REPLACEMENT_CHARACTER = '�'