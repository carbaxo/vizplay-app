package com.carbaxo.torrentbox

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * El mando de la tele: qué se está viendo, pausa, saltos y siguiente capítulo. Se
 * puede salir y elegir otra cosa sin desconectar.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CastScreen(onClose: () -> Unit) {
    var pos by remember { mutableLongStateOf(0L) }
    var dur by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(false) }
    // Mientras se arrastra la barra manda el dedo; al soltar se salta UNA vez. Antes
    // se mandaba un salto por cada píxel y la tele se atragantaba.
    var drag by remember { mutableStateOf<Float?>(null) }

    LaunchedEffect(Unit) {
        while (true) {
            pos = CastManager.positionMs
            dur = CastManager.durationMs
            playing = CastManager.playing
            kotlinx.coroutines.delay(500)
        }
    }
    BackHandler { onClose() }
    var change by remember { mutableStateOf(false) }
    if (change) ChangeLink(CastManager.playCtx, (dur / 60_000).toInt(), onClose = { change = false }) { url, c ->
        change = false
        // Por donde iba; si no llegó a arrancar, por donde tenía que empezar
        CastManager.castUrl(url, c.copy(resumeMs = if (CastManager.resumeMs > 0) CastManager.resumeMs else if (pos > 5000) pos else c.resumeMs))
    }

    var tracks by remember { mutableStateOf(false) }
    if (tracks) TrackDialog(
        CastManager.audios, CastManager.subs, CastManager.audio, CastManager.sub, CastManager.keepsPlace, onClose = { tracks = false }
    ) { a, s -> tracks = false; CastManager.pickTracks(a, s) }

    fun seek(ms: Long) = CastManager.seek(ms)

    Column(
        Modifier.fillMaxSize().background(Bg).verticalScroll(rememberScrollState()).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Filled.KeyboardArrowDown, "Volver a la app") }
            Text(
                "Viendo en ${CastManager.deviceName ?: "la tele"}", style = MaterialTheme.typography.titleSmall,
                textAlign = TextAlign.Center, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            CastIconButton()
        }
        FadeImage(CastManager.poster, CastManager.title, Modifier.height(300.dp).aspectRatio(2f / 3f).clip(NfShape), ContentScale.Crop)
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(CastManager.title.ifBlank { "Elige algo para ver" }, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            val c = CastManager.playCtx
            if (c.episode > 0) Text("Temporada ${c.season} · Capítulo ${c.episode}", color = Muted, style = MaterialTheme.typography.bodyMedium)
        }
        AnimatedContent(CastManager.status, label = "estado") { s ->
            if (s.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
                if (!CastManager.failed) {
                    CircularProgressIndicator(Modifier.size(18.dp), color = Accent, strokeWidth = 2.dp); Spacer(Modifier.width(10.dp))
                }
                Text(s, color = if (CastManager.failed) WarnAmber else Muted, style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (CastManager.failed) Button(onClick = { CastManager.retry() }, shape = NfShape) { Text("Reintentar") }
        // Ha empezado desde el principio y se iba por la mitad
        val back = clock(CastManager.resumeMs)
        when (CastManager.jump) {
            CastManager.Jump.READY -> Button(onClick = { CastManager.jumpToResume() }, shape = NfShape) { Text("Seguir por $back") }
            CastManager.Jump.WAITING -> Text("Ibas por $back. Seguirá ahí en cuanto se pueda.", color = Muted, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
            CastManager.Jump.NO -> Text("Ibas por $back. Para seguir ahí, prueba «Cambiar enlace».", color = Muted, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
            CastManager.Jump.NONE -> {}
        }
        if (CastManager.warning.isNotBlank()) Text(CastManager.warning, color = WarnAmber, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
        else if (playing) Text("Puedes apagar la pantalla del móvil: la tele sigue sola.", color = Muted, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)

        Column(Modifier.widthIn(max = 560.dp)) {
            Slider(
                value = drag ?: if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f,
                onValueChange = { drag = it },
                onValueChangeFinished = { drag?.let { f -> seek((f * dur).toLong()); pos = (f * dur).toLong() }; drag = null },
                enabled = dur > 0,
                colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent, inactiveTrackColor = Surface2)
            )
            Row(Modifier.fillMaxWidth()) {
                Text(clock(drag?.let { (it * dur).toLong() } ?: pos), style = MaterialTheme.typography.labelSmall, color = Muted)
                Spacer(Modifier.weight(1f))
                Text(clock(dur), style = MaterialTheme.typography.labelSmall, color = Muted)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { seek(pos - 10_000) }, modifier = Modifier.size(56.dp)) { Icon(Icons.Filled.Replay10, "Atrás 10 segundos", Modifier.size(34.dp)) }
            FilledIconButton(
                onClick = { CastManager.toggle() },
                shape = CircleShape, modifier = Modifier.size(72.dp),
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color.White, contentColor = Color.Black)
            ) { Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (playing) "Pausa" else "Reproducir", Modifier.size(40.dp)) }
            IconButton(onClick = { seek(pos + 10_000) }, modifier = Modifier.size(56.dp)) { Icon(Icons.Filled.Forward10, "Adelante 10 segundos", Modifier.size(34.dp)) }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (CastManager.playCtx.episode > 0) OutlinedButton(onClick = { CastManager.next() }, shape = NfShape) {
                Icon(Icons.Filled.SkipNext, contentDescription = null); Spacer(Modifier.width(6.dp)); Text("Siguiente")
            }
            if (CastManager.audios.size > 1 || CastManager.subs.isNotEmpty())
                OutlinedButton(onClick = { tracks = true }, shape = NfShape) { Text("Audio y subtítulos") }
            if (CastManager.playCtx.tmdbId > 0) OutlinedButton(onClick = { change = true }, shape = NfShape) { Text("Cambiar enlace") }
            OutlinedButton(onClick = { CastManager.stop(); onClose() }, shape = NfShape) { Text("Parar") }
            OutlinedButton(onClick = { CastManager.disconnect(); onClose() }, shape = NfShape) { Text("Desconectar") }
        }
        // Lo que ha ido pasando, para poder decir qué falla en cada tele
        var more by remember { mutableStateOf(false) }
        if (CastManager.title.isNotBlank() && CastManager.details.isNotBlank()) {
            TextButton(onClick = { more = !more }) { Text(if (more) "Ocultar detalles" else "Ver detalles", color = Muted) }
            if (more) SelectionContainer { Text(CastManager.details, color = Muted, style = MaterialTheme.typography.labelSmall) }
        }
    }
}

/** Elegir audio y subtítulos de lo que se ve en la tele. */
@Composable
internal fun TrackDialog(
    audios: List<CastPlan.Pick>, subs: List<CastPlan.Pick>, audio: String, sub: String, keepsPlace: Boolean,
    onClose: () -> Unit, onPick: (String, String) -> Unit
) {
    var a by remember { mutableStateOf(audio) }
    var s by remember { mutableStateOf(sub) }

    @Composable
    fun row(name: String, on: Boolean, pick: () -> Unit) = Row(
        Modifier.fillMaxWidth().clip(NfShape).clickable(onClick = pick).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = on, onClick = null, modifier = Modifier.padding(10.dp), colors = RadioButtonDefaults.colors(selectedColor = Accent))
        Text(name)
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Audio y subtítulos") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Audio", color = Muted, style = MaterialTheme.typography.labelLarge)
                audios.forEach { row(it.name, it.id == a) { a = it.id } }
                Spacer(Modifier.height(12.dp))
                Text("Subtítulos", color = Muted, style = MaterialTheme.typography.labelLarge)
                row("Sin subtítulos", s.isBlank()) { s = "" }
                subs.forEach { row(it.name, it.id == s) { s = it.id } }
                Spacer(Modifier.height(12.dp))
                Text(
                    if (keepsPlace) "La tele tardará unos segundos en volver a ponerlo."
                    else "Con este enlace, al cambiarlo la película vuelve a empezar.",
                    color = if (keepsPlace) Muted else WarnAmber, style = MaterialTheme.typography.bodySmall
                )
            }
        },
        confirmButton = { Button(onClick = { onPick(a, s) }, enabled = a != audio || s != sub, shape = NfShape) { Text("Poner") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancelar") } }
    )
}
