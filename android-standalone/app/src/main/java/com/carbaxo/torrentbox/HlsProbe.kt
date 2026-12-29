package com.carbaxo.torrentbox

import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Mira una conversión HLS **como lo haría la tele** antes de mandársela: la lista, la
 * lista de dentro y el trozo de vídeo por el que hay que empezar.
 *
 * Mirar solo la primera lista no basta. La conversión se hace al vuelo: la lista sale al
 * momento, pero el trozo de la mitad de la película puede no llegar nunca, y la tele se
 * queda con la carátula y la barra puestas, cargando sin fin y sin dar ningún error.
 */
object HlsProbe {

    enum class State { OK, NO_CORS, BAD }

    data class Result(
        val state: State,
        /** Se puede empezar por donde se ha pedido; si no, solo desde el principio. */
        val seekable: Boolean = true,
        /** Trozos en MP4 y no en TS: a la tele hay que decírselo. */
        val fmp4: Boolean = false,
        /** La lista aún está creciendo: lo que falta puede llegar en un rato. */
        val grows: Boolean = false,
        /** Vídeo que llevan de verdad los trozos TS ("h264", "hevc"…), o vacío. */
        val video: String = "",
        /** Qué ha pasado, para los detalles del envío. */
        val note: String = ""
    )

    data class Segment(val start: Double, val length: Double, val url: String)
    data class Media(val segments: List<Segment>, val ended: Boolean, val map: String?)

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build()

    private fun abs(base: String, u: String) = URI(base).resolve(u.trim()).toString()

    /** La lista de dentro, si esta es una lista de listas. */
    fun variant(text: String, base: String): String? {
        val l = text.lines()
        val i = l.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF") }
        if (i < 0) return null
        return l.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.let { abs(base, it) }
    }

    fun media(text: String, base: String): Media {
        val out = ArrayList<Segment>()
        var at = 0.0
        var len = 0.0
        var map: String? = null
        var ended = false
        for (l in text.lines()) when {
            l.startsWith("#EXTINF:") -> len = l.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
            l.startsWith("#EXT-X-MAP") -> map = Regex("URI=\"([^\"]+)\"").find(l)?.groupValues?.get(1)?.let { abs(base, it) }
            l.startsWith("#EXT-X-ENDLIST") -> ended = true
            l.isBlank() || l.startsWith("#") -> {}
            else -> { out.add(Segment(at, len, abs(base, l))); at += len }
        }
        return Media(out, ended, map)
    }

    private class Got(val ok: Boolean, val cors: Boolean, val url: String, val text: String, val note: String, val video: String = "")

    /** Al enviar no se hace esperar: si la mitad no está ya, se empieza y se salta luego. */
    private val quick = http.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()
    /** Con el vídeo ya en marcha no hay prisa. */
    private val patient = http.newBuilder().readTimeout(25, TimeUnit.SECONDS).callTimeout(28, TimeUnit.SECONDS).build()

    private fun get(url: String, text: Boolean, client: OkHttpClient = http): Got = runCatching {
        val req = Request.Builder().url(url).header("Origin", "https://www.gstatic.com").build()
        client.newCall(req).execute().use { r ->
            val cors = !r.header("Access-Control-Allow-Origin").isNullOrBlank()
            // De un trozo de vídeo basta con que empiece a llegar
            var video = ""
            val body = if (text) r.body?.string().orEmpty()
            else { if (r.isSuccessful && r.body?.source()?.request(1024) != true) return@use Got(false, cors, url, "", "vacío")
                if (r.isSuccessful) r.body?.source()?.let { s ->
                    s.request(188L * 40)
                    video = tsVideo(s.buffer.snapshot().toByteArray())
                }
                ""
            }
            Got(r.isSuccessful, cors, r.request.url.toString(), body, "HTTP ${r.code}", video)
        }
    }.getOrElse { Got(false, true, url, "", if (it is java.io.InterruptedIOException) "no contesta" else it.javaClass.simpleName) }

    /** Qué vídeo lleva un trozo TS, según su propio índice (PAT y PMT). */
    fun tsVideo(b: ByteArray): String {
        fun u(i: Int) = b[i].toInt() and 0xff
        var pmt = -1
        var p = 0
        while (p + 188 <= b.size && u(p) == 0x47) {
            val pid = (u(p + 1) and 0x1f shl 8) or u(p + 2)
            val start = u(p + 1) and 0x40 != 0
            var i = p + 4
            if (u(p + 3) and 0x20 != 0) i += 1 + u(i)
            val end = p + 188
            if (start && (pid == 0 || pid == pmt) && i < end) {
                i += 1 + u(i)
                if (i + 12 < end) {
                    val last = minOf(end, i + 3 + ((u(i + 1) and 0x0f shl 8) or u(i + 2)) - 4)
                    if (pid == 0) {
                        var j = i + 8
                        while (j + 4 <= last) {
                            if (u(j) or u(j + 1) != 0) pmt = (u(j + 2) and 0x1f shl 8) or u(j + 3)
                            j += 4
                        }
                    } else {
                        var j = i + 12 + ((u(i + 10) and 0x0f shl 8) or u(i + 11))
                        while (j + 5 <= last) {
                            when (u(j)) { 0x1b -> return "h264"; 0x24 -> return "hevc"; 0x01, 0x02 -> return "mpeg2" }
                            j += 5 + ((u(j + 3) and 0x0f shl 8) or u(j + 4))
                        }
                    }
                }
            }
            p += 188
        }
        return ""
    }

    /** Tarda lo que tarde la red: nunca en el hilo de la pantalla. */
    fun check(url: String, startSec: Double): Result {
        var list = get(url, true)
        if (!list.ok || !list.text.trimStart().startsWith("#EXTM3U")) return Result(State.BAD, note = "lista: ${list.note}")
        var cors = list.cors
        // Lo que la lista dice que lleva: si la tele la rechaza, suele ser por esto
        val codecs = Regex("CODECS=\"([^\"]+)\"").find(list.text)?.groupValues?.get(1)?.let { " [$it]" }.orEmpty()
        variant(list.text, list.url)?.let { v ->
            list = get(v, true)
            if (!list.ok) return Result(State.BAD, note = "lista interior: ${list.note}")
            cors = cors && list.cors
        }
        val m = media(list.text, list.url)
        val first = m.segments.firstOrNull() ?: return Result(State.BAD, note = "lista sin vídeo")

        fun done(seg: Got, seekable: Boolean, note: String) =
            Result(if (cors && seg.cors) State.OK else State.NO_CORS, seekable, m.map != null, !m.ended, note = note + codecs + (if (seg.video.isNotBlank()) ", ${seg.video}" else ""), video = seg.video)

        var why = ""
        if (startSec > 0) {
            val at = m.segments.firstOrNull { startSec < it.start + it.length }
            val ready = "hay ${(m.segments.last().let { it.start + it.length } / 60).toInt()} min"
            // Sin final, la tele la toma por un directo y no deja empezar por la mitad
            if (!m.ended) why = "lista sin final, $ready"
            else if (at == null) why = "la lista es más corta, $ready"
            else {
                val g = get(at.url, false, quick)
                if (g.ok) return done(g, true, "bien desde donde ibas")
                why = "ese trozo: ${g.note}"
            }
        }
        val s = get(first.url, false)
        if (!s.ok) return Result(State.BAD, note = "vídeo: ${s.note}")
        return done(s, startSec <= 0, if (startSec > 0) "solo desde el principio ($why)" else "bien")
    }

    /** Ya se puede saltar a [sec]: la lista llega hasta ahí y, si está completa, el trozo sale. */
    fun reaches(url: String, sec: Double): Boolean {
        var l = get(url, true)
        variant(l.text, l.url)?.let { l = get(it, true) }
        if (!l.ok) return false
        val m = media(l.text, l.url)
        if (!m.ended) return m.segments.lastOrNull()?.let { it.start + it.length > sec + 30 } == true
        val at = m.segments.firstOrNull { sec < it.start + it.length } ?: return false
        return get(at.url, false, patient).ok
    }
}
