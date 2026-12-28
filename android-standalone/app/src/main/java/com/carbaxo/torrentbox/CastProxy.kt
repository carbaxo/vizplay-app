package com.carbaxo.torrentbox

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.PowerManager
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Un servidor mínimo dentro del móvil para lo que la tele no puede coger sola:
 *
 *  - un vídeo **descargado**, que solo existe en el móvil;
 *  - una conversión HLS que venga **sin permiso CORS**: el receptor de Google Cast
 *    la rechaza siempre, por bien que esté el vídeo. Pasándola por aquí se le añade.
 *
 * Solo se usa en esos dos casos; lo normal es que la tele descargue directamente de
 * Real-Debrid y el móvil no intervenga (se puede apagar la pantalla o irse).
 *
 * No es un proxy abierto: solo sirve direcciones que la propia app ha apuntado, cada
 * una con un código al azar.
 */
object CastProxy {

    private lateinit var app: Context
    private val routes = ConcurrentHashMap<String, String>()   // código -> dirección real
    private val codes = ConcurrentHashMap<String, String>()    // dirección real -> código
    private val pool = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null
    private var wifi: WifiManager.WifiLock? = null
    private var wake: PowerManager.WakeLock? = null

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).build()

    fun init(ctx: Context) { app = ctx.applicationContext }

    /** Dirección del móvil en la red donde está la tele, o null si no está en ninguna. */
    private fun localIp(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            // La wifi primero; una VPN o los datos móviles no llegan a la tele
            // («ap», «swlan»: la wifi que COMPARTE el móvil, con la tele o el proyector
            // conectados a él).
            .filterNot { n -> listOf("tun", "rmnet", "ccmni", "ppp", "pdp", "dummy", "v4-").any { n.name.startsWith(it) } }
            .sortedBy { n -> listOf("ap", "swlan", "softap", "wlan", "eth").indexOfFirst { n.name.startsWith(it) }.let { if (it < 0) 9 else it } }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
    }.getOrNull()

    /** Dirección que la tele puede abrir para [target], o null si no hay red local. */
    @Synchronized
    fun publish(target: String): String? {
        val ip = localIp() ?: return null
        val s = server ?: runCatching { ServerSocket(0) }.getOrNull()?.also { srv ->
            server = srv
            pool.submit { while (!srv.isClosed) runCatching { val c = srv.accept(); pool.submit { serve(c) } } }
            hold()
        } ?: return null
        return "http://$ip:${s.localPort}/${code(target)}"
    }

    private fun code(target: String): String = codes.getOrPut(target) {
        UUID.randomUUID().toString().replace("-", "").also { routes[it] = target }
    }

    @Synchronized
    fun stop() {
        runCatching { server?.close() }
        server = null
        routes.clear(); codes.clear()
        runCatching { wifi?.release() }; wifi = null
        runCatching { wake?.release() }; wake = null
    }

    /** Mientras el vídeo pase por el móvil, que no se duerma ni apague la wifi. */
    @Suppress("DEPRECATION")
    private fun hold() {
        runCatching {
            wifi = (app.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "vizplay:cast").also { it.acquire() }
            wake = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vizplay:cast").also { it.acquire(6 * 3600_000L) }
        }
    }

    private const val CORS = "Access-Control-Allow-Origin: *\r\n" +
        "Access-Control-Allow-Headers: Content-Type, Accept-Encoding, Range\r\n" +
        "Access-Control-Expose-Headers: Content-Length, Content-Range\r\n"

    private fun serve(sock: Socket) = runCatching {
        sock.use { s ->
            s.soTimeout = 30_000
            val inp = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val out = s.getOutputStream()
            val first = inp.readLine() ?: return@use
            var range: String? = null
            while (true) {
                val h = inp.readLine() ?: break
                if (h.isEmpty()) break
                if (h.startsWith("range:", true)) range = h.substringAfter(':').trim()
            }
            val (method, path) = first.split(' ').let { it[0] to (it.getOrNull(1) ?: "/") }
            if (method == "OPTIONS") {
                out.write("HTTP/1.1 204 No Content\r\n${CORS}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return@use
            }
            val target = routes[path.trim('/').substringBefore('?').substringBefore('.')]
            when {
                target == null -> out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                target.startsWith("http", true) -> remote(target, range, method == "HEAD", out)
                else -> local(Uri.parse(target), range, method == "HEAD", out)
            }
            out.flush()
        }
    }

    private fun remote(url: String, range: String?, head: Boolean, out: OutputStream) {
        val rb = Request.Builder().url(url)
        if (range != null) rb.header("Range", range)
        http.newCall(rb.build()).execute().use { r ->
            val body = r.body ?: return
            val type = r.header("Content-Type") ?: "application/octet-stream"
            if (r.isSuccessful && (type.contains("mpegurl", true) || url.substringBefore('?').endsWith(".m3u8"))) {
                // Las direcciones de dentro de la lista también tienen que pasar por aquí
                val bytes = rewrite(body.string(), r.request.url.toString()).toByteArray()
                header(out, 200, CastPlan.HLS, bytes.size.toLong(), null)
                if (!head) out.write(bytes)
                return
            }
            header(out, r.code, type, body.contentLength(), r.header("Content-Range"))
            if (!head) body.byteStream().copyTo(out, 128 * 1024)
        }
    }

    internal fun rewrite(m3u8: String, base: String): String {
        fun abs(u: String) = "/" + code(URI(base).resolve(u.trim()).toString())
        return m3u8.lines().joinToString("\n") { l ->
            when {
                l.isBlank() -> l
                l.startsWith("#") -> l.replace(Regex("URI=\"([^\"]+)\"")) { "URI=\"${abs(it.groupValues[1])}\"" }
                else -> abs(l)
            }
        }
    }

    private fun local(uri: Uri, range: String?, head: Boolean, out: OutputStream) {
        val cr = app.contentResolver
        val size = cr.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        val m = range?.let { Regex("bytes=(\\d+)-(\\d*)").find(it) }
        val from = m?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val to = m?.groupValues?.get(2)?.toLongOrNull()?.coerceAtMost(size - 1) ?: (size - 1)
        if (size in 1..from) {
            header(out, 416, "text/plain", 0, "bytes */$size"); return
        }
        header(
            out, if (m != null && size > 0) 206 else 200, "video/mp4",
            if (size > 0) to - from + 1 else -1, if (m != null && size > 0) "bytes $from-$to/$size" else null
        )
        if (head) return
        cr.openAssetFileDescriptor(uri, "r")?.use { fd ->
            fd.createInputStream().use { ins ->
                if (from > 0) runCatching { ins.channel.position(fd.startOffset + from) }
                copy(ins, out, if (size > 0) to - from + 1 else Long.MAX_VALUE)
            }
        }
    }

    private fun copy(ins: InputStream, out: OutputStream, max: Long) {
        val buf = ByteArray(128 * 1024)
        var left = max
        while (left > 0) {
            val n = ins.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) return
            out.write(buf, 0, n); left -= n
        }
    }

    private fun header(out: OutputStream, code: Int, type: String, len: Long, contentRange: String?) {
        val sb = StringBuilder("HTTP/1.1 $code ${if (code < 300) "OK" else "Error"}\r\n")
            .append("Content-Type: $type\r\nAccept-Ranges: bytes\r\n").append(CORS)
        if (len >= 0) sb.append("Content-Length: $len\r\n")
        if (contentRange != null) sb.append("Content-Range: $contentRange\r\n")
        out.write(sb.append("Connection: close\r\n\r\n").toString().toByteArray(Charsets.ISO_8859_1))
    }
}
