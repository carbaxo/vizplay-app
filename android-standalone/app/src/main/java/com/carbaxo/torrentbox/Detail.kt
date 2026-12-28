package com.carbaxo.torrentbox

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

private val main = android.os.Handler(android.os.Looper.getMainLooper())
private fun onMain(b: () -> Unit) { main.post(b) }

/** «1:02:45» o «43:10». */
fun clock(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** Lo que está pasando mientras se prepara un vídeo. */
private data class Prep(
    val msg: String,
    val download: Boolean = false,
    val error: String? = null,
    /** Enlace del fallo: para poder mandarlo a la cuenta de Real-Debrid a mano. */
    val magnet: String = "",
    /** Real-Debrid lo está bajando: se puede dejar y mirar el progreso en Descargas. */
    val atRd: Boolean = false
)

/** Los enlaces de una película o de UN capítulo. */
private class FoundLinks(val season: Int?, val episode: Int?, val label: String) {
    var list by mutableStateOf<List<Search.Result>>(emptyList())
    var loading by mutableStateOf(true)
    var errors by mutableStateOf<List<String>>(emptyList())
}

/**
 * La ficha.
 *
 * El centro es UN botón grande: «Reproducir» o «Reanudar». Encuentra solo la mejor
 * versión y la pone. Elegir enlace a mano sigue estando, pero ya no es un paso
 * obligatorio para ver algo.
 */
@Composable
fun DetailScreen(
    req: OpenReq,
    onBack: () -> Unit,
    onPlayUrl: (String, PlayCtx) -> Unit,
    onOpenDownloads: () -> Unit
) {
    val title = req.title
    val ctx = LocalContext.current
    val series = title.type == "series"

    var dt by remember { mutableStateOf<Tmdb.Detail?>(null) }
    var netError by remember { mutableStateOf("") }
    var imdb by remember { mutableStateOf<String?>(null) }
    var imdbReady by remember { mutableStateOf(false) }
    var trailer by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }

    // Por qué capítulo va: el que se ha pedido, el siguiente al último visto o el 1
    val nextUp = WatchStore.continueWatching().firstOrNull { it.prog.titleId == "series:${title.tmdbId}" }
    val last = WatchStore.lastEpisodeOf(title.tmdbId)
    val season0 = req.season ?: nextUp?.season ?: last?.season
    val episode0 = req.episode ?: nextUp?.episode ?: last?.episode
    var season by remember { mutableStateOf(season0) }
    var episodes by remember { mutableStateOf<List<Tmdb.Episode>>(emptyList()) }

    // Capítulo del botón grande
    val playS = if (series) nextUp?.season ?: season0 ?: dt?.seasons?.firstOrNull()?.season ?: 1 else null
    val playE = if (series) nextUp?.episode ?: episode0 ?: 1 else null

    LaunchedEffect(title.key, retry) {
        netError = ""
        Tmdb.detail(title.type, title.tmdbId) { d, err ->
            onMain {
                dt = d
                if (d == null) netError = err ?: "No se ha podido cargar la ficha."
                else if (series && d.seasons.none { it.season == season }) season = d.seasons.firstOrNull()?.season
            }
        }
        Tmdb.imdbId(title.type, title.tmdbId) { id -> onMain { imdb = id; imdbReady = true } }
        Tmdb.trailer(title.type, title.tmdbId) { k -> onMain { trailer = k } }
    }
    LaunchedEffect(season, retry) {
        val s = season ?: return@LaunchedEffect
        episodes = emptyList()
        if (series) Tmdb.episodes(title.tmdbId, s) { l, _ -> onMain { if (season == s) episodes = l ?: emptyList() } }
    }
    LaunchedEffect(RealDebrid.token) { RealDebrid.refreshCached(); if (RealDebrid.configured) Speed.ensure() }

    /** Lo que dura, para saber cuánta conexión pide cada enlace. */
    fun minutes(s: Int?, e: Int?) =
        if (!series) dt?.runtime ?: 0
        else episodes.firstOrNull { season == s && it.episode == e }?.runtime ?: 0

    fun playCtx(s: Int?, e: Int?) = PlayCtx(
        title.tmdbId, title.type, s ?: -1, e ?: -1, dt?.title?.ifBlank { null } ?: title.title,
        title.poster ?: dt?.poster, WatchStore.resumeMs(title.tmdbId, title.type, s, e),
        query = dt?.originalTitle ?: title.originalTitle
    )

    // ------------------------------------------------------------------
    //  Buscar enlaces
    // ------------------------------------------------------------------
    var links by remember { mutableStateOf<FoundLinks?>(null) }
    var panel by remember { mutableStateOf(false) }
    val stop = remember { arrayOf<() -> Unit>({}) }

    fun find(s: Int?, e: Int?): FoundLinks {
        links?.let { if (it.season == s && it.episode == e && (it.loading || it.list.isNotEmpty())) return it }
        stop[0]()
        val l = FoundLinks(s, e, if (e != null) "T$s E$e" else "")
        links = l
        stop[0] = Sources.search(title.type, title.title, imdb, s, e) { list, done, errs ->
            l.list = list; l.loading = !done; l.errors = errs
        }
        return l
    }
    // En una película se buscan ya: cuando se le da al botón, están
    LaunchedEffect(imdbReady) { if (imdbReady && !series) find(null, null) }

    // ------------------------------------------------------------------
    //  Reproducir
    // ------------------------------------------------------------------
    var prep by remember { mutableStateOf<Prep?>(null) }
    val cancel = remember { arrayOf<() -> Unit>({}) }
    /** Capítulos entre los que elegir cuando el pack no lo deja claro. */
    var pick by remember { mutableStateOf<Triple<Search.Result, List<RdResolver.Item>, Boolean>?>(null) }
    DisposableEffect(Unit) { onDispose { stop[0](); cancel[0]() } }

    fun ready(url: String, name: String, r: Search.Result, s: Int?, e: Int?, download: Boolean) {
        prep = null
        val c = playCtx(s, e).withSource(r)
        if (download) {
            // Se queda en la ficha: el propio botón va diciendo cuánto lleva
            RdDownloads.enqueue(ctx, url, name, r.magnet, c, r.fileIdx)
            panel = false
            Toast.makeText(ctx, "Descargando. Lo tienes en Descargas.", Toast.LENGTH_SHORT).show()
        } else {
            Sources.remember(History.titleIdOf(title.tmdbId, title.type, s), r)
            panel = false
            onPlayUrl(url, c)
        }
    }

    /**
     * El botón grande: que se vea, sin preguntar nada. Con [download], lo mismo pero
     * guardándolo: elige el enlace igual.
     */
    fun autoPlay(s: Int?, e: Int?, download: Boolean = false) {
        cancel[0]()
        // Ya descargado: no se gasta internet. Enviando a la tele no, que tendría que
        // salir del móvil y el enlace de Real-Debrid va mejor.
        val job = Downloads.find(title.tmdbId, title.type, s, e)?.takeIf { it.done }
        if (!download && job != null && !CastManager.connected && Downloads.uriFor(ctx, job) != null) {
            playDownloaded(ctx, job, onPlayUrl)
            return
        }
        prep = Prep("Buscando la mejor versión…")
        val have = links?.takeIf { it.season == s && it.episode == e && !it.loading }?.list
        cancel[0] = Sources.autoPlay(
            title.type, title.title, title.tmdbId, imdb, s, e, have, minutes(s, e), measure = !download,
            onStatus = { if (prep != null) prep = Prep(it, download) }
        ) { url, r, err ->
            if (prep == null) return@autoPlay
            if (url != null && r != null) ready(url, r.name, r, s, e, download)
            else { prep = Prep("", error = err ?: if (download) "No se ha podido descargar." else "No se ha podido poner."); if (RealDebrid.configured) find(s, e) }
        }
    }

    /** Un enlace elegido a mano. Si Real-Debrid no lo tiene, se espera a que lo baje. */
    fun use(r: Search.Result, s: Int?, e: Int?, download: Boolean, attempt: Int = 0) {
        if (attempt == 0) { cancel[0](); prep = Prep(if (download) "Preparando la descarga…" else "Preparando el vídeo…", download) }
        RealDebrid.resolve(r.magnet, r.fileIdx, s, e) { out ->
            onMain {
                if (prep == null) return@onMain      // cancelado
                when (out) {
                    is RdResolver.Out.Play -> ready(out.url, out.name, r, s, e, download)
                    is RdResolver.Out.Pick -> { prep = null; pick = Triple(r, out.files, download) }
                    is RdResolver.Out.Fail -> prep = Prep("", download, out.message, r.magnet)
                    is RdResolver.Out.Wait ->
                        if (attempt < 30) {
                            prep = Prep(
                                "Real-Debrid no lo tenía y lo está bajando: ${out.percent}%. " +
                                    "Se pondrá solo al terminar." +
                                    if (r.seeders == 0) "\n\nEste enlace no dice cuánta gente lo comparte: si no avanza, prueba otro." else "",
                                download, atRd = true
                            )
                            main.postDelayed({ if (prep != null) use(r, s, e, download, attempt + 1) }, 4000)
                        } else prep = Prep("", download, "Real-Debrid sigue bajándolo (${out.percent}%). Está en tu cuenta: mira en Descargas cómo va.")
                }
            }
        }
    }

    /** Un archivo elegido dentro de un pack: cuenta como SU capítulo, no como el abierto. */
    fun usePicked(r: Search.Result, item: RdResolver.Item, download: Boolean) {
        pick = null
        prep = Prep("Preparando el vídeo…", download)
        val ep = if (series) Search.episodeOf(item.name.substringAfterLast('/')) else null
        RealDebrid.open(r.magnet, item) { out ->
            onMain {
                if (prep == null) return@onMain
                when (out) {
                    is RdResolver.Out.Play -> ready(
                        out.url, out.name, r.copy(fileIdx = item.fileId - 1),
                        ep?.first ?: links?.season, ep?.second ?: links?.episode, download
                    )
                    is RdResolver.Out.Wait -> {
                        prep = Prep("Real-Debrid lo está sacando del pack: ${out.percent}%", download, atRd = true)
                        main.postDelayed({ if (prep != null) usePicked(r, item, download) }, 4000)
                    }
                    is RdResolver.Out.Fail -> prep = Prep("", download, out.message, r.magnet)
                    is RdResolver.Out.Pick -> prep = Prep("", download, "No se ha podido abrir ese archivo.")
                }
            }
        }
    }

    // Desde «Continuar viendo» se pone directamente
    var auto by remember { mutableStateOf(req.autoplay) }
    LaunchedEffect(imdbReady) {
        if (auto && imdbReady) { auto = false; autoPlay(req.season, req.episode) }
    }

    // ------------------------------------------------------------------
    //  Ventanas
    // ------------------------------------------------------------------
    prep?.let { p ->
        PrepDialog(
            p,
            onClose = { cancel[0](); prep = null },
            onLinks = if (p.error != null && !p.download && !panel && RealDebrid.configured) ({ prep = null; panel = true }) else null,
            onDownloads = { prep = null; onOpenDownloads() },
            onRetryRd = if (p.magnet.isNotBlank() && p.error != RdResolver.COMPRESSED) ({
                if (p.error?.contains("copyright") == true) {
                    val err = TorrentApp.open(ctx, p.magnet)
                    prep = err?.let { p.copy(error = it) }
                } else { MagnetInbox.offer(p.magnet); prep = null; onOpenDownloads() }
            }) else null
        )
    }
    pick?.let { (r, files, download) ->
        PickDialog(title, files, onClose = { pick = null }) { usePicked(r, it, download) }
    }
    /** Descargar un capítulo, o ir a verlo si ya está en ello. */
    fun downloadEp(ep: Tmdb.Episode) {
        val s = season ?: 1
        if (Downloads.find(title.tmdbId, title.type, s, ep.episode) == null) autoPlay(s, ep.episode, download = true)
        else onOpenDownloads()
    }
    var epMenu by remember { mutableStateOf<Tmdb.Episode?>(null) }
    epMenu?.let { ep ->
        val s = season ?: 1
        EpisodeMenu(
            title, s, ep, onClose = { epMenu = null },
            onLinks = { epMenu = null; find(s, ep.episode); panel = true },
            onPlay = { epMenu = null; autoPlay(s, ep.episode) },
            onDownload = { epMenu = null; downloadEp(ep) }
        )
    }
    links?.let { l ->
        if (panel) LinksPanel(
            title.title + (if (l.label.isNotBlank()) " · ${l.label}" else ""), l.list, l.loading, l.errors, minutes(l.season, l.episode), playCtx(l.season, l.episode).lastHash(),
            onClose = { panel = false },
            onReload = { links = null; find(l.season, l.episode) },
            onDownload = { use(it, l.season, l.episode, true) }
        ) { use(it, l.season, l.episode, false) }
    }

    // ------------------------------------------------------------------
    //  Piezas
    // ------------------------------------------------------------------
    BackHandler { onBack() }
    val playFocus = rememberTvFocus()
    LaunchedEffect(Unit) { if (Tv.isTv) { kotlinx.coroutines.delay(350); runCatching { playFocus.requestFocus() } } }

    val resume = WatchStore.resumeMs(title.tmdbId, title.type, playS, playE)
    val prog = WatchStore.progressFor(History.keyOf(title.tmdbId, title.type, playS, playE))

    val buttons: @Composable () -> Unit = {
        Column(Modifier.widthIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { autoPlay(playS, playE) }, shape = NfShape,
                contentPadding = PaddingValues(horizontal = 22.dp, vertical = 13.dp),
                modifier = Modifier.fillMaxWidth().tvFocusRing(NfShape, scale = 1.04f, focusRequester = playFocus)
            ) {
                Icon(if (CastManager.connected) Icons.Filled.Cast else Icons.Filled.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    (if (resume > 0) "Reanudar" else "Reproducir") +
                        (if (series) " T$playS E$playE" else "") +
                        (if (resume > 0) "  ·  ${clock(resume)}" else ""),
                    style = MaterialTheme.typography.titleSmall, maxLines = 1
                )
            }
            if (resume > 0 && prog != null) LinearProgressIndicator(
                progress = { prog.fraction }, color = Accent, trackColor = Surface2,
                modifier = Modifier.fillMaxWidth().height(3.dp)
            )
            Speed.sample?.let { s ->
                Text(
                    "Tu internet: ${SpeedRules.text(s.mbps)}  ·  irá bien hasta ${SpeedRules.best(s.mbps)}",
                    style = MaterialTheme.typography.labelSmall, color = Muted
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!series) {
                    val job = Downloads.find(title.tmdbId, "movie", null, null)
                    SmallAction(null, downloadText(job), Modifier.weight(1f), mark = { DownloadMark(job, "Descargar") }) {
                        if (job == null) autoPlay(null, null, download = true) else onOpenDownloads()
                    }
                    val n = links?.list?.size ?: 0
                    SmallAction(Icons.Filled.List, if (n > 0) "Enlaces ($n)" else "Enlaces", Modifier.weight(1f)) { find(null, null); panel = true }
                    val seen = WatchStore.isWatched(title.tmdbId, "movie", null, null)
                    SmallAction(if (seen) Icons.Filled.CheckCircle else Icons.Filled.Visibility, if (seen) "Vista" else "Marcar vista", Modifier.weight(1f)) {
                        if (seen) WatchStore.forget(title.tmdbId, "movie", null, null)
                        else WatchStore.markWatched(title.tmdbId, "movie", null, null, title.title, title.poster)
                    }
                }
                if (Sync.activeProfile != null) {
                    val fav = Sync.isFav("tmdb:${title.tmdbId}")
                    SmallAction(if (fav) Icons.Filled.Check else Icons.Filled.Add, "Mi lista", Modifier.weight(1f)) {
                        Sync.toggleFavorite(dt?.let { title.copy(title = it.title, year = it.year, poster = title.poster ?: it.poster, rating = it.rating) } ?: title)
                    }
                }
                trailer?.let { k ->
                    SmallAction(Icons.Filled.Movie, "Tráiler", Modifier.weight(1f)) {
                        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube:$k"))) }
                            .onFailure { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$k"))) } }
                    }
                }
            }
        }
    }

    val heading: @Composable () -> Unit = {
        Text(dt?.title?.ifBlank { null } ?: title.title, style = MaterialTheme.typography.headlineMedium)
        Text(
            listOfNotNull(
                (dt?.year ?: title.year).ifBlank { null },
                (dt?.rating ?: title.rating).takeIf { it > 0 }?.let { "★ $it" },
                dt?.runtime?.takeIf { it > 0 }?.let { "${it / 60} h ${it % 60} min" },
                dt?.seasons?.size?.takeIf { it > 0 }?.let { if (it == 1) "1 temporada" else "$it temporadas" },
                dt?.genres?.joinToString(", ")?.ifBlank { null }
            ).joinToString("  ·  "),
            style = MaterialTheme.typography.bodySmall, color = Muted
        )
    }
    val overview: @Composable () -> Unit = {
        val txt = dt?.overview.orEmpty().ifBlank { title.overview }
        if (txt.isNotBlank()) {
            var open by remember { mutableStateOf(false) }
            var cut by remember(txt) { mutableStateOf(false) }
            Text(
                txt, style = MaterialTheme.typography.bodyMedium, color = Color(0xFFD6D6D6),
                maxLines = if (open) Int.MAX_VALUE else if (Tv.isTv) 5 else 3, overflow = TextOverflow.Ellipsis,
                onTextLayout = { if (!open) cut = it.hasVisualOverflow },
                modifier = Modifier.animateContentSize()
                    .then(if (cut || open) Modifier.tvRow(NfShape) { open = !open } else Modifier)
            )
        }
        if (netError.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(netError, color = WarnAmber, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { retry++ }, modifier = Modifier.tvFocusRing()) { Text("Reintentar") }
        }
        if (!RealDebrid.configured) Text(
            "Para ver algo hay que conectar Real-Debrid en Ajustes.", color = WarnAmber,
            style = MaterialTheme.typography.bodySmall
        )
    }

    // Capítulos: una fila de temporadas y la lista. LazyColumn y no una columna
    // entera: hay series con 300 capítulos.
    val epState = rememberLazyListState()
    LaunchedEffect(episodes) {
        val i = episodes.indexOfFirst { it.episode == playE }
        // Que se abra por donde vas, sin bajar a buscarlo
        if (i > 1 && season == playS && Tv.isTv) epState.scrollToItem(i)
    }
    var askSeason by remember { mutableStateOf(false) }
    val missing = episodes.filter { !it.upcoming && Downloads.find(title.tmdbId, "series", season, it.episode) == null }
    if (askSeason) SeasonDialog(
        season ?: 1, missing, missing.filter { !WatchStore.isWatched(title.tmdbId, "series", season, it.episode) },
        onClose = { askSeason = false }
    ) { l ->
        askSeason = false
        val s = season ?: 1
        SeasonDownload.start(ctx, title, imdb, s, l, { playCtx(s, it).copy(resumeMs = 0) }) { failed ->
            if (failed.isNotEmpty()) Toast.makeText(
                ctx, "Sin enlace para " + (if (failed.size == 1) "el capítulo " else "los capítulos ") + failed.joinToString(", ") + ".", Toast.LENGTH_LONG
            ).show()
        }
    }

    @Composable
    fun SeasonButton(m: PaddingValues) {
        if (episodes.none { !it.upcoming }) return
        val st = SeasonDownload.state
        val mine = st?.takeIf { it.tmdbId == title.tmdbId && it.season == season }
        TextButton(
            onClick = {
                when {
                    mine != null -> SeasonDownload.stop()
                    missing.isEmpty() -> onOpenDownloads()
                    !RealDebrid.configured -> prep = Prep("", error = "Conecta Real-Debrid en Ajustes para poder descargar.")
                    else -> askSeason = true
                }
            },
            enabled = st == null || mine != null, shape = NfShape, modifier = Modifier.padding(m).tvFocusRing(NfShape)
        ) {
            if (mine != null) CircularProgressIndicator(
                progress = { (mine.found + mine.failed.size).toFloat() / mine.total }, color = Accent, strokeWidth = 2.dp, modifier = Modifier.size(18.dp)
            ) else Icon(if (missing.isEmpty()) Icons.Filled.DownloadDone else Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                when {
                    mine != null -> mine.text + "  ·  Parar"
                    missing.isEmpty() -> "Temporada $season en Descargas"
                    else -> "Descargar temporada $season"
                }
            )
        }
    }

    @Composable
    fun Seasons(m: PaddingValues) {
        val list = dt?.seasons.orEmpty()
        if (list.size > 1) {
            val st = rememberLazyListState()
            LaunchedEffect(list.size) { st.scrollToItem(list.indexOfFirst { it.season == season }.coerceAtLeast(0)) }
            LazyRow(state = st, horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = m) {
                items(list.size) { i ->
                    val s = list[i]
                    val total = s.episodes
                    val seen = (1..total).count { WatchStore.isWatched(title.tmdbId, "series", s.season, it) }
                    FilterChip(
                        selected = season == s.season, onClick = { season = s.season },
                        label = { Text("Temporada ${s.season}" + if (seen >= total) "  ✓" else "") },
                        shape = RoundedCornerShape(20.dp),
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Color.White, selectedLabelColor = Color.Black),
                        modifier = Modifier.tvFocusRing(RoundedCornerShape(20.dp))
                    )
                }
            }
        }
    }

    // ------------------------------------------------------------------
    //  Tele: la ficha a la izquierda y los capítulos a la derecha
    // ------------------------------------------------------------------
    val back = dt?.backdrop ?: title.backdrop
    if (Tv.isTv) Box(Modifier.fillMaxSize().background(Bg)) {
        if (back != null) FadeImage(back, null, Modifier.fillMaxHeight().fillMaxWidth(0.75f).align(Alignment.CenterEnd))
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Bg, 0.3f to Bg, 0.65f to Color(if (series) 0xE6141414 else 0x33141414), 1f to Color(if (series) 0xE6141414 else 0x33141414))))
        Row(Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 22.dp), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
            Column(
                Modifier.weight(if (series) 0.44f else 0.6f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
            ) { heading(); overview(); buttons() }
            if (series) Column(Modifier.weight(0.56f).fillMaxHeight()) {
                Seasons(PaddingValues(vertical = 6.dp, horizontal = 6.dp))
                SeasonButton(PaddingValues(horizontal = 6.dp))
                LazyColumn(state = epState, contentPadding = PaddingValues(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (episodes.isEmpty()) items(5) { Box(Modifier.fillMaxWidth().height(70.dp).clip(NfShape).background(shimmer())) }
                    items(episodes.size, key = { episodes[it].episode }) { i ->
                        val ep = episodes[i]
                        EpisodeRow(title, season ?: 1, ep, onMenu = { epMenu = ep }, onDownload = { downloadEp(ep) }) { autoPlay(season, ep.episode) }
                    }
                }
            } else Spacer(Modifier.weight(0.4f))
        }
    } else LazyColumn(Modifier.fillMaxSize().background(Bg), contentPadding = PaddingValues(bottom = 32.dp)) {
        item {
            Box {
                FadeImage(back ?: title.poster, null, Modifier.fillMaxWidth().aspectRatio(if (sideMargin() > 20.dp) 2.4f else 1.6f))
                Box(Modifier.matchParentSize().background(Brush.verticalGradient(0f to Color(0x66141414), 0.4f to Color.Transparent, 1f to Bg)))
                IconButton(onClick = onBack, modifier = Modifier.padding(6.dp)) { Icon(Icons.Filled.ArrowBack, "Volver", tint = Color.White) }
                Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) { CastIconButton() }
            }
        }
        item {
            Column(Modifier.padding(horizontal = sideMargin()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                heading(); buttons(); overview()
            }
        }
        if (series) {
            item { Spacer(Modifier.height(14.dp)); Seasons(PaddingValues(horizontal = sideMargin())); SeasonButton(PaddingValues(horizontal = sideMargin() - 12.dp)) }
            if (episodes.isEmpty()) items(4) {
                Box(Modifier.padding(horizontal = sideMargin(), vertical = 5.dp).fillMaxWidth().height(74.dp).clip(NfShape).background(shimmer()))
            }
            items(episodes.size, key = { "e${episodes[it].episode}" }) { i ->
                val ep = episodes[i]
                Box(Modifier.padding(horizontal = sideMargin() - 6.dp, vertical = 3.dp)) {
                    EpisodeRow(title, season ?: 1, ep, onMenu = { epMenu = ep }, onDownload = { downloadEp(ep) }) { autoPlay(season, ep.episode) }
                }
            }
        }
    }
}

/** Cómo va la descarga, en una palabra. */
private fun downloadText(j: Downloads.Job?): String = when {
    j == null -> "Descargar"
    j.done -> "Descargada"
    j.paused -> "En pausa"
    j.failed -> "Parada"
    j.state == Downloads.QUEUED -> "En cola"
    else -> "${(j.pct * 100).toInt()} %"
}
private fun downloadIcon(j: Downloads.Job?): ImageVector = when {
    j == null -> Icons.Filled.Download
    j.done -> Icons.Filled.DownloadDone
    j.paused || j.failed -> Icons.Filled.Pause
    else -> Icons.Filled.Downloading
}

/** La flecha de descargar; mientras baja, un anillo que se va llenando, como en Spotify. */
@Composable
private fun DownloadMark(j: Downloads.Job?, what: String) {
    Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
        if (j != null && !j.done) {
            CircularProgressIndicator(progress = { 1f }, color = Color(0x40FFFFFF), strokeWidth = 2.dp, modifier = Modifier.fillMaxSize())
            CircularProgressIndicator(progress = { j.pct }, color = Accent, strokeWidth = 2.dp, modifier = Modifier.fillMaxSize())
            Icon(if (j.paused || j.failed) Icons.Filled.Pause else Icons.Filled.ArrowDownward, downloadText(j), tint = Color.White, modifier = Modifier.size(12.dp))
        } else Icon(if (j == null) Icons.Filled.Download else Icons.Filled.CheckCircle, if (j == null) what else "Descargada", tint = Color.White)
    }
}

/** Qué capítulos de la temporada se bajan. */
@Composable
private fun SeasonDialog(
    season: Int, all: List<Tmdb.Episode>, unseen: List<Tmdb.Episode>, onClose: () -> Unit, onGo: (List<Tmdb.Episode>) -> Unit
) {
    val first = rememberTvFocus()
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(150); runCatching { first.requestFocus() } }
    fun n(l: List<Tmdb.Episode>) = if (l.size == 1) "1 capítulo" else "${l.size} capítulos"
    AlertDialog(
        onDismissRequest = onClose, containerColor = Surface2,
        title = { Text("Descargar la temporada $season") },
        text = {
            Column {
                Text("Se elige el mejor enlace de cada capítulo y bajan de dos en dos.", color = Muted, modifier = Modifier.padding(bottom = 8.dp))
                if (unseen.isNotEmpty() && unseen.size < all.size)
                    MenuRow(Icons.Filled.Visibility, "Solo lo que no he visto (${n(unseen)})", first) { onGo(unseen) }
                MenuRow(Icons.Filled.Download, "Todo lo que falta (${n(all)})", if (unseen.isEmpty() || unseen.size == all.size) first else null) { onGo(all) }
            }
        },
        confirmButton = { TextButton(onClick = onClose, modifier = Modifier.tvFocusRing()) { Text("Cancelar") } }
    )
}

/** Botón pequeño con icono y texto debajo. */
@Composable
private fun SmallAction(
    icon: ImageVector?, text: String, modifier: Modifier = Modifier, mark: @Composable () -> Unit = {}, onClick: () -> Unit
) {
    Column(
        modifier.tvRow(NfShape, onClick = onClick).padding(vertical = 8.dp, horizontal = 1.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (icon != null) Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp)) else mark()
        Text(
            text, style = MaterialTheme.typography.labelSmall, color = Muted, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp)
        )
    }
}

/** Un capítulo. Pulsar lo pone; mantener pulsado (o los tres puntos) abre su menú. */
@Composable
private fun EpisodeRow(title: Tmdb.Title, season: Int, ep: Tmdb.Episode, onMenu: () -> Unit, onDownload: () -> Unit, onPlay: () -> Unit) {
    val prog = WatchStore.progressFor(History.keyOf(title.tmdbId, "series", season, ep.episode))
    val seen = prog?.watched == true
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f)
                .tvClickableLong(NfShape, scale = 1.02f, onLongClick = onMenu) { if (ep.upcoming) onMenu() else onPlay() }
                .padding(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.width(if (Tv.isTv) 112.dp else 124.dp).aspectRatio(16f / 9f).clip(NfShape)) {
                FadeImage(ep.still, null, Modifier.fillMaxSize())
                if (seen) Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.CheckCircle, "Visto", tint = Color.White, modifier = Modifier.size(24.dp))
                }
                if (prog?.inProgress == true && prog.fraction > 0f) {
                    Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(Color(0x66FFFFFF)))
                    Box(Modifier.align(Alignment.BottomStart).fillMaxWidth(prog.fraction).height(3.dp).background(Accent))
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "${ep.episode}. ${ep.name}", style = MaterialTheme.typography.titleSmall,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, color = if (seen) Muted else Color.White
                )
                val job = Downloads.find(title.tmdbId, "series", season, ep.episode)
                if (job != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(downloadIcon(job), contentDescription = null, tint = Muted, modifier = Modifier.size(14.dp))
                    Text(
                        if (job.done) "Descargado" else downloadText(job), style = MaterialTheme.typography.labelSmall,
                        color = Muted, modifier = Modifier.padding(start = 4.dp)
                    )
                }
                Text(
                    when {
                        ep.upcoming -> "Se estrena el " + ep.airDate.split("-").reversed().joinToString("/")
                        prog?.inProgress == true -> minutesLeft(prog).let { if (it.isBlank()) "A medias" else "Quedan $it" }
                        ep.runtime > 0 -> "${ep.runtime} min"
                        else -> ""
                    },
                    style = MaterialTheme.typography.labelSmall, color = if (prog?.inProgress == true) Color.White else Muted
                )
                if (ep.overview.isNotBlank() && !seen) Text(
                    ep.overview, style = MaterialTheme.typography.labelSmall, color = Muted,
                    maxLines = 2, overflow = TextOverflow.Ellipsis
                )
            }
        }
        // Con el mando está en el menú: una parada menos por capítulo
        if (!Tv.isTv && !ep.upcoming) IconButton(onClick = onDownload, modifier = Modifier.size(40.dp)) {
            DownloadMark(Downloads.find(title.tmdbId, "series", season, ep.episode), "Descargar el capítulo ${ep.episode}")
        }
        IconButton(onClick = onMenu, modifier = Modifier.tvFocusRing(RoundedCornerShape(50))) {
            Icon(Icons.Filled.MoreVert, "Más opciones del capítulo ${ep.episode}", tint = Muted)
        }
    }
}

@Composable
private fun EpisodeMenu(
    title: Tmdb.Title, season: Int, ep: Tmdb.Episode,
    onClose: () -> Unit, onLinks: () -> Unit, onPlay: () -> Unit, onDownload: () -> Unit
) {
    val first = rememberTvFocus()
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(150); runCatching { first.requestFocus() } }
    val seen = WatchStore.isWatched(title.tmdbId, "series", season, ep.episode)
    AlertDialog(
        onDismissRequest = onClose, containerColor = Surface2,
        title = { Text("T$season E${ep.episode} · ${ep.name}", maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                MenuRow(Icons.Filled.PlayArrow, "Reproducir", first, onPlay)
                val job = Downloads.find(title.tmdbId, "series", season, ep.episode)
                if (!ep.upcoming) MenuRow(downloadIcon(job), if (job == null) "Descargar" else "${downloadText(job)} (ver en Descargas)", onClick = onDownload)
                MenuRow(Icons.Filled.List, "Elegir enlace", onClick = onLinks)
                MenuRow(Icons.Filled.Visibility, if (seen) "Marcar como no visto" else "Marcar como visto") {
                    if (seen) WatchStore.forget(title.tmdbId, "series", season, ep.episode)
                    else WatchStore.markWatched(title.tmdbId, "series", season, ep.episode, title.title, title.poster)
                    onClose()
                }
                if (!seen && ep.episode > 1) MenuRow(Icons.Filled.DoneAll, "Marcar vistos hasta aquí") {
                    WatchStore.markUpTo(title.tmdbId, season, ep.episode, title.title, title.poster)
                    onClose()
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose, modifier = Modifier.tvFocusRing()) { Text("Cerrar") } }
    )
}

@Composable
private fun PrepDialog(
    p: Prep, onClose: () -> Unit, onLinks: (() -> Unit)?, onDownloads: () -> Unit, onRetryRd: (() -> Unit)?
) {
    AlertDialog(
        onDismissRequest = onClose, containerColor = Surface2,
        title = if (p.error != null) ({ Text("No se ha podido") }) else null,
        text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (p.error == null) {
                    CircularProgressIndicator(Modifier.size(30.dp), color = Accent, strokeWidth = 3.dp)
                    Spacer(Modifier.width(18.dp))
                }
                Text(p.error ?: p.msg, style = MaterialTheme.typography.bodyLarge, color = Color.White, modifier = Modifier.animateContentSize())
            }
        },
        confirmButton = {
            if (onLinks != null) Button(onClick = onLinks, shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)) { Text("Elegir enlace") }
            else TextButton(onClick = onClose, modifier = Modifier.tvFocusRing()) { Text(if (p.error != null) "Cerrar" else "Cancelar") }
        },
        dismissButton = {
            when {
                p.atRd -> TextButton(onClick = onDownloads, modifier = Modifier.tvFocusRing()) { Text("Ver progreso") }
                p.error?.contains("copyright") == true && onRetryRd != null ->
                    TextButton(onClick = onRetryRd, modifier = Modifier.tvFocusRing()) { Text("Abrir en app de torrents") }
                p.error != null && onRetryRd != null ->
                    TextButton(onClick = onRetryRd, modifier = Modifier.tvFocusRing()) { Text("Añadirlo a Real-Debrid") }
                onLinks != null -> TextButton(onClick = onClose, modifier = Modifier.tvFocusRing()) { Text("Cerrar") }
            }
        }
    )
}

/** Lista de archivos de un pack, con lo ya visto marcado. */
@Composable
private fun PickDialog(title: Tmdb.Title, files: List<RdResolver.Item>, onClose: () -> Unit, onPick: (RdResolver.Item) -> Unit) {
    val first = rememberTvFocus()
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(150); runCatching { first.requestFocus() } }
    AlertDialog(
        onDismissRequest = onClose, containerColor = Surface2,
        title = { Text(if (title.type == "series") "¿Qué capítulo?" else "¿Cuál quieres ver?") },
        text = {
            LazyColumn(Modifier.heightIn(max = 380.dp)) {
                items(files.size) { i ->
                    val f = files[i]
                    val name = f.name.substringAfterLast('/')
                    val ep = if (title.type == "series") Search.episodeOf(name) else null
                    val seen = ep != null && WatchStore.isWatched(title.tmdbId, "series", ep.first, ep.second)
                    MenuRow(
                        if (seen) Icons.Filled.CheckCircle else Icons.Filled.PlayArrow,
                        (if (ep != null) "T${ep.first} E${ep.second}  ·  " else "") + name, if (i == 0) first else null
                    ) { onPick(f) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose, modifier = Modifier.tvFocusRing()) { Text("Cerrar") } }
    )
}

/** Un filtro que se despliega: una sola parada para el mando en vez de una por opción. */
@Composable
private fun <T> FilterMenu(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        AssistChip(
            onClick = { open = true },
            label = { Text(options.firstOrNull { it.first == selected }?.second ?: "") },
            trailingIcon = { Icon(Icons.Filled.ArrowDropDown, contentDescription = null) },
            shape = RoundedCornerShape(20.dp), modifier = Modifier.tvFocusRing(RoundedCornerShape(20.dp))
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (v, l) ->
                DropdownMenuItem(
                    text = { Text(l, fontWeight = if (v == selected) FontWeight.Bold else FontWeight.Normal) },
                    onClick = { open = false; onSelect(v) }
                )
            }
        }
    }
}

/**
 * Todos los enlaces, a pantalla completa. Una línea por enlace con lo que decide
 * (calidad, idioma, tamaño, si sale al instante): pulsar lo pone.
 */
@Composable
private fun LinksPanel(
    heading: String, all: List<Search.Result>, loading: Boolean, errors: List<String>, minutes: Int, current: String?,
    onClose: () -> Unit, onReload: () -> Unit, onDownload: ((Search.Result) -> Unit)?, onPlay: (Search.Result) -> Unit
) {
    var lang by remember { mutableStateOf("mine") }
    var quality by remember { mutableStateOf("all") }
    val engine = Prefs.engine
    val cached = RealDebrid.cachedHashes
    // Lo de tu cuenta sale siempre, elijas el motor que elijas; y lo que no dice su
    // idioma no se esconde nunca, porque se adivina por el nombre y falla a menudo.
    val byEngine = all.filter { it.fromEngine(engine) || it.engine.contains(Search.ENGINE_RD) }
    val byLang = when (lang) {
        "all" -> byEngine
        "mine" -> byEngine.filter { it.lang == null || it.lang == "multi" || it.lang in Prefs.languageOrder }
        else -> byEngine.filter { it.lang == lang }
    }
    val shown = byLang.filter { quality == "all" || it.quality == quality }
        .sortedBy { if (it.pack) 1 else 0 }.sortedByDescending { it.infoHash in cached }

    val first = remember { FocusRequester() }
    LaunchedEffect(shown.isNotEmpty()) {
        if (Tv.isTv && shown.isNotEmpty()) { kotlinx.coroutines.delay(200); runCatching { first.requestFocus() } }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Bg).padding(horizontal = if (Tv.isTv) 32.dp else 10.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose, modifier = Modifier.tvFocusRing()) { Icon(Icons.Filled.ArrowBack, "Volver") }
                Text(heading, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (loading) CircularProgressIndicator(Modifier.size(22.dp), color = Accent, strokeWidth = 2.dp)
                else IconButton(onClick = onReload, modifier = Modifier.tvFocusRing()) { Icon(Icons.Filled.Refresh, "Buscar otra vez") }
            }
            Row(Modifier.padding(horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterMenu(
                    listOf("mine" to "Mis idiomas", "all" to "Todos los idiomas") +
                        byEngine.mapNotNull { it.lang }.distinct().map { it to "${Lang.flag(it)} ${Lang.label(it)}" }, lang
                ) { lang = it }
                FilterMenu(
                    listOf("all" to "Calidad") + (Search.QUALITIES + Search.QUALITY_OTHER)
                        .filter { q -> byEngine.any { it.quality == q } }
                        .map { it to if (it == Search.QUALITY_OTHER) "Otras" else it }, quality
                ) { quality = it }
                FilterMenu(
                    listOfNotNull(
                        Search.ENGINE_ALL, Search.ENGINE_EXTRA.takeIf { ExtraAddon.configured },
                        Search.ENGINE_PEERFLIX, Search.ENGINE_TORRENTIO
                    ).map { it to if (it == Search.ENGINE_ALL) "Buscador" else Search.engineName(it) }, engine
                ) { Prefs.selectEngine(it) }
            }
            AnimatedVisibility(shown.isEmpty()) {
                Text(
                    when {
                        loading -> "Buscando enlaces…"
                        all.isEmpty() -> errors.joinToString("\n").ifBlank { "No se han encontrado enlaces." }
                        else -> "Con estos filtros no queda ninguno. Prueba «Todos los idiomas»."
                    },
                    color = if (loading) Muted else WarnAmber, modifier = Modifier.padding(14.dp)
                )
            }
            LazyColumn(contentPadding = PaddingValues(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(shown.size, key = { "${shown[it].dedupKey}|$it" }) { i ->
                    LinkRow(
                        shown[i], shown[i].infoHash in cached, minutes, shown[i].infoHash == current,
                        if (i == 0) first else null, onDownload?.let { d -> { d(shown[i]) } }
                    ) { onPlay(shown[i]) }
                }
            }
        }
    }
}

@Composable
private fun LinkRow(r: Search.Result, instant: Boolean, minutes: Int, current: Boolean, focus: FocusRequester?, onDownload: (() -> Unit)?, onPlay: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(NfShape).background(Surface1), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).tvRow(NfShape, focusRequester = focus, onClick = onPlay).padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.width(62.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(if (r.quality == Search.QUALITY_OTHER) "–" else r.quality, fontWeight = FontWeight.Black, style = MaterialTheme.typography.titleSmall)
                Text(Lang.flag(r.lang), style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(r.name, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(
                        if (r.sizeBytes > 0) Search.humanSize(r.sizeBytes) else null,
                        // «0 semillas» no es que esté muerto: es que el buscador no lo dice
                        if (r.seeders > 0) "${r.seeders} compartiendo" else null,
                        if (r.pack) "pack" else null, r.engineLabel.ifBlank { null }
                    ).joinToString("  ·  "),
                    style = MaterialTheme.typography.labelSmall, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                if (current) Text("El último que has visto", color = Color.White, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                val speed = Speed.sample?.mbps
                if (speed != null && !SpeedRules.fits(SpeedRules.need(r, minutes), speed)) Text(
                    "Puede pararse con tu internet", color = WarnAmber, style = MaterialTheme.typography.labelSmall
                )
                if (instant) Text("⚡ Al instante", color = OkGreen, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
            }
        }
        if (onDownload != null) IconButton(onClick = onDownload, modifier = Modifier.tvFocusRing(RoundedCornerShape(50))) {
            Icon(Icons.Filled.Download, "Descargar", tint = Muted)
        }
    }
}

private fun PlayCtx.lastHash(): String? =
    Sources.last(History.titleIdOf(tmdbId, type, season.takeIf { it > 0 }))?.hash

/**
 * Cambiar de enlace con algo ya puesto, aquí o en la tele: busca los de ESE capítulo,
 * se elige uno y [onUrl] lo pone por donde iba.
 *
 * @param minutes lo que dura lo que se está viendo; 0 = no se sabe.
 */
@Composable
fun ChangeLink(c: PlayCtx, minutes: Int, onClose: () -> Unit, onUrl: (String, PlayCtx) -> Unit) {
    val s = c.season.takeIf { it > 0 }
    val e = c.episode.takeIf { it > 0 }
    val links = remember { FoundLinks(s, e, if (e != null) "T$s E$e" else "") }
    val current = remember { c.lastHash() }
    var retry by remember { mutableIntStateOf(0) }
    var prep by remember { mutableStateOf<Prep?>(null) }
    val alive = remember { booleanArrayOf(true) }
    DisposableEffect(retry) {
        links.loading = true
        var on = true
        var stop: () -> Unit = {}
        RealDebrid.refreshCached()
        Tmdb.imdbId(c.type, c.tmdbId) { id ->
            onMain {
                if (on) stop = Sources.search(c.type, c.name, id, s, e) { list, done, errs ->
                    links.list = list; links.loading = !done; links.errors = errs
                }
            }
        }
        onDispose { on = false; stop() }
    }
    DisposableEffect(Unit) { onDispose { alive[0] = false } }

    prep?.let { p -> PrepDialog(p, onClose = { prep = null }, onLinks = null, onDownloads = {}, onRetryRd = null) }
    LinksPanel(
        "Cambiar de enlace" + (if (e != null) " · T$s E$e" else ""), links.list, links.loading, links.errors,
        minutes, current, onClose = onClose, onReload = { retry++ }, onDownload = null
    ) { r ->
        val mine = Prep("Cambiando de enlace…")
        prep = mine
        RealDebrid.resolve(r.magnet, r.fileIdx, s, e, quick = true) { out ->
            onMain {
                if (!alive[0] || prep !== mine) return@onMain     // cancelado
                when (out) {
                    is RdResolver.Out.Play -> {
                        Sources.remember(History.titleIdOf(c.tmdbId, c.type, s), r)
                        onUrl(out.url, c.withSource(r))
                    }
                    is RdResolver.Out.Wait -> prep = Prep("", error = "Real-Debrid todavía no tiene ese. Prueba otro: los que ponen «Al instante» salen seguro.")
                    is RdResolver.Out.Pick -> prep = Prep("", error = "Ese trae varios vídeos y no está claro cuál es. Prueba otro.")
                    is RdResolver.Out.Fail -> prep = Prep("", error = out.message)
                }
            }
        }
    }
}
