package com.carbaxo.torrentbox

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** El catálogo externo nunca aparece en un perfil infantil ni se carga al arrancar. */
@Composable
internal fun LiveCatalogDialog(initialQuery: String, onClose: () -> Unit, onPlay: (Iptv.Channel) -> Unit) {
    var source by rememberSaveable { mutableStateOf(Prefs.liveCatalogUrl) }
    var query by rememberSaveable { mutableStateOf(initialQuery) }
    var results by remember { mutableStateOf(emptyList<Iptv.Channel>()) }
    var loading by remember { mutableStateOf(false) }
    var loadedSource by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val shown = Iptv.search(results, query)
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = Surface2,
        title = { Text("Buscar en catálogo externo") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Introduce un catálogo HTTPS (M3U, JSON o página con enlaces Ace Stream) de emisiones autorizadas. Busca por nombre o grupo; no se reproduce nada hasta que lo elijas.",
                    color = Muted, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = source, onValueChange = {
                        source = it; results = emptyList(); loadedSource = ""; message = ""
                    },
                    enabled = !loading, singleLine = true,
                    label = { Text("URL del catálogo") },
                    modifier = Modifier.fillMaxWidth().tvLeaveField()
                )
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    label = { Text("Canal o grupo") },
                    modifier = Modifier.fillMaxWidth().tvLeaveField()
                )
                Button(
                    enabled = !loading && source.isNotBlank(),
                    onClick = {
                        val target = source.trim()
                        loading = true; results = emptyList(); loadedSource = ""; message = ""
                        scope.launch {
                            try {
                                results = withContext(Dispatchers.IO) { LiveCatalog.fetch(target) }
                                Prefs.saveLiveCatalogUrl(target)
                                loadedSource = target
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: IllegalArgumentException) {
                                message = e.message ?: "El catálogo no es válido."
                            } catch (e: IllegalStateException) {
                                message = e.message ?: "No se pudo leer el catálogo."
                            } catch (_: Exception) {
                                // No mostrar URL ni posibles parámetros privados de la fuente.
                                message = "No se pudo conectar al catálogo. Comprueba la dirección y vuelve a intentar."
                            } finally {
                                loading = false
                            }
                        }
                    },
                    shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)
                ) { Text(if (loading) "Cargando…" else if (loadedSource.isNotEmpty()) "Recargar catálogo" else "Buscar en catálogo") }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotBlank()) Text(message, color = Muted, style = MaterialTheme.typography.bodySmall)
                if (loadedSource.isNotBlank()) {
                    Text(if (shown.isEmpty()) "No hay resultados compatibles para esta búsqueda."
                        else "${shown.size} resultados; el catálogo no garantiza que estén emitiendo.",
                        color = Muted, style = MaterialTheme.typography.bodySmall)
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
                        items(shown, key = { it.url }) { ch ->
                            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(ch.clean, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        Text(ch.group.orEmpty() + if (AceStream.isAce(ch.url)) " · Ace Stream" else " · HLS",
                                            color = Muted, style = MaterialTheme.typography.labelSmall)
                                    }
                                    TextButton(
                                        onClick = { onClose(); onPlay(ch) },
                                        modifier = Modifier.tvFocusRing(NfShape)
                                    ) { Text("Ver") }
                                    if (AceStream.isAce(ch.url)) {
                                        val saved = AceStream.list.any { it.url == ch.url }
                                        TextButton(
                                            enabled = !saved,
                                            onClick = { message = AceStream.add(ch.url, ch.clean) ?: "Canal añadido." },
                                            modifier = Modifier.tvFocusRing(NfShape)
                                        ) { Text(if (saved) "Guardado" else "Añadir") }
                                    }
                                }
                                HorizontalDivider(color = Surface1)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose, modifier = Modifier.tvFocusRing(NfShape)) { Text("Cerrar") } }
    )
}
