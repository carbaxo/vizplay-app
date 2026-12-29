package com.carbaxo.torrentbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Conversiones HLS como las de Real-Debrid, buenas y rotas, contra un servidor local. */
class HlsProbeTest {

    private val list = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n" + (0 until 60).joinToString("") { "#EXTINF:10.0,\ns$it.ts\n" }
    private val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=5000000\nin/list.m3u8\n"

    /** [body] da el contenido de cada dirección; null = 404. */
    private fun probe(startSec: Double, cors: (String) -> Boolean = { true }, body: (String) -> String?): HlsProbe.Result {
        val s = ServerSocket(0)
        thread(isDaemon = true) {
            while (!s.isClosed) runCatching {
                s.accept().use { c ->
                    val r = c.getInputStream().bufferedReader()
                    val path = r.readLine().split(' ')[1]
                    while (r.readLine().orEmpty().isNotEmpty()) Unit
                    val b = body(path)?.toByteArray()
                    c.getOutputStream().write(
                        ("HTTP/1.1 ${if (b == null) 404 else 200} X\r\nContent-Length: ${b?.size ?: 0}\r\n" +
                            (if (cors(path)) "Access-Control-Allow-Origin: *\r\n" else "") + "Connection: close\r\n\r\n").toByteArray() + (b ?: ByteArray(0))
                    )
                }
            }
        }
        return s.use { HlsProbe.check("http://127.0.0.1:${s.localPort}/m.m3u8", startSec) }
    }

    private val chunk = "x".repeat(5000)
    private fun full(path: String, media: String = "$list#EXT-X-ENDLIST\n") = when {
        path == "/m.m3u8" -> master
        path == "/in/list.m3u8" -> media
        path.startsWith("/in/s") -> chunk
        else -> null
    }

    @Test fun `buena, empieza por donde ibas`() {
        val r = probe(455.0) { full(it) }
        assertEquals(HlsProbe.State.OK, r.state); assertTrue(r.seekable); assertFalse(r.fmp4)
    }

    @Test fun `si el trozo de la mitad no llega, solo desde el principio`() {
        HlsProbe.retryMs = 10
        val r = probe(455.0) { if (it == "/in/s45.ts") null else full(it) }
        assertEquals(HlsProbe.State.OK, r.state); assertFalse(r.seekable)
    }

    @Test fun `una lista sin final no deja empezar por la mitad, pero se espera`() {
        val r = probe(455.0) { full(it, list) }
        assertFalse(r.seekable); assertTrue(r.grows)
    }

    @Test fun `si el trozo tarda un poco en estar, se insiste`() {
        HlsProbe.retryMs = 10
        var asked = 0
        assertTrue(probe(455.0) { if (it == "/in/s45.ts" && asked++ < 2) null else full(it) }.seekable)
    }

    @Test fun `el nombre dice si la tele podra con el`() {
        assertTrue(CastPlan.nameScore("Peli.2014.1080p.WEB-DL.AAC2.0.H.264.mkv") > 0)
        assertTrue(CastPlan.nameScore("Peli 1080p x265 AAC") < 0)
        assertTrue(CastPlan.nameScore("Peli.BluRay.1080p.DTS-HD.x264") < 0)
        assertTrue(CastPlan.nameScore("Peli.1080p.DDP5.1.H264") < 0)
        assertEquals(0, CastPlan.nameScore("Isaac y los addictos 1080p"))
    }

    @Test fun `si no llega ningun trozo, no vale`() =
        assertEquals(HlsProbe.State.BAD, probe(0.0) { if (it.endsWith(".ts")) null else full(it) }.state)

    @Test fun `el permiso se mira tambien en los trozos`() =
        assertEquals(HlsProbe.State.NO_CORS, probe(0.0, cors = { !it.endsWith(".ts") }) { full(it) }.state)

    @Test fun `trozos en mp4`() =
        assertTrue(probe(0.0) { full(it, list.replace("#EXTINF:10.0,\ns0", "#EXT-X-MAP:URI=\"i.mp4\"\n#EXTINF:10.0,\ns0") + "#EXT-X-ENDLIST\n") }.fmp4)

    @Test fun `cada version lleva sus repuestos`() {
        val o = CastPlan.Option("https://rd/x.m3u8", CastPlan.HLS, CastPlan.Kind.HLS)
        val l = CastPlan.withBackups(o, resume = true, phone = true)
        assertEquals(listOf(false, true, false), l.map { it.viaPhone })
        assertEquals(listOf(true, true, false), l.map { it.seekable })
    }
}
