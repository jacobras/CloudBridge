package nl.jacobras.cloudbridge.util

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isSameInstanceAs
import kotlinx.io.Buffer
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
    fun `replaceLoneSurrogates replaces only lone surrogates by U+FFFD`() {
        assertThat(LONE_SURROGATE_STRINGS.map { it.replaceLoneSurrogates() })
            .containsExactly(*REPLACED_STRINGS.toTypedArray())
    }

    @Test
    fun `replaceLoneSurrogates returns the same instance without lone surrogates`() {
        val string = "a€😀é"
        assertThat(string.replaceLoneSurrogates()).isSameInstanceAs(string)
    }

    @Test
    fun `encodeUtf8 writes lone surrogates as U+FFFD`() {
        assertThat(LONE_SURROGATE_STRINGS.map { it.encodeUtf8().toList() })
            .containsExactly(*REPLACED_STRINGS.map { it.encodeToByteArray().toList() }.toTypedArray())
    }

    @Test
    fun `utf8Size matches the size of encodeUtf8 and writeUtf8Text`() {
        for (string in LONE_SURROGATE_STRINGS) {
            assertThat(string.utf8Size()).isEqualTo(string.encodeUtf8().size.toLong())
            assertThat(string.utf8Size()).isEqualTo(Buffer().apply { writeUtf8Text(string) }.size)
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

/**
 * [LONE_SURROGATE_STRINGS] with their lone surrogates replaced by U+FFFD.
 */
private val REPLACED_STRINGS = listOf("abc", "😀", "a�b", "�", "x�", "€��😀")