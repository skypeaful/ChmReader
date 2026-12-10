package com.rustchm.reader

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MhtmlConverterTest {
    @Test
    fun convertsHtmlAndEmbeddedScriptCssAndCidImage() {
        val source = """MIME-Version: 1.0
Content-Type: multipart/related; boundary="mix-boundary"; type="text/html"; start="<root>"

--mix-boundary
Content-Type: text/html; charset="UTF-8"
Content-Transfer-Encoding: quoted-printable
Content-Location: https://book.local/chapters/intro.mht
Content-ID: <root>

<html><head><script src="helper.js"></script><link rel="stylesheet" href="style.css"></head><body><img src="cid:cover"><p>Xin ch=C3=A0o Vi=E1=BB=87t Nam</p><script>window.inlineReady = true;</script></body></html>
--mix-boundary
Content-Type: application/javascript; charset="UTF-8"
Content-Transfer-Encoding: quoted-printable
Content-Location: https://book.local/chapters/helper.js

window.chmTest = true;
--mix-boundary
Content-Type: text/css; charset="UTF-8"
Content-Location: https://book.local/chapters/style.css

body { background-image: url('cid:cover'); }
--mix-boundary
Content-Type: image/png
Content-ID: <cover>
Content-Transfer-Encoding: base64

aGVsbG8=
--mix-boundary--
""".trimIndent().replace("\n", "\r\n").toByteArray(Charsets.ISO_8859_1)

        val html = MhtmlConverter.toHtml(
            source,
            "windows-1258",
            "https://chm.local/chapters/intro.mht"
        )

        assertTrue(html.contains("Xin chào Việt Nam"))
        assertTrue(html.contains("window.inlineReady = true"))
        assertTrue(html.contains("data:application/javascript;base64,"))
        assertTrue(html.contains("data:text/css;base64,"))
        assertTrue(html.contains("data:image/png;base64,aGVsbG8="))
        assertFalse(html.contains("src=\"helper.js\""))
        assertFalse(html.contains("href=\"style.css\""))
    }

    @Test
    fun handlesUnquotedResourceLocations() {
        val source = """MIME-Version: 1.0
Content-Type: multipart/related; boundary="b"

--b
Content-Type: text/html; charset="UTF-8"
Content-Location: https://book.local/page.mht

<html><body><img src=cover.png></body></html>
--b
Content-Type: image/png
Content-Location: https://book.local/cover.png
Content-Transfer-Encoding: base64

aGVsbG8=
--b--
""".trimIndent().replace("\n", "\r\n").toByteArray(Charsets.ISO_8859_1)

        val html = MhtmlConverter.toHtml(source, "UTF-8", "https://chm.local/page.mht")
        assertTrue(html.contains("src=data:image/png;base64,aGVsbG8="))
    }
    @Test
    fun handlesSinglePartHtmlMhtAndAddsVirtualBase() {
        val source = """Content-Type: text/html; charset="UTF-8"
Content-Transfer-Encoding: quoted-printable

<html><body>Single =E2=9C=93</body></html>"""
            .replace("\n", "\r\n")
            .toByteArray(Charsets.ISO_8859_1)

        val html = MhtmlConverter.toHtml(
            source,
            "windows-1258",
            "https://chm.local/single.mht"
        )

        assertTrue(html.contains("Single ✓"))
        assertTrue(html.contains("<base href=\"https://chm.local/single.mht\">"))
    }

}
