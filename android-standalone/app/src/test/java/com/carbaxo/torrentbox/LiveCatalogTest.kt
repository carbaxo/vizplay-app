package com.carbaxo.torrentbox

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveCatalogTest {
    private val id = "0123456789abcdef0123456789abcdef01234567"
    private val ace = "acestream://$id"

    @Test fun `tabla JSON de nombres y enlaces compatible con el catálogo`() {
        val text = """{"channels":[
            {"name":"Música local","url":"$ace","group":"Públicos"},
            {"name":"Duplicado","url":"$ace"},
            {"name":"Canal dos","url":"https://example.test/tv/playlist.m3u8"},
            {"name":"Inválido","url":"javascript:alert(1)"},
            {"name":"Sin permiso HTTPS","url":"http://example.test/playlist.m3u8"},
            {"name":"Web","url":"https://example.test/"}
        ]}"""
        val rows = LiveCatalog.parse(text)
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.adult })
        assertEquals("Canal dos", rows[0].name)
        assertEquals(listOf(ace), Iptv.search(rows, "musica publicos").map { it.url })
    }

    @Test fun `extrae solo JSON literal de HTML sin evaluar el script`() {
        val html = """<html>
            <script src="https://example.test/otro.js"></script>
            <script>
                var links = [{"name":"Canal de prueba","url":"$ace"}];
                executeSomething();
            </script>
        </html>"""
        assertEquals(listOf(ace), LiveCatalog.parse(html).map { it.url })
        assertTrue(LiveCatalog.parse("<script>fetch('https://example.test/')</script>").isEmpty())
    }

    @Test fun `permite M3U con canales compatibles, deduplicados y adultos`() {
        val input = "#EXTM3U\n#EXTINF:-1 group-title=\"Grupo\",Canal\n$ace\n" +
            "#EXTINF:-1,Otro\nhttps://example.test/live.m3u8\n" +
            "#EXTINF:-1,Repetido\n$ace\n"
        val rows = LiveCatalog.parse(input)
        assertEquals(listOf(ace, "https://example.test/live.m3u8"), rows.map { it.url })
        assertEquals("Grupo", rows[0].group)
        assertTrue(rows.all { it.adult })
    }

    @Test fun `fuentes HTTPS válidas, sin credenciales ni fragmentos`() {
        assertNotNull(LiveCatalog.sourceUrl("https://example.test/canales.json"))
        for (u in listOf("http://example.test/", "file:///tmp/x", "acestream://$id",
            "https://user:pass@example.test/", "https://example.test/#a", "")) {
            assertNull(u, LiveCatalog.sourceUrl(u))
        }
    }

    @Test fun `limita el tamaño y tolera respuestas sin catálogo`() {
        assertTrue(LiveCatalog.parse("{\"error\":\"sin lista\"}").isEmpty())
        assertTrue(LiveCatalog.parse("404 Not Found").isEmpty())
        try {
            LiveCatalog.parse(" ".repeat(2 * 1024 * 1024 + 1))
            fail("Debería rechazar los catálogos demasiado grandes")
        } catch (_: IllegalArgumentException) { }
    }
}
