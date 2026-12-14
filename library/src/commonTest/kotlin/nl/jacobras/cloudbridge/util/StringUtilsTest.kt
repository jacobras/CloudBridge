package nl.jacobras.cloudbridge.util

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import kotlinx.io.Buffer
import kotlinx.io.writeString
import kotlin.io.encoding.Base64
import kotlin.test.Test

class StringUtilsTest {

    @Test
    fun `utf8Size matches the encoded size`() {
        val strings = listOf("", "abc", "é", "€", "😀", "a€😀é\n")
        for (string in strings) {
            assertThat(string.utf8Size()).isEqualTo(string.encodeToByteArray().size.toLong())
        }
    }

    @Test
    fun `utf8Size with lone surrogates matches the size written by writeString`() {
        for (string in LONE_SURROGATE_STRINGS) {
            val written = Buffer().apply { writeString(string) }.size
            assertThat(string.utf8Size()).isEqualTo(written)
        }
    }

    @Test
    fun `encodeUtf8 replaces lone surrogates by a question mark`() {
        assertThat(LONE_SURROGATE_STRINGS.map { it.encodeUtf8().decodeToString() })
            .containsExactly("abc", "😀", "a?b", "?", "x?", "€??😀")
        for (string in LONE_SURROGATE_STRINGS) {
            assertThat(string.encodeUtf8().size.toLong()).isEqualTo(string.utf8Size())
        }
    }

    @Test
    fun `base64Length matches the encoded length`() {
        for (size in 0..10) {
            assertThat(base64Length(size.toLong())).isEqualTo(Base64.encode(ByteArray(size)).length.toLong())
        }
    }
}

private val LONE_SURROGATE_STRINGS = listOf("abc", "😀", "a\uD800b", "\uDC00", "x\uD83D", "€\uDC00\uD800😀")