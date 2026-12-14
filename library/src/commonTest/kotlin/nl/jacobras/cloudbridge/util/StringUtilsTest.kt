package nl.jacobras.cloudbridge.util

import assertk.assertThat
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
    fun `utf8Size with lone surrogates of 1 byte matches the size written by writeString`() {
        val strings = listOf("abc", "😀", "a\uD800b", "\uDC00", "x\uD83D", "€\uDC00\uD800😀")
        for (string in strings) {
            val written = Buffer().apply { writeString(string) }.size
            assertThat(string.utf8Size(loneSurrogateSize = 1)).isEqualTo(written)
        }
    }

    @Test
    fun `base64Length matches the encoded length`() {
        for (size in 0..10) {
            assertThat(base64Length(size.toLong())).isEqualTo(Base64.encode(ByteArray(size)).length.toLong())
        }
    }
}