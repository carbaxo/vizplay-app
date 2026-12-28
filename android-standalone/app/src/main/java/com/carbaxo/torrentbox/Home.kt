package com.carbaxo.torrentbox

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts

private val main = android.os.Handler(android.os.Looper.getMainLooper())
private fun onMain(b: () -> Unit) { main.post(b) }

/** Lo que se pide al tocar algo: qué título, por qué capítulo y si ponerlo ya. */
data class OpenReq(
    val title: Tmdb.Title,
    val season: Int? = null, val episode: Int? = null,
    val autoplay: Boolean = false
)

/**
 * Lo que recuerda Inicio mientras se está en otra pantalla. Al volver de una ficha
 * tiene que estar todo igual: las filas por donde iban y, con el mando, el foco en la
 * misma carátula.
 */
class DescubrirState {
    var rows by mutableStateOf<List<Tmdb.Row>>(emptyList())
    var status by mutableStateOf("")
    var loading by mutableStateOf(Tmdb.hasKey)
    var browse by mutableStateOf<Pair<String, String>?>(null)
    val recs = mutableStateListOf<Tmdb.Title>()
    /** (tipo, infantil) cuyos catálogos ya están cargados: no se vuelven a pedir. */
    var cargadoPara: Pair<String, Boolean>? = null
    val lista = LazyListState()
    val filas = HashMap<String, LazyListState>()
    /** Última carátula con el foco del mando: "fila|título". */
    var focusKey = ""
    /** Lo que enseñaba la cabecera de la tele. */
    var hero: Tmdb.Title? = null
    /** Lo ya cargado de «Ver más», para volver de una ficha al mismo sitio. */
    var ampliada: BrowseState? = null
    fun fila(name: String) = filas.getOrPut(name) { LazyListState() }
    private val focos = HashMap<String, RowFocus>()
    /** La carátula de cada fila en la que estaba el mando. */
    fun foco(name: String) = focos.getOrPut(name) { RowFocus() }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
@Composable
fun DiscoverScreen(
    st: DescubrirState, type: String, onType: (String) -> Unit, kids: Boolean,
    onOpen: (OpenReq) -> Unit
) {
    val ctx = LocalContext.current
    // Las recomendaciones son del tipo elegido y se rehacen al ver algo nuevo
    LaunchedEffect(type, WatchStore.list.size, Sync.favorites.size) {
        if (!Tmdb.hasKey) { st.recs.clear(); return@LaunchedEffect }
        val seeds = (
            WatchStore.seeds(type) + Sync.favorites.filter { it.type == type }.map { it.tmdbId to it.type }
            ).distinctBy { it.first }.take(6)
        if (seeds.isEmpty()) { st.recs.clear(); return@LaunchedEffect }
        Tmdb.recommendations(seeds) { list ->
            onMain { st.recs.clear(); st.recs.addAll(list.filter { it.type == type }) }
        }
    }
    LaunchedEffect(type, kids) {
        if (!Tmdb.hasKey) { st.status = "Catálogos no disponibles en esta compilación."; return@LaunchedEffect }
        if (st.cargadoPara == (type to kids) && st.rows.isNotEmpty()) return@LaunchedEffect
        st.loading = true; st.status = ""; st.rows = emptyList()
        Tmdb.catalogs(type, kids) { list, err ->
            onMain {
                st.loading = false
                st.rows = list ?: emptyList()
                st.status = if (list == null) (err ?: "No se han podido cargar los catálogos.") else ""
                if (list != null) st.cargadoPara = type to kids
            }
        }
    }

    st.browse?.let { (prov, nm) ->
        val key = "$prov|$type|$kids"
        val bs = remember(key) { st.ampliada?.takeIf { it.key == key } ?: BrowseState(key).also { st.ampliada = it } }
        BrowseScreen(bs, prov, nm, type, kids, onOpen = { onOpen(OpenReq(it)) }, onBack = { st.browse = null; st.ampliada = null })
        return
    }

    val cont = WatchStore.continueWatching().filter { it.prog.type == type }
    val favs = Sync.favorites.filter { it.type == type }
        .map { Tmdb.Title(it.tmdbId, it.title, it.title, it.year, it.poster, it.rating, it.type) }
    var menu by remember { mutableStateOf<Pair<Tmdb.Title, History.Item?>?>(null) }
    menu?.let { (t, c) ->
        TitleMenu(t, c, onOpen = { onOpen(OpenReq(t, c?.season, c?.episode)) }, onClose = { menu = null })
    }

    // Lo que enseña la cabecera: en la tele, lo que tenga el foco; en el móvil, lo
    // más popular, cambiando solo.
    var hero by remember { mutableStateOf(if (Tv.isTv) st.hero else null) }
    val top = st.rows.firstOrNull()?.items.orEmpty().filter { it.backdrop != null }.take(6)
    if (!Tv.isTv) LaunchedEffect(top.map { it.tmdbId }) {
        if (top.isEmpty()) return@LaunchedEffect
        var i = 0
        while (true) { hero = top[i++ % top.size]; kotlinx.coroutines.delay(7000) }
    } else LaunchedEffect(top.firstOrNull()?.tmdbId) { if (hero == null) hero = top.firstOrNull() }

    // --- El foco del mando: al volver, donde estaba; al entrar, en lo primero ---
    val focus = rememberTvFocus()
    val rowNames = remember(cont.isNotEmpty(), st.rows) {
        if (cont.isNotEmpty()) CONT else st.rows.firstOrNull()?.name ?: ""
    }
    if (st.focusKey.isBlank() && rowNames.isNotBlank()) st.focusKey = when (rowNames) {
        CONT -> "$CONT|${cont.first().prog.titleId}"
        else -> "$rowNames|${st.rows.first().items.first().key}"
    }
    val enter = tvEnterFocus(rowNames, focus, ready = rowNames.isNotBlank())
    fun focusFor(k: String) = if (Tv.isTv && k == st.focusKey) focus else null

    val margin = sideMargin()

    @Composable
    fun PosterRow(name: String, items: List<Tmdb.Title>, more: String? = null) {
        Column(Modifier.padding(top = 14.dp)) {
            SectionTitle(name, Modifier.padding(horizontal = margin))
            LazyRow(
                Modifier.tvRowFocus(st.foco("$type|$name"), st.fila("$type|$name")),
                state = st.fila("$type|$name"),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(horizontal = margin, vertical = 10.dp)
            ) {
                items(items.size, key = { items[it].key }) { i ->
                    val t = items[i]
                    val k = "$name|${t.key}"
                    PosterCard(
                        t, Modifier.width(posterWidth()).focusRequester(st.foco("$type|$name").card(t.key)), focusFor(k),
                        onFocus = { hero = t; st.hero = t; st.focusKey = k; st.foco("$type|$name").last = t.key },
                        onLong = { menu = t to null }
                    ) { st.focusKey = k; onOpen(OpenReq(t)) }
                }
                if (more != null) item(key = "more") {
                    Box(
                        Modifier.width(posterWidth()).aspectRatio(2f / 3f).clip(NfShape).background(Surface1)
                            .tvClickable(NfShape) { st.browse = more to name },
                        contentAlignment = Alignment.Center
                    ) { Text("Ver más  ›", fontWeight = FontWeight.Bold) }
                }
            }
        }
    }

    val rowsList: @Composable (Modifier) -> Unit = { mod ->
        LazyColumn(mod, state = st.lista, contentPadding = PaddingValues(bottom = 32.dp)) {
            if (!Tv.isTv) item(key = "hero") {
                if (hero != null) Hero(hero!!) { onOpen(OpenReq(it)) }
                else if (st.loading) Box(Modifier.fillMaxWidth().height(heroHeight()).background(shimmer()))
            }
            Update.available?.let { up ->
                item(key = "update") {
                    Row(
                        Modifier.padding(horizontal = margin, vertical = 8.dp).fillMaxWidth()
                            .tvClickable(NfShape, scale = 1.01f) { Update.downloadAndInstall(ctx) }
                            .clip(NfShape).background(AccentDeep.copy(alpha = 0.35f)).padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.SystemUpdate, contentDescription = null)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text("Hay una versión nueva. Púlsala para instalarla.", fontWeight = FontWeight.Bold)
                            if (Update.status.isNotBlank()) Text(
                                Update.status, style = MaterialTheme.typography.labelSmall, color = Muted
                            )
                        }
                    }
                }
            }
            // Películas o Series: manda en TODO lo de debajo, también en lo empezado
            item(key = "filtro") {
                Column(Modifier.padding(horizontal = margin).padding(top = 10.dp)) {
                    ChipRow(listOf("movie" to "Películas", "series" to "Series"), type) {
                        st.focusKey = ""; onType(it)
                    }
                    if (st.status.isNotBlank()) Row(
                        Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(st.status, color = WarnAmber, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f, fill = false))
                        if (Tmdb.hasKey) TextButton(
                            onClick = {
                                st.loading = true; st.status = ""
                                Tmdb.catalogs(type, kids) { l, e ->
                                    onMain {
                                        st.loading = false; st.rows = l ?: emptyList(); st.status = if (l == null) e ?: "" else ""
                                        if (l != null) st.cargadoPara = type to kids
                                    }
                                }
                            },
                            modifier = Modifier.tvFocusRing()
                        ) { Text("Reintentar") }
                    }
                }
            }
            // Lo primero, lo que estabas viendo del tipo elegido arriba
            if (cont.isNotEmpty()) item(key = CONT) {
                Column(Modifier.padding(top = 10.dp)) {
                    SectionTitle(CONT, Modifier.padding(horizontal = margin))
                    LazyRow(
                        Modifier.tvRowFocus(st.foco("$type|$CONT"), st.fila("$type|$CONT")),
                        state = st.fila("$type|$CONT"),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(horizontal = margin, vertical = 10.dp)
                    ) {
                        items(cont.size, key = { cont[it].prog.titleId }) { i ->
                            val it = cont[i]
                            val p = it.prog
                            val t = Tmdb.Title(p.tmdbId, p.name, p.name, "", p.poster, 0.0, p.type)
                            val k = "$CONT|${p.titleId}"
                            ContinueCard(
                                it, Modifier.focusRequester(st.foco("$type|$CONT").card(p.titleId)), focusFor(k),
                                onFocus = { hero = t; st.hero = t; st.focusKey = k; st.foco("$type|$CONT").last = p.titleId },
                                onLong = { menu = t to it }
                            ) { st.focusKey = k; onOpen(OpenReq(t, it.season, it.episode, autoplay = true)) }
                        }
                    }
                }
            }
            if (favs.isNotEmpty()) item(key = "lista") { PosterRow("Mi lista", favs) }
            if (st.recs.isNotEmpty() && !kids) item(key = "recs") { PosterRow("Recomendado para ti", st.recs.toList()) }
            if (st.loading) items(3) { Box(Modifier.padding(start = margin)) { SkeletonRow() } }
            items(st.rows.size, key = { "$type|${st.rows[it].name}" }) { i ->
                val row = st.rows[i]
                PosterRow(row.name, row.items, Tmdb.PLATFORMS.firstOrNull { it.name == row.name }?.providers)
            }
            if (Tmdb.hasKey && !kids) item(key = "generos") {
                Column(Modifier.padding(top = 14.dp)) {
                    SectionTitle("Por género", Modifier.padding(horizontal = margin))
                    val genres = if (type == "movie") MOVIE_GENRES else TV_GENRES
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(horizontal = margin, vertical = 10.dp)
                    ) {
                        items(genres.size) { g ->
                            Text(
                                genres[g].second, fontWeight = FontWeight.Bold,
                                modifier = Modifier.tvClickable(NfShape) { st.browse = "genre:${genres[g].first}" to genres[g].second }
                                    .clip(NfShape).background(Surface2).padding(horizontal = 18.dp, vertical = 16.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    if (Tv.isTv) Column(Modifier.fillMaxSize().then(enter)) {
        // Caben enteros el selector y la primera fila: al encender no tiene que desplazarse
        TvHero(hero, Modifier.fillMaxWidth().weight(0.33f))
        rowsList(Modifier.fillMaxWidth().weight(0.67f))
    } else rowsList(Modifier.fillMaxSize())
}

private const val CONT = "Continuar viendo"

private val MOVIE_GENRES = listOf(
    28 to "Acción", 35 to "Comedia", 18 to "Drama", 27 to "Terror", 878 to "Ciencia ficción",
    16 to "Animación", 53 to "Thriller", 10749 to "Romance", 12 to "Aventura", 80 to "Crimen",
    99 to "Documental", 14 to "Fantasía"
)
private val TV_GENRES = listOf(
    10759 to "Acción y aventura", 35 to "Comedia", 18 to "Drama", 16 to "Animación", 80 to "Crimen",
    9648 to "Misterio", 10765 to "Ciencia ficción", 99 to "Documental", 10751 to "Familia"
)

@Composable
private fun heroHeight() = when {
    androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 600 -> 340.dp
    else -> 250.dp
}

/** Cabecera del móvil: lo más popular, con un fundido entre uno y otro. */
@Composable
private fun Hero(t: Tmdb.Title, onOpen: (Tmdb.Title) -> Unit) {
    Crossfade(t, animationSpec = tween(700), label = "hero") { x ->
        Box(Modifier.fillMaxWidth().height(heroHeight()).tvClickable(NfShape, scale = 1f) { onOpen(x) }) {
            FadeImage(x.backdrop, null, Modifier.fillMaxSize())
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(0f to Color(0x33141414), 0.45f to Color.Transparent, 1f to Bg)
                )
            )
            Column(Modifier.align(Alignment.BottomStart).padding(horizontal = sideMargin(), vertical = 10.dp)) {
                Text(x.title, style = MaterialTheme.typography.headlineMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Meta(x)
            }
        }
    }
}

@Composable
private fun Meta(t: Tmdb.Title, extra: String = "") {
    Text(
        listOfNotNull(
            if (t.type == "series") "Serie" else "Película", t.year.ifBlank { null },
            if (t.rating > 0) "★ ${t.rating}" else null, extra.ifBlank { null }
        ).joinToString("  ·  "),
        style = MaterialTheme.typography.bodySmall, color = Muted, modifier = Modifier.padding(top = 3.dp)
    )
}

/**
 * Cabecera de la tele: cuenta qué es lo que tiene el foco del mando. Así se sabe de
 * qué va cada carátula sin tener que abrirla.
 */
@Composable
private fun TvHero(t: Tmdb.Title?, modifier: Modifier) {
    // Lo de «Continuar viendo» no trae sinopsis ni fondo: se piden, con un respiro
    // para no lanzar una petición por cada carátula por la que se pasa
    var full by remember { mutableStateOf<Tmdb.Title?>(null) }
    LaunchedEffect(t?.key) {
        full = t
        if (t == null || t.backdrop != null) return@LaunchedEffect
        kotlinx.coroutines.delay(300)
        Tmdb.detail(t.type, t.tmdbId) { d, _ ->
            if (d != null) onMain {
                if (full?.key == t.key) full = t.copy(
                    year = d.year, rating = d.rating, overview = d.overview, backdrop = d.backdrop
                )
            }
        }
    }
    Crossfade(full, modifier, animationSpec = tween(350), label = "tvhero") { x ->
        Box(Modifier.fillMaxSize()) {
            if (x?.backdrop != null) FadeImage(
                x.backdrop, null, Modifier.fillMaxHeight().fillMaxWidth(0.62f).align(Alignment.CenterEnd)
            )
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Bg, 0.4f to Bg, 0.75f to Color.Transparent)))
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.6f to Color.Transparent, 1f to Bg)))
            if (x != null) Column(Modifier.align(Alignment.CenterStart).fillMaxWidth(0.52f).padding(start = sideMargin())) {
                Text(x.title, style = MaterialTheme.typography.headlineMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Meta(x)
                if (x.overview.isNotBlank()) Text(
                    x.overview, style = MaterialTheme.typography.bodySmall, color = Color(0xFFD6D6D6),
                    maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

// ----------------------------------------------------------------------
//  Rejilla (una plataforma o un género)
// ----------------------------------------------------------------------

@Composable
private fun gridCells() = GridCells.Adaptive(posterWidth() - 8.dp)

class BrowseState(val key: String) {
    val items = mutableStateListOf<Tmdb.Title>()
    var page = 0
    var loading by mutableStateOf(false)
    var end by mutableStateOf(false)
    val grid = androidx.compose.foundation.lazy.grid.LazyGridState()
}

@Composable
fun BrowseScreen(
    st: BrowseState, provider: String, name: String, type: String, kids: Boolean,
    onOpen: (Tmdb.Title) -> Unit, onBack: () -> Unit
) {
    val items = st.items
    val grid = st.grid
    val focus = rememberTvFocus()

    fun loadNext() {
        if (st.loading || st.end) return
        st.loading = true
        val genreId = provider.substringAfter("genre:", "").toIntOrNull()
        Tmdb.discover(type, if (genreId == null) provider else null, genreId, st.page + 1, kids) { list, _ ->
            onMain {
                st.loading = false
                if (list.isNullOrEmpty()) st.end = true
                else { st.page++; val have = items.map { it.key }.toSet(); items.addAll(list.filter { it.key !in have }) }
            }
        }
    }
    LaunchedEffect(st) { if (items.isEmpty()) loadNext() }
    val wantedKey = remember(items.isNotEmpty()) {
        (items.firstOrNull { it.key == TvVuelta.key } ?: items.firstOrNull())?.key
    }
    val enter = tvEnterFocus(Unit, focus, ready = items.isNotEmpty())
    // Al acercarse al final se piden más, sin tener que pulsar nada
    val near by remember { derivedStateOf { (grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) > items.size - 12 } }
    LaunchedEffect(near, items.size) { if (near && items.isNotEmpty()) loadNext() }
    BackHandler { onBack() }

    var menu by remember { mutableStateOf<Tmdb.Title?>(null) }
    menu?.let { t -> TitleMenu(t, null, onOpen = { onOpen(t) }, onClose = { menu = null }) }

    Column(Modifier.fillMaxSize().then(enter)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = sideMargin() - 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack, modifier = Modifier.tvFocusRing()) { Icon(Icons.Filled.ArrowBack, "Volver") }
            Text(name, style = MaterialTheme.typography.titleLarge)
        }
        LazyVerticalGrid(
            columns = gridCells(), state = grid,
            contentPadding = PaddingValues(start = sideMargin(), end = sideMargin(), top = 6.dp, bottom = 32.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(items.size, key = { items[it].key }) { i ->
                PosterCard(
                    items[i], Modifier.fillMaxWidth(), focus = if (items[i].key == wantedKey) focus else null, showTitle = true,
                    onLong = { menu = items[i] }
                ) { onOpen(items[i]) }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                    if (st.loading) CircularProgressIndicator(color = Accent, modifier = Modifier.size(28.dp))
                    else if (st.end) Text("No hay más", color = Muted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

// ----------------------------------------------------------------------
//  Buscar
// ----------------------------------------------------------------------

class BuscarState {
    var query by mutableStateOf("")
    /** "" = todo, "movie" o "series". */
    var type by mutableStateOf("")
    var results by mutableStateOf<List<Tmdb.Title>>(emptyList())
    var status by mutableStateOf("")
    /** Texto al que corresponden los resultados: al volver no se busca otra vez. */
    var done = ""
}

/** Baja o sube con el mando desde un campo de texto, que si no se queda atrapado. */
@Composable
fun Modifier.tvLeaveField(): Modifier {
    val fm = LocalFocusManager.current
    return if (!Tv.isTv) this else onPreviewKeyEvent { e ->
        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        when (e.key) {
            Key.DirectionDown -> fm.moveFocus(FocusDirection.Down)
            Key.DirectionUp -> fm.moveFocus(FocusDirection.Up)
            else -> false
        }
    }
}

@Composable
fun SearchScreen(st: BuscarState, onOpen: (OpenReq) -> Unit) {
    val ctx = LocalContext.current
    val fm = LocalFocusManager.current
    // Se busca mientras se escribe, esperando a que se pare un momento
    LaunchedEffect(st.query) {
        val q = st.query.trim()
        if (q.length < 2) { st.results = emptyList(); st.status = ""; st.done = ""; return@LaunchedEffect }
        if (q == st.done || !Tmdb.hasKey) return@LaunchedEffect
        kotlinx.coroutines.delay(350)
        st.status = "Buscando…"
        Tmdb.searchAll(q) { list, err ->
            onMain {
                if (st.query.trim() != q) return@onMain
                st.results = list ?: emptyList()
                st.done = if (list != null) q else ""
                st.status = when { list == null -> err ?: "Error de red."; list.isEmpty() -> "No hay nada con ese nombre."; else -> "" }
            }
        }
    }
    // Dictar: con el mando de una tele, escribir es lo más lento que hay
    val voice = remember {
        android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "es-ES")
            .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "¿Qué quieres ver?")
    }
    val canTalk = remember { voice.resolveActivity(ctx.packageManager) != null }
    val talk = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { st.query = it }
    }
    var menu by remember { mutableStateOf<Tmdb.Title?>(null) }
    menu?.let { t -> TitleMenu(t, null, onOpen = { onOpen(OpenReq(t)) }, onClose = { menu = null }) }
    val field = rememberTvFocus()
    // De vuelta de una ficha, en la carátula que se abrió; si no, en el buscador
    val back = rememberTvFocus()
    val returning = remember { st.results.any { it.key == TvVuelta.key } }
    val enter = tvEnterFocus(Unit, if (returning) back else field)

    fun open(t: Tmdb.Title) { Prefs.addRecentSearch(st.query); onOpen(OpenReq(t)) }

    val m = sideMargin()
    Column(Modifier.fillMaxSize().then(enter)) {
        Row(Modifier.padding(horizontal = m, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (canTalk && Tv.isTv) {
                FilledIconButton(
                    onClick = { runCatching { talk.launch(voice) } },
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = Accent, contentColor = Color.White),
                    modifier = Modifier.size(52.dp).tvFocusRing(androidx.compose.foundation.shape.CircleShape, focusRequester = field)
                ) { Icon(Icons.Filled.Mic, "Buscar hablando") }
                Spacer(Modifier.width(12.dp))
            }
            OutlinedTextField(
                value = st.query, onValueChange = { st.query = it },
                placeholder = { Text("Películas y series") }, singleLine = true,
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = {
                    if (st.query.isNotEmpty()) IconButton(onClick = { st.query = "" }) { Icon(Icons.Filled.Close, "Borrar") }
                    else if (canTalk && !Tv.isTv) IconButton(onClick = { runCatching { talk.launch(voice) } }) { Icon(Icons.Filled.Mic, "Buscar hablando") }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { Prefs.addRecentSearch(st.query); fm.clearFocus() }),
                modifier = Modifier.fillMaxWidth().tvLeaveField()
                    .then(if (canTalk && Tv.isTv) Modifier else Modifier.tvFocusRing(NfShape, scale = 1f, focusRequester = field))
            )
        }
        if (st.query.isBlank()) {
            if (Prefs.recentSearches.isNotEmpty()) Column(Modifier.padding(horizontal = m)) {
                SectionTitle("Búsquedas recientes", Modifier.padding(vertical = 8.dp))
                Prefs.recentSearches.forEach { q -> MenuRow(Icons.Filled.History, q) { st.query = q } }
            } else Text(
                "Escribe el nombre de una película o una serie.", color = Muted,
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = m, vertical = 8.dp)
            )
            return
        }
        if (st.results.isNotEmpty()) ChipRow(
            listOf("" to "Todo", "movie" to "Películas", "series" to "Series"), st.type,
            Modifier.padding(horizontal = m)
        ) { st.type = it }
        if (st.status.isNotBlank()) Text(st.status, color = Muted, modifier = Modifier.padding(horizontal = m, vertical = 8.dp))
        val shown = st.results.filter { st.type.isBlank() || it.type == st.type }
        LazyVerticalGrid(
            columns = gridCells(),
            contentPadding = PaddingValues(start = m, end = m, top = 10.dp, bottom = 32.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(shown.size, key = { shown[it].key }) { i ->
                PosterCard(
                    shown[i], Modifier.fillMaxWidth(), focus = if (returning && shown[i].key == TvVuelta.key) back else null,
                    showTitle = true, onLong = { menu = shown[i] }
                ) { open(shown[i]) }
            }
        }
    }
}

// ----------------------------------------------------------------------
//  Mi biblioteca
// ----------------------------------------------------------------------

/** Lo guardado, lo empezado y lo visto: el historial, que antes no se podía mirar. */
@Composable
fun LibraryScreen(onOpen: (OpenReq) -> Unit, onPlayUrl: (String) -> Unit) {
    // Añadir enlaces a mano y lo que hay en Real-Debrid: es otra forma de guardar cosas
    var adding by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(MagnetInbox.pending) { if (MagnetInbox.pending != null) adding = true }
    if (adding) { RdScreen(onBack = { adding = false }, onPlayUrl = onPlayUrl); return }

    var tab by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("lista") }
    var type by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    val m = sideMargin()
    val all = History.titles(WatchStore.list.toList())
    val items: List<Tmdb.Title> = when (tab) {
        "lista" -> Sync.favorites.map { Tmdb.Title(it.tmdbId, it.title, it.title, it.year, it.poster, it.rating, it.type) }
        "curso" -> all.filter { it.inProgress }.map { it.toTitle() }
        else -> all.filter { it.watched }.map { it.toTitle() }
    }.filter { type.isBlank() || it.type == type }.distinctBy { it.key }
    var menu by remember { mutableStateOf<Tmdb.Title?>(null) }
    menu?.let { t -> TitleMenu(t, null, onOpen = { onOpen(OpenReq(t)) }, onClose = { menu = null }) }

    val back = rememberTvFocus()
    val returning = remember { items.any { it.key == TvVuelta.key } }
    val enter = tvEnterFocus(Unit, if (returning) back else null)

    Column(Modifier.fillMaxSize().then(enter)) {
        Row(Modifier.padding(start = m, end = m - 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Mi biblioteca", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = { adding = true }, shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                Text("Añadir enlace")
            }
        }
        ChipRow(
            listOf("lista" to "Mi lista", "curso" to "Empezado", "visto" to "Visto"), tab,
            Modifier.padding(horizontal = m)
        ) { tab = it }
        ChipRow(
            listOf("" to "Todo", "movie" to "Películas", "series" to "Series"), type,
            Modifier.padding(horizontal = m)
        ) { type = it }
        if (items.isEmpty()) Text(
            when (tab) {
                "lista" -> if (Sync.email == null) "Entra con tu cuenta en Ajustes para tener tu lista en todos tus aparatos."
                    else "Todavía no has guardado nada. Mantén pulsada una carátula para añadirla."
                "curso" -> "No tienes nada a medias."
                else -> "Aquí saldrá lo que vayas viendo."
            },
            color = Muted, modifier = Modifier.padding(horizontal = m, vertical = 16.dp)
        )
        LazyVerticalGrid(
            columns = gridCells(),
            contentPadding = PaddingValues(start = m, end = m, top = 10.dp, bottom = 32.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(items.size, key = { items[it].key }) { i ->
                val t = items[i]
                PosterCard(
                    t, Modifier.fillMaxWidth(), focus = if (returning && t.key == TvVuelta.key) back else null,
                    showTitle = true, onLong = { menu = t }
                ) { onOpen(OpenReq(t)) }
            }
        }
    }
}

private fun History.Prog.toTitle() = Tmdb.Title(tmdbId, name, name, "", poster, 0.0, type)
