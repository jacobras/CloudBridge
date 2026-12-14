package nl.jacobras.cloudbridge.service.dropbox

import assertk.assertThat
import assertk.assertions.isEqualTo
import kotlin.test.Test

/** A single backslash, so expected escapes read as `${BS}u00e7`. */
internal const val BS = "\\"

class DropboxApiArgTest {

    @Test
    fun `ASCII is unchanged`() {
        assertThat("""{"path":"/a b/~c.txt"}""".escapeNonAscii())
            .isEqualTo("""{"path":"/a b/~c.txt"}""")
    }

    @Test
    fun `non-ASCII is escaped`() {
        assertThat("/Grammar - Français/x".escapeNonAscii())
            .isEqualTo("/Grammar - Fran${BS}u00e7ais/x")
    }

    @Test
    fun `DEL and surrogate pairs are escaped`() {
        assertThat((127.toChar() + "😀").escapeNonAscii())
            .isEqualTo("${BS}u007f${BS}ud83d${BS}ude00")
    }

    @Test
    fun `encodes arg as escaped JSON`() {
        assertThat(dropboxApiArg(DropboxDownloadArg(path = "/Ünïcode")))
            .isEqualTo("""{"path":"/${BS}u00dcn${BS}u00efcode"}""")
    }
}