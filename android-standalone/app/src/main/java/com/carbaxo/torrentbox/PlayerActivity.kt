package com.carbaxo.torrentbox

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import com.google.android.gms.cast.framework.CastButtonFactory

/**
 * El reproductor.
 *
 * Con el dedo: doble toque a los lados salta 10 s, deslizar a la derecha cambia el
 * volumen y a la izquierda el brillo. Con el mando: izquierda y derecha saltan 10 s,
 * el botón central pausa y arriba o abajo sacan los controles.
 */
@UnstableApi
class PlayerActivity : AppCompatActivity() {

    internal var player: ExoPlayer? = null
        private set
    /** El audio se descomprime siempre con FFmpeg, porque el del aparato ha fallado. */
    private var ffmpegFirst = false
    private lateinit var playerView: PlayerView
    private lateinit var toast: TextView
    private lateinit var topBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var nextCard: TextView

    private val mainH = Handler(Looper.getMainLooper())

    /** Lo que se está viendo; cambia al pasar de capítulo. */
    private var c = PlayCtx()
    private var url = ""

    // Siguiente capítulo: se prepara un poco antes de acabar, para que entre al momento
    private var nextUrl: String? = null
    private var nextCtx: PlayCtx? = null
    private var nextAsked = false
    private var nextDismissed = false
    private var countdown = -1
    private var cancelNext: () -> Unit = {}

    private var retries = 0

    /** Un canal de Ace Stream: [url] es su `acestream://`, y el vídeo lo da el motor. */
    private val ace get() = AceStream.isAce(url)
    private var usesAce = false
    private var cancelAce: () -> Unit = {}

    /** Abierta la lista para cambiar de enlace. */
    private var changing by mutableStateOf(false)
    private var resumeAfter = false

    private val pickSubtitle = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            applyExternalSubtitle(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableImmersive()

        // Siempre una URL directa: streaming de Real-Debrid o un fichero descargado
        url = intent.getStringExtra("url").orEmpty()
        if (url.isBlank()) { finish(); return }
        if (ace) { usesAce = true; AceStream.acquire() }
        c = PlayCtx(
            tmdbId = intent.getIntExtra("tmdbId", -1),
            type = intent.getStringExtra("type") ?: "movie",
            season = intent.getIntExtra("season", -1),
            episode = intent.getIntExtra("episode", -1),
            name = intent.getStringExtra("name") ?: "",
            poster = intent.getStringExtra("poster"),
            resumeMs = intent.getLongExtra("resumeMs", 0L),
            engine = intent.getStringExtra("engine") ?: "",
            quality = intent.getStringExtra("quality") ?: "",
            lang = intent.getStringExtra("lang"),
            query = intent.getStringExtra("query") ?: ""
        )

        buildUi()
        setupGestures()
        startPlayer()

        CastManager.init(this)
        // Si se elige una tele viendo algo aquí, sigue en ella por donde iba y el
        // móvil pasa a ser el mando.
        CastManager.onSessionChanged = { on -> if (on) toTv() }
        if (CastManager.connected) toTv()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    nextCard.visibility == View.VISIBLE -> dismissNext()
                    Tv.isTv && playerView.isControllerFullyVisible -> playerView.hideController()
                    else -> finish()
                }
            }
        })
    }

    // ------------------------------------------------------------------
    //  Pantalla
    // ------------------------------------------------------------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Botón oscuro que se vuelve blanco con el foco del mando, como el resto. */
    private fun button(text: String, primary: Boolean = false, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        textSize = if (primary) 16f else 14f
        typeface = Typeface.DEFAULT_BOLD
        isFocusable = true
        isClickable = true
        setPadding(dp(16), dp(10), dp(16), dp(10))
        fun shape(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(4).toFloat() }
        val normal = if (primary) 0xFFE50914.toInt() else 0x99000000.toInt()
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(0xFFFFFFFF.toInt()))
            addState(intArrayOf(android.R.attr.state_pressed), shape(0xFFFFFFFF.toInt()))
            addState(intArrayOf(), shape(normal))
        }
        setTextColor(
            ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                intArrayOf(0xFF000000.toInt(), 0xFF000000.toInt(), 0xFFFFFFFF.toInt())
            )
        )
        setOnClickListener { onClick() }
    }

    private fun buildUi() {
        val root = FrameLayout(this)
        root.setBackgroundColor(0xFF000000.toInt())
        playerView = PlayerView(this).apply {
            setShowSubtitleButton(true)
            setShowNextButton(false); setShowPreviousButton(false)
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            controllerShowTimeoutMs = 3500
            findViewById<DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)?.apply {
                setPlayedColor(0xFFE50914.toInt()); setScrubberColor(0xFFE50914.toInt())
                setKeyTimeIncrement(10_000)
            }
        }
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(16), dp(28))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xB3000000.toInt(), 0x00000000)
            )
        }
        titleView = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt()); textSize = 17f; typeface = Typeface.DEFAULT_BOLD
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        topBar.addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
        fun add(v: View) = topBar.addView(v, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        if (c.type == "series" && c.episode > 0) add(button("Siguiente capítulo") { goNext() })
        if (c.tmdbId > 0 && RealDebrid.configured) add(button("Cambiar enlace") { openLinks() })
        if (!Tv.isTv && !ace) add(button("Subtítulo de archivo") { runCatching { pickSubtitle.launch(arrayOf("*/*")) } })
        if (!ace && ExternalPlayer.vlcInstalled(this)) add(button("VLC") { openInVlc() })
        if (!Tv.isTv && !ace) runCatching {
            val themed = androidx.appcompat.view.ContextThemeWrapper(this, R.style.Theme_TorrentBox_CastButton)
            val castBtn = androidx.mediarouter.app.MediaRouteButton(themed)
            CastButtonFactory.setUpMediaRouteButton(applicationContext, castBtn)
            add(castBtn)
        }
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
            topBar.animate().cancel()
            if (v == View.VISIBLE) { topBar.visibility = View.VISIBLE; topBar.animate().alpha(1f).setDuration(180).start() }
            else topBar.animate().alpha(0f).setDuration(180).withEndAction { topBar.visibility = View.GONE }.start()
        })

        toast = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt()); textSize = 18f; typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply { setColor(0xB3000000.toInt()); cornerRadius = dp(6).toFloat() }
            setPadding(dp(18), dp(10), dp(18), dp(10))
            visibility = View.GONE
        }
        root.addView(toast, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(90) })

        nextCard = button("Siguiente capítulo", primary = true) { goNext() }.apply { visibility = View.GONE }
        root.addView(nextCard, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = dp(96); marginEnd = dp(28)
        })
        // La lista de enlaces es una ventana aparte: esto solo la aloja
        root.addView(ComposeView(this).apply {
            setContent {
                if (changing) VizTheme {
                    ChangeLink(c, ((player?.duration ?: 0L) / 60_000).toInt().coerceAtLeast(0), onClose = { closeLinks() }) { u, x -> changeTo(u, x) }
                }
            }
        }, FrameLayout.LayoutParams(1, 1))
        setContentView(root)
        showTitle()
    }

    private fun showTitle() {
        titleView.text = c.name + if (c.episode > 0) "  ·  T${c.season} E${c.episode}" else ""
    }

    /** Pantalla completa: oculta la barra de estado y la de navegación. */
    private fun enableImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val ctl = WindowInsetsControllerCompat(window, window.decorView)
        ctl.hide(WindowInsetsCompat.Type.systemBars())
        ctl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableImmersive()
    }

    private var toastHide: Runnable? = null
    private fun showToast(msg: String, durationMs: Long = 1000) {
        toast.text = msg
        toast.visibility = View.VISIBLE
        toastHide?.let { mainH.removeCallbacks(it) }
        toastHide = Runnable { toast.visibility = View.GONE }.also { mainH.postDelayed(it, durationMs) }
    }

    // ------------------------------------------------------------------
    //  Reproducción
    // ------------------------------------------------------------------

    private fun startPlayer(fromMs: Long = c.resumeMs) {
        // Lo que el aparato (o la tele por HDMI) sabe hacer, lo hace él; el resto, FFmpeg
        val renderers = DefaultRenderersFactory(this)
            .setExtensionRendererMode(
                if (ffmpegFirst) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
            )
            .setEnableDecoderFallback(true)
        val p = ExoPlayer.Builder(this, renderers)
            .setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000)
            // Más colchón que el de fábrica: aguanta bajones de wifi sin pararse
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(40_000, 120_000, 1_500, 4_000).build())
            // Que se calle si entra una llamada o se quitan los auriculares
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        player = p
        // La pista de audio en el idioma de Ajustes, sin tener que buscarla en el menú
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguages(*Prefs.languageOrder.map { it.substringBefore('-') }.filter { it.length == 2 }.distinct().toTypedArray())
            .build()
        playerView.player = p
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) retries = 0
                if (state == Player.STATE_ENDED) finished()
            }

            override fun onPlayerError(error: PlaybackException) = failed(error)

            override fun onTracksChanged(tracks: Tracks) {
                fun unsupported(type: Int) = tracks.groups.filter { it.type == type }
                    .let { l -> l.isNotEmpty() && l.none { it.isSupported } }
                val what = if (unsupported(C.TRACK_TYPE_VIDEO)) "la imagen" else if (unsupported(C.TRACK_TYPE_AUDIO)) "el audio" else return
                showToast("Este aparato no puede con $what de este vídeo. Prueba con «Cambiar enlace».", 7000)
            }
        })
        play(url, fromMs)
        playerView.requestFocus()
    }

    private fun play(u: String, fromMs: Long) {
        val p = player ?: return
        url = u
        cancelAce()
        if (ace) {
            p.stop()
            cancelAce = AceStream.open(this, u, onStatus = { showToast(it, 100_000) }) { real, err ->
                toast.visibility = View.GONE
                if (real != null) start(real, 0L) else aceFailed(err.orEmpty())
            }
            return
        }
        start(u, fromMs)
    }

    private fun start(u: String, fromMs: Long) {
        val p = player ?: return
        // Un directo tiene que empezar por el final de lo emitido, no por el principio
        if (fromMs > 0) p.setMediaItem(MediaItem.fromUri(u), fromMs) else p.setMediaItem(MediaItem.fromUri(u))
        p.prepare()
        p.playWhenReady = true
    }

    private fun aceFailed(why: String) {
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle("No se puede ver el canal")
            .setMessage(why)
            .setPositiveButton("Reintentar") { _, _ -> retries = 0; play(url, 0L) }
            .setNegativeButton("Volver") { _, _ -> finish() }
            .show()
    }

    private fun openLinks() {
        // Parado mientras se elige: así no se pierde nada ni suena por detrás
        resumeAfter = player?.playWhenReady ?: false
        player?.playWhenReady = false
        changing = true
    }

    private fun closeLinks() {
        changing = false
        if (resumeAfter) player?.playWhenReady = true
        playerView.requestFocus()
    }

    /** Lo mismo, por donde iba, desde otro enlace. */
    private fun changeTo(u: String, x: PlayCtx) {
        val p = player ?: return
        // Si el anterior falló antes de arrancar, vale por donde tenía que empezar
        val pos = if (p.currentPosition > 5000) p.currentPosition else c.resumeMs
        saveProgress()
        changing = false
        retries = 0
        c = x.copy(resumeMs = pos)
        play(u, pos)
        playerView.requestFocus()
        showToast("Enlace cambiado", 2000)
    }

    /**
     * Un corte de red se arregla solo: se vuelve a pedir por donde iba. Lo demás se
     * explica y se ofrece una salida; antes la pantalla se quedaba en negro.
     */
    private fun failed(e: PlaybackException) {
        val p = player ?: return
        // Tras una pausa larga, lo que se veía de un directo ya no existe: se sigue en vivo
        if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            p.seekToDefaultPosition(); p.prepare()
            return
        }
        val network = e.errorCode in 2000..2999
        if (ace && network) {
            if (retries++ < 3) play(url, 0L) else aceFailed("El canal se ha cortado.")
            return
        }
        if (network && retries < 4) {
            retries++
            showToast("Se ha cortado la conexión. Volviendo…", 3000)
            mainH.postDelayed({ if (!isFinishing) { p.prepare(); p.playWhenReady = true } }, 1500L * retries)
            return
        }
        // Hay aparatos que dicen que pueden con un audio y luego no: se sigue con FFmpeg
        val audio = e.errorCode in 5000..5999 ||
            (e as? ExoPlaybackException)?.rendererFormat?.sampleMimeType?.let(MimeTypes::isAudio) == true
        if (audio && !ffmpegFirst && !isFinishing) {
            ffmpegFirst = true
            val pos = if (p.currentPosition > 0) p.currentPosition else c.resumeMs
            p.release()
            startPlayer(pos)
            return
        }
        saveProgress()
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle("No se puede reproducir")
            .setMessage(
                if (network) "Se ha perdido la conexión con el vídeo."
                else if (ace) "Este aparato no puede con el formato de este canal."
                else "Este aparato no puede con el formato de este vídeo. Prueba otro enlace" +
                    if (!ace && ExternalPlayer.vlcInstalled(this)) " o ábrelo con VLC." else "."
            )
            .apply {
                if (c.tmdbId > 0 && RealDebrid.configured) setPositiveButton("Cambiar enlace") { _, _ -> openLinks(); resumeAfter = false }
                else setPositiveButton("Reintentar") { _, _ -> retries = 0; p.prepare(); p.playWhenReady = true }
            }
            .setNegativeButton("Volver") { _, _ -> finish() }
            .apply { if (!ace && ExternalPlayer.vlcInstalled(this@PlayerActivity)) setNeutralButton("Abrir con VLC") { _, _ -> openInVlc() } }
            .show()
    }

    private val external = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        ExternalPlayer.result(r.data)?.let { (pos, dur) ->
            if (pos < 0) markWatched() else record(pos, dur)
            WatchStore.flush()
        }
        player?.release(); player = null
        finish()
    }

    private fun openInVlc() {
        val pos = player?.currentPosition ?: 0L
        saveProgress()
        player?.pause()
        ExternalPlayer.open(this, url, titleView.text.toString(), pos, ExternalPlayer.VLC) { external.launch(it) }
            ?.let { showToast(it, 4000) }
    }

    /** Pasa a la tele lo que se está viendo; el móvil se queda de mando. */
    private fun toTv() {
        if (ace) { showToast("Para verlo en la tele, abre el canal en la VizPlay de la tele.", 6000); return }
        val pos = player?.currentPosition ?: c.resumeMs
        saveProgress()
        CastManager.castUrl(url, c.copy(resumeMs = pos))
        CastManager.openRemote = true
        player?.release(); player = null
        finish()
    }

    // ------------------------------------------------------------------
    //  Mando
    // ------------------------------------------------------------------

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val p = player
        val free = p != null && !playerView.isControllerFullyVisible && nextCard.visibility != View.VISIBLE
        if (free && p != null) {
            when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (e.action == KeyEvent.ACTION_DOWN) {
                        // Mantenido, cada vez salta más
                        val step = when { e.repeatCount > 20 -> 60_000L; e.repeatCount > 6 -> 30_000L; else -> 10_000L }
                        skip(if (e.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -step else step)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
                        p.playWhenReady = !p.playWhenReady
                        playerView.showController()
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(e)
    }

    private fun skip(ms: Long) {
        val p = player ?: return
        val end = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        val to = (p.currentPosition + ms).coerceIn(0L, end)
        p.seekTo(to)
        showToast((if (ms < 0) "−" else "+") + "${kotlin.math.abs(ms) / 1000} s   ${clock(to)}")
    }

    // ------------------------------------------------------------------
    //  Gestos
    // ------------------------------------------------------------------
    private fun setupGestures() {
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        val maxVol = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        var volAcc = 0f
        var briAcc = -1f

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                volAcc = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
                briAcc = window.attributes.screenBrightness.let { if (it < 0) 0.5f else it }
                return true
            }
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (playerView.isControllerFullyVisible) playerView.hideController() else playerView.showController()
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val p = player ?: return true
                val w = playerView.width
                when {
                    e.x < w / 3f -> skip(-10_000)
                    e.x > w * 2 / 3f -> skip(10_000)
                    else -> p.playWhenReady = !p.playWhenReady
                }
                return true
            }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dX: Float, dY: Float): Boolean {
                val h = playerView.height.takeIf { it > 0 } ?: return false
                val startX = e1?.x ?: return false
                if (kotlin.math.abs(dY) < kotlin.math.abs(dX)) return false
                if (startX > playerView.width / 2f) {
                    volAcc = (volAcc + dY / h * maxVol * 1.5f).coerceIn(0f, maxVol.toFloat())
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, volAcc.toInt(), 0)
                    showToast("Volumen ${(volAcc / maxVol * 100).toInt()}%")
                } else {
                    briAcc = (briAcc + dY / h * 1.5f).coerceIn(0.02f, 1f)
                    val attrs = window.attributes; attrs.screenBrightness = briAcc; window.attributes = attrs
                    showToast("Brillo ${(briAcc * 100).toInt()}%")
                }
                return true
            }
        })
        playerView.setOnTouchListener { _, ev -> detector.onTouchEvent(ev); true }
    }

    // ------------------------------------------------------------------
    //  Subtítulos externos
    // ------------------------------------------------------------------
    private fun applyExternalSubtitle(uri: Uri) {
        val p = player ?: return
        val name = uri.lastPathSegment ?: ""
        val mime = when {
            name.endsWith(".vtt", true) -> MimeTypes.TEXT_VTT
            name.endsWith(".ass", true) || name.endsWith(".ssa", true) -> MimeTypes.TEXT_SSA
            else -> MimeTypes.APPLICATION_SUBRIP
        }
        val sub = MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(mime).setLanguage("es").setLabel("Subtítulo externo")
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
        val pos = p.currentPosition
        p.setMediaItem(MediaItem.Builder().setUri(url).setSubtitleConfigurations(listOf(sub)).build(), pos)
        p.prepare()
        p.playWhenReady = true
        showToast("Subtítulo cargado")
    }

    // ------------------------------------------------------------------
    //  Siguiente capítulo
    // ------------------------------------------------------------------

    private val hasNext: Boolean get() = c.type == "series" && c.episode > 0 && c.tmdbId > 0

    /** Va mirando cuánto queda, cada segundo. */
    private val ticker = object : Runnable {
        override fun run() {
            val p = player
            if (p != null) {
                val left = if (p.duration > 0) p.duration - p.currentPosition else Long.MAX_VALUE
                if (hasNext && left < 120_000 && !nextAsked) prepareNext()
                val credits = left < 40_000 && p.duration > 300_000
                if (hasNext && nextUrl != null && credits && !nextDismissed && nextCard.visibility != View.VISIBLE) showNext()
                if (countdown > 0) {
                    countdown--
                    nextCard.text = "Siguiente capítulo en $countdown"
                    if (countdown == 0) goNext()
                }
            }
            mainH.postDelayed(this, 1000)
        }
    }

    private fun prepareNext(onReady: () -> Unit = {}, onFail: (String) -> Unit = {}, onStatus: (String) -> Unit = {}) {
        nextAsked = true
        cancelNext()
        cancelNext = Sources.next(c, onStatus) { u, x, err ->
            if (u != null && x != null) { nextUrl = u; nextCtx = x; onReady() } else onFail(err ?: "No hay más capítulos por ahora.")
        }
    }

    private fun showNext() {
        nextCard.text = "Siguiente capítulo"
        nextCard.alpha = 0f
        nextCard.visibility = View.VISIBLE
        nextCard.animate().alpha(1f).setDuration(250).start()
        if (Tv.isTv) nextCard.requestFocus()
    }

    private fun dismissNext() {
        nextDismissed = true
        countdown = -1
        nextCard.visibility = View.GONE
        playerView.requestFocus()
    }

    /** Ha llegado al final. */
    private fun finished() {
        // Se marca AQUÍ: al salir, un vídeo terminado puede tener la posición a 0
        markWatched()
        if (!hasNext) { finish(); return }
        if (nextUrl != null && !nextDismissed) {
            showNext()
            countdown = 6
            nextCard.text = "Siguiente capítulo en $countdown"
        } else if (nextUrl == null) goNext() else playerView.showController()
    }

    private fun goNext() {
        countdown = -1
        val u = nextUrl
        val x = nextCtx
        if (u == null || x == null) {
            showToast("Buscando el siguiente capítulo…", 20_000)
            prepareNext(onReady = { goNext() }, onFail = { showToast(it, 4000) }, onStatus = { showToast(it, 20_000) })
            return
        }
        // Lo que se deja se guarda ANTES de cambiar: si no, se apuntaría al que empieza
        saveProgress()
        c = x
        nextUrl = null; nextCtx = null; nextAsked = false; nextDismissed = false
        nextCard.visibility = View.GONE
        showTitle()
        play(u, 0L)
        playerView.requestFocus()
        showToast("T${c.season} E${c.episode}", 2000)
    }

    // ------------------------------------------------------------------
    //  Por dónde vas
    // ------------------------------------------------------------------

    private fun markWatched() {
        WatchStore.markWatched(
            c.tmdbId, c.type, c.season.takeIf { it > 0 }, c.episode.takeIf { it > 0 }, c.name, c.poster
        )
    }

    private fun record(posMs: Long, durMs: Long) = WatchStore.record(
        c.tmdbId, c.type, c.season.takeIf { it > 0 }, c.episode.takeIf { it > 0 }, c.name, c.poster,
        posMs / 1000.0, if (durMs > 0) durMs / 1000.0 else 0.0
    )

    private fun saveProgress() {
        val p = player ?: return
        // Terminado: ya está marcado, y su posición no vale
        if (p.playbackState == Player.STATE_ENDED) return
        if (c.tmdbId > 0 && p.currentPosition > 5000) record(p.currentPosition, p.duration)
    }

    /** Cada 10 s: si el sistema cierra la app de golpe, no se pierde por dónde ibas. */
    private val autosave = object : Runnable {
        override fun run() {
            if (player?.isPlaying == true) saveProgress()
            mainH.postDelayed(this, 10_000)
        }
    }

    override fun onStart() {
        super.onStart()
        mainH.removeCallbacks(autosave); mainH.postDelayed(autosave, 10_000)
        mainH.removeCallbacks(ticker); mainH.postDelayed(ticker, 1000)
    }

    override fun onStop() {
        super.onStop()
        mainH.removeCallbacks(autosave); mainH.removeCallbacks(ticker)
        saveProgress()
        WatchStore.flush()
        player?.playWhenReady = false
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelNext()
        cancelAce()
        if (usesAce) AceStream.release()
        mainH.removeCallbacksAndMessages(null)
        CastManager.onSessionChanged = null
        player?.release()
        player = null
    }
}
