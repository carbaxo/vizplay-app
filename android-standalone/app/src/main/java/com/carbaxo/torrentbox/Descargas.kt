package com.carbaxo.torrentbox

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun Downloads.Job.s() = ctx.season.takeIf { it > 0 }
private fun Downloads.Job.e() = ctx.episode.takeIf { it > 0 }
private fun going(j: Downloads.Job) = j.running || j.state == Downloads.QUEUED
private fun Downloads.Job.prog() = if (ctx.tmdbId > 0) WatchStore.progressFor(History.keyOf(ctx.tmdbId, ctx.type, s(), e())) else null
private fun Downloads.Job.seen() = prog()?.let { it.watched && !it.inProgress } == true
private fun Downloads.Job.asTitle() = Tmdb.Title(ctx.tmdbId, ctx.name, ctx.query.ifBlank { ctx.name }, "", ctx.poster, 0.0, ctx.type)

/** Pone un vídeo descargado, por donde ibas y contando como visto. */
fun playDownloaded(ctx: android.content.Context, j: Downloads.Job, onPlay: (String, PlayCtx) -> Unit) {
    val url = Downloads.uriFor(ctx, j)
    if (url == null) {
        Toast.makeText(ctx, "El vídeo ya no está en el aparato. Bórralo de la lista y descárgalo otra vez.", Toast.LENGTH_LONG).show()
        return
    }
    val c = j.ctx
    onPlay(url, if (c.tmdbId > 0) c.copy(resumeMs = WatchStore.resumeMs(c.tmdbId, c.type, j.s(), j.e())) else PlayCtx(name = DownloadRules.title(j)))
}

/** El icono de Descargas de la barra, con cuántas hay en marcha. */
@Composable
fun DownloadsIcon(content: @Composable () -> Unit) {
    val n = Downloads.list.count { it.running || it.state == Downloads.QUEUED }
    if (n == 0) content()
    else BadgedBox(badge = { Badge(containerColor = Accent, contentColor = Color.White) { Text("$n") } }) { content() }
}

/**
 * Descargas. Arriba lo que está bajando, con cuánto le queda; debajo lo que ya se puede ver
 * sin internet, con su carátula y separado en series y películas. Los capítulos de una
 * serie van juntos en su propia pantalla.
 */
@Composable
fun DownloadsScreen(onPlay: (String, PlayCtx) -> Unit, onOpen: (OpenReq) -> Unit, onBrowse: () -> Unit) {
    val ctx = LocalContext.current
    var openSeries by rememberSaveable { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf<String?>(null) }
    var cleaning by remember { mutableStateOf(false) }
    // Al volver de otra vista o borrar algo, el foco del mando se queda sin sitio
    var moved by remember { mutableIntStateOf(0) }

    // Mientras se mira, al día: lo que otra app deje en la carpeta y lo que haga Real-Debrid
    LaunchedEffect(RealDebrid.configured) {
        while (true) {
            RdCloud.refresh()
            Covers.fill()
            kotlinx.coroutines.delay(if (RdCloud.list.any { it.working }) 4000L else 20000L)
        }
    }

    val all = Downloads.list
    val groups = DownloadRules.groups(all)

    menu?.let { id ->
        val j = all.firstOrNull { it.id == id }
        if (j == null) menu = null
        else JobMenu(
            j, onClose = { menu = null }, onDeleted = { moved++ },
            onPlay = { playDownloaded(ctx, j, onPlay) },
            onOpen = if (j.ctx.tmdbId > 0) ({ onOpen(OpenReq(j.asTitle(), j.s(), j.e())) }) else null
        )
    }
    val seen = all.filter { it.done && it.seen() }
    if (cleaning) ConfirmDelete(
        if (seen.size == 1) "¿Borrar lo que ya has visto?" else "¿Borrar los ${seen.size} vídeos que ya has visto?",
        "Se liberan ${Search.humanSize(seen.sumOf { it.total })}. Podrás descargarlos otra vez.",
        onClose = { cleaning = false }
    ) { seen.forEach { Downloads.remove(ctx, it.id) }; cleaning = false; moved++ }

    val series = groups.firstOrNull { it.key == openSeries }
    if (series != null) {
        SeriesDownloads(
            series, moved, onBack = { openSeries = null; moved++ }, onMenu = { menu = it.id },
            onOpen = if (series.first.ctx.tmdbId > 0) ({ onOpen(OpenReq(series.first.asTitle())) }) else null
        ) { j -> playDownloaded(ctx, j, onPlay) }
        return
    }

    val gap = if (Tv.isTv) 12.dp else 10.dp
    val enter = tvEnterFocus(moved, null, ready = moved > 0)
    LazyVerticalGrid(
        columns = GridCells.Adaptive(posterWidth() - 8.dp),
        modifier = Modifier.fillMaxSize().then(enter),
        contentPadding = PaddingValues(start = sideMargin(), end = sideMargin(), top = 12.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(gap), verticalArrangement = Arrangement.spacedBy(gap)
    ) {
        fun full(key: String, c: @Composable () -> Unit) = item(key = key, span = { GridItemSpan(maxLineSpan) }) { c() }

        full("cabecera") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Descargas", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Space(all.sumOf { it.bytes })
                }
                if (seen.isNotEmpty()) TextButton(
                    onClick = { cleaning = true }, shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                ) { Text("Borrar vistas (${seen.size})", color = Muted) }
            }
        }
        // Lo que Real-Debrid está preparando todavía no baja, pero hay que saber que va
        val working = RdCloud.list.filter { it.working }
        val active = groups.filter { it.active.isNotEmpty() }
        val season = SeasonDownload.state
        if (active.isNotEmpty() || working.isNotEmpty() || season != null) {
            full("t-activas") { SectionTitle("Descargando", Modifier.padding(top = 8.dp)) }
            if (active.isNotEmpty() && RdDownloads.dataSaverBlocks(ctx)) full("ahorro") {
                Text(
                    "El «Ahorro de datos» de Android puede tener parada la descarga con datos móviles. " +
                        "Conéctate a una wifi o deja fuera a VizPlay en los ajustes de Android.",
                    color = WarnAmber, style = MaterialTheme.typography.bodySmall
                )
            }
            if (season != null) full("temporada") {
                InfoCard("${season.name}  ·  Temporada ${season.season}", season.found.toFloat() / season.total, season.text)
            }
            active.forEach { g ->
                full("a-${g.key}") {
                    val l = g.active
                    // Varios capítulos a la vez son una línea: dentro se ve cada uno
                    if (l.size > 1) {
                        val total = l.sumOf { it.total }
                        JobRow(
                            g.first, DownloadRules.title(g.first),
                            "Bajando ${countText(l.size)}" + if (l.none { going(it) }) "  ·  en pausa" else "",
                            bar = if (total > 0) l.map { it.pct }.average().toFloat() else 0f, dim = l.none { going(it) },
                            icon = Icons.Filled.KeyboardArrowRight, iconText = "Ver capítulos", onMenu = null
                        ) { openSeries = g.key; moved++ }
                    } else ActiveRow(l[0], DownloadRules.label(l[0]), onMenu = { menu = l[0].id })
                }
            }
            working.forEach { t ->
                full("rd-${t.id}") {
                    InfoCard(
                        DownloadRules.cleanName(t.name), t.progress / 100f,
                        "Real-Debrid lo está preparando  ·  ${t.progress} %. Cuando acabe, búscalo y dale a ver o descargar."
                    )
                }
            }
        }
        val ready = groups.filter { it.done.isNotEmpty() }
        if (ready.isNotEmpty() && Tv.isTv) full("pista") {
            Text("Mantén pulsado OK sobre una carátula para borrarla o ver su ficha", style = MaterialTheme.typography.labelSmall, color = Muted)
        }
        for ((kind, name) in listOf(
            DownloadRules.Kind.SERIES to "Series", DownloadRules.Kind.MOVIE to "Películas", DownloadRules.Kind.OTHER to "Otros vídeos"
        )) {
            val l = ready.filter { it.kind == kind }
            if (l.isEmpty()) continue
            full("t-$name") { SectionTitle(name, Modifier.padding(top = 8.dp)) }
            l.forEach { g ->
                item(key = g.key) {
                    ReadyCard(g, onMenu = if (g.series) null else ({ menu = g.first.id })) {
                        when {
                            g.series -> { openSeries = g.key; moved++ }
                            g.first.broken -> menu = g.first.id
                            else -> playDownloaded(ctx, g.first, onPlay)
                        }
                    }
                }
            }
        }
        if (all.isEmpty() && working.isEmpty() && season == null) full("vacio") {
            Column(
                Modifier.fillMaxWidth().padding(vertical = if (Tv.isTv) 50.dp else 90.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(Icons.Filled.Download, contentDescription = null, tint = Color(0xFF5A5A5A), modifier = Modifier.size(64.dp))
                Text("Películas y series para ver sin internet", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                Text(
                    "Abre una película o una serie y pulsa «Descargar». Aparecerá aquí.",
                    style = MaterialTheme.typography.bodyMedium, color = Muted, textAlign = TextAlign.Center
                )
                Button(onClick = onBrowse, shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)) { Text("Buscar algo que descargar") }
            }
        }
    }
}

/** Los capítulos descargados (y los que están bajando) de una serie. */
@Composable
private fun SeriesDownloads(
    g: DownloadRules.Group, moved: Int, onBack: () -> Unit, onMenu: (Downloads.Job) -> Unit,
    onOpen: (() -> Unit)?, onPlay: (Downloads.Job) -> Unit
) {
    BackHandler { onBack() }
    var deleting by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    if (deleting) ConfirmDelete(
        "¿Borrar toda la serie?", "Se borran ${countText(g.jobs.size)} y se liberan ${Search.humanSize(g.jobs.sumOf { it.bytes })}.",
        onClose = { deleting = false }
    ) { deleting = false; g.jobs.forEach { Downloads.remove(ctx, it.id) }; onBack() }

    val first = rememberTvFocus()
    val bySeason = g.jobs.groupBy { DownloadRules.number(it)?.first ?: 0 }
    LazyColumn(
        Modifier.fillMaxSize().then(tvEnterFocus(moved, first)),
        contentPadding = PaddingValues(start = sideMargin(), end = sideMargin(), top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.tvFocusRing(RoundedCornerShape(50))) { Icon(Icons.Filled.ArrowBack, "Volver", tint = Color.White) }
                Spacer(Modifier.width(8.dp))
                FadeImage(g.first.ctx.poster, null, Modifier.width(84.dp).aspectRatio(2f / 3f).clip(NfShape))
                Column(Modifier.weight(1f).padding(start = 14.dp)) {
                    Text(DownloadRules.title(g.first), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(countText(g.jobs.size) + "  ·  " + Search.humanSize(g.jobs.sumOf { it.bytes }), style = MaterialTheme.typography.bodySmall, color = Muted)
                    Row {
                        if (onOpen != null) TextButton(onClick = onOpen, shape = NfShape, contentPadding = PaddingValues(end = 12.dp), modifier = Modifier.tvFocusRing(NfShape)) { Text("Ver ficha") }
                        TextButton(onClick = { deleting = true }, shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)) { Text("Borrar todo", color = Muted) }
                    }
                }
            }
        }
        bySeason.forEach { (s, l) ->
            if (s > 0) item(key = "t$s") { SectionTitle("Temporada $s", Modifier.padding(top = 8.dp)) }
            items(l.size, key = { l[it].id }) { i ->
                val j = l[i]
                val name = DownloadRules.number(j)?.let { "Capítulo ${it.second}" } ?: DownloadRules.cleanName(j.name)
                val p = j.prog()
                Box(if (j.id == g.first.id) Modifier.focusRequester(first).focusGroup() else Modifier) {
                if (!j.done) ActiveRow(j, name, poster = false, onMenu = { onMenu(j) })
                else JobRow(
                    j, name,
                    listOf(
                        when {
                            j.broken -> ""
                            p?.inProgress == true -> minutesLeft(p).let { if (it.isBlank()) "A medias" else "Quedan $it" }
                            p?.watched == true -> "✓ Visto"
                            else -> ""
                        }, DownloadRules.status(j)
                    ).filter { it.isNotBlank() }.joinToString("  ·  "),
                    bar = p?.takeIf { it.inProgress }?.fraction, warn = j.broken, poster = false,
                    icon = Icons.Filled.PlayArrow, iconText = "Ver", onMenu = { onMenu(j) }
                ) { if (j.broken) onMenu(j) else onPlay(j) }
                }
            }
        }
    }
}

private fun countText(n: Int) = if (n == 1) "1 capítulo" else "$n capítulos"

/** Algo que va avanzando y con lo que no hay nada que hacer. */
@Composable
private fun InfoCard(title: String, f: Float, text: String) {
    Column(Modifier.fillMaxWidth().clip(NfShape).background(Surface1).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Bar(f)
        Text(text, style = MaterialTheme.typography.labelMedium, color = Muted)
    }
}

/** Una descarga en marcha o parada: pulsarla la pausa o la continúa. */
@Composable
private fun ActiveRow(j: Downloads.Job, title: String, poster: Boolean = true, onMenu: () -> Unit) {
    val ctx = LocalContext.current
    val going = going(j)
    JobRow(
        j, title, DownloadRules.status(j, !Prefs.downloadOverMobile && RdDownloads.metered(ctx)),
        bar = if (j.known) j.pct else if (j.running) -1f else 0f, warn = j.failed, dim = !going, poster = poster,
        icon = if (going) Icons.Filled.Pause else Icons.Filled.PlayArrow, iconText = if (going) "Pausar" else "Continuar",
        onMenu = onMenu
    ) { if (going) Downloads.pause(ctx, j.id) else Downloads.resume(ctx, j.id) }
}

/** Cuánto ocupan y cuánto queda. Con carpeta propia el hueco no se puede saber. */
@Composable
private fun Space(used: Long) {
    val ctx = LocalContext.current
    var free by remember { mutableLongStateOf(-1L) }
    LaunchedEffect(Downloads.list.size, Prefs.downloadTree) {
        free = if (!Downloads.usingAppFolder) -1L else withContext(Dispatchers.IO) {
            runCatching { (ctx.getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES) ?: ctx.filesDir).usableSpace }.getOrDefault(-1L)
        }
    }
    val low = free in 0 until (2L shl 30)
    Text(
        listOf(
            if (used > 0) "Ocupan ${Search.humanSize(used)}" else "",
            if (free > 0) "quedan ${Search.humanSize(free)} libres" else if (!Downloads.usingAppFolder) "en ${Downloads.folderLabel()}" else ""
        ).filter { it.isNotBlank() }.joinToString("  ·  ").replaceFirstChar { it.uppercase() },
        style = MaterialTheme.typography.bodySmall, color = if (low) WarnAmber else Muted
    )
}

/** Barra de avance; negativa = no se sabe cuánto falta. */
@Composable
private fun Bar(f: Float, modifier: Modifier = Modifier, dim: Boolean = false) {
    val color = if (dim) Color(0xFF8A8A8A) else Accent
    val m = modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
    if (f < 0) LinearProgressIndicator(color = color, trackColor = Color(0x33FFFFFF), modifier = m)
    else {
        val a by animateFloatAsState(f, tween(700), label = "descarga")
        Box(m.background(Color(0x33FFFFFF))) { Box(Modifier.fillMaxHeight().fillMaxWidth(a.coerceIn(0f, 1f)).background(color)) }
    }
}

/**
 * Una descarga en una línea. Pulsarla hace lo evidente (pausar, continuar o ver) y lo
 * demás está en los tres puntos, o manteniendo pulsado.
 */
@Composable
private fun JobRow(
    j: Downloads.Job, title: String, status: String, bar: Float?, icon: ImageVector, iconText: String,
    warn: Boolean = false, dim: Boolean = false, poster: Boolean = true, onMenu: (() -> Unit)?, onClick: () -> Unit
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).tvClickableLong(NfShape, scale = 1.02f, onLongClick = onMenu ?: onClick, onClick = onClick)
                .clip(NfShape).background(Surface1).padding(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (poster) FadeImage(j.ctx.poster, null, Modifier.width(48.dp).aspectRatio(2f / 3f).clip(NfShape))
            Column(Modifier.weight(1f).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (bar != null) Bar(bar, dim = dim)
                Text(status, style = MaterialTheme.typography.labelMedium, color = if (warn) WarnAmber else Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Icon(
                icon, iconText, tint = Color.White,
                modifier = Modifier.size(38.dp).clip(RoundedCornerShape(50)).background(Color(0x26FFFFFF)).padding(8.dp)
            )
        }
        if (onMenu != null) IconButton(onClick = onMenu, modifier = Modifier.tvFocusRing(RoundedCornerShape(50))) {
            Icon(Icons.Filled.MoreVert, "Más opciones de $title", tint = Muted)
        }
    }
}

/** Algo descargado: su carátula. Pulsarla lo pone (o abre los capítulos). */
@Composable
private fun ReadyCard(g: DownloadRules.Group, onMenu: (() -> Unit)?, onClick: () -> Unit) {
    val j = g.first
    val title = DownloadRules.title(j)
    val prog = if (g.series) null else j.prog()
    var focused by remember { mutableStateOf(false) }
    Column(Modifier.onFocusChanged { focused = it.isFocused }.tvCard(null, onMenu ?: onClick, onClick)) {
        Box(Modifier.tvRing(focused, NfShape, 1.08f).fillMaxWidth().aspectRatio(2f / 3f).clip(NfShape)) {
            FadeImage(j.ctx.poster, title, Modifier.fillMaxSize())
            // Un vídeo suelto no tiene carátula: que al menos se lea qué es
            if (j.ctx.poster == null) Text(
                title, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center, maxLines = 4,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.align(Alignment.TopCenter).padding(10.dp)
            )
            Icon(
                if (g.series) Icons.Filled.List else Icons.Filled.PlayArrow, contentDescription = null, tint = Color.White,
                modifier = Modifier.align(Alignment.Center).size(38.dp).clip(RoundedCornerShape(50)).background(Color(0x99000000)).padding(6.dp)
            )
            if (g.series) CornerBadge("${g.done.size}", Accent)
            else if (j.broken) CornerBadge("Incompleta", Color(0xFFB26A00))
            else if (j.seen()) CornerBadge("✓ Vista", Color(0xCC000000))
            if (prog?.inProgress == true) {
                Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp).background(Color(0x66FFFFFF)))
                Box(Modifier.align(Alignment.BottomStart).fillMaxWidth(prog.fraction).height(4.dp).background(Accent))
            }
        }
        Row(Modifier.padding(top = if (Tv.isTv) 11.dp else 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (g.series) countText(g.done.size) else Search.humanSize(j.total),
                    style = MaterialTheme.typography.labelSmall, color = Muted, maxLines = 1
                )
            }
            // Con el mando esto es mantener pulsado: otra parada por carátula cansa
            if (!Tv.isTv && onMenu != null) IconButton(onClick = onMenu, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Filled.MoreVert, "Más opciones de $title", tint = Muted, modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun JobMenu(j: Downloads.Job, onClose: () -> Unit, onDeleted: () -> Unit, onPlay: () -> Unit, onOpen: (() -> Unit)?) {
    val ctx = LocalContext.current
    var deleting by remember { mutableStateOf(false) }
    if (deleting) {
        ConfirmDelete(
            if (j.done) "¿Borrar la descarga?" else "¿Cancelar la descarga?",
            if (j.done) "Se liberan ${Search.humanSize(j.total)}. Podrás descargarla otra vez."
            else "Se borra lo que ya había bajado. Para seguir luego, mejor «Pausar».",
            onClose = onClose
        ) { Downloads.remove(ctx, j.id); onClose(); onDeleted() }
        return
    }
    val first = rememberTvFocus()
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(150); runCatching { first.requestFocus() } }
    AlertDialog(
        onDismissRequest = onClose, containerColor = Surface2,
        title = {
            Text(
                DownloadRules.label(j), maxLines = 2, overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            Column {
                if (j.broken) Text(
                    "Solo hay ${Search.humanSize(j.total)}: no es la película entera. Bórrala y descárgala otra vez desde su ficha.",
                    color = WarnAmber, modifier = Modifier.padding(bottom = 8.dp)
                )
                when {
                    j.done -> MenuRow(Icons.Filled.PlayArrow, "Ver", first) { onClose(); onPlay() }
                    j.paused || j.failed -> MenuRow(Icons.Filled.PlayArrow, "Continuar la descarga", first) { Downloads.resume(ctx, j.id); onClose() }
                    else -> MenuRow(Icons.Filled.Pause, "Pausar", first) { Downloads.pause(ctx, j.id); onClose() }
                }
                // Un fichero a medias se puede ir viendo: el reproductor aguanta
                if (!j.done && j.bytes > 0) MenuRow(Icons.Filled.Visibility, "Ver lo que ya ha bajado") { onClose(); onPlay() }
                if (onOpen != null) MenuRow(Icons.Filled.Info, "Ver ficha") { onClose(); onOpen() }
                if (j.done && j.ctx.tmdbId > 0) {
                    val seen = j.seen()
                    MenuRow(Icons.Filled.CheckCircle, if (seen) "Marcar como no vista" else "Marcar como vista") {
                        if (seen) WatchStore.forget(j.ctx.tmdbId, j.ctx.type, j.s(), j.e())
                        else WatchStore.markWatched(j.ctx.tmdbId, j.ctx.type, j.s(), j.e(), j.ctx.name, j.ctx.poster)
                        onClose()
                    }
                }
                MenuRow(Icons.Filled.Delete, if (j.done) "Borrar" else "Cancelar la descarga") { deleting = true }
            }
        },
        confirmButton = { TextButton(onClick = onClose, modifier = Modifier.tvFocusRing()) { Text("Cerrar") } }
    )
}

/** Borrar no tiene vuelta atrás: se pregunta, con el foco en «No». */
@Composable
private fun ConfirmDelete(title: String, text: String, onClose: () -> Unit, onYes: () -> Unit) {
    val no = rememberTvFocus()
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(150); runCatching { no.requestFocus() } }
    AlertDialog(
        onDismissRequest = onClose, containerColor = Surface2, title = { Text(title) }, text = { Text(text) },
        confirmButton = {
            Button(
                onClick = onYes, shape = NfShape, modifier = Modifier.tvFocusRing(NfShape),
                colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Color.White)
            ) { Text("Sí, borrar") }
        },
        dismissButton = { TextButton(onClick = onClose, modifier = Modifier.tvFocusRing(focusRequester = no)) { Text("No") } }
    )
}
