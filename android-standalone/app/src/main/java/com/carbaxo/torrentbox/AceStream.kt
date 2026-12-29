package com.carbaxo.torrentbox

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateListOf
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Canales `acestream://` dentro de VizPlay.
 *
 * El motor es **Outpace** (https://github.com/outpace-stream/outpace-engine, AGPL v3): un
 * programa aparte que va en el APK como `liboutpace.so`, porque Android solo deja ejecutar
 * lo que instala como biblioteca. No es el motor oficial de Ace Stream, y los canales
 * Premium o cifrados no los abre. Entrega el canal como HLS en 127.0.0.1 y lo reproduce el
 * reproductor de siempre.
 *
 * Solo está en marcha mientras se ve un canal.
 *
 * PARA QUITARLO: borrar este fichero, `AceTest.kt` y la tarea `motorAce` de
 * `build.gradle.kts`, y lo que deje de compilar (todo dice `AceStream.`).
 */
object AceStream {

    private const val SCHEME = "acestream://"
    private val HEX = Regex("[0-9a-f]{40}")
    private val LINK = Regex("acestream://([0-9a-f]{40})(?![0-9a-f])", RegexOption.IGNORE_CASE)
    private val PARAM = Regex("[?&](content_id|infohash|id)=([0-9a-f]{40})(?![0-9a-f])", RegexOption.IGNORE_CASE)

    // ------------------------------------------------------------- direcciones

    /**
     * La dirección en su forma corta (`acestream://<código>`, o `acestream://ih:<código>` si
     * es un infohash), o null si [text] no es de Ace Stream. Entiende también las que
     * apuntan a un motor (`http://127.0.0.1:6878/ace/getstream?id=…`), que es como vienen en
     * muchas listas M3U.
     */
    fun parse(text: String?): String? {
        val t = text?.trim().orEmpty()
        if (HEX.matches(t.lowercase())) return SCHEME + t.lowercase()
        if (isAce(t.lowercase())) return t.lowercase()
        LINK.find(t)?.let { return SCHEME + it.groupValues[1].lowercase() }
        if (!t.contains("acestream:?", true) && !t.contains("/ace/", true)) return null
        val m = PARAM.find(t) ?: return null
        val code = m.groupValues[2].lowercase()
        return SCHEME + if (m.groupValues[1].equals("infohash", true)) "ih:$code" else code
    }

    /** ¿Es ya una dirección en su forma corta? */
    fun isAce(url: String) = url.startsWith(SCHEME) && HEX.matches(url.removePrefix(SCHEME).removePrefix("ih:"))

    // ---------------------------------------------------------- canales sueltos

    data class Entry(val url: String, val name: String)

    /** Los canales añadidos de uno en uno. Solo se ven en los perfiles de adultos. */
    val list = mutableStateListOf<Entry>()

    private lateinit var app: Context
    private fun file() = File(app.filesDir, "canales_acestream.tsv")

    fun init(ctx: Context) {
        app = ctx.applicationContext
        list.clear()
        runCatching {
            if (file().exists()) file().readLines().forEach { l ->
                val p = l.split("\t")
                if (p.size == 2 && isAce(p[0])) list.add(Entry(p[0], p[1]))
            }
        }
    }

    private fun save() = runCatching { file().writeText(list.joinToString("\n") { "${it.url}\t${it.name}" }) }

    /** @return null si se añadió, o el motivo si no. */
    fun add(link: String?, name: String): String? {
        val url = parse(link) ?: return "Ese enlace no es de Ace Stream. Tiene que ser como acestream:// y 40 letras y números."
        if (list.any { it.url == url }) return "Ese canal ya está en la lista."
        val label = name.replace(Regex("\\s+"), " ").trim().ifBlank { "Canal ${url.takeLast(4)}" }
        list.add(Entry(url, label))
        save()
        return null
    }

    fun remove(e: Entry) { list.remove(e); save() }

    fun channels(): List<Iptv.Channel> = list.map { Iptv.Channel(it.name, it.url, group = "Mis canales", adult = true) }

    // ----------------------------------------------------------------- el motor

    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(100, TimeUnit.SECONDS).build()

    private var process: Process? = null
    private var port = 0
    private var users = 0

    private fun binary(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, "liboutpace.so")

    /** Hay aparatos (con procesador Intel, sobre todo) para los que no se incluye el motor. */
    fun supported(ctx: Context) = binary(ctx).exists()

    private fun Process.running() = runCatching { exitValue() }.isFailure

    internal val running: Boolean get() = process?.running() == true

    /** Lo pone en marcha si no lo está. Tarda uno o dos segundos: no llamar desde la pantalla. */
    @Synchronized
    internal fun start(ctx: Context): Int {
        // `process` es el `sh` que lo envuelve, que sigue vivo aunque el motor se haya caído
        if (running && runCatching { get("/healthz").first == 200 }.getOrDefault(false)) return port
        kill()
        val data = File(ctx.noBackupFilesDir, "outpace").apply { mkdirs() }
        val cache = File(ctx.cacheDir, "outpace").apply { deleteRecursively(); mkdirs() }
        port = ServerSocket(0).use { it.localPort }
        // El motor cuelga de un `cat` que espera a VizPlay: si la app muere, se cierra la
        // entrada, el `cat` acaba y el motor se para. Sin esto seguiría gastando batería.
        val script = "\"$0\" serve </dev/null & p=\$!; cat >/dev/null; kill \$p; wait \$p"
        val pb = ProcessBuilder("/system/bin/sh", "-c", script, binary(ctx).path)
            .redirectErrorStream(true)
        pb.environment().putAll(
            mapOf(
                "HOME" to data.path, "TMPDIR" to cache.path,
                // Solo para esta app: nadie más de la red puede usarlo
                "OUTPACE_BIND" to "127.0.0.1:$port", "OUTPACE_RTMP_BIND" to "127.0.0.1:0",
                "OUTPACE_DATA_DIR" to data.path, "OUTPACE_CACHE_DIR" to cache.path,
                "OUTPACE_ACE_COMPAT" to "0",
                // Compartir es opcional, y nunca abre puertos en el aparato
                "OUTPACE_ENABLE_INBOUND" to "0", "OUTPACE_ENABLE_SEEDING" to if (Prefs.aceShare) "1" else "0",
                // Poca memoria, que las teles van justas
                "OUTPACE_CACHE_TYPE" to "disk", "OUTPACE_SEED_STORE_BYTES" to "33554432",
                "OUTPACE_PREBUFFER_BYTES" to "33554432", "OUTPACE_SESSION_BUFFER" to "64",
                // Empezar con unos 15 segundos guardados, en vez de 30
                "OUTPACE_PREBUFFER_MS" to "10000", "OUTPACE_HLS_STARTUP_SEGMENTS" to "3",
                "OUTPACE_HLS_STARTUP_TIMEOUT_MS" to "75000"
            )
        )
        pb.environment().putAll(testEnv)
        val p = pb.start()
        process = p
        val last = StringBuilder()
        log = last
        // Hay que ir leyendo lo que escribe, o se para al llenarse la tubería
        thread(isDaemon = true) {
            runCatching {
                p.inputStream.bufferedReader().forEachLine { l -> synchronized(last) { last.append(l).append('\n'); if (last.length > 8000) last.delete(0, 4000) } }
            }
        }
        val end = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < end && p.running()) {
            if (runCatching { get("/healthz").first == 200 }.getOrDefault(false)) return port
            Thread.sleep(200)
        }
        kill()
        throw IllegalStateException("El motor de Ace Stream no arranca en este aparato. " + synchronized(last) { last.toString().trim().takeLast(200) })
    }

    @Synchronized
    private fun kill() {
        process?.let { p -> runCatching { p.outputStream.close() } }
        process = null
    }

    /** Una pantalla empieza a usar el motor. Cada una llama después a [release]. */
    fun acquire() { users++; main.removeCallbacks(idle) }

    /** Se espera un poco antes de pararlo, por si solo se está cambiando de canal. */
    fun release() { users--; if (users <= 0) { users = 0; main.postDelayed(idle, 10_000) } }

    private val idle = Runnable { if (users == 0) thread { kill() } }

    private fun get(path: String): Pair<Int, String> =
        http.newCall(Request.Builder().url("http://127.0.0.1:$port$path").build()).execute().use { it.code to (it.body?.string() ?: "") }

    private fun path(url: String) = "/streams/ace/" + url.removePrefix(SCHEME)

    /** Solo para `AceTest`: recibir un canal de prueba de un emisor privado. */
    internal var testEnv: Map<String, String> = emptyMap()

    /** Lo último que ha dicho el motor. */
    private var log = StringBuilder()
    internal val lastLog: String get() = log.let { synchronized(it) { it.toString() } }

    /**
     * Arranca el canal y avisa cuando ya hay vídeo: puede tardar un minuto. [onStatus] va
     * diciendo por dónde va. Todo se avisa en el hilo de la pantalla.
     *
     * @return lo que hay que llamar para dejarlo.
     */
    fun open(ctx: Context, url: String, onStatus: (String) -> Unit, onDone: (playUrl: String?, error: String?) -> Unit): () -> Unit {
        val app = ctx.applicationContext
        val off = AtomicBoolean(false)
        fun ui(f: () -> Unit) = main.post { if (!off.get()) f() }
        if (!supported(app)) {
            ui { onDone(null, "Los canales de Ace Stream no funcionan en este aparato, por su procesador.") }
            return { off.set(true) }
        }
        onStatus("Preparando el canal…")
        thread(isDaemon = true) {
            val done = AtomicBoolean(false)
            try {
                start(app)
                thread(isDaemon = true) {
                    while (!done.get() && !off.get()) {
                        Thread.sleep(1000)
                        val j = runCatching { JSONObject(get(path(url) + "/status").second) }.getOrNull() ?: continue
                        val s = status(j.optString("phase"), j.optInt("peers")) ?: continue
                        ui { if (!done.get()) onStatus(s) }
                    }
                }
                val (code, body) = get(path(url) + ".m3u8")
                done.set(true)
                if (code == 200) ui { onDone("http://127.0.0.1:$port${path(url)}.m3u8", null) }
                else ui { onDone(null, reason(runCatching { JSONObject(body).getJSONObject("error").optString("code") }.getOrDefault(""))) }
            } catch (e: Throwable) {
                done.set(true)
                ui { onDone(null, if (e is IllegalStateException) e.message else reason("")) }
            }
        }
        return { off.set(true) }
    }

    internal fun status(phase: String, peers: Int): String? = when (phase) {
        "resolving" -> "Buscando el canal…"
        "connecting" -> "Buscando quién lo comparte…"
        "buffering", "playing" -> "Cargando" + if (peers > 0) " ($peers ${if (peers == 1) "persona lo comparte" else "personas lo comparten"})…" else "…"
        else -> null
    }

    internal fun reason(code: String): String = when (code) {
        "no_peers" -> "Ahora mismo nadie comparte este canal. Puede que no esté emitiendo; prueba otro enlace."
        "protected" -> "Este canal es Premium o está cifrado, y VizPlay no puede abrirlo."
        "network" -> "No se puede conectar con la red de Ace Stream. Revisa la conexión: algunas redes la bloquean."
        "not_found" -> "Ese canal no existe o el enlace está mal copiado."
        else -> "El canal no ha llegado a arrancar. Prueba otra vez dentro de un rato o con otro enlace."
    }
}
