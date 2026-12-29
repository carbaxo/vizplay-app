package com.carbaxo.torrentbox

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * Catálogo externo de TV, consultado únicamente bajo petición de un perfil adulto.
 * Inspirado en el flujo nombre/enlace de acestream-search v2.7.25, pero sin su
 * código, proveedores ni descubrimiento ADB. El usuario elige un catálogo HTTPS
 * de emisiones que tiene permiso para ver. No se ejecutan scripts ni se siguen
 * enlaces de una página hacia otros índices. Consultar el catálogo no abre vídeos.
 */
object LiveCatalog {
    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val MAX_CHANNELS = 5000
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun sourceUrl(value: String): HttpUrl? =
        value.trim().toHttpUrlOrNull()?.takeIf {
            it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null
        }

    /** Llamar desde IO; nunca descarga los enlaces de emisión. */
    fun fetch(source: String): List<Iptv.Channel> {
        val url = sourceUrl(source) ?: throw IllegalArgumentException("Introduce una URL HTTPS válida, sin usuario ni contraseña.")
        val req = Request.Builder().url(url)
            .header("Accept", "application/json, audio/x-mpegurl, application/vnd.apple.mpegurl, text/html, text/plain")
            .build()
        return http.newCall(req).execute().use { r ->
            if (r.code in 300..399) throw IllegalStateException("El catálogo cambió de dirección. Introduce su URL final.")
            if (!r.isSuccessful) throw IllegalStateException("El catálogo respondió HTTP ${r.code}.")
            val body = r.body ?: throw IllegalStateException("El catálogo está vacío.")
            if (body.contentLength() > MAX_BYTES) throw IllegalStateException("El catálogo supera 2 MB.")
            val bytes = ByteArrayOutputStream()
            body.byteStream().use { input ->
                val buf = ByteArray(8192)
                var n = input.read(buf)
                while (n != -1) {
                    if (bytes.size() + n > MAX_BYTES) throw IllegalStateException("El catálogo supera 2 MB.")
                    bytes.write(buf, 0, n)
                    n = input.read(buf)
                }
            }
            parse(bytes.toString("UTF-8"))
        }
    }

    /**
     * M3U, JSON [{name,url,group?}] / {channels:[...]}, o esa misma tabla JSON
     * incrustada en un script HTML. Nunca se evalúa JavaScript.
     * El esquema de nombre y enlace permite tanto Ace Stream como HLS HTTPS.
     */
    fun parse(text: String): List<Iptv.Channel> {
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "El catálogo supera 2 MB." }
        val clean = text.trim().removePrefix("\uFEFF").trimStart()
        val rows = if (clean.startsWith("#EXTM3U", true) || clean.startsWith("#EXTINF", true)) {
            Iptv.parse(clean)
        } else {
            val arrays = mutableListOf<JSONArray>()
            fun readJson(raw: String) {
                val value = runCatching { JSONTokener(raw).nextValue() }.getOrNull()
                when (value) {
                    is JSONArray -> arrays.add(value)
                    is JSONObject -> value.optJSONArray("channels")?.let { arrays.add(it) }
                }
            }
            if (clean.startsWith("[") || clean.startsWith("{")) {
                readJson(clean)
            } else {
                // Solo valores JSON literales delimitados por la etiqueta <script>.
                // No se carga el src, no se interpreta ni evalúa nada.
                val scripts = Regex("<script\\b[^>]*>([\\s\\S]*?)</script\\s*>", RegexOption.IGNORE_CASE)
                val assignments = Regex("(?:^|[;\\n])\\s*(?:(?:const|let|var)\\s+)?(?:window\\.)?[A-Za-z_$][\\w$]*\\s*=\\s*(?=[\\[{])")
                for (s in scripts.findAll(clean)) {
                    val raw = s.groupValues[1].trim()
                    if (raw.startsWith("[") || raw.startsWith("{")) readJson(raw)
                    for (m in assignments.findAll(raw).take(16)) readJson(raw.substring(m.range.last + 1))
                    if (arrays.size >= 16) break
                }
            }
            val out = ArrayList<Iptv.Channel>()
            for (arr in arrays) {
                for (i in 0 until arr.length()) {
                    if (out.size >= MAX_CHANNELS) break
                    val row = arr.optJSONObject(i) ?: continue
                    val name = row.optString("name")
                    val raw = row.optString("url").ifBlank { row.optString("link") }
                    val group = row.optString("group").ifBlank { "Catálogo externo" }
                    out.add(Iptv.Channel(name, raw, group = group))
                }
            }
            out
        }
        val seen = HashSet<String>()
        return rows.asSequence().mapNotNull { c ->
            val name = c.clean.replace(Regex("\\s+"), " ").trim().take(160)
            val raw = c.url.trim()
            // No aceptar una URL de motor HTTP de terceros; conservar solo el
            // identificador Ace Stream válido y usar el reproductor propio.
            val ace = if (raw.startsWith("acestream:", true) || raw.matches(Regex("[0-9a-fA-F]{40}"))) {
                AceStream.parse(raw)?.takeIf(AceStream::isAce)
            } else null
            val hls = sourceUrl(raw)?.takeIf { it.encodedPath.endsWith(".m3u8", true) }
            val link = ace ?: hls?.toString() ?: return@mapNotNull null
            if (name.isBlank() || !seen.add(link)) return@mapNotNull null
            Iptv.Channel(name, link, group = c.group?.take(100), adult = true)
        }.take(MAX_CHANNELS).sortedBy { it.clean.lowercase(java.util.Locale.ROOT) }.toList()
    }
}
