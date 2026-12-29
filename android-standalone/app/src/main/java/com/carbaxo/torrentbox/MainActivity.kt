package com.carbaxo.torrentbox

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import coil.compose.AsyncImage

private val mainHandler = Handler(Looper.getMainLooper())
private fun onMain(block: () -> Unit) = mainHandler.post(block)

/** El aspecto de la app, también para lo que se pinta encima del reproductor. */
@Composable
fun VizTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = vizColorScheme(), typography = vizTypography(Tv.isTv)) {
        // Sin una Surface debajo, el texto saldría negro sobre negro
        CompositionLocalProvider(LocalContentColor provides Color.White, content = content)
    }

// AppCompatActivity: el diálogo "emitir a…" de Chromecast lo exige
class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        CrashLog.init(this)
        Tv.init(this)          // ¿estamos en una tele? cambia foco y navegación
        Prefs.init(this)
        Downloads.init(this)   // descargas propias (pausar/continuar)
        Iptv.init(this)        // hace falta para la lista importada, que va a fichero
        Iptv.load()            // canales de TV (lista integrada o la del usuario)
        Sources.init(this)
        Speed.init(this)
        WatchStore.init(this)
        RealDebrid.init(this)
        // Chromecast: sesión global, se elige la TV antes de abrir nada
        CastManager.init(this)
        YouTube.init(this)
        AceStream.init(this)
        Update.cleanup(this)
        Update.check()
        // El token de Real-Debrid guardado en la nube (cuenta) se adopta aquí
        Sync.onRdToken = { t -> RealDebrid.adoptToken(t) }
        Sync.init(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
                .launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        // Magnets que llegan de fuera: al pulsar uno en el navegador o al
        // compartir un texto con VizPlay. Se usa el listener de androidx en
        // vez de sobrescribir onNewIntent (la app es singleTop).
        if (savedInstanceState == null) handleIncoming(intent)
        addOnNewIntentListener { handleIncoming(it) }

        setContent {
            VizTheme {
                Surface(Modifier.fillMaxSize(), color = Bg) {
                    AppScreen(
                        onPlayUrl = { url, c -> startActivity(playerIntent(c).putExtra("url", url)) }
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        Sync.refresh()   // lo visto en otro aparato mientras la app estaba cerrada
    }

    /**
     * Deja lo recibido en el buzón; Biblioteca lo recoge.
     *
     * Puede llegar un magnet (texto), un enlace (texto) o un **fichero .torrent**
     * (un `content://`). Lo del fichero es lo que hace fácil lo difícil: el
     * navegador baja el .torrent sin problema, se pulsa y se abre con VizPlay, y la
     * app no tiene que interpretar el HTML de ninguna web.
     */
    private fun handleIncoming(i: Intent?) {
        val text = when (i?.action) {
            Intent.ACTION_VIEW -> i.dataString
            Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        } ?: return
        // El QR de otro aparato, leído con la cámara del móvil
        if (QrLogin.offer(text)) return
        // Un enlace de YouTube NO va al buzón de magnets: se añade a «En directo».
        // Compartir desde la app de YouTube es la forma cómoda de añadir un canal
        // —en la tele, teclear una URL con el mando es inviable— y de paso el
        // enlace llega bien copiado, que es justo lo que no se puede verificar
        // pegándolo a mano.
        if (YouTube.looksLikeYouTube(text)) {
            val err = YouTube.add(text, name = "")
            YouTube.status = err
                ?: "Añadido a «En directo». Puedes ponerle nombre en Ajustes → Canales."
            return
        }
        // Un canal de Ace Stream se guarda en «En directo»; si se ha pulsado, además se abre
        AceStream.parse(text)?.let { url ->
            if (Sync.activeProfile?.kids == true) return
            AceStream.add(url, "")
            if (i?.action == Intent.ACTION_VIEW) {
                val name = AceStream.list.firstOrNull { it.url == url }?.name.orEmpty()
                startActivity(playerIntent(PlayCtx(name = name)).putExtra("url", url))
            }
            return
        }
        MagnetInbox.offer(text)
    }

    private fun playerIntent(c: PlayCtx) = Intent(this, PlayerActivity::class.java).apply {
        putExtra("tmdbId", c.tmdbId); putExtra("type", c.type)
        putExtra("season", c.season); putExtra("episode", c.episode)
        putExtra("name", c.name); putExtra("poster", c.poster); putExtra("resumeMs", c.resumeMs)
        putExtra("engine", c.engine); putExtra("quality", c.quality)
        putExtra("lang", c.lang); putExtra("query", c.query)
    }
}

/** Contexto del título que se está reproduciendo (para marcar visto / reanudar). */
data class PlayCtx(
    val tmdbId: Int = -1, val type: String = "movie",
    val season: Int = -1, val episode: Int = -1,
    val name: String = "", val poster: String? = null, val resumeMs: Long = 0L,
    // Con que se esta viendo, para que el SIGUIENTE EPISODIO use lo mismo
    // (motor, calidad e idioma), como hace Stremio.
    val engine: String = "", val quality: String = "", val lang: String? = null,
    /** Titulo original: hace falta para buscar por texto en Peerflix. */
    val query: String = ""
) {
    /** Anota de qué enlace viene la reproducción (motor, calidad, idioma). */
    fun withSource(r: Search.Result) = copy(engine = r.engine, quality = r.quality, lang = r.lang)
}

private enum class Tab(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    DISCOVER("Inicio", Icons.Filled.Home),
    SEARCH("Buscar", Icons.Filled.Search),
    LIBRARY("Biblioteca", Icons.Filled.VideoLibrary),
    LIVE("En directo", Icons.Filled.LiveTv),
    DOWNLOADS("Descargas", Icons.Filled.Download),
    SETTINGS("Ajustes", Icons.Filled.Settings)
}

/** El icono de una sección; el de Descargas dice cuántas hay en marcha. */
@Composable
private fun TabIcon(t: Tab, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current) {
    val icon: @Composable () -> Unit = { Icon(t.icon, contentDescription = t.label, tint = tint, modifier = modifier) }
    if (t == Tab.DOWNLOADS) DownloadsIcon(icon) else icon()
}

@Composable
fun AppScreen(onPlayUrl: (String, PlayCtx) -> Unit) {
    var tab by remember { mutableStateOf(Tab.DISCOVER) }
    var detail by remember { mutableStateOf<OpenReq?>(null) }
    var catalogType by remember { mutableStateOf("movie") }
    var showCastScreen by remember { mutableStateOf(false) }
    var showProfiles by remember { mutableStateOf(false) }
    // Sobreviven a abrir una ficha: ver [BuscarState]
    val buscar = remember { BuscarState() }
    val descubrir = remember { DescubrirState() }
    // "Preguntar cada vez" con qué reproductor abrir, y errores al lanzarlo
    var askPlayer by remember { mutableStateOf<Pair<String, PlayCtx>?>(null) }
    // (título, mensaje, ¿ofrecer instalar VLC?)
    var playerMsg by remember { mutableStateOf<Triple<String, String, Boolean>?>(null) }
    val ctx = LocalContext.current

    LaunchedEffect(CastManager.openRemote) {
        if (CastManager.openRemote) { CastManager.openRemote = false; showCastScreen = true }
    }
    // Si Play Services no estaba listo al arrancar, se reintenta al pintar
    LaunchedEffect(Unit) { CastManager.init(ctx) }

    // Con TV conectada todo va a la TV; si no, al reproductor del móvil
    // Al volver de VLC o MX Player se apunta por dónde iba
    val external = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val c = ExternalPlayer.pending ?: return@rememberLauncherForActivityResult
        ExternalPlayer.pending = null
        val (pos, dur) = ExternalPlayer.result(r.data) ?: return@rememberLauncherForActivityResult
        val s = c.season.takeIf { it > 0 }
        val e = c.episode.takeIf { it > 0 }
        if (pos < 0) WatchStore.markWatched(c.tmdbId, c.type, s, e, c.name, c.poster)
        else WatchStore.record(c.tmdbId, c.type, s, e, c.name, c.poster, pos / 1000.0, dur / 1000.0)
        WatchStore.flush()
    }
    fun openExternal(url: String, c: PlayCtx, pkg: String? = null) {
        ExternalPlayer.pending = c
        val name = c.name + if (c.episode > 0) " T${c.season} E${c.episode}" else ""
        val err = ExternalPlayer.open(ctx, url, name, c.resumeMs, pkg) { external.launch(it) }
        if (err == null) return
        playerMsg = Triple(
            "Reproductor externo", err,
            pkg == ExternalPlayer.VLC && !ExternalPlayer.vlcInstalled(ctx)
        )
    }

    /**
     * Pasa el vídeo a VLC para que sea VLC quien lo emita a la TV. VLC
     * transcodifica en el móvil, así que se traga cualquier MKV con DTS; a
     * cambio el vídeo pasa por el teléfono y el último paso lo tiene que dar el
     * usuario dentro de VLC: Android no permite elegirle el dispositivo desde
     * fuera.
     */
    fun castViaVlc(url: String, c: PlayCtx) {
        // El receptor de la TV solo atiende a una app: si nuestra sesión sigue
        // abierta, VLC no podría conectarse. Se cierra antes de pasar el relevo.
        if (CastManager.connected) CastManager.disconnect()
        val err = ExternalPlayer.open(ctx, url, c.name, c.resumeMs, ExternalPlayer.VLC)
        if (err != null) {
            playerMsg = Triple("Emitir con VLC", err, !ExternalPlayer.vlcInstalled(ctx))
            return
        }
        playerMsg = Triple(
            "Emitir con VLC",
            "Ya está abierto en VLC. Ahora pulsa el icono de emitir (📺) arriba en VLC y " +
                "elige tu TV. Ese último paso hay que darlo ahí: Android no deja que otra " +
                "app le diga a VLC a qué dispositivo emitir.",
            false
        )
    }

    fun play(url: String, c: PlayCtx) {
        when {
            // TV elegida arriba + "emitir con VLC" en Ajustes
            CastManager.connected && Prefs.castWithVlc -> castViaVlc(url, c)
            CastManager.connected -> { CastManager.castUrl(url, c); showCastScreen = true }
            // Reproductor externo (VLC, MX Player…) según Ajustes → Reproducción
            Prefs.playerMode == Prefs.PLAYER_VLC -> openExternal(url, c, ExternalPlayer.VLC)
            Prefs.playerMode == Prefs.PLAYER_EXTERNAL -> openExternal(url, c)
            Prefs.playerMode == Prefs.PLAYER_ASK -> askPlayer = url to c
            else -> onPlayUrl(url, c)
        }
    }
    // Modo infantil: el perfil activo marca kids. Los catálogos se filtran a
    // géneros familiares, pero **Buscar sí está**: sin buscador no se puede pedir
    // una serie por su nombre, que es justo lo que se quiere hacer con los niños.
    val kids = Sync.activeProfile?.kids == true
    val visibleTabs = Tab.values().toList()
    LaunchedEffect(kids) { if (tab !in visibleTabs) tab = Tab.DISCOVER }

    // Avisos de episodios nuevos cuando llegan los favoritos de la nube
    LaunchedEffect(Sync.favorites.size) { if (Sync.favorites.isNotEmpty()) EpisodeAlerts.check(ctx) }

    // Un magnet compartido desde fuera (o el de un enlace que falló) se añade en
    // Biblioteca: nos vamos allí para que se vea el campo ya relleno.
    LaunchedEffect(MagnetInbox.pending) {
        if (MagnetInbox.pending != null) { detail = null; showCastScreen = false; tab = Tab.LIBRARY }
    }

    QrConfirm()

    // --- ¿Con qué reproductor? (modo "preguntar cada vez") ---
    askPlayer?.let { (url, c) ->
        val hasVlc = ExternalPlayer.vlcInstalled(ctx)
        AlertDialog(
            onDismissRequest = { askPlayer = null },
            title = { Text("¿Con qué lo abrimos?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "El de la app recuerda por dónde ibas y pasa solo al siguiente episodio.",
                        style = MaterialTheme.typography.bodySmall, color = Muted
                    )
                    Button(
                        onClick = { askPlayer = null; onPlayUrl(url, c) },
                        modifier = Modifier.fillMaxWidth().tvFocusRing(NfShape)
                    ) { Text("Reproductor de la app") }
                    if (hasVlc) OutlinedButton(
                        onClick = { askPlayer = null; openExternal(url, c, ExternalPlayer.VLC) },
                        modifier = Modifier.fillMaxWidth().tvFocusRing(NfShape)
                    ) { Text("VLC") }
                    OutlinedButton(
                        onClick = { askPlayer = null; openExternal(url, c) },
                        modifier = Modifier.fillMaxWidth().tvFocusRing(NfShape)
                    ) { Text("Otra app…") }
                }
            },
            confirmButton = {
                TextButton(onClick = { askPlayer = null }, modifier = Modifier.tvFocusRing()) { Text("Cancelar") }
            }
        )
    }
    playerMsg?.let { (mTitle, mText, offerVlc) ->
        AlertDialog(
            onDismissRequest = { playerMsg = null },
            title = { Text(mTitle) },
            text = { Text(mText) },
            confirmButton = {
                TextButton(onClick = { playerMsg = null }, modifier = Modifier.tvFocusRing()) { Text("Cerrar") }
            },
            dismissButton = {
                if (offerVlc) TextButton(
                    onClick = { playerMsg = null; ExternalPlayer.installVlc(ctx) },
                    modifier = Modifier.tvFocusRing()
                ) { Text("Instalar VLC") }
            }
        )
    }

    if (showProfiles) ProfilePicker(
        onClose = { showProfiles = false },
        onManage = { showProfiles = false; detail = null; tab = Tab.SETTINGS }
    )

    // Con el mando, "atrás" vuelve a Descubrir en vez de cerrar la app
    BackHandler(enabled = tab != Tab.DISCOVER && detail == null) { tab = Tab.DISCOVER }

    // Botón de Chromecast siempre visible: se elige la TV ANTES de abrir
    // ningún título, igual que en HBO o Netflix.
    val topBar: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().background(Bg).padding(start = 14.dp, end = 6.dp, top = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Wordmark(MaterialTheme.typography.titleLarge)
            }
            if (CastManager.connected) {
                Text(
                    CastManager.deviceName ?: "TV", color = OkGreen,
                    style = MaterialTheme.typography.labelSmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 130.dp)
                )
            }
            // Cambiar de perfil desde cualquier pestaña, sin pasar por Ajustes
            ProfileChip { showProfiles = true }
            CastIconButton()
        }
    }

    // Barra "emitiendo": abre el mando de la TV
    val castBar: @Composable () -> Unit = {
        AnimatedVisibility(CastManager.title.isNotBlank() || CastManager.status.isNotBlank()) {
            Row(
                Modifier.fillMaxWidth().background(Surface2)
                    .tvClickable(RoundedCornerShape(0.dp), scale = 1f) { if (CastManager.connected) showCastScreen = true }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.Cast, contentDescription = null, tint = Color.White)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    if (CastManager.title.isNotBlank()) Text(
                        CastManager.title, style = MaterialTheme.typography.labelLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        CastManager.status.ifBlank { "Viéndose en ${CastManager.deviceName ?: "la tele"}" },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (CastManager.failed) WarnAmber else Muted,
                        maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                }
                if (CastManager.connected) Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "Abrir el mando")
            }
        }
    }

    // Abrir una ficha quita de en medio la pantalla de debajo: esto guarda por dónde iba
    // cada lista y qué filtro tenía, para encontrarla igual al volver
    val saved = rememberSaveableStateHolder()
    val open: (OpenReq) -> Unit = { TvVuelta.key = it.title.key; detail = it }
    val screen: @Composable (Tab) -> Unit = { t ->
        when (t) {
            Tab.DISCOVER -> DiscoverScreen(descubrir, catalogType, { catalogType = it }, kids = kids, onOpen = open)
            Tab.LIBRARY -> LibraryScreen(onOpen = open) { play(it, PlayCtx()) }
            // Buscar también con perfil infantil: antes llevaba al catálogo
            // filtrado, y así no había forma de pedir una serie por su nombre.
            Tab.SEARCH -> SearchScreen(buscar, onOpen = open)
            Tab.LIVE -> LiveScreen(kids = kids) { ch ->
                // Los de YouTube no van por ExoPlayer: llevan su reproductor
                // incrustado, que es lo que permite verlos sin salir de la app.
                val yt = YouTube.fromChannelUrl(ch.url)
                if (yt != null) ctx.startActivity(
                    Intent(ctx, YtPlayerActivity::class.java)
                        .putExtra(YtPlayerActivity.EXTRA_URL, YouTube.embedUrl(yt))
                ) else play(ch.url, PlayCtx(name = ch.clean))
            }
            Tab.DOWNLOADS -> DownloadsScreen(onPlay = { u, c -> play(u, c) }, onOpen = open, onBrowse = { tab = Tab.DISCOVER })
            Tab.SETTINGS -> SettingsScreen()
        }
    }

    val content: @Composable () -> Unit = {
        AnimatedContent(
            tab, label = "seccion",
            transitionSpec = {
                (fadeIn(tween(220, delayMillis = 40)) + slideInVertically(tween(260)) { it / 40 }) togetherWith fadeOut(tween(120))
            }
        ) { t -> Box(Modifier.fillMaxSize()) { saved.SaveableStateProvider(t.name) { screen(t) } } }
    }

    val home: @Composable () -> Unit = {
        val wide = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 720
        when {
            // TELE: las secciones van en una columna estrecha a la izquierda, solo con
            // iconos, que se abre al llegar a ella con el mando.
            Tv.isTv -> Box(Modifier.fillMaxSize().background(Bg)) {
                Column(Modifier.fillMaxSize().padding(start = RAIL_CLOSED)) {
                    castBar()
                    Box(Modifier.weight(1f).focusGroup()) { content() }
                }
                TvNavRail(visibleTabs, tab, onProfiles = { showProfiles = true }) { tab = it }
            }
            // Tableta o móvil tumbado: a lo ancho sobra sitio y a lo alto falta
            wide -> Row(Modifier.fillMaxSize().background(Bg).safeDrawingPadding()) {
                NavigationRail(containerColor = Bg) {
                    Spacer(Modifier.weight(1f))
                    visibleTabs.forEach { t ->
                        NavigationRailItem(
                            selected = tab == t, onClick = { tab = t },
                            icon = { TabIcon(t) }, label = { Text(t.label) },
                            colors = NavigationRailItemDefaults.colors(
                                selectedIconColor = Color.White, selectedTextColor = Color.White,
                                unselectedIconColor = Color(0xFF808080), unselectedTextColor = Color(0xFF808080),
                                indicatorColor = Color.Transparent
                            )
                        )
                    }
                    Spacer(Modifier.weight(1f))
                }
                Column(Modifier.weight(1f)) { topBar(); Box(Modifier.weight(1f)) { content() }; castBar() }
            }
            else -> Scaffold(
                containerColor = Bg,
                topBar = topBar,
                bottomBar = {
                    Column {
                        castBar()
                        NavigationBar(containerColor = Surface1) {
                            visibleTabs.forEach { t ->
                                NavigationBarItem(
                                    selected = tab == t,
                                    onClick = { tab = t },
                                    icon = { TabIcon(t) },
                                    // Con seis pestañas, a tamaño normal se cortan «Biblioteca» y «Descargas»
                                    label = {
                                        Text(t.label, maxLines = 1, softWrap = false, fontSize = 10.sp, letterSpacing = 0.sp)
                                    },
                                    // Netflix marca la seccion activa en BLANCO y deja
                                    // el rojo para lo importante
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = Color.White,
                                        selectedTextColor = Color.White,
                                        unselectedIconColor = Color(0xFF808080),
                                        unselectedTextColor = Color(0xFF808080),
                                        indicatorColor = Color.Transparent
                                    )
                                )
                            }
                        }
                    }
                }
            ) { pad -> Box(Modifier.padding(pad)) { content() } }
        }
    }

    // La ficha sube desde abajo con un fundido y al cerrarla vuelve a bajar; debajo
    // está la pantalla de la que venías, tal y como la dejaste.
    val layer = when {
        showCastScreen && CastManager.connected -> 2 to null
        detail != null -> 1 to detail
        else -> 0 to null
    }
    AnimatedContent(
        layer, label = "ficha", contentKey = { it.first to it.second?.title?.key },
        transitionSpec = {
            if (targetState.first > initialState.first)
                (fadeIn(tween(240)) + slideInVertically(tween(300)) { it / 12 }) togetherWith fadeOut(tween(200))
            else fadeIn(tween(220)) togetherWith (fadeOut(tween(180)) + slideOutVertically(tween(240)) { it / 12 })
        }
    ) { (kind, req) ->
        when {
            kind == 2 -> CastScreen(onClose = { showCastScreen = false })
            kind == 1 && req != null -> DetailScreen(
                req,
                onBack = { detail = null },
                onPlayUrl = { url, c -> play(url, c) },
                onOpenDownloads = { tab = Tab.DOWNLOADS; detail = null }
            )
            else -> home()
        }
    }
}

/** Ancho de la barra de la tele cerrada: el contenido empieza ahí. */
private val RAIL_CLOSED = 62.dp

/**
 * Barra de secciones de la tele. La sección activa va marcada con el color de
 * la app y una barra lateral; la que tiene el foco del mando, con el anillo
 * blanco. Son dos cosas distintas a propósito: una dice DÓNDE ESTÁS y la otra
 * QUÉ VAS A PULSAR, que es justo lo que se pierde sin pantalla táctil.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun TvNavRail(
    tabs: List<Tab>,
    current: Tab,
    onProfiles: () -> Unit,
    onSelect: (Tab) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    val width by animateDpAsState(if (open) 220.dp else RAIL_CLOSED, tween(200), label = "barra")
    val active = rememberTvFocus()

    Column(
        Modifier.width(width).fillMaxHeight()
            .background(
                if (open) Brush.horizontalGradient(0f to Color(0xFF0B0B0B), 0.75f to Color(0xF20B0B0B), 1f to Color(0xCC0B0B0B))
                else Brush.horizontalGradient(listOf(Bg, Bg))
            )
            .onFocusChanged { open = it.hasFocus }
            // Al entrar desde el contenido se cae en la sección en la que estás
            .focusProperties { enter = { active } }
            .focusGroup()
            .padding(horizontal = 8.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(Modifier.height(40.dp).padding(start = 12.dp)) {
            if (open) Wordmark(MaterialTheme.typography.titleLarge)
            else Text("V", color = AccentDeep, style = MaterialTheme.typography.titleLarge.copy(fontFamily = WordmarkFont, fontWeight = FontWeight.Black))
        }
        Spacer(Modifier.weight(1f))
        tabs.forEach { t ->
            val selected = t == current
            RailRow(t.label, open, selected, if (selected) active else null, { onSelect(t) }) {
                TabIcon(t, Modifier.size(22.dp), if (selected) Color.White else Color(0xFF8A8A8A))
            }
        }
        Spacer(Modifier.weight(1f))
        // El perfil activo, al fondo de la barra: en la tele es donde se busca
        Sync.activeProfile?.let { p ->
            RailRow(p.name, open, false, null, onProfiles) { Text(p.avatar, style = MaterialTheme.typography.titleMedium) }
        }
    }
}

@Composable
private fun RailRow(
    label: String, open: Boolean, selected: Boolean,
    focus: androidx.compose.ui.focus.FocusRequester?, onClick: () -> Unit, icon: @Composable () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().height(44.dp).tvRow(NfShape, focusRequester = focus, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Raya roja: dónde estás. El anillo blanco: qué vas a pulsar.
        Box(Modifier.width(3.dp).height(20.dp).background(if (selected) Accent else Color.Transparent))
        Box(Modifier.width(40.dp), contentAlignment = Alignment.Center) { icon() }
        if (open) Text(
            label, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
            color = if (selected) Color.White else Color(0xFFBDBDBD),
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 8.dp)
        )
    }
}

/** Quién está viendo: el avatar del perfil activo, en la barra superior. */
@Composable
private fun ProfileChip(onClick: () -> Unit) {
    val p = Sync.activeProfile ?: return
    Row(
        Modifier.tvClickable(NfShape) { onClick() }
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(p.avatar, style = MaterialTheme.typography.titleMedium)
        // En la tele cabe el nombre; en el móvil la barra va justa de sitio
        if (Tv.isTv) {
            Spacer(Modifier.width(6.dp))
            Text(
                p.name, color = Color.White, maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.widthIn(max = 140.dp)
            )
        }
    }
}

/**
 * "¿Quién está viendo?" al estilo de Netflix. Se llega desde la barra superior en
 * cualquier pestaña y, en la tele, desde el fondo de la barra de secciones.
 */
@Composable
private fun ProfilePicker(onClose: () -> Unit, onManage: () -> Unit) {
    val activeFocus = rememberTvFocus()
    LaunchedEffect(Unit) {
        if (!Tv.isTv) return@LaunchedEffect
        kotlinx.coroutines.delay(150)
        runCatching { activeFocus.requestFocus() }
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("¿Quién está viendo?") },
        text = {
            Column(
                Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (Sync.profiles.isEmpty()) Text(
                    "Todavía no hay perfiles. Se crean en Ajustes → Cuenta.",
                    color = Muted, style = MaterialTheme.typography.bodySmall
                )
                Sync.profiles.forEach { p ->
                    val active = Sync.activeProfile?.id == p.id
                    Row(
                        Modifier.fillMaxWidth()
                            .tvRow(
                                RoundedCornerShape(12.dp),
                                // El foco empieza en el perfil activo
                                focusRequester = if (active) activeFocus else null
                            ) { Sync.selectProfile(p.id); onClose() }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(p.avatar, style = MaterialTheme.typography.headlineSmall)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                p.name + if (p.kids) "  🧒" else "",
                                color = if (active) Accent else MaterialTheme.colorScheme.onSurface,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                style = MaterialTheme.typography.bodyLarge
                            )
                            if (p.kids) Text(
                                "Modo infantil", color = Muted,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        if (active) Icon(Icons.Filled.Check, contentDescription = "Activo", tint = Accent)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onClose, modifier = Modifier.tvFocusRing()) { Text("Cerrar") }
        },
        dismissButton = {
            TextButton(onClick = onManage, modifier = Modifier.tvFocusRing()) { Text("Gestionar") }
        }
    )
}

/**
 * El logotipo: VIZ en blanco y PLAY en granate, en la tipografía de titulares y
 * con la letra apretada. Va en un solo sitio para que la barra superior y la
 * barra lateral de la tele no puedan quedar distintas.
 */
@Composable
fun Wordmark(style: TextStyle) {
    Text(
        buildAnnotatedString {
            withStyle(SpanStyle(color = Color.White)) { append("VIZ") }
            withStyle(SpanStyle(color = AccentDeep)) { append("PLAY") }
        },
        style = style.copy(fontFamily = WordmarkFont, fontWeight = FontWeight.Black),
        maxLines = 1
    )
}

/** Botón nativo de Chromecast (abre el diálogo "emitir a…" del sistema). */
@Composable
fun CastIconButton() {
    AndroidView(
        modifier = Modifier.size(44.dp),
        factory = { c ->
            // Tema propio para que el icono salga blanco sobre el fondo oscuro
            val themed = androidx.appcompat.view.ContextThemeWrapper(c, R.style.Theme_TorrentBox_CastButton)
            androidx.mediarouter.app.MediaRouteButton(themed).apply {
                runCatching {
                    com.google.android.gms.cast.framework.CastButtonFactory
                        .setUpMediaRouteButton(c.applicationContext, this)
                }
            }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)   // FlowRow (chips de reproductor)
@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    val kids = Sync.activeProfile?.kids == true
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        Sync.onSignInResult(res.data) { _, _ -> }
    }
    var rdInput by remember { mutableStateOf("") }
    var rdStatus by remember { mutableStateOf("") }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = sideMargin(), vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Ajustes", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        // --- Cuenta (Google / sincronización) + selección de perfil ---
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Surface1)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Cuenta", fontWeight = FontWeight.Bold)
                if (!Sync.enabled) {
                    Text("Esta compilación no lleva Firebase, así que no hay cuentas ni sincronización.", color = Muted, style = MaterialTheme.typography.bodySmall)
                } else if (Sync.email == null) {
                    Text(
                        "Inicia sesión para tener tus perfiles, favoritos, historial y el token de " +
                            "Real-Debrid en todos tus dispositivos (y compartidos con la app del PC).",
                        color = Muted, style = MaterialTheme.typography.bodySmall
                    )
                    // Lo primero: con el móvil a mano no hay que escribir nada
                    QrLoginButton()
                    // --- Email y contraseña (sin depender de Google) ---
                    var mail by remember { mutableStateOf("") }
                    var pass by remember { mutableStateOf("") }
                    var showPass by remember { mutableStateOf(false) }
                    var authMsg by remember { mutableStateOf("") }
                    var authBusy by remember { mutableStateOf(false) }

                    OutlinedTextField(
                        value = mail, onValueChange = { mail = it.trim() },
                        label = { Text("Email") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = pass, onValueChange = { pass = it },
                        label = { Text("Contraseña (mínimo ${Sync.MIN_PASS})") }, singleLine = true,
                        visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        trailingIcon = {
                            // Con el mando de la tele escribir a ciegas es horrible:
                            // que se pueda ver lo escrito.
                            IconButton(onClick = { showPass = !showPass }, modifier = Modifier.tvFocusRing()) {
                                Icon(
                                    if (showPass) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                    contentDescription = if (showPass) "Ocultar" else "Ver"
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    val done: (Boolean, String?) -> Unit = { ok, err ->
                        onMain { authBusy = false; authMsg = if (ok) "" else (err ?: "Error") }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            onClick = { authBusy = true; authMsg = "Entrando…"; Sync.signInEmail(mail, pass, done) },
                            enabled = !authBusy,
                            shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                        ) { Text("Entrar") }
                        OutlinedButton(
                            onClick = { authBusy = true; authMsg = "Creando la cuenta…"; Sync.signUpEmail(mail, pass, done) },
                            enabled = !authBusy,
                            shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                        ) { Text("Crear cuenta") }
                        TextButton(
                            onClick = {
                                authBusy = true
                                Sync.resetPassword(mail) { ok, msg ->
                                    onMain { authBusy = false; authMsg = msg ?: if (ok) "Correo enviado." else "Error" }
                                }
                            },
                            enabled = !authBusy,
                            shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                        ) { Text("Olvidé la contraseña") }
                    }
                    if (authMsg.isNotBlank()) Text(
                        authMsg, color = WarnAmber, style = MaterialTheme.typography.labelSmall
                    )
                    if (Sync.googleEnabled) {
                        HorizontalDivider(color = Color(0x22FFFFFF), modifier = Modifier.padding(vertical = 4.dp))
                        Button(
                            onClick = { Sync.signInIntent()?.let { launcher.launch(it) } },
                            shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                        ) { Text("Entrar con Google") }
                        Text(
                            "Las dos formas valen; si ya entrabas con Google, sigue usando ese botón " +
                                "para encontrar tus datos de siempre.",
                            color = Muted, style = MaterialTheme.typography.labelSmall
                        )
                        if (Sync.googleMsg.isNotBlank()) Text(
                            Sync.googleMsg, color = WarnAmber,
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                } else {
                    Text("👤 ${Sync.email}", style = MaterialTheme.typography.bodyMedium)
                    if (Sync.loading) Text("Sincronizando…", color = Muted, style = MaterialTheme.typography.labelSmall)
                    QrScanButton()
                    // Estado del formulario de crear/editar perfil
                    var editingId by remember { mutableStateOf<String?>(null) }
                    var showForm by remember { mutableStateOf(false) }
                    var pName by remember { mutableStateOf("") }
                    var pKids by remember { mutableStateOf(false) }
                    var pAvatar by remember { mutableStateOf("") }
                    var pMsg by remember { mutableStateOf("") }
                    fun resetForm() { editingId = null; showForm = false; pName = ""; pKids = false; pAvatar = ""; pMsg = "" }

                    if (Sync.profiles.isNotEmpty()) {
                        Text("Perfil", style = MaterialTheme.typography.labelMedium, color = Muted)
                        Sync.profiles.forEach { p ->
                            val active = Sync.activeProfile?.id == p.id
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                FilterChip(
                                    selected = active,
                                    onClick = { Sync.selectProfile(p.id) },
                                    label = { Text("${p.avatar} ${p.name}${if (p.kids) " 🧒" else ""}") },
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = {
                                    editingId = p.id; pName = p.name; pKids = p.kids; pAvatar = p.avatar; showForm = true; pMsg = ""
                                }) { Icon(Icons.Filled.Edit, "Editar perfil") }
                                if (Sync.profiles.size > 1) IconButton(onClick = {
                                    Sync.removeProfile(p.id) { ok, err -> onMain { if (!ok) pMsg = err ?: "Error" } }
                                }) { Icon(Icons.Filled.Close, "Borrar perfil") }
                            }
                        }
                    } else if (!Sync.loading) {
                        Text("No hay perfiles todavía. Crea el primero aquí abajo.", color = Muted, style = MaterialTheme.typography.labelSmall)
                    }

                    if (showForm) {
                        Text(if (editingId == null) "Nuevo perfil" else "Editar perfil", style = MaterialTheme.typography.labelMedium, color = Muted)
                        OutlinedTextField(value = pName, onValueChange = { pName = it }, label = { Text("Nombre") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = pAvatar, onValueChange = { pAvatar = it.take(2) }, label = { Text("Emoji (opcional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = pKids, onCheckedChange = { pKids = it })
                            Text("Modo infantil (solo catálogos familiares)")
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                val cb: (Boolean, String?) -> Unit = { ok, err -> onMain { if (ok) resetForm() else pMsg = err ?: "Error" } }
                                if (editingId == null) Sync.addProfile(pName, pKids, pAvatar, cb)
                                else Sync.updateProfile(editingId!!, pName, pKids, pAvatar, cb)
                            }) { Text("Guardar") }
                            OutlinedButton(onClick = { resetForm() }) { Text("Cancelar") }
                        }
                    } else if (Sync.profiles.size < 5) {
                        OutlinedButton(onClick = { showForm = true; editingId = null; pName = ""; pKids = false; pAvatar = "" }) { Text("＋ Nuevo perfil") }
                    }
                    if (pMsg.isNotBlank()) Text(pMsg, color = Muted, style = MaterialTheme.typography.labelSmall)

                    OutlinedButton(onClick = { Sync.signOut() }) { Text("Cerrar sesión") }
                }
            }
        }

        // --- Idiomas (filtro y orden de preferencia) ---
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Surface1)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Idiomas", fontWeight = FontWeight.Bold)
                Text("Orden de preferencia: al buscar, las fuentes salen primero en el idioma de arriba.", color = Muted, style = MaterialTheme.typography.bodySmall)
                val order = Prefs.languageOrder
                order.forEachIndexed { i, code ->
                    val info = Lang.byCode(code)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${i + 1}. ${info?.flag ?: "🏳️"}  ${info?.label ?: code}", modifier = Modifier.weight(1f))
                        IconButton(onClick = {
                            if (i > 0) { val l = order.toMutableList(); l.add(i - 1, l.removeAt(i)); Prefs.setLanguageOrder(l) }
                        }, enabled = i > 0) { Icon(Icons.Filled.KeyboardArrowUp, "Subir") }
                        IconButton(onClick = {
                            if (i < order.size - 1) { val l = order.toMutableList(); l.add(i + 1, l.removeAt(i)); Prefs.setLanguageOrder(l) }
                        }, enabled = i < order.size - 1) { Icon(Icons.Filled.KeyboardArrowDown, "Bajar") }
                        IconButton(onClick = {
                            if (order.size > 1) Prefs.setLanguageOrder(order.filter { it != code })
                        }, enabled = order.size > 1) { Icon(Icons.Filled.Close, "Quitar") }
                    }
                }
                val notAdded = Lang.ALL.filter { it.code !in order }
                if (notAdded.isNotEmpty()) {
                    Text("Añadir:", style = MaterialTheme.typography.labelMedium, color = Muted)
                    FlowRowSimple {
                        notAdded.forEach { info ->
                            AssistChip(onClick = { Prefs.setLanguageOrder(order + info.code) },
                                label = { Text("${info.flag} ${info.label}") })
                        }
                    }
                }
            }
        }

        // --- Real-Debrid ---
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Surface1)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Real-Debrid", fontWeight = FontWeight.Bold)
                if (RealDebrid.configured) {
                    // Se lee al entrar, no al arrancar la app: son dos peticiones
                    // y aquí es donde se miran.
                    LaunchedEffect(RealDebrid.token) {
                        if (RealDebrid.info == null) RealDebrid.refreshInfo()
                    }
                    Text("⚡ Conectado${RealDebrid.account?.let { " · $it" } ?: ""}", color = OkGreen, style = MaterialTheme.typography.bodyMedium)
                    RdAccountInfo()
                    Text(
                        if (Sync.email != null)
                            "Vinculado a la cuenta ${Sync.email}: el mismo Real-Debrid en todos tus " +
                                "dispositivos con esa cuenta. Al cerrar sesión se queda con la cuenta, " +
                                "no en este móvil."
                        else
                            "Guardado solo en este móvil (cifrado). Inicia sesión en Ajustes → Cuenta " +
                                "para tenerlo en todos tus dispositivos.",
                        color = Muted, style = MaterialTheme.typography.labelSmall
                    )
                    OutlinedButton(
                        onClick = {
                            RealDebrid.disconnect()
                            // También en la nube: si no, al arrancar se volvería a
                            // bajar y parecería que no se ha desconectado.
                            if (Sync.email != null) Sync.clearAccountRdToken()
                        },
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) { Text("Desconectar") }
                } else {
                    Text("⚠️ Real-Debrid es imprescindible: la app no descarga por BitTorrent, todo el vídeo llega por streaming directo desde los servidores de RD. Pega tu token para empezar. Se comparte con tu cuenta si has entrado con Google.", color = WarnAmber, style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(value = rdInput, onValueChange = { rdInput = it }, label = { Text("Token de Real-Debrid") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Button(onClick = {
                        rdStatus = "Validando…"
                        val tk = rdInput.trim()
                        RealDebrid.connect(tk) { ok, msg ->
                            onMain {
                                rdStatus = if (ok) {
                                    // Se sube a la cuenta: el token va con ella, no
                                    // con el aparato.
                                    if (Sync.email != null) {
                                        Sync.saveAccountRdToken(tk)
                                        "Conectado como $msg · vinculado a ${Sync.email}"
                                    } else "Conectado como $msg"
                                } else (msg ?: "Error")
                            }
                        }
                    }, enabled = rdInput.isNotBlank(), shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)) { Text("Conectar") }
                    Text("Consíguelo en real-debrid.com/apitoken", color = Muted, style = MaterialTheme.typography.labelSmall)
                }
                if (rdStatus.isNotBlank()) Text(rdStatus, color = Muted, style = MaterialTheme.typography.bodySmall)
            }
        }

        // --- Reproducción ---
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Surface1)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Reproducción", fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val s = Speed.sample
                    var failed by remember { mutableStateOf(false) }
                    Column(Modifier.weight(1f)) {
                        Text(
                            when {
                                Speed.measuring -> "Midiendo tu internet…"
                                s != null -> "Tu internet: ${SpeedRules.text(s.mbps)}"
                                failed -> "No se ha podido medir. Prueba otra vez."
                                else -> "Velocidad de internet"
                            },
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            (if (s != null) "Irá bien hasta ${SpeedRules.best(s.mbps)}. " else "") +
                                "Al darle a Reproducir, la app elige sola el enlace que tu conexión aguanta, 1080p si puede.",
                            color = Muted, style = MaterialTheme.typography.labelSmall
                        )
                    }
                    OutlinedButton(
                        onClick = { failed = false; Speed.test { failed = it == null } }, enabled = !Speed.measuring,
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) { Text("Medir") }
                }
                HorizontalDivider(color = Color(0x22FFFFFF), modifier = Modifier.padding(vertical = 4.dp))
                Text("¿Con qué se abre el vídeo al pulsar Ver?", color = Muted, style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        Prefs.PLAYER_APP to "Reproductor de la app",
                        Prefs.PLAYER_VLC to "Siempre VLC",
                        Prefs.PLAYER_ASK to "Preguntar",
                        Prefs.PLAYER_EXTERNAL to "Otra app"
                    ).forEach { (mode, label) ->
                        FilterChip(
                            selected = Prefs.playerMode == mode,
                            onClick = { Prefs.savePlayerMode(mode) },
                            label = { Text(label) },
                            modifier = Modifier.tvFocusRing(RoundedCornerShape(8.dp))
                        )
                    }
                }
                val hasVlc = ExternalPlayer.vlcInstalled(ctx)
                if (Prefs.playerMode == Prefs.PLAYER_VLC && !hasVlc) {
                    Text(
                        "⚠️ VLC no está instalado en este dispositivo, así que no se puede usar.",
                        color = WarnAmber, style = MaterialTheme.typography.labelSmall
                    )
                    OutlinedButton(
                        onClick = { ExternalPlayer.installVlc(ctx) },
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) { Text("Instalar VLC") }
                }
                Text(
                    "El de la app ya reproduce también el audio DTS, Dolby y TrueHD, sin salir de " +
                        "aquí. Con VLC u otra app se pierde el siguiente episodio automático.",
                    color = Muted, style = MaterialTheme.typography.labelSmall
                )

                HorizontalDivider(color = Color(0x22FFFFFF), modifier = Modifier.padding(vertical = 4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Emitir a la TV con VLC", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            if (Prefs.castWithVlc) "Activado: al pulsar Ver con una TV elegida, el vídeo se abre en VLC."
                            else "Desactivado: emite la propia app (Chromecast).",
                            color = Muted, style = MaterialTheme.typography.labelSmall
                        )
                    }
                    Switch(
                        checked = Prefs.castWithVlc,
                        onCheckedChange = { Prefs.saveCastWithVlc(it) },
                        modifier = Modifier.tvFocusRing(NfShape)
                    )
                }
                Text(
                    "VLC transcodifica en el móvil, así que se traga cualquier MKV con Dolby o " +
                        "DTS que el Chromecast rechaza. Dos peajes: el vídeo pasa por el teléfono " +
                        "(que tiene que quedarse encendido y en la misma WiFi) y el último paso lo " +
                        "das tú, pulsando el icono de emitir DENTRO de VLC — Android no permite " +
                        "elegirle el dispositivo desde fuera. Al activarlo, la app cierra su " +
                        "propia sesión de Chromecast para no pelearse con VLC por la TV.",
                    color = Muted, style = MaterialTheme.typography.labelSmall
                )
            }
        }

        // --- Descargas ---
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Surface1)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Descargas", fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Descargar con datos móviles", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            if (Prefs.downloadOverMobile) "Activado: baja también sin WiFi (y en roaming)."
                            else "Desactivado: las descargas esperan a tener WiFi.",
                            color = Muted, style = MaterialTheme.typography.labelSmall
                        )
                    }
                    Switch(
                        checked = Prefs.downloadOverMobile,
                        onCheckedChange = { Prefs.saveDownloadOverMobile(it) }
                    )
                }
                if (Prefs.downloadOverMobile && RdDownloads.dataSaverBlocks(ctx)) {
                    Text(
                        "⚠️ El «Ahorro de datos» de Android está activo y bloquea las descargas " +
                            "con datos móviles aunque la app las permita. Desactívalo, o excluye " +
                            "VizPlay en Ajustes de Android → Red → Ahorro de datos → Datos sin restricción.",
                        color = WarnAmber, style = MaterialTheme.typography.labelSmall
                    )
                }
                Text(
                    "El cambio afecta a las descargas NUEVAS: el sistema conserva la condición " +
                        "de red con la que se encoló cada una.",
                    color = Muted, style = MaterialTheme.typography.labelSmall
                )

                HorizontalDivider(color = Color(0x22FFFFFF), modifier = Modifier.padding(vertical = 4.dp))

                // --- Dónde se guardan ---
                var folderMsg by remember { mutableStateOf("") }
                val pickFolder = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocumentTree()
                ) { uri ->
                    if (uri == null) return@rememberLauncherForActivityResult
                    // Sin el permiso PERSISTENTE, la carpeta deja de valer al
                    // reiniciar la app y las descargas fallarían al día siguiente.
                    val ok = runCatching {
                        ctx.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        )
                    }.isSuccess
                    if (ok) { Prefs.saveDownloadTree(uri.toString()); folderMsg = "" }
                    else folderMsg = "Android no dio permiso permanente sobre esa carpeta. Prueba con otra."
                }
                Text("Carpeta de descargas", style = MaterialTheme.typography.bodyMedium)
                Text(Downloads.folderLabel(), color = OkGreen, style = MaterialTheme.typography.labelSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            folderMsg = ""
                            // En una Android TV puede no haber selector de ficheros
                            runCatching { pickFolder.launch(null) }.onFailure {
                                folderMsg = "Este dispositivo no tiene selector de carpetas " +
                                    "(pasa en algunas teles). Se seguirá usando la carpeta de la app."
                            }
                        },
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) { Text("Elegir carpeta…") }
                    if (Prefs.downloadTree.isNotBlank()) OutlinedButton(
                        onClick = { Prefs.saveDownloadTree(""); folderMsg = "" },
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) { Text("Usar la de la app") }
                }
                if (folderMsg.isNotBlank()) Text(
                    folderMsg, color = WarnAmber, style = MaterialTheme.typography.labelSmall
                )
                Text(
                    if (Downloads.usingAppFolder)
                        "Ahora se guardan en la carpeta privada de la app " +
                            "(Android/data/com.carbaxo.torrentbox/files/Movies): no la ve la galería y " +
                            "se borra si desinstalas la app. Elige otra carpeta (Descargas, Películas, " +
                            "la tarjeta SD…) para que los vídeos queden accesibles y sobrevivan."
                    else
                        "Los vídeos se guardan ahí, visibles para la galería y otras apps, y no se " +
                            "borran al desinstalar. Afecta a las descargas NUEVAS; las que ya están " +
                            "siguen donde estaban. Si la carpeta deja de estar disponible (tarjeta " +
                            "fuera), la descarga cae a la carpeta de la app en vez de fallar.",
                    color = Muted, style = MaterialTheme.typography.labelSmall
                )
            }
        }

        // --- Motores de búsqueda ---
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Surface1)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Buscadores", fontWeight = FontWeight.Bold)
                Text(
                    "Peerflix (DonTorrent, MejorTorrent, Wolfmax4k, Popcorntime, Bitsearch: " +
                        "las webs españolas) y Torrentio. Se puede añadir un tercero. Además " +
                        "se busca siempre en TU Real-Debrid: lo que añadas en Biblioteca sale " +
                        "en la ficha como un enlace más, y es el que va primero.",
                    color = Muted, style = MaterialTheme.typography.bodySmall
                )
                var pf by remember { mutableStateOf(Prefs.peerflixUrl) }
                OutlinedTextField(
                    value = pf, onValueChange = { pf = it },
                    label = { Text("URL propia de Peerflix (opcional)") },
                    placeholder = { Text(Peerflix.DEFAULT_BASE) },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { Prefs.savePeerflixUrl(pf) }) { Text("Guardar") }
                    if (Prefs.peerflixUrl.isNotBlank()) {
                        OutlinedButton(onClick = { Prefs.savePeerflixUrl(""); pf = "" }) { Text("Usar la pública") }
                    }
                }
                Text(
                    "Si configuras tu Peerflix en config.peerflix.mov (por ejemplo con tu " +
                        "Real-Debrid), pega aquí la URL que te dé. Vacío = la pública.",
                    color = Muted, style = MaterialTheme.typography.labelSmall
                )

                HorizontalDivider(color = Surface2)

                // --- Un tercer addon, el que quiera el usuario ---
                var ex by remember { mutableStateOf(Prefs.extraAddonUrl) }
                var exTest by remember { mutableStateOf("") }
                OutlinedTextField(
                    value = ex, onValueChange = { ex = it },
                    label = { Text("Addon extra de Stremio (opcional)") },
                    placeholder = { Text("https://…/manifest.json") },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                FlowRowSimple {
                    Button(
                        onClick = { Prefs.saveExtraAddonUrl(ex); exTest = "" },
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) { Text("Guardar") }
                    OutlinedButton(
                        onClick = { exTest = "Probando…"; ExtraAddon.test { r -> onMain { exTest = r } } },
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) { Text("Probar") }
                    if (Prefs.extraAddonUrl.isNotBlank()) OutlinedButton(
                        onClick = { Prefs.saveExtraAddonUrl(""); ex = ""; exTest = "" },
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) { Text("Quitar") }
                }
                if (exTest.isNotBlank()) Text(
                    exTest,
                    color = if (exTest.startsWith("✅")) OkGreen else WarnAmber,
                    style = MaterialTheme.typography.labelSmall
                )
                Text(
                    "Vacío = no hay tercer buscador. Vale cualquier addon de Stremio que dé " +
                        "torrents: pega su URL (con /manifest.json o sin él) y dale a «Probar». " +
                        "Útil para MediaFusion, Comet o Jackettio, que se pueden configurar con " +
                        "indexadores españoles. No hace falta configurarlo con Real-Debrid: la " +
                        "app manda el magnet a tu cuenta ella sola.",
                    color = Muted, style = MaterialTheme.typography.labelSmall
                )

            }
        }

        // --- Canales de TV en directo ---
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Surface1)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Canales (TV en directo)", fontWeight = FontWeight.Bold)
                Text(
                    "Salen en «En directo». De serie van canales en abierto que las propias " +
                        "cadenas emiten gratis por internet: RTVE, autonómicas y alguna más. Varios solo " +
                        "se ven desde España. En el perfil infantil solo " +
                        "aparecen los de dibujos.",
                    color = Muted, style = MaterialTheme.typography.bodySmall
                )
                if (!kids) AceSettings()
                var m3u by remember { mutableStateOf(Prefs.iptvUrl) }

                // Atajos a las plataformas FAST: es donde está Dragon Ball en
                // castellano, que no aparece en ningún índice de torrents.
                Text(
                    "Añadir canales gratis:", style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(top = 4.dp)
                )
                Iptv.PRESETS.forEach { p ->
                    Column {
                        OutlinedButton(
                            onClick = { m3u = p.url; Prefs.saveIptvUrl(p.url) },
                            shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                        ) { Text(p.name) }
                        Text(p.note, color = Muted, style = MaterialTheme.typography.labelSmall)
                    }
                }
                Text(
                    "Estos canales se SUMAN a los de RTVE, no los sustituyen: Clan sigue ahí. " +
                        "No he podido comprobar estas listas al programarlo, así que si una no " +
                        "trae nada, dale a «Volver a RTVE».",
                    color = Muted, style = MaterialTheme.typography.labelSmall
                )

                OutlinedTextField(
                    value = m3u, onValueChange = { m3u = it },
                    label = { Text("Tu lista M3U (opcional)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                FlowRowSimple {
                    Button(
                        onClick = { Prefs.saveIptvUrl(m3u) },
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) { Text("Usar esta lista") }
                    if (Prefs.iptvUrl.isNotBlank()) OutlinedButton(
                        onClick = { Prefs.saveIptvUrl(""); m3u = "" },
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) { Text("Volver a RTVE") }
                    OutlinedButton(
                        onClick = { Iptv.load() },
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) { Text("Recargar") }
                }
                if (Iptv.status.isNotBlank()) Text(
                    Iptv.status, color = Muted, style = MaterialTheme.typography.labelSmall
                )

                HorizontalDivider(color = Surface2)

                // --- Canales de YouTube ---
                // No hay ninguno de serie a propósito: un ID de YouTube mal copiado
                // no da error, cae en OTRO vídeo, y en una sección infantil eso no
                // se puede arriesgar. Los pone quien los está mirando.
                Text("Canales de YouTube", style = MaterialTheme.typography.labelLarge)
                Text(
                    "Se ven DENTRO de VizPlay, no abren la app de YouTube. Lo más cómodo: " +
                        "en la app de YouTube dale a Compartir → VizPlay y se añade solo. " +
                        "Vale un vídeo, un directo o una lista de reproducción.",
                    color = Muted, style = MaterialTheme.typography.bodySmall
                )
                var ytLink by remember { mutableStateOf("") }
                var ytName by remember { mutableStateOf("") }
                OutlinedTextField(
                    value = ytLink, onValueChange = { ytLink = it },
                    label = { Text("Enlace de YouTube") },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = ytName, onValueChange = { ytName = it },
                    label = { Text("Nombre (opcional)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = {
                        YouTube.status = YouTube.add(ytLink, ytName)
                            ?: run { ytLink = ""; ytName = ""; "Añadido a «En directo»." }
                    },
                    shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                ) { Text("Añadir canal") }
                if (YouTube.status.isNotBlank()) Text(
                    YouTube.status, color = Muted, style = MaterialTheme.typography.labelSmall
                )
                YouTube.list.forEach { e ->
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(e.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                            Text(
                                "${if (e.ref.kind == YouTube.Kind.PLAYLIST) "Lista" else "Vídeo"} · ${e.ref.id}",
                                color = Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1
                            )
                        }
                        OutlinedButton(
                            onClick = { YouTube.remove(e); YouTube.status = "«${e.name}» quitado." },
                            shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                        ) { Text("Quitar") }
                    }
                }

                HorizontalDivider(color = Surface2)

                // --- Importar una lista que NO está en una URL ---
                // Una M3U no siempre se puede "suscribir": puede venir en un
                // documento, en un mensaje o en un fichero ya descargado. Antes solo
                // se aceptaba una URL y con el texto en la mano no había forma.
                var pegada by remember { mutableStateOf("") }
                var impMsg by remember { mutableStateOf("") }
                val pickM3u = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri == null) return@rememberLauncherForActivityResult
                    val txt = runCatching {
                        ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() }
                    }.getOrNull()
                    impMsg = when {
                        txt.isNullOrBlank() -> "No se pudo leer el fichero."
                        else -> Iptv.importText(txt, adult = !kids)
                            ?.let { "✅ Importados $it canales." }
                            ?: "Ese fichero no parecía una lista M3U."
                    }
                }
                Text("Importar una lista (pegada o de un fichero)", fontWeight = FontWeight.Bold)
                OutlinedTextField(
                    value = pegada, onValueChange = { pegada = it },
                    label = { Text("Pega aquí el contenido de la M3U") },
                    minLines = 2, maxLines = 5, modifier = Modifier.fillMaxWidth()
                )
                FlowRowSimple {
                    Button(
                        enabled = pegada.isNotBlank(),
                        onClick = {
                            impMsg = Iptv.importText(pegada, adult = !kids)
                                ?.let { pegada = ""; "✅ Importados $it canales." }
                                ?: "Ese texto no parecía una lista M3U (falta el #EXTINF)."
                        },
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) { Text("Importar lo pegado") }
                    OutlinedButton(
                        onClick = {
                            // Varios tipos MIME: casi ningún gestor de archivos
                            // reconoce el .m3u como audio/x-mpegurl
                            pickM3u.launch(
                                arrayOf("audio/x-mpegurl", "application/x-mpegurl", "text/plain", "*/*")
                            )
                        },
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) { Text("Desde un fichero") }
                    if (Iptv.hasImported(!kids)) OutlinedButton(
                        onClick = { Iptv.clearImported(!kids); impMsg = "Lista importada borrada." },
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) { Text("Borrar la importada") }
                }
                if (impMsg.isNotBlank()) Text(
                    impMsg,
                    color = if (impMsg.startsWith("✅")) OkGreen else WarnAmber,
                    style = MaterialTheme.typography.labelSmall
                )
                Text(
                    (if (kids) "" else "Lo que importas desde un perfil de adultos no sale en el infantil. Vale " +
                        "también una lista con canales acestream://. ") +
                        "Lo importado se guarda en el aparato y se SUMA a lo demás. Aviso sobre las " +
                        "listas que circulan por ahí: muchas apuntan a servidores IPTV privados " +
                        "(una IP con usuario y clave dentro de la URL) que emiten canales de pago " +
                        "SIN autorización, se caen cada pocas semanas y suelen estar en otro " +
                        "idioma — una lista «FR-KIDS» te dará los dibujos en francés, no en " +
                        "castellano. Por eso de serie solo van canales en abierto.",
                    color = WarnAmber, style = MaterialTheme.typography.labelSmall
                )
            }
        }

        // --- Actualizaciones ---
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Surface1)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Actualizaciones", fontWeight = FontWeight.Bold)
                var crash by remember { mutableStateOf(CrashLog.last()) }
                var showCrash by remember { mutableStateOf(false) }
                crash?.let { c ->
                    Text("La app se cerró sola la última vez.", color = WarnAmber, style = MaterialTheme.typography.bodySmall)
                    Row {
                        TextButton(onClick = { showCrash = !showCrash }, modifier = Modifier.tvFocusRing()) { Text(if (showCrash) "Ocultar" else "Ver el motivo") }
                        TextButton(onClick = { CrashLog.clear(); crash = null }, modifier = Modifier.tvFocusRing()) { Text("Borrar aviso") }
                    }
                    if (showCrash) Text(c, color = Muted, style = MaterialTheme.typography.labelSmall)
                }
                Text("Versión instalada: ${BuildConfig.VERSION_NAME} (build ${BuildConfig.CI_BUILD})",
                    style = MaterialTheme.typography.bodySmall, color = Muted)
                val up = Update.available
                if (up != null) {
                    Text("⬆️ Hay una versión nueva: build ${up.build}", color = OkGreen, fontWeight = FontWeight.Bold)
                    Button(onClick = { Update.downloadAndInstall(ctx) }) { Text("Descargar e instalar") }
                } else {
                    // Solo se puede afirmar que está al día si la consulta salió bien
                    Text(
                        when {
                            !Update.checked -> "Comprobando…"
                            Update.status.isBlank() -> "Estás en la última versión."
                            else -> "No se pudo comprobar."
                        },
                        style = MaterialTheme.typography.bodySmall, color = Muted
                    )
                    OutlinedButton(onClick = { Update.check() }) { Text("Buscar actualización") }
                }
                if (Update.status.isNotBlank()) Text(
                    Update.status, color = WarnAmber, style = MaterialTheme.typography.bodySmall
                )

            }
        }

        // --- Aplicación ---
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Surface1)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Aplicación", fontWeight = FontWeight.Bold)
                Text(
                    "Al salir no queda nada corriendo: la app no tiene servicio en segundo plano ni motor de torrents. " +
                        "Las descargas las gestiona el sistema, así que siguen aunque cierres la app.",
                    color = Muted, style = MaterialTheme.typography.bodySmall
                )

                // Huella de la firma. Está aquí y no escondida en un error porque es
                // lo que hay que pegar en Firebase para que funcione el botón de
                // Google, y cambia cada vez que se cambia la clave de firma. Tenerla
                // a mano ahorra sacar el keystore y el keytool para consultarla.
                Sync.signingSha1()?.let { sha ->
                    HorizontalDivider(color = Surface2)
                    Text("Huella de la firma (SHA-1)", style = MaterialTheme.typography.labelLarge)
                    Text(
                        sha, color = Muted, style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        "Va en Firebase Console → Configuración del proyecto → Tus apps → " +
                            "Android → «Añadir huella digital». Sin ella, el botón de " +
                            "«Entrar con Google» falla con el código 10.",
                        color = Muted, style = MaterialTheme.typography.labelSmall
                    )
                    OutlinedButton(
                        onClick = {
                            val cb = ctx.getSystemService(android.content.ClipboardManager::class.java)
                            cb?.setPrimaryClip(android.content.ClipData.newPlainText("SHA-1", sha))
                        },
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) { Text("Copiar huella") }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

// FlowRow simple (evita depender de la API experimental en algunos sitios)
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowRowSimple(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) { content() }
}

/**
 * Canales de TV en directo. **Solo aparece con perfil infantil**, que es para lo
 * que se hizo.
 *
 * Nace del problema de los dibujos: Peppa Pig y Bluey en castellano no salían en
 * los índices de torrents, pero **Clan** (RTVE) los emite 24 h, gratis y en
 * abierto. Aquí no hay que esperar a que un torrent tenga semillas ni a que
 * Real-Debrid lo tenga en caché.
 */
@Composable
fun LiveScreen(kids: Boolean, onPlay: (Iptv.Channel) -> Unit) {
    // Con perfil infantil se filtra a los canales de dibujos, PERO lo que el
    // usuario ha importado a mano se respeta siempre: esconderle sus propios
    // canales porque el nombre no cuadra con un patrón es decidir por él. Y como
    // esta pestaña solo existe en el perfil infantil, esconderlos era hacerlos
    // desaparecer del todo — que es exactamente lo que pasaba.
    // Los de YouTube se suman aquí y no dentro de Iptv.load() para que Compose los
    // repinte al añadir uno: Iptv.list se rellena de forma asíncrona y no se
    // recompondría al cambiar YouTube.list, que es otra lista observable.
    val all = (if (kids) emptyList() else AceStream.channels()) +
        (Iptv.list + YouTube.channels()).filter { !kids || !it.adult }
    var adding by remember { mutableStateOf(false) }
    var find by rememberSaveable { mutableStateOf("") }
    var searchingCatalog by remember { mutableStateOf(false) }
    val shown = if (kids) all.filter { it.kids || it.imported }.ifEmpty { all }
    else Iptv.search(all, find)
    if (!kids && adding) AddAceDialog { adding = false }
    if (!kids && searchingCatalog) LiveCatalogDialog(find, { searchingCatalog = false }, onPlay)
    val groups = shown.groupBy { it.group?.ifBlank { null } ?: "Canales" }

    Column(Modifier.fillMaxSize()) {
    if (!kids) ChannelSearch(find) { find = it }
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = if (Tv.isTv) 4.dp else 12.dp),
        contentPadding = PaddingValues(top = 12.dp, bottom = 24.dp)
    ) {
        item {
            Text("En directo", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            if (Iptv.loading) Text("Cargando la lista…", color = Muted, style = MaterialTheme.typography.labelSmall)
            if (Iptv.status.isNotBlank()) Text(
                Iptv.status, color = Muted, style = MaterialTheme.typography.labelSmall
            )
            // Se dice CUANTOS se esconden: si desaparecen en silencio, parece que
            // la lista no se ha cargado en vez de que hay un filtro puesto.
            if (kids) Text(
                "Perfil infantil: solo canales de dibujos" +
                    (all.size - shown.size).let { if (it > 0) " ($it ocultos)" else "" } +
                    ". Lo que importas se muestra siempre.",
                color = Muted, style = MaterialTheme.typography.labelSmall
            )
            Spacer(Modifier.height(8.dp))
            if (!kids) {
                Button(
                    onClick = { adding = true }, shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                ) { Text("Añadir canal") }
                OutlinedButton(
                    onClick = { searchingCatalog = true },
                    shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                ) { Text("Buscar en catálogo externo") }
            }
        }

        groups.forEach { (grupo, canales) ->
            item {
                Text(
                    grupo, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 10.dp, bottom = 4.dp)
                )
            }
            items(canales.size) { i ->
                val ch = canales[i]
                Row(
                    Modifier.fillMaxWidth()
                        .tvRow(NfShape) { onPlay(ch) }
                        .padding(horizontal = 10.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!ch.logo.isNullOrBlank()) {
                        AsyncImage(
                            model = ch.logo, contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.width(56.dp).height(34.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                    }
                    Text(
                        ch.clean, style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text("▶", color = Accent, style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        if (shown.isEmpty()) item {
            Text(
                if (find.isNotBlank()) "Ningún canal se llama así."
                else "No hay canales. Puedes poner tu propia lista M3U en Ajustes → Canales.",
                color = Muted, style = MaterialTheme.typography.bodySmall
            )
        }
    }
    }
}

/** Busca entre los canales que ya están en la app. En la tele se puede dictar. */
@Composable
private fun ChannelSearch(text: String, onChange: (String) -> Unit) {
    val ctx = LocalContext.current
    val fm = androidx.compose.ui.platform.LocalFocusManager.current
    val voice = remember {
        Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "es-ES")
            .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "¿Qué canal?")
    }
    val canTalk = remember { voice.resolveActivity(ctx.packageManager) != null }
    val talk = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let(onChange)
    }
    Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (canTalk && Tv.isTv) {
            FilledIconButton(
                onClick = { runCatching { talk.launch(voice) } },
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = Accent, contentColor = Color.White),
                modifier = Modifier.size(52.dp).tvFocusRing(androidx.compose.foundation.shape.CircleShape)
            ) { Icon(Icons.Filled.Mic, "Buscar hablando") }
            Spacer(Modifier.width(12.dp))
        }
        OutlinedTextField(
            value = text, onValueChange = onChange, placeholder = { Text("Buscar un canal") }, singleLine = true,
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            trailingIcon = {
                if (text.isNotEmpty()) IconButton(onClick = { onChange("") }) { Icon(Icons.Filled.Close, "Borrar") }
                else if (canTalk && !Tv.isTv) IconButton(onClick = { runCatching { talk.launch(voice) } }) { Icon(Icons.Filled.Mic, "Buscar hablando") }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { fm.clearFocus() }),
            modifier = Modifier.fillMaxWidth().tvLeaveField().tvFocusRing(NfShape, scale = 1f)
        )
    }
}

/** Un canal suelto de Ace Stream. Las listas enteras van en Ajustes → Canales. */
@Composable
private fun AddAceDialog(onClose: () -> Unit) {
    var link by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onClose, containerColor = Surface2, title = { Text("Añadir canal") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = link, onValueChange = { link = it; error = "" }, label = { Text("Enlace acestream://") },
                    singleLine = true, modifier = Modifier.fillMaxWidth().tvLeaveField()
                )
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, label = { Text("Nombre (opcional)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth().tvLeaveField()
                )
                if (error.isNotBlank()) Text(error, color = WarnAmber, style = MaterialTheme.typography.bodySmall)
                Text(
                    "Para una lista M3U entera: Ajustes → Canales.",
                    color = Muted, style = MaterialTheme.typography.labelSmall
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { AceStream.add(link, name)?.let { error = it } ?: onClose() },
                shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
            ) { Text("Añadir") }
        },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.tvFocusRing(NfShape)) { Text("Cancelar") } }
    )
}

/** Ajustes → Canales: los de Ace Stream añadidos de uno en uno. */
@Composable
private fun AceSettings() {
    var adding by remember { mutableStateOf(false) }
    if (adding) AddAceDialog { adding = false }
    HorizontalDivider(color = Surface2)
    Text("Canales de Ace Stream", style = MaterialTheme.typography.labelLarge)
    Text(
        "Se ven dentro de VizPlay, sin instalar nada más. Pueden tardar hasta un minuto en " +
            "arrancar, y los Premium no se abren. No salen en el perfil infantil.",
        color = Muted, style = MaterialTheme.typography.bodySmall
    )
    AceStream.list.forEach { e ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(e.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            OutlinedButton(
                onClick = { AceStream.remove(e) }, shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
            ) { Text("Quitar") }
        }
    }
    OutlinedButton(
        onClick = { adding = true }, shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
    ) { Text("Añadir canal") }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Compartir mientras lo ves", style = MaterialTheme.typography.bodyMedium)
            Text(
                if (Prefs.aceShare) "Activado: ayuda a que el canal vaya bien, pero también gasta subida."
                else "Desactivado: solo descarga.",
                color = Muted, style = MaterialTheme.typography.labelSmall
            )
        }
        Switch(
            checked = Prefs.aceShare, onCheckedChange = { Prefs.saveAceShare(it) },
            modifier = Modifier.tvFocusRing(NfShape)
        )
    }
    HorizontalDivider(color = Surface2)
}

/**
 * Cuenta y límites de Real-Debrid, leídos de su propia API (`/user` y
 * `/torrents/activeCount`).
 *
 * Los números no se estiman: dependen del plan y de los puntos de fidelidad, y
 * el de los huecos de torrent es el que explica el fallo más desconcertante —al
 * llenarse, añadir un magnet deja de funcionar sin motivo aparente—.
 */
@Composable
private fun RdAccountInfo() {
    val a = RealDebrid.info
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (a == null) {
            Text(
                if (RealDebrid.infoLoading) "Leyendo la cuenta…"
                else RealDebrid.infoError.ifBlank { "" },
                color = if (RealDebrid.infoError.isNotBlank()) WarnAmber else Muted,
                style = MaterialTheme.typography.labelSmall
            )
        } else {
            if (a.premium) {
                Text(
                    "⏳ Premium: quedan ${a.days} días" +
                        (if (a.expiration.isNotBlank()) "  ·  hasta el ${a.expiresPretty}" else ""),
                    color = if (a.days <= 7) WarnAmber else Muted,
                    style = MaterialTheme.typography.labelSmall
                )
            } else {
                Text(
                    "⚠️ Esta cuenta NO es premium: Real-Debrid no dará enlaces.",
                    color = WarnAmber, style = MaterialTheme.typography.labelSmall
                )
            }
            Text("🎟 Puntos de fidelidad: ${a.points}", color = Muted, style = MaterialTheme.typography.labelSmall)
            if (a.slotsKnown) {
                Text(
                    "📥 Torrents activos: ${a.slotsUsed} / ${a.slotsLimit}",
                    color = if (a.slotsFull) WarnAmber else Muted,
                    style = MaterialTheme.typography.labelSmall
                )
                LinearProgressIndicator(
                    progress = { (a.slotsUsed.toFloat() / a.slotsLimit).coerceIn(0f, 1f) }, color = Accent,
                    modifier = Modifier.fillMaxWidth().height(3.dp)
                )
                if (a.slotsFull) Text(
                    "Sin huecos libres: hasta que acaben o borres alguno, Real-Debrid " +
                        "rechazará los magnets nuevos. Se quitan en Biblioteca → Añadir enlace.",
                    color = WarnAmber, style = MaterialTheme.typography.labelSmall
                )
            }
            if (RealDebrid.infoError.isNotBlank()) Text(
                RealDebrid.infoError, color = WarnAmber, style = MaterialTheme.typography.labelSmall
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = { RealDebrid.refreshInfo() },
                enabled = !RealDebrid.infoLoading,
                shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
            ) { Text("Actualizar datos") }
            if (RealDebrid.infoLoading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        }
    }
}

/** Real-Debrid a mano: añadir un enlace y ver lo que hay en la cuenta. Se abre en Biblioteca. */
@Composable
fun RdScreen(onBack: () -> Unit, onPlayUrl: (String) -> Unit) {
    BackHandler { onBack() }
    LaunchedEffect(RealDebrid.configured) {
        while (true) {
            RdCloud.refresh()
            kotlinx.coroutines.delay(if (RdCloud.list.any { it.working }) 4000L else 20000L)
        }
    }
    LazyColumn(
        Modifier.fillMaxSize().then(tvEnterFocus(Unit, null)),
        contentPadding = PaddingValues(start = sideMargin(), end = sideMargin(), top = 8.dp, bottom = 24.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.tvFocusRing(RoundedCornerShape(50))) { Icon(Icons.Filled.ArrowBack, "Volver", tint = Color.White) }
                Spacer(Modifier.width(6.dp))
                Text("Real-Debrid", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(8.dp))
        }
        item { RdCloudSection(onPlayUrl) }
    }
}

/**
 * Añadir un magnet o un enlace a Real-Debrid A MANO, y ver qué está haciendo RD
 * con los torrents de la cuenta.
 *
 * Es la salida a los dos fallos habituales de los enlaces de los buscadores, que
 * no dependen de la app: que RD todavía no tenga el torrent en su caché (lo baja
 * a sus servidores, y eso tarda) o que el archivo ya se haya borrado de ella. En
 * los dos casos la solución es meter el magnet en la cuenta y esperar a que RD lo
 * tenga; desde aquí se ve el progreso real en vez de un mensaje de error.
 */
@Composable
fun RdCloudSection(onPlayUrl: (String) -> Unit) {
    val ctx = LocalContext.current
    // rememberSaveable: la sección vive en un item de la lista y se destruye al
    // salir de pantalla; el magnet pegado no se puede perder por eso.
    var input by rememberSaveable { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val list = RdCloud.list
    val listErr = RdCloud.error
    var expanded by rememberSaveable { mutableStateOf(true) }
    // Elegir archivo dentro de un pack: (archivos, ¿descargar o ver?)
    var picker by remember { mutableStateOf<Triple<RealDebrid.Torrent, List<RdResolver.Item>, Boolean>?>(null) }

    fun refresh() = RdCloud.refresh()

    /** Del archivo elegido a la URL directa, y a ver o a descargar. */
    fun useFile(t: RealDebrid.Torrent, f: RdResolver.Item, download: Boolean) {
        busy = true; msg = "Preparando el vídeo…"
        val magnet = if (t.hash.isNotBlank()) Search.buildMagnet(t.hash, t.name) else ""
        RealDebrid.open(magnet, f) { out ->
            onMain {
                busy = false
                when (out) {
                    is RdResolver.Out.Play ->
                        if (download) {
                            RdDownloads.enqueue(ctx, out.url, out.name, magnet, fileIdx = f.fileId - 1)
                            msg = "Descarga en marcha: ${out.name}"
                        } else { msg = ""; onPlayUrl(out.url) }
                    is RdResolver.Out.Wait -> msg = "Real-Debrid lo está sacando del pack: ${out.percent}%. Prueba en un momento."
                    is RdResolver.Out.Fail -> msg = out.message
                    is RdResolver.Out.Pick -> msg = "No se ha podido abrir ese archivo."
                }
            }
        }
    }

    /** Abre un torrent ya listo: si trae varios archivos, deja elegir. */
    fun openTorrent(t: RealDebrid.Torrent, download: Boolean) {
        busy = true; msg = "Mirando qué archivos tiene…"
        RealDebrid.torrentFiles(t.id) { files, err ->
            onMain {
                busy = false
                when {
                    files == null -> msg = err ?: "No se pudo leer el torrent."
                    files.size == 1 -> useFile(t, files[0], download)
                    else -> { msg = ""; picker = Triple(t, files, download) }
                }
            }
        }
    }

    /** Lo añadido a RD sale ya en la ficha: hay que olvidar la copia del motor. */
    fun addedToRd(what: String) {
        input = ""; expanded = true
        RdEngine.invalidate()
        msg = "✅ Añadido ($what). Real-Debrid lo está bajando a sus servidores; " +
            "cuando ponga «listo» ya se puede ver. Y a partir de ahora saldrá en la " +
            "ficha del título, en el buscador, como un enlace más."
        refresh()
    }

    fun add() {
        // Se limpia antes de decidir el camino: el portapapeles trae morralla (el
        // «#:~:text=…» de Chrome, el «https://» que falta) y la decisión debe
        // tomarse sobre el enlace de verdad.
        val v = Links.tidy(input)
        busy = true
        if (v.startsWith("magnet:", true)) {
            msg = "Añadiendo el magnet a Real-Debrid…"
            RealDebrid.addMagnet(v) { id, err ->
                onMain {
                    busy = false
                    if (id == null) msg = err ?: "No se pudo añadir."
                    else addedToRd("magnet")
                }
            }
        } else {
            // Enlace de hoster (1fichier, Mega…): es el "Descargador" de la web de RD
            msg = "Preparando el enlace con Real-Debrid…"
            RealDebrid.unrestrict(v) { url, name, err ->
                onMain {
                    busy = false
                    if (url == null) msg = err ?: "No se pudo preparar el enlace."
                    else {
                        RdDownloads.enqueue(ctx, url, name ?: "video")
                        input = ""; msg = "⬇ Descarga encolada: ${name ?: ""}"
                    }
                }
            }
        }
    }

    // Un magnet llegado de fuera (o de un enlace que falló) entra por aquí
    LaunchedEffect(MagnetInbox.pending) {
        MagnetInbox.pending?.let {
            input = it; expanded = true
            msg = "Pegado. Pulsa «Añadir a Real-Debrid»."
            MagnetInbox.clear()
        }
    }

    // Los huecos de torrent se miran aquí: es donde se liberan
    LaunchedEffect(RealDebrid.token, list.size) {
        if (RealDebrid.configured) RealDebrid.refreshInfo()
    }

    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Surface1)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Añadir un enlace", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (RealDebrid.configured) {
                    IconButton(onClick = { refresh() }) { Icon(Icons.Filled.Refresh, "Actualizar") }
                }
            }
            if (!RealDebrid.configured) {
                Text(
                    "Conecta Real-Debrid en Ajustes para poder añadir magnets.",
                    color = WarnAmber, style = MaterialTheme.typography.bodySmall
                )
            } else {
                Text(
                    "Pega un magnet, o desde el navegador pulsa Compartir y elige VizPlay. Luego saldrá " +
                        "como un enlace más en la ficha de su título.",
                    color = Muted, style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = input, onValueChange = { input = it },
                    label = { Text("magnet:?xt=… o un enlace de hoster") },
                    minLines = 2, maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                FlowRowSimple {
                    Button(
                        onClick = { add() }, enabled = input.isNotBlank() && !busy,
                        shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                    ) {
                        Text("Añadir a Real-Debrid")
                    }
                    OutlinedButton(shape = NfShape, modifier = Modifier.tvFocusRing(NfShape), onClick = {
                        val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                            as? android.content.ClipboardManager
                        val t = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                        if (t.isNullOrBlank()) msg = "No hay nada copiado." else { input = t; msg = "" }
                    }) { Text("Pegar") }
                    if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                }
                if (msg.isNotBlank()) Text(msg, color = Muted, style = MaterialTheme.typography.labelSmall)

                // --- Lo que hay en la cuenta de RD ---
                Spacer(Modifier.height(2.dp))
                val working = list.count { it.working }
                Row(
                    Modifier.fillMaxWidth()
                        .tvClickable(RoundedCornerShape(8.dp), scale = 1f) { expanded = !expanded }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "En tu Real-Debrid (${list.size})" + if (working > 0) " · $working en marcha" else "",
                        fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                        if (expanded) "Ocultar" else "Mostrar"
                    )
                }
                RealDebrid.info?.let { a ->
                    if (a.slotsKnown) Text(
                        "Huecos de torrent: ${a.slotsUsed} / ${a.slotsLimit}" +
                            if (a.slotsFull) " — sin huecos: borra alguno para poder añadir" else "",
                        color = if (a.slotsFull) WarnAmber else Muted,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                if (listErr.isNotBlank()) Text(listErr, color = WarnAmber, style = MaterialTheme.typography.labelSmall)
                if (expanded) {
                    if (list.isEmpty() && listErr.isBlank()) {
                        Text("No hay nada en la cuenta.", color = Muted, style = MaterialTheme.typography.labelSmall)
                    }
                    list.forEach { t ->
                        RdCloudRow(
                            t = t,
                            onPlay = { openTorrent(t, false) },
                            onDownload = { openTorrent(t, true) },
                            onDelete = {
                                RealDebrid.deleteTorrent(t.id) { err ->
                                    onMain { if (err != null) msg = err; refresh() }
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    // --- Elegir archivo cuando el torrent trae varios (packs de temporada) ---
    picker?.let { (t, files, download) ->
        AlertDialog(
            onDismissRequest = { picker = null },
            title = { Text(if (download) "¿Cuál descargo?" else "¿Cuál pongo?") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    files.forEach { f ->
                        Text(
                            f.name + if (f.bytes > 0) "   ·   ${Search.humanSize(f.bytes)}" else "",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.fillMaxWidth()
                                .tvRow(RoundedCornerShape(8.dp)) { picker = null; useFile(t, f, download) }
                                .padding(vertical = 8.dp, horizontal = 6.dp)
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { picker = null }) { Text("Cancelar") } }
        )
    }
}

/** Una línea de la lista de torrents de la cuenta de Real-Debrid. */
@Composable
private fun RdCloudRow(
    t: RealDebrid.Torrent,
    onPlay: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(t.name, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val detail = buildList {
            add(RealDebrid.statusEs(t.status))
            if (t.working && t.status != "queued") add("${t.progress}%")
            if (t.speed > 0) add("${Search.humanSize(t.speed)}/s")
            if (t.status == "downloading" && t.seeders > 0) add("${t.seeders} semillas")
            if (t.bytes > 0) add(Search.humanSize(t.bytes))
            if (t.ready && t.links > 1) add("${t.links} archivos")
        }.joinToString("  ·  ")
        Text(
            detail,
            style = MaterialTheme.typography.labelSmall,
            color = if (t.ready) OkGreen else if (t.working) Muted else WarnAmber
        )
        if (t.working && t.progress in 1..99) {
            LinearProgressIndicator(
                progress = { t.progress / 100f },
                modifier = Modifier.fillMaxWidth().height(3.dp)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (t.ready) {
                TextButton(onClick = onPlay, shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)) { Text("▶ Ver") }
                TextButton(onClick = onDownload, shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)) { Text("⬇ Descargar") }
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = onDelete, modifier = Modifier.tvFocusRing(NfShape)) {
                Icon(Icons.Filled.Delete, "Quitar de Real-Debrid", tint = Muted)
            }
        }
        HorizontalDivider(color = Color(0x22FFFFFF))
    }
}
