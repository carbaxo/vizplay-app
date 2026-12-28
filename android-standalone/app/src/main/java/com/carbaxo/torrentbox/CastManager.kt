package com.carbaxo.torrentbox

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.SessionAvailabilityListener
import androidx.media3.common.util.UnstableApi
import com.google.android.gms.cast.MediaError
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Enviar a la tele, compartido por toda la app (como HBO o Netflix): la tele se elige
 * una vez con el botón de arriba y, a partir de ahí, lo que se abra se ve en ella. En
 * la tele no hay que instalar nada: usa el receptor de Google Cast que ya trae.
 *
 * QUÉ se manda lo decide [CastPlan]. Aquí se manda y, sobre todo, se VIGILA:
 *
 *  - Se habla con la tele con [RemoteMediaClient] y no con `CastPlayer.setMediaItem`.
 *    CastPlayer no avisa cuando la tele rechaza un vídeo, y la app solo se enteraba
 *    esperando veinte segundos a que no pasara nada. Así se sabe al instante y se
 *    prueba la siguiente versión.
 *  - Si se corta a mitad, se vuelve a poner sola por donde iba.
 *  - Por dónde va se apunta aquí, no en la pantalla del mando: antes, con la app en
 *    otra pestaña o el móvil bloqueado, no se guardaba nada.
 *  - Al acabar un capítulo pone el siguiente.
 */
@UnstableApi
object CastManager {

    private var castContext: CastContext? = null

    /** Para el mando (posición, pausa, saltar). null si no hay Google Play Services. */
    var player: CastPlayer? = null
        private set

    // ---- Estado observable por la interfaz (Compose) ----
    var available by mutableStateOf(false); private set
    var connected by mutableStateOf(false); private set
    /** Se está conectando con la tele. */
    var connecting by mutableStateOf(false); private set
    var deviceName by mutableStateOf<String?>(null); private set
    var status by mutableStateOf(""); private set
    var warning by mutableStateOf(""); private set
    /** El último intento ha fallado: se ofrece reintentar. */
    var failed by mutableStateOf(false); private set
    var title by mutableStateOf(""); private set
    var poster by mutableStateOf<String?>(null); private set
    /** Lo que se está emitiendo (para «continuar viendo»). */
    var playCtx by mutableStateOf(PlayCtx()); private set

    /** Al pasar un vídeo del reproductor a la tele: que se abra el mando al volver. */
    var openRemote by mutableStateOf(false)

    /** Aviso de conexión para pantallas que no son Compose (el reproductor). */
    var onSessionChanged: ((Boolean) -> Unit)? = null

    private var options: List<CastPlan.Option> = emptyList()
    private var idx = 0
    private var current: CastPlan.Option? = null
    private var duration = 0.0
    private var startMs = 0L
    private var lastPosMs = 0L
    private var started = false
    /** La tele ha aceptado este envío: a partir de aquí, un error es de este vídeo. */
    private var accepted = false
    /** Reenganches seguidos tras un corte; se perdona todo al aguantar un minuto. */
    private var recoveries = 0
    private var playingSince = 0L
    /** Cada envío lleva un número: una respuesta de uno anterior no cuenta. */
    private var gen = 0
    private var cancelNext: () -> Unit = {}
    private var source: (() -> Unit)? = null

    private val mainH = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).build()

    private val client: RemoteMediaClient?
        get() = runCatching { castContext?.sessionManager?.currentCastSession?.remoteMediaClient }.getOrNull()

    // ------------------------------------------------------------------
    // Conexión
    // ------------------------------------------------------------------

    /** Se puede llamar varias veces: reintenta si Play Services no estaba listo. */
    fun init(context: Context) {
        if (castContext != null) return
        CastProxy.init(context)
        runCatching {
            val cc = CastContext.getSharedInstance(context.applicationContext)
            castContext = cc
            player = CastPlayer(cc).also { cp ->
                cp.setSessionAvailabilityListener(object : SessionAvailabilityListener {
                    override fun onCastSessionAvailable() = attach()
                    override fun onCastSessionUnavailable() = detach()
                })
            }
            cc.sessionManager.addSessionManagerListener(sessions, CastSession::class.java)
            available = true
            if (player?.isCastSessionAvailable == true) attach()
        }
    }

    private fun attach() {
        connecting = false
        connected = true
        deviceName = runCatching {
            castContext?.sessionManager?.currentCastSession?.castDevice?.friendlyName
        }.getOrNull()
        client?.let { c ->
            c.unregisterCallback(callback); c.registerCallback(callback)
            c.removeProgressListener(progress); c.addProgressListener(progress, 1000)
        }
        // Si había algo esperando a que se conectara la tele, va ahora
        if (options.isNotEmpty() && !started) load(idx)
        onSessionChanged?.invoke(true)
    }

    private fun detach() {
        savePosition(); WatchStore.flush()
        cancelWatchdog(); cancelNext()
        gen++
        connected = false; connecting = false; deviceName = null
        status = ""; warning = ""; title = ""; failed = false
        options = emptyList(); current = null; started = false
        CastProxy.stop()
        onSessionChanged?.invoke(false)
    }

    private val sessions = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(s: CastSession) { connecting = true; status = "Conectando con la tele…" }
        override fun onSessionStarted(s: CastSession, id: String) { connecting = false; if (options.isEmpty()) status = "" }
        override fun onSessionStartFailed(s: CastSession, error: Int) {
            connecting = false
            status = "No se ha podido conectar con la tele. Comprueba que está encendida y en la misma wifi que el móvil."
        }
        override fun onSessionEnding(s: CastSession) {}
        override fun onSessionEnded(s: CastSession, error: Int) { connecting = false }
        override fun onSessionResuming(s: CastSession, id: String) { connecting = true }
        override fun onSessionResumed(s: CastSession, wasSuspended: Boolean) { connecting = false; if (started) status = "" }
        override fun onSessionResumeFailed(s: CastSession, error: Int) { connecting = false }
        // Microcorte de wifi: la tele sigue con el vídeo, no hay que hacer nada
        override fun onSessionSuspended(s: CastSession, reason: Int) { status = "Reconectando con la tele…" }
    }

    // ------------------------------------------------------------------
    // Enviar
    // ------------------------------------------------------------------

    /** Emite un vídeo ya resuelto, o uno descargado en el móvil. */
    fun castUrl(url: String, ctx: PlayCtx) {
        begin(ctx)
        source = { castUrl(url, ctx.copy(resumeMs = maxOf(ctx.resumeMs, lastPosMs))) }
        if (!url.startsWith("http", ignoreCase = true)) {
            // Descargado: la tele lo lee del móvil, que tiene que seguir encendido
            val local = CastProxy.publish(url)
                ?: return fail("El móvil tiene que estar en la misma wifi que la tele.")
            warning = "Este vídeo sale del móvil: no lo apagues ni salgas de la wifi."
            options = listOf(CastPlan.Option(local, "video/mp4", CastPlan.Kind.ORIGINAL))
            return load(0)
        }
        plan(url, gen)
    }

    /** Vuelve a intentarlo desde el principio. */
    fun retry() { source?.invoke() }

    private fun begin(ctx: PlayCtx) {
        savePosition()
        cancelWatchdog(); cancelNext()
        gen++
        playCtx = ctx
        title = ctx.name.ifBlank { "VizPlay" }
        poster = ctx.poster
        startMs = ctx.resumeMs
        lastPosMs = ctx.resumeMs
        duration = 0.0
        warning = ""; failed = false
        options = emptyList(); idx = 0; current = null
        started = false; recoveries = 0
        status = "Enviando a la tele…"
    }

    /** Para de emitir (la tele vuelve a su pantalla de inicio). */
    fun stop() {
        savePosition(); WatchStore.flush()
        cancelWatchdog(); cancelNext()
        gen++
        runCatching { client?.stop() }
        options = emptyList(); current = null; started = false; failed = false
        status = ""; warning = ""; title = ""; poster = null
        CastProxy.stop()
    }

    fun disconnect() {
        stop()
        runCatching { castContext?.sessionManager?.endCurrentSession(true) }
    }

    private fun fail(msg: String) { status = msg; failed = true }

    private fun plan(url: String, g: Int) {
        status = "Preparando la versión para la tele…"
        RealDebrid.castPlan(url) { p ->
            // Las listas HLS se comprueban antes de mandarlas (esto ya va en un hilo
            // aparte): una rota dejaría la tele en negro, y una sin permiso CORS la
            // rechaza siempre, así que esa va a través del móvil.
            val ok = p.options.mapNotNull { o ->
                if (o.kind != CastPlan.Kind.HLS) return@mapNotNull o
                when (checkHls(o.url)) {
                    Hls.OK -> o
                    Hls.NO_CORS -> CastProxy.publish(o.url)?.let { o.copy(url = it) }
                    Hls.BAD -> null
                }
            }
            mainH.post {
                if (g != gen) return@post
                options = ok
                duration = p.duration
                warning = p.warning
                load(0)
            }
        }
    }

    private enum class Hls { OK, NO_CORS, BAD }

    private fun checkHls(url: String): Hls = runCatching {
        val req = Request.Builder().url(url).header("Origin", "https://www.gstatic.com").build()
        http.newCall(req).execute().use { r ->
            val head = r.body?.source()?.readUtf8Line().orEmpty()
            when {
                !r.isSuccessful || !head.contains("#EXTM3U") -> Hls.BAD
                r.header("Access-Control-Allow-Origin").isNullOrBlank() -> Hls.NO_CORS
                else -> Hls.OK
            }
        }
    }.getOrDefault(Hls.BAD)

    private fun load(i: Int) {
        val o = options.getOrNull(i) ?: return fail("No hay ninguna versión que la tele pueda reproducir. Prueba otro enlace.")
        idx = i; current = o; started = false; accepted = false; failed = false
        val c = client
        if (c == null) { status = "Elige una tele con el botón de arriba."; return }
        val g = ++gen
        status = if (i == 0) "Enviando a la tele…" else "Probando otra versión (${o.label})…"

        val meta = MediaMetadata(
            if (playCtx.type == "series") MediaMetadata.MEDIA_TYPE_TV_SHOW else MediaMetadata.MEDIA_TYPE_MOVIE
        ).apply {
            putString(MediaMetadata.KEY_TITLE, title)
            if (playCtx.season > 0) putString(
                MediaMetadata.KEY_SUBTITLE, "Temporada ${playCtx.season} · Capítulo ${playCtx.episode}"
            )
            poster?.let { addImage(WebImage(Uri.parse(it))) }
        }
        val info = MediaInfo.Builder(o.url)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(o.mime)
            .setMetadata(meta)
            .apply { if (duration > 0) setStreamDuration((duration * 1000).toLong()) }
            .build()
        // Una conversión al vuelo no se puede empezar por la mitad: pedírselo la deja
        // cargando para siempre.
        val from = if (o.seekable) startMs else 0L
        val req = MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).setCurrentTime(from).build()
        c.load(req).setResultCallback { r ->
            // 2103 = lo ha sustituido otro envío: no es un fallo
            if (g != gen) return@setResultCallback
            if (r.status.isSuccess) accepted = true
            else if (r.status.statusCode != 2103 && !started) advance()
        }
        armWatchdog(g, if (o.converted) 30_000L else 20_000L)
    }

    // ------------------------------------------------------------------
    // Vigilar
    // ------------------------------------------------------------------

    private val progress = RemoteMediaClient.ProgressListener { pos, _ ->
        if (started && pos > 0) {
            lastPosMs = pos
            if (System.currentTimeMillis() - savedAt > 10_000) savePosition()
            if (recoveries > 0 && System.currentTimeMillis() - playingSince > 60_000) recoveries = 0
        }
    }

    private val callback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val s = client?.mediaStatus ?: return
            val o = current ?: return
            // De un vídeo anterior: no cuenta
            val id = s.mediaInfo?.contentId
            if (id != null && id != o.url) return
            when (s.playerState) {
                MediaStatus.PLAYER_STATE_PLAYING, MediaStatus.PLAYER_STATE_PAUSED -> if (!started) {
                    started = true; failed = false
                    playingSince = System.currentTimeMillis()
                    cancelWatchdog()
                    status = ""
                }
                MediaStatus.PLAYER_STATE_IDLE -> when (s.idleReason) {
                    MediaStatus.IDLE_REASON_ERROR -> if (started || accepted) broken()
                    MediaStatus.IDLE_REASON_FINISHED -> if (started) finished()
                }
            }
        }

        override fun onMediaError(e: MediaError) { if (!started && accepted) broken() }
    }

    /** La tele ha rechazado el vídeo, o se ha cortado a mitad. */
    private fun broken() {
        if (!started) return advance()
        // Iba bien y se ha cortado: se pone otra vez por donde iba, con la misma
        // versión; si insiste en cortarse, con la siguiente.
        startMs = lastPosMs
        started = false
        val g = ++gen
        if (recoveries++ < 2) {
            status = "Se ha cortado; volviendo a ponerlo…"
            mainH.postDelayed({ if (g == gen) load(idx) }, 1500)
        } else advance()
    }

    private fun advance() {
        cancelWatchdog()
        if (idx + 1 < options.size) load(idx + 1)
        else {
            gen++
            fail("La tele no puede con este enlace. Prueba con otro de la lista.")
        }
    }

    /** La tele no siempre avisa: si no arranca en un rato, se prueba otra versión. */
    private var watchdog: Runnable? = null

    private fun armWatchdog(g: Int, ms: Long) {
        cancelWatchdog()
        watchdog = Runnable { if (g == gen && !started) advance() }.also { mainH.postDelayed(it, ms) }
    }

    private fun cancelWatchdog() {
        watchdog?.let { mainH.removeCallbacks(it) }
        watchdog = null
    }

    // ------------------------------------------------------------------
    // Lo visto y el siguiente capítulo
    // ------------------------------------------------------------------

    private var savedAt = 0L

    private fun savePosition() {
        val c = playCtx
        if (!started || c.tmdbId <= 0 || lastPosMs < 5000) return
        savedAt = System.currentTimeMillis()
        val dur = if (duration > 0) duration else (client?.streamDuration ?: 0L).coerceAtLeast(0L) / 1000.0
        WatchStore.record(
            c.tmdbId, c.type, c.season.takeIf { it > 0 }, c.episode.takeIf { it > 0 },
            c.name, c.poster, lastPosMs / 1000.0, dur
        )
    }

    private fun finished() {
        val c = playCtx
        started = false
        gen++
        if (c.tmdbId > 0) WatchStore.markWatched(
            c.tmdbId, c.type, c.season.takeIf { it > 0 }, c.episode.takeIf { it > 0 }, c.name, c.poster
        )
        if (c.type == "series" && c.episode > 0) next() else { status = "Se ha terminado."; title = "" }
    }

    /** Pone el capítulo siguiente en la tele. */
    fun next() {
        savePosition()
        cancelNext()
        val g = ++gen
        status = "Buscando el siguiente capítulo…"
        cancelNext = Sources.next(playCtx, onStatus = { if (g == gen) status = it }) { url, ctx, err ->
            if (g != gen) return@next
            if (url != null && ctx != null) castUrl(url, ctx) else status = err ?: "No hay más capítulos por ahora."
        }
    }

    /** Lo que se emite lleva el audio convertido (sonará seguro). */
    val playingConverted: Boolean get() = current?.converted == true
}
