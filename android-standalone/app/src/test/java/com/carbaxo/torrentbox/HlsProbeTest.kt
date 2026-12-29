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
        val r = probe(455.0) { if (it == "/in/s45.ts") null else full(it) }
        assertEquals(HlsProbe.State.OK, r.state); assertFalse(r.seekable)
    }

    @Test fun `una lista sin final no deja empezar por la mitad, pero se espera`() {
        val r = probe(455.0) { full(it, list) }
        assertFalse(r.seekable); assertTrue(r.grows)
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

    private val raw = CastPlan.Option("o", "video/mp4", CastPlan.Kind.ORIGINAL)
    private val hls = CastPlan.Option("h", CastPlan.HLS, CastPlan.Kind.HLS)
    private val mp4 = CastPlan.Option("m", "video/mp4", CastPlan.Kind.MP4)

    /** Un trozo TS con su índice: [type] es el tipo de vídeo que anuncia. */
    private fun ts(type: Int): ByteArray {
        fun packet(pid: Int, section: List<Int>) = ByteArray(188) { 0xff.toByte() }.also { b ->
            (listOf(0x47, 0x40 or (pid shr 8), pid and 0xff, 0x10, 0) + section).forEachIndexed { i, v -> b[i] = v.toByte() }
        }
        val pat = listOf(0, 0xb0, 13, 0, 1, 0xc1, 0, 0, 0, 1, 0xf0, 0x00, 0, 0, 0, 0)
        val pmt = listOf(2, 0xb0, 23, 0, 1, 0xc1, 0, 0, 0xe1, 0x00, 0xf0, 0, 0x0f, 0xe1, 0x01, 0xf0, 0, type, 0xe1, 0x00, 0xf0, 0, 0, 0, 0, 0)
        return packet(0x1fff, emptyList()) + packet(0, pat) + packet(0x1000, pmt)
    }

    @Test fun `se ve que video lleva un trozo`() {
        assertEquals("hevc", HlsProbe.tsVideo(ts(0x24)))
        assertEquals("h264", HlsProbe.tsVideo(ts(0x1b)))
        assertEquals("", HlsProbe.tsVideo("x".repeat(5000).toByteArray()))
        assertEquals("", HlsProbe.tsVideo(ts(0x24).copyOf(300)))
    }

    @Test fun `lo que falla con un hevc no se vuelve a probar con otro`() {
        val m = mapOf<String, Any?>("mal|t|hevc/eac3/x-matroska|HLS" to 100L, "mal|t|h264/ac3/x-matroska|HLS" to 100L, "bien|t|h264/aac/mp4|HLS" to true, "v|t|movie|1" to "MP4")
        assertEquals(setOf("HLS"), CastPlan.badFor(m, "t", "hevc/ac3/mp4", 50))
        assertEquals(setOf("HLS"), CastPlan.badFor(m, "t", "h264/ac3/x-matroska", 50))
        assertEquals(emptySet<String>(), CastPlan.badFor(m, "t", "h264/dts/x-matroska", 50))
        assertEquals(emptySet<String>(), CastPlan.badFor(m, "otra", "hevc/ac3/mp4", 50))
        assertEquals(emptySet<String>(), CastPlan.badFor(m, "t", "hevc/ac3/mp4", 200))
    }

    @Test fun `por el movil solo si no queda otra`() {
        assertEquals(listOf("HLS", "HLS+ts", "MP4", "HLS+movil", "ORIGINAL"), CastPlan.queue(listOf(hls, mp4, raw), false).map { it.key })
        assertEquals(listOf("ORIGINAL", "HLS", "HLS+ts", "MP4", "ORIGINAL+movil", "HLS+movil"), CastPlan.queue(listOf(raw, hls, mp4), false).map { it.key })
        assertEquals("HLS+movil", CastPlan.queue(listOf(hls, mp4, raw), true)[1].key)
    }

    @Test fun `se empieza por la que ya funciono y acaba por las que no`() {
        val q = CastPlan.queue(listOf(hls, mp4, raw), false)
        assertEquals("MP4", CastPlan.learned(q, "MP4", emptySet())[0].key)
        assertEquals(listOf("MP4", "HLS+movil", "ORIGINAL", "HLS", "HLS+ts"), CastPlan.learned(q, null, setOf("HLS", "HLS+ts")).map { it.key })
        assertEquals(q, CastPlan.learned(q, null, emptySet()))
    }
}
