package com.carbaxo.torrentbox

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Descargar una temporada: busca el mejor enlace de cada capítulo, uno detrás de otro, y lo
 * va poniendo en la cola. Vive fuera de la ficha para poder salir de ella mientras tanto.
 */
object SeasonDownload {
    data class State(val tmdbId: Int, val name: String, val season: Int, val total: Int, val found: Int = 0, val failed: List<Int> = emptyList()) {
        val text get() = "Buscando enlaces: ${found + failed.size} de $total capítulos"
    }

    var state by mutableStateOf<State?>(null)
        private set
    private var cancel: () -> Unit = {}
    private val main = Handler(Looper.getMainLooper())

    /** [ctxOf] da el contexto de cada capítulo; [onEnd] recibe los que no se han encontrado. */
    fun start(
        ctx: Context, title: Tmdb.Title, imdb: String?, season: Int, eps: List<Tmdb.Episode>,
        ctxOf: (Int) -> PlayCtx, onEnd: (List<Int>) -> Unit
    ) {
        if (state != null || eps.isEmpty()) return
        val app = ctx.applicationContext
        state = State(title.tmdbId, ctxOf(eps[0].episode).name, season, eps.size)
        fun next(i: Int) {
            val st = state ?: return
            val ep = eps.getOrNull(i) ?: run { state = null; onEnd(st.failed); return }
            // Ya bajado o bajando: puede haberse pedido suelto mientras tanto
            if (Downloads.find(title.tmdbId, "series", season, ep.episode) != null) {
                state = st.copy(found = st.found + 1)
                main.post { next(i + 1) }
                return
            }
            cancel = Sources.autoPlay(
                "series", title.title, title.tmdbId, imdb, season, ep.episode, minutes = ep.runtime, measure = false
            ) { url, r, _ ->
                val now = state ?: return@autoPlay
                if (url != null && r != null) {
                    RdDownloads.enqueue(app, url, r.name, r.magnet, ctxOf(ep.episode).withSource(r), r.fileIdx)
                    state = now.copy(found = now.found + 1)
                } else state = now.copy(failed = now.failed + ep.episode)
                main.post { next(i + 1) }
            }
        }
        next(0)
    }

    /** Deja de buscar más. Lo que ya está en la cola sigue. */
    fun stop() { cancel(); state = null }
}

/**
 * Carátulas para lo que llegó sin ellas (vídeos de la carpeta, descargas de antes): se busca
 * el título por el nombre del fichero. Una vez por fichero, y de uno en uno.
 */
object Covers {
    private var busy = false
    private val main = Handler(Looper.getMainLooper())

    fun fill() {
        if (busy) return
        val j = Downloads.list.firstOrNull { it.ctx.tmdbId <= 0 && !it.looked } ?: return
        busy = true
        val ep = Search.episodeOf(j.name)
        Tmdb.searchText(DownloadRules.cleanName(j.name), if (ep != null) "series" else "movie") { found, _ ->
            main.post {
                busy = false
                if (found == null) return@post      // sin red: otra vez será
                val t = DownloadRules.match(j.name, found)
                Downloads.identify(j.id, t?.let {
                    PlayCtx(it.tmdbId, it.type, ep?.first ?: -1, ep?.second ?: -1, it.title, it.poster, query = it.originalTitle)
                })
                fill()
            }
        }
    }
}
