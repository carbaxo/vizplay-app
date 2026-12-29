package com.carbaxo.torrentbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AceStreamTest {

    private val id = "0123456789abcdef0123456789abcdef01234567"

    @Test fun `entiende todas las formas de escribir un canal`() {
        val ok = "acestream://$id"
        assertEquals(ok, AceStream.parse(id))
        assertEquals(ok, AceStream.parse(" acestream://${id.uppercase()} "))
        assertEquals(ok, AceStream.parse("Mira esto\nacestream://$id"))
        assertEquals(ok, AceStream.parse("acestream:?content_id=$id"))
        assertEquals(ok, AceStream.parse("http://127.0.0.1:6878/ace/getstream?id=$id&.mp4"))
        assertEquals("acestream://ih:$id", AceStream.parse("http://127.0.0.1:6878/ace/manifest.m3u8?infohash=$id"))
        assertEquals("acestream://ih:$id", AceStream.parse("acestream://ih:$id"))
    }

    @Test fun `lo que no es un canal no cuela`() {
        assertNull(AceStream.parse("https://ejemplo.com/video.m3u8?id=$id"))
        assertNull(AceStream.parse("magnet:?xt=urn:btih:$id"))
        assertNull(AceStream.parse("acestream://123"))
        assertNull(AceStream.parse(null))
    }

    @Test fun `una lista puede mezclar canales normales y de Ace Stream`() {
        val l = Iptv.parse(
            "#EXTM3U\n#EXTINF:-1 group-title=\"A\",Uno\nacestream://$id\n#EXTINF:-1,Dos\nhttps://ejemplo.com/dos.m3u8\n#EXTINF:-1,Tres\nrtmp://ejemplo.com/x\n"
        )
        assertEquals(listOf("acestream://$id", "https://ejemplo.com/dos.m3u8"), l.map { it.url })
        assertEquals("A", l[0].group)
    }

    @Test fun `el buscador mira nombre y grupo, sin tildes`() {
        val l = listOf(
            Iptv.Channel("Cuéntame", "https://a", group = "Cine y series"),
            Iptv.Channel("TV Canaria", "https://b", group = "Autonómicos"),
            Iptv.Channel("TVG", "https://c", group = "Autonómicos")
        )
        assertEquals(listOf("Cuéntame"), Iptv.search(l, "cuentame").map { it.name })
        assertEquals(listOf("TV Canaria"), Iptv.search(l, "AUTONOMICOS canaria ").map { it.name })
        assertEquals(l, Iptv.search(l, " "))
        assertEquals(emptyList<Iptv.Channel>(), Iptv.search(l, "nada"))
    }
}
