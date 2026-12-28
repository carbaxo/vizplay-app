package com.carbaxo.torrentbox

import android.content.Context
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Qué vídeo aguanta cada conexión. Sin Android, para poder probarlo.
 *
 * Lo que necesita un vídeo es su tamaño entre lo que dura; no la resolución. Hay
 * 1080p de 2 GB que van con cualquier wifi y otros de 30 GB que piden fibra.
 *
 * Las mismas reglas están en `lib/speed.js` y en `escritorio/nucleo/velocidad.py`.
 */
object SpeedRules {
    /** Un vídeo no gasta siempre lo mismo y el wifi tampoco: hace falta aire. */
    const val MARGIN = 1.4

    /** Lo que suele pedir cada calidad, en Mbps, para cuando no se sabe el tamaño. */
    private fun typical(quality: String) = when (quality) {
        "4K" -> 25.0
        "1080p" -> 8.0
        "720p" -> 4.0
        "480p", "SD" -> 2.0
        else -> 5.0
    }

    fun mbps(bytes: Long, minutes: Int) = bytes * 8 / (minutes * 60.0) / 1e6

    /** Megabits por segundo que pide un enlace. [minutes] = lo que dura; 0 = no se sabe. */
    fun need(r: Search.Result, minutes: Int): Double {
        if (r.sizeBytes <= 0 || minutes <= 0 || r.pack) return typical(r.quality)
        val m = mbps(r.sizeBytes, minutes)
        // Fuera de lo normal es que el tamaño es el del pack entero, o está mal
        return if (m < 0.3 || m > (if (r.quality == "4K") 110.0 else 45.0)) typical(r.quality) else m
    }

    fun fits(need: Double, speed: Double) = need * MARGIN <= speed

    /** La calidad que irá bien, para decirlo. */
    fun best(speed: Double) = when {
        fits(typical("4K"), speed) -> "4K"
        fits(typical("1080p"), speed) -> "1080p"
        fits(typical("720p"), speed) -> "720p"
        else -> "480p"
    }

    /**
     * De la lista ya ordenada, dentro de CADA idioma pone delante lo que la conexión
     * aguanta y detrás lo que no, de menos a más pesado. No mezcla idiomas: antes un
     * vídeo justo en castellano que uno perfecto en un idioma que no se ha pedido.
     */
    fun order(sorted: List<Search.Result>, minutes: Int, speed: Double, bad: (Search.Result) -> Boolean): List<Search.Result> {
        val queues = sorted.groupBy { it.lang }.mapValues { (_, l) ->
            val (cam, good) = l.partition(bad)
            val (ok, heavy) = good.partition { fits(need(it, minutes), speed) }
            ArrayDeque(ok + heavy.sortedBy { need(it, minutes) } + cam)
        }
        return sorted.map { queues.getValue(it.lang).removeFirst() }
    }

    fun text(mbps: Double) = if (mbps < 10) "%.1f Mbps".format(java.util.Locale("es"), mbps) else "${Math.round(mbps)} Mbps"
}

/**
 * La velocidad de internet de este aparato.
 *
 * Se mide bajando durante un par de segundos. Lo que más vale es medir con el propio
 * vídeo, desde el servidor de Real-Debrid que lo va a servir; para enseñarla antes de
 * darle a nada se usa el servidor de pruebas de Cloudflare. Vale media hora y solo
 * para la red en la que se midió: al cambiar de wifi a datos se mide otra vez.
 */
object Speed {
    /** @param real medida con un vídeo de Real-Debrid, no con el servidor de pruebas. */
    data class Sample(val mbps: Double, val at: Long, val net: String, val real: Boolean)

    private const val TEST_URL = "https://speed.cloudflare.com/__down?bytes=40000000"
    private const val FRESH = 30 * 60_000L
    private const val RUN_MS = 2_200L
    private const val WARM_MS = 400L

    var sample by mutableStateOf<Sample?>(null)
        private set
    var measuring by mutableStateOf(false)
        private set

    private var ctx: Context? = null
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).callTimeout(9, TimeUnit.SECONDS).build()

    fun init(c: Context) { ctx = c.applicationContext }

    private fun cm() = ctx?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private fun net() = runCatching { cm()?.activeNetwork?.networkHandle?.toString() }.getOrNull().orEmpty()
    private fun metered() = runCatching { cm()?.isActiveNetworkMetered }.getOrNull() ?: false

    /** La última medida de ESTA red, si no es más vieja que [maxAge]. */
    fun current(maxAge: Long = FRESH): Sample? =
        sample?.takeIf { it.net == net() && SystemClock.elapsedRealtime() - it.at < maxAge }

    /** Al abrir una ficha: que esté medida para cuando se pulse el botón. Con datos
     *  móviles no, que gasta; ahí se mide al reproducir. */
    fun ensure() { if (current() == null && !measuring && !metered()) test() }

    /** Mide ahora con el servidor de pruebas. */
    fun test(onDone: (Sample?) -> Unit = {}) = run(TEST_URL, false) { s, _ -> onDone(s) }

    /** Mide con el vídeo de verdad. [onDone] (medida, tamaño del archivo), en el hilo principal. */
    fun check(url: String, onDone: (Sample?, Long) -> Unit) = run(url, true, onDone)

    private fun run(url: String, real: Boolean, onDone: (Sample?, Long) -> Unit) {
        measuring = true
        val net = net()
        io.execute {
            var total = 0L
            val mbps = runCatching { download(url, real) { total = it } }.getOrNull()
            main.post {
                measuring = false
                val s = mbps?.let { Sample(it, SystemClock.elapsedRealtime(), net, real) }
                if (s != null) sample = s
                onDone(s, total)
            }
        }
    }

    private fun download(url: String, range: Boolean, onTotal: (Long) -> Unit): Double? {
        val req = Request.Builder().url(url).header("User-Agent", "VizPlay").header("Accept-Encoding", "identity")
        if (range) req.header("Range", "bytes=0-")
        // Con datos móviles se corta antes: 2 segundos de 5G son muchos megas
        val cap = if (metered()) 10_000_000L else 40_000_000L
        val call = client.newCall(req.build())
        call.execute().use { resp ->
            val body = resp.body
            if (!resp.isSuccessful || body == null) return null
            if (range) onTotal(
                resp.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: body.contentLength().coerceAtLeast(0L)
            )
            val input = body.byteStream()
            val buf = ByteArray(64 * 1024)
            val t0 = System.nanoTime()
            var all = 0L
            // El arranque de la conexión es lento y no cuenta
            var warmAt = 0L
            var warmBytes = 0L
            var now = t0
            while (all < cap && (now - t0) / 1_000_000 < RUN_MS) {
                val n = input.read(buf)
                if (n < 0) break
                all += n
                now = System.nanoTime()
                if (warmAt == 0L && (now - t0) / 1_000_000 >= WARM_MS) { warmAt = now; warmBytes = all }
            }
            call.cancel()    // si no, al cerrar intenta leer lo que queda
            val fromWarm = warmAt > 0L && now - warmAt > 300_000_000L
            val ns = if (fromWarm) now - warmAt else now - t0
            val bytes = if (fromWarm) all - warmBytes else all
            return if (bytes < 20_000 || ns <= 0) null else bytes * 8.0 / (ns / 1e9) / 1e6
        }
    }
}
