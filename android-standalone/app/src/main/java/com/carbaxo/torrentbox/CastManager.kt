package com.carbaxo.torrentbox

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.android.gms.cast.HlsSegmentFormat
import com.google.android.gms.cast.HlsVideoSegmentFormat
import com.google.android.gms.cast.MediaError
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage

/**
 * Enviar a la tele, compartido por toda la app (como HBO o Netflix): la tele se elige
 * una vez con el botón de arriba y, a partir de ahí, lo que se abra se ve en ella. En
 * la tele no hay que instalar nada: usa el receptor de Google Cast que ya trae.
 *
 * QUÉ se manda lo decide [CastPlan]. Aquí se manda y, sobre todo, se VIGILA:
 *
 *  - Se habla con la tele SOLO con [RemoteMediaClient], nunca con el `CastPlayer` de
 *    media3. CastPlayer no avisa cuando la tele rechaza un vídeo y, peor, da por hecho
 *    que todo lo que suena lo ha enviado él: en cuanto la tele contaba lo que tenía
 *    puesto, CastPlayer no encontraba sus datos y CERRABA la app en el móvil.
 *  - Si se corta a mitad, se vuelve a poner sola por donde iba.
 *  - Por dónde va se apunta aquí, no en la pantalla del mando: antes, con la app en
 *    otra pestaña o el móvil bloqueado, no se guardaba nada.
 *  - Al acabar un capítulo pone el siguiente.
 */
object CastManager {

    private var castContext: CastContext? = null

    // ---- Para el mando ----
    val positionMs: Long get() = runCatching { client?.approximateStreamPosition }.getOrNull() ?: 0L
    val durationMs: Long get() = runCatching { client?.streamDuration }.getOrNull()?.coerceAtLeast(0L) ?: 0L
    val playing: Boolean get() = runCatching { client?.isPlaying }.getOrNull() == true

    fun toggle() { runCatching { client?.togglePlayback() } }

    fun seek(ms: Long) {
        val to = ms.coerceIn(0L, durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
        runCatching { client?.seek(MediaSeekOptions.Builder().setPosition(to).build()) }
    }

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
    private var planWarning = ""
    /** Lo que se le ha dado a la tele, que puede ser la dirección del móvil. */
    private var sentUrl = ""
    private var lastPosMs = 0L
    private var started = false
    /** Se le ha dicho ya que arranque, si se ha quedado en pausa al cargar. */
    private var nudged = false
    /** Desde cuándo está cargando sin moverse; 0 si no lo está. */
    private var waitingSince = 0L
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
    // ---- Detalles del último envío, para saber qué falla sin tener la tele delante ----
    var details by mutableStateOf(""); private set
    private var sentAt = 0L

    /** Sin direcciones: los enlaces de Real-Debrid son personales. */
    private fun note(s: String) {
        mainH.post { details += "${(System.currentTimeMillis() - sentAt) / 1000} s · $s\n" }
    }

    private var app: Context? = null

    private fun vpn(): Boolean = runCatching {
        val cm = app!!.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }.getOrDefault(false)

    private val client: RemoteMediaClient?
        get() = runCatching { castContext?.sessionManager?.currentCastSession?.remoteMediaClient }.getOrNull()

    // ------------------------------------------------------------------
    // Conexión
    // ------------------------------------------------------------------

    /** Se puede llamar varias veces: reintenta si Play Services no estaba listo. */
    fun init(context: Context) {
        if (castContext != null) return
        CastProxy.init(context)
        app = context.applicationContext
        runCatching {
            val cc = CastContext.getSharedInstance(context.applicationContext)
            castContext = cc
            cc.sessionManager.addSessionManagerListener(sessions, CastSession::class.java)
            available = true
            if (cc.sessionManager.currentCastSession?.isConnected == true) attach()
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
        status = ""; warning = ""; title = ""; failed = false; endJump()
        options = emptyList(); current = null; started = false
        CastProxy.stop()
        onSessionChanged?.invoke(false)
    }

    private val sessions = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(s: CastSession) { connecting = true; status = "Conectando con la tele…" }
        override fun onSessionStarted(s: CastSession, id: String) { if (options.isEmpty()) status = ""; attach() }
        override fun onSessionStartFailed(s: CastSession, error: Int) {
            connecting = false
            status = "No se ha podido conectar con la tele. Comprueba que está encendida y en la misma wifi que el móvil."
        }
        override fun onSessionEnding(s: CastSession) {}
        override fun onSessionEnded(s: CastSession, error: Int) = detach()
        override fun onSessionResuming(s: CastSession, id: String) { connecting = true }
        override fun onSessionResumed(s: CastSession, wasSuspended: Boolean) { if (started || options.isEmpty()) status = ""; attach() }
        override fun onSessionResumeFailed(s: CastSession, error: Int) = detach()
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
            CastProxy.publish(url)
                ?: return fail("El móvil tiene que estar en la misma wifi que la tele.")
            warning = "Este vídeo sale del móvil: deja VizPlay abierta y no salgas de la wifi."
            note("vídeo descargado en el móvil")
            options = listOf(CastPlan.Option(url, "video/mp4", CastPlan.Kind.ORIGINAL, viaPhone = true))
            return load(0)
        }
        plan(url, gen)
    }

    // ------------------------------------------------------------------
    // Puesta desde el principio cuando se iba por la mitad
    // ------------------------------------------------------------------

    enum class Jump { NONE, WAITING, READY, NO }

    /** Si se puede saltar ya a [resumeMs]. */
    var jump by mutableStateOf(Jump.NONE); private set
    /** Por dónde se iba, si la tele ha tenido que empezar desde el principio. */
    var resumeMs by mutableStateOf(0L); private set
    private var jumpedAt = 0L
    /** Ya se ha probado a saltar y la tele se ha atascado. */
    private var noJump = false

    fun jumpToResume() {
        if (resumeMs <= 0) return
        note("salto a donde ibas")
        jumpedAt = System.currentTimeMillis()
        seek(resumeMs)
    }

    /** Ya no hace falta: se ha llegado, o se ha elegido otro punto a mano. */
    private fun endJump() { resumeMs = 0L; jump = Jump.NONE; jumpedAt = 0L }

    /**
     * Mira cada poco si la conversión ya llega a donde se iba. Si está enseguida, salta
     * sola; más tarde no, que ya se estará viendo: sale un botón.
     */
    private fun follow(g: Int, o: CastPlan.Option) {
        val sec = resumeMs / 1000.0
        kotlin.concurrent.thread(isDaemon = true) {
            Thread.sleep(4000)
            var tries = 0
            while (g == gen && jump == Jump.WAITING && tries++ < 180) {
                if (HlsProbe.reaches(o.url, sec)) {
                    mainH.post {
                        if (g != gen || jump != Jump.WAITING) return@post
                        jump = Jump.READY
                        if (System.currentTimeMillis() - playingSince < 45_000) jumpToResume()
                    }
                    return@thread
                }
                Thread.sleep(20_000)
            }
        }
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
        warning = ""; planWarning = ""; failed = false
        options = emptyList(); idx = 0; current = null
        started = false; recoveries = 0; noJump = false; endJump()
        status = "Enviando a la tele…"
        sentAt = System.currentTimeMillis()
        details = "VizPlay ${BuildConfig.VERSION_NAME} · ${deviceName ?: "tele"}" + (if (vpn()) " · VPN puesta" else "") +
            (if (startMs > 0) " · desde el minuto ${startMs / 60_000}" else "") + "\n"
    }

    /** Para de emitir (la tele vuelve a su pantalla de inicio). */
    fun stop() {
        savePosition(); WatchStore.flush()
        cancelWatchdog(); cancelNext()
        gen++
        runCatching { client?.stop() }
        options = emptyList(); current = null; started = false; failed = false
        status = ""; warning = ""; title = ""; poster = null; endJump()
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
            if (g != gen) return@castPlan
            note(p.about)
            val from = startMs
            // Las listas HLS se comprueban antes de mandarlas (esto ya va en un hilo
            // aparte): una rota dejaría la tele cargando, y una sin permiso CORS la
            // rechaza siempre, así que esa va solo a través del móvil.
            var hls = false
            val ok = p.options.flatMapIndexed { i, o ->
                if (o.kind != CastPlan.Kind.HLS) return@flatMapIndexed if (i == 0 && o.kind == CastPlan.Kind.ORIGINAL && p.options.any { it.converted })
                    CastPlan.withBackups(o, from > 0, true) else listOf(o)
                // Con una buena basta: cada comprobación hace trabajar a Real-Debrid
                if (hls) return@flatMapIndexed listOf(o)
                val r = HlsProbe.check(o.url, from / 1000.0)
                note("${o.label}: ${r.note}" + (if (r.state == HlsProbe.State.NO_CORS) ", sin permiso para la tele" else "") + if (r.fmp4) ", MP4" else "")
                if (r.state == HlsProbe.State.BAD) return@flatMapIndexed emptyList()
                val good = o.copy(fmp4 = r.fmp4, fromStart = !r.seekable, grows = r.grows)
                val l = if (r.state == HlsProbe.State.OK) CastPlan.withBackups(good, from > 0, true)
                else CastPlan.withBackups(good.copy(viaPhone = true), from > 0, false)
                hls = true
                l
            }
            mainH.post {
                if (g != gen) return@post
                options = ok
                duration = p.duration
                planWarning = p.warning
                load(0)
            }
        }
    }

    private fun load(i: Int) {
        val o = options.getOrNull(i) ?: return fail("No hay ninguna versión que la tele pueda reproducir. Prueba otro enlace.")
        idx = i; current = o; started = false; accepted = false; failed = false; nudged = false
        waitingSince = System.currentTimeMillis()
        val c = client
        if (c == null) { status = "Elige una tele con el botón de arriba."; return }
        val url = if (o.viaPhone) CastProxy.publish(o.url) else o.url
        if (url == null) { note("${o.label}: el móvil no está en la wifi"); return advance() }
        sentUrl = url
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
        val info = MediaInfo.Builder(url)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(o.mime)
            .setMetadata(meta)
            .apply {
                if (duration > 0) setStreamDuration((duration * 1000).toLong())
                if (o.fmp4) {
                    setHlsSegmentFormat(HlsSegmentFormat.FMP4)
                    setHlsVideoSegmentFormat(HlsVideoSegmentFormat.FMP4)
                }
            }
            .build()
        // Una conversión al vuelo no se puede empezar por la mitad: pedírselo la deja
        // cargando para siempre.
        val from = if (o.seekable) startMs else 0L
        warning = when {
            o.viaPhone -> "El vídeo pasa por el móvil: deja VizPlay abierta y no salgas de la wifi."
            else -> planWarning
        }
        if (startMs > 60_000 && from == 0L) {
            resumeMs = startMs
            jump = when {
                noJump || o.kind != CastPlan.Kind.HLS -> Jump.NO
                o.grows -> Jump.WAITING
                else -> Jump.READY
            }
        } else endJump()
        jumpedAt = 0L
        note("envío: ${o.label}")
        val req = MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).setCurrentTime(from).build()
        c.load(req).setResultCallback { r ->
            // 2103 = lo ha sustituido otro envío: no es un fallo
            if (g != gen) return@setResultCallback
            if (r.status.isSuccess) accepted = true
            else if (r.status.statusCode != 2103 && !started) {
                note("la tele lo rechaza (${r.status.statusCode}${r.mediaError?.detailedErrorCode?.let { ", $it" } ?: ""})")
                advance()
            }
        }
        armWatchdog(g)
    }

    // ------------------------------------------------------------------
    // Vigilar
    // ------------------------------------------------------------------

    private val progress = RemoteMediaClient.ProgressListener { pos, _ ->
        // Puesta desde el principio, no se pierde por dónde ibas hasta volver a pasarlo
        if (started && resumeMs > 0 && pos >= resumeMs - 5000) endJump()
        if (started && pos > 0 && (current?.seekable == true || pos > startMs)) {
            lastPosMs = pos
            if (System.currentTimeMillis() - savedAt > 10_000) savePosition()
            if (recoveries > 0 && System.currentTimeMillis() - playingSince > 60_000) recoveries = 0
        }
    }

    private val callback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val s = client?.mediaStatus ?: return
            if (current == null) return
            // De un vídeo anterior: no cuenta
            val id = s.mediaInfo?.contentId
            if (id != null && id != sentUrl) return
            when (s.playerState) {
                MediaStatus.PLAYER_STATE_PLAYING -> {
                    waitingSince = 0L
                    if (!started) {
                        started = true; failed = false
                        playingSince = System.currentTimeMillis()
                        note("en marcha")
                        if (jump == Jump.WAITING) current?.let { follow(gen, it) }
                    }
                    status = ""
                }
                // En pausa nada más cargar no es que esté puesto: se le dice que arranque
                MediaStatus.PLAYER_STATE_PAUSED -> if (started) { waitingSince = 0L; status = "" }
                else if (accepted && !nudged) { nudged = true; runCatching { client?.play() } }
                MediaStatus.PLAYER_STATE_BUFFERING, MediaStatus.PLAYER_STATE_LOADING ->
                    if (waitingSince == 0L) waitingSince = System.currentTimeMillis()
                MediaStatus.PLAYER_STATE_IDLE -> when (s.idleReason) {
                    MediaStatus.IDLE_REASON_ERROR -> if (started || accepted) broken()
                    MediaStatus.IDLE_REASON_FINISHED -> if (started) finished()
                }
            }
        }

        override fun onMediaError(e: MediaError) {
            note("error de la tele: ${e.detailedErrorCode ?: e.type} ${e.reason.orEmpty()}")
            if (!started && accepted) broken()
        }
    }

    /** La tele ha rechazado el vídeo, o se ha cortado a mitad. */
    private fun broken() {
        // Se ha atascado al saltar: otra vez desde el principio, sin volver a saltar
        if (started && jumpedAt > 0 && System.currentTimeMillis() - jumpedAt < 60_000) {
            note("no ha podido saltar")
            noJump = true
            return load(idx)
        }
        // Un parpadeo y parado no es haber arrancado
        if (!started || System.currentTimeMillis() - playingSince < 15_000) return advance()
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
            started = false
            note("ninguna versión ha arrancado")
            // Que no se quede la tele con la carátula, cargando sin fin
            runCatching { client?.stop() }
            fail(
                "La tele no puede con este enlace. Prueba con «Cambiar enlace»" +
                    if (vpn()) " o quita la VPN del móvil y dale a Reintentar." else "."
            )
        }
    }

    /**
     * La tele no siempre avisa: se queda cargando y ya está, al empezar o a mitad. Se mira
     * cada segundo y, si lleva un rato parada, se hace lo mismo que si hubiera fallado.
     */
    private var watchdog: Runnable? = null

    private fun armWatchdog(g: Int) {
        cancelWatchdog()
        val o = current ?: return
        val limit = if (o.converted) 20_000L else 15_000L
        watchdog = object : Runnable {
            override fun run() {
                if (g != gen) return
                val stuck = waitingSince > 0 && System.currentTimeMillis() - waitingSince > (if (started) 30_000L else limit)
                if (stuck) { note("la tele se ha quedado cargando"); broken() } else mainH.postDelayed(this, 1000)
            }
        }.also { mainH.postDelayed(it, 1000) }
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
