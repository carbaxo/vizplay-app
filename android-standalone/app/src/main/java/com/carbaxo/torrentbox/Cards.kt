package com.carbaxo.torrentbox

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest

/**
 * Las piezas que se repiten por toda la app: carátulas, menú de un título, huecos
 * mientras carga… Aquí también viven las medidas, que dependen de la pantalla y no de
 * un número suelto en cada sitio.
 */

/** Ancho de una carátula en una fila, según la pantalla. */
@Composable
fun posterWidth(): Dp {
    val w = LocalConfiguration.current.screenWidthDp
    return when {
        Tv.isTv -> 122.dp       // caben siete en una tele: se ve de un vistazo
        w >= 1000 -> 158.dp
        w >= 600 -> 138.dp
        else -> 112.dp
    }
}

/** Margen a los lados del contenido. */
@Composable
fun sideMargin(): Dp {
    val w = LocalConfiguration.current.screenWidthDp
    return when { Tv.isTv -> 20.dp; w >= 600 -> 28.dp; else -> 16.dp }
}

/** Imagen que aparece con un fundido, sobre un hueco del color de las tarjetas. */
@Composable
fun FadeImage(
    url: String?, description: String?, modifier: Modifier = Modifier,
    scale: ContentScale = ContentScale.Crop
) {
    Box(modifier.background(Surface1)) {
        if (url != null) AsyncImage(
            model = ImageRequest.Builder(LocalContext.current).data(url).crossfade(280).build(),
            contentDescription = description, contentScale = scale,
            modifier = Modifier.fillMaxSize()
        ) else Icon(
            Icons.Filled.Movie, contentDescription = description, tint = Color(0xFF4A4A4A),
            modifier = Modifier.align(Alignment.Center).size(32.dp)
        )
    }
}

/** Brillo que recorre los huecos mientras carga, para que no parezca parada. */
@Composable
fun shimmer(): Brush {
    val t = rememberInfiniteTransition(label = "shimmer")
    val x by t.animateFloat(
        0f, 1000f, infiniteRepeatable(tween(1300, easing = LinearEasing), RepeatMode.Restart), label = "x"
    )
    return Brush.linearGradient(
        listOf(Surface1, Color(0xFF303030), Surface1),
        start = Offset(x - 400f, 0f), end = Offset(x, 200f)
    )
}

/** Una fila de carátulas vacías. */
@Composable
fun SkeletonRow() {
    val b = shimmer()
    val w = posterWidth()
    Column(Modifier.padding(vertical = 10.dp)) {
        Box(Modifier.width(150.dp).height(16.dp).clip(NfShape).background(b))
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            repeat(8) { Box(Modifier.width(w).aspectRatio(2f / 3f).clip(NfShape).background(b)) }
        }
    }
}

/** Título de una sección. */
@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = modifier)
}

/** Etiqueta pequeña sobre una carátula. */
@Composable
fun BoxScope.CornerBadge(text: String, color: Color) {
    Text(
        text, style = MaterialTheme.typography.labelSmall, color = Color.White, fontWeight = FontWeight.Bold,
        modifier = Modifier.align(Alignment.TopEnd).padding(5.dp).clip(NfShape)
            .background(color).padding(horizontal = 6.dp, vertical = 2.dp)
    )
}

@Composable
fun PosterCard(
    t: Tmdb.Title,
    modifier: Modifier = Modifier.width(posterWidth()),
    focus: FocusRequester? = null,
    showTitle: Boolean = !Tv.isTv,
    onFocus: () -> Unit = {},
    onLong: () -> Unit = {},
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Column(
        modifier.onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocus() }
            .tvCard(focus, onLong, onClick)
    ) {
        Box(Modifier.tvRing(focused, NfShape, 1.08f).fillMaxWidth().aspectRatio(2f / 3f).clip(NfShape)) {
            FadeImage(t.poster, t.title, Modifier.fillMaxSize())
            if (WatchStore.isWatchedTitle(t.type, t.tmdbId)) CornerBadge("✓ Vista", Color(0xCC000000))
        }
        if (showTitle) {
            Text(
                t.title, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = if (Tv.isTv) 11.dp else 6.dp)
            )
            Text(
                listOfNotNull(
                    t.year.ifBlank { null }, if (t.rating > 0) "★ ${t.rating}" else null
                ).joinToString("  "),
                style = MaterialTheme.typography.labelSmall, color = Muted, maxLines = 1
            )
        }
    }
}

/** «43 min» o «1 h 12 min», para lo que queda por ver. */
fun minutesLeft(p: History.Prog): String {
    val m = ((p.duration - p.position) / 60).toInt()
    return when { p.duration <= 0 || m <= 0 -> ""; m >= 60 -> "${m / 60} h ${m % 60} min"; else -> "$m min" }
}

/** Una tarjeta de «Continuar viendo». Al pulsarla se pone, sin pasos intermedios. */
@Composable
fun ContinueCard(
    it: History.Item,
    modifier: Modifier = Modifier,
    focus: FocusRequester? = null,
    onFocus: () -> Unit = {},
    onLong: () -> Unit,
    onClick: () -> Unit
) {
    val p = it.prog
    var focused by remember { mutableStateOf(false) }
    Column(
        modifier.width(posterWidth()).onFocusChanged { f -> focused = f.isFocused; if (f.isFocused) onFocus() }
            .tvCard(focus, onLong, onClick)
    ) {
        Box(Modifier.tvRing(focused, NfShape, 1.08f).fillMaxWidth().aspectRatio(2f / 3f).clip(NfShape)) {
            FadeImage(p.poster, p.name, Modifier.fillMaxSize())
            Box(
                Modifier.fillMaxWidth().fillMaxHeight(0.4f).align(Alignment.BottomCenter)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xD9000000))))
            )
            Icon(
                Icons.Filled.PlayArrow, contentDescription = null, tint = Color.White,
                modifier = Modifier.align(Alignment.Center).size(38.dp)
                    .clip(RoundedCornerShape(50)).background(Color(0x99000000)).padding(5.dp)
            )
            if (it.isNext) CornerBadge("Siguiente", Accent)
            else {
                val f by animateFloatAsState(p.fraction, tween(600, easing = FastOutSlowInEasing), label = "avance")
                Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp).background(Color(0x66FFFFFF)))
                Box(Modifier.align(Alignment.BottomStart).fillMaxWidth(f).height(4.dp).background(Accent))
            }
        }
        Text(
            p.name, style = MaterialTheme.typography.bodySmall, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = if (Tv.isTv) 11.dp else 6.dp)
        )
        val left = if (it.isNext) "" else minutesLeft(p).let { m -> if (m.isBlank()) "" else "quedan $m" }
        Text(
            listOfNotNull(
                it.episode?.let { e -> "T${it.season} E$e" }, left.ifBlank { null }
            ).joinToString(" · "),
            style = MaterialTheme.typography.labelSmall, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Menú de un título al mantener pulsado (el dedo o el botón central del mando): lo
 * que antes obligaba a abrir la ficha, o no se podía hacer.
 */
@Composable
fun TitleMenu(t: Tmdb.Title, cont: History.Item?, onOpen: () -> Unit, onClose: () -> Unit) {
    val first = rememberTvFocus()
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(150); runCatching { first.requestFocus() } }
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = Surface2,
        title = { Text(t.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                MenuRow(Icons.Filled.Info, "Ver ficha", first) { onClose(); onOpen() }
                if (Sync.activeProfile != null) {
                    val fav = Sync.isFav("tmdb:${t.tmdbId}")
                    MenuRow(
                        if (fav) Icons.Filled.Check else Icons.Filled.Add,
                        if (fav) "Quitar de Mi lista" else "Añadir a Mi lista"
                    ) { Sync.toggleFavorite(t); onClose() }
                }
                if (t.type != "series") {
                    val seen = WatchStore.isWatched(t.tmdbId, "movie", null, null)
                    MenuRow(Icons.Filled.Visibility, if (seen) "Marcar como no vista" else "Marcar como vista") {
                        if (seen) WatchStore.forget(t.tmdbId, "movie", null, null)
                        else WatchStore.markWatched(t.tmdbId, "movie", null, null, t.title, t.poster)
                        onClose()
                    }
                }
                if (cont != null) {
                    if (t.type == "series" && !cont.isNext) MenuRow(
                        Icons.Filled.Visibility, "Marcar visto T${cont.season} E${cont.episode}"
                    ) {
                        WatchStore.markWatched(t.tmdbId, "series", cont.season, cont.episode, t.title, t.poster)
                        onClose()
                    }
                    MenuRow(Icons.Filled.Close, "Quitar de Continuar viendo") {
                        WatchStore.hideFromContinue(cont.prog.titleId); onClose()
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose, modifier = Modifier.tvFocusRing()) { Text("Cerrar") } }
    )
}

@Composable
fun MenuRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector, text: String,
    focus: FocusRequester? = null, onClick: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().tvRow(NfShape, focusRequester = focus, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(14.dp))
        Text(text, style = MaterialTheme.typography.bodyLarge, color = Color.White)
    }
}

/** Chips de filtro, uno marcado. En una sola línea que se desliza. */
@Composable
fun <T> ChipRow(options: List<Pair<T, String>>, selected: T, modifier: Modifier = Modifier, onSelect: (T) -> Unit) {
    androidx.compose.foundation.lazy.LazyRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(options.size) { i ->
            val (value, label) = options[i]
            FilterChip(
                selected = value == selected, onClick = { onSelect(value) },
                label = { Text(label) },
                shape = RoundedCornerShape(20.dp),
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = Color.White, selectedLabelColor = Color.Black
                ),
                modifier = Modifier.tvFocusRing(RoundedCornerShape(20.dp))
            )
        }
    }
}
