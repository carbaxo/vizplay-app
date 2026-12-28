package com.carbaxo.torrentbox

/**
 * Las REGLAS de lo visto y de «Continuar viendo», sin nada de Android dentro.
 *
 * Están separadas del almacén ([WatchStore]) y de la nube ([Sync]) por dos
 * motivos: se pueden probar en un test normal de JVM, y son las mismas que
 * aplican el escritorio (`nucleo/watch_store.py`) y la web (`lib/history.js`).
 * Si cambia una, tienen que cambiar las tres.
 */
object History {

    data class Prog(
        val key: String, val titleId: String, val tmdbId: Int, val type: String,
        val season: Int?, val episode: Int?, val name: String, val poster: String?,
        /** Por dónde se iba, en segundos. */
        val position: Double, val duration: Double,
        /** Se ha visto entero alguna vez. Volver a ponerlo NO lo quita. */
        val watched: Boolean,
        val updatedAt: String,
        /** Quitado a mano de «Continuar viendo». Se limpia al volver a verlo. */
        val hidden: Boolean = false
    ) {
        val isSeries: Boolean get() = type == "series" && season != null

        /** Porcentaje visto (0..1), o 0 si no se sabe la duración. */
        val fraction: Float
            get() = if (duration > 0) (position / duration).coerceIn(0.0, 1.0).toFloat() else 0f

        /**
         * Empezado y sin acabar. Vale también para algo que ya se había visto y se
         * está volviendo a ver: el «visto» se conserva, pero hay que poder seguir.
         */
        val inProgress: Boolean
            get() = position > MIN_POS && if (duration > 0) position / duration < WATCHED_AT else !watched

        /**
         * No queda nada que recordar: es la marca que deja «quitar visto». Se guarda
         * en vez de borrar la entrada porque, si no, el siguiente aparato que
         * sincronizara la volvería a traer.
         */
        val isBlank: Boolean get() = !watched && position <= 0.0
    }

    /** A partir de aquí se da por visto: los créditos no los ve casi nadie. */
    const val WATCHED_AT = 0.9

    /** Menos de esto es haberlo abierto sin querer. */
    const val MIN_POS = 20.0

    /** Tope de entradas. Todo va en UN documento de Firestore (máx. 1 MB). */
    const val MAX = 1000

    fun keyOf(tmdbId: Int, type: String, season: Int?, episode: Int?): String =
        if (type == "series" && season != null) "series:$tmdbId:$season:${episode ?: 1}" else "movie:$tmdbId"

    fun titleIdOf(tmdbId: Int, type: String, season: Int?): String =
        "${if (type == "series" && season != null) "series" else "movie"}:$tmdbId"

    /**
     * Une dos listas quedándose, para cada título, con lo MÁS RECIENTE.
     *
     * Antes se sustituía una por la otra entera, y por eso se perdían cosas: lo
     * visto en el móvil sin conexión desaparecía al bajar lo de la nube, y al
     * cambiar de perfil volvía lo que había al arrancar la app.
     */
    fun merge(a: List<Prog>, b: List<Prog>): List<Prog> {
        val out = LinkedHashMap<String, Prog>()
        for (p in a + b) {
            val prev = out[p.key]
            if (prev == null || p.updatedAt > prev.updatedAt) out[p.key] = p
        }
        return out.values.sortedByDescending { it.updatedAt }.take(MAX)
    }

    /**
     * Apunta por dónde se va. El «visto» es PERMANENTE: volver a poner una película
     * ya vista la dejaba como no vista a los diez segundos.
     */
    fun advance(prev: Prog?, next: Prog): Prog {
        val done = next.duration > 0 && next.position / next.duration >= WATCHED_AT
        return next.copy(
            name = next.name.ifBlank { prev?.name ?: "" },
            poster = next.poster ?: prev?.poster,
            duration = if (next.duration > 0) next.duration else prev?.duration ?: 0.0,
            watched = done || prev?.watched == true,
            hidden = false
        )
    }

    /** Una tarjeta de «Continuar viendo». */
    data class Item(
        val prog: Prog,
        /** El capítulo que toca. En una película, null. */
        val season: Int?, val episode: Int?,
        /** No está a medias: es el SIGUIENTE al último que se acabó. */
        val isNext: Boolean
    )

    /**
     * «Continuar viendo»: UNA tarjeta por título, la de lo último que se tocó.
     *
     * Antes salía una por cada capítulo a medias, así que una serie llenaba la
     * fila; y al acabar un capítulo la serie desaparecía, que es justo cuando más
     * se quiere: para poner el siguiente.
     *
     * @param episodesOf capítulos EMITIDOS por temporada de una serie, o null si
     *   todavía no se saben (en ese caso no se ofrece el siguiente: más vale que
     *   aparezca un segundo después que ofrecer uno que no existe).
     */
    fun continueItems(list: List<Prog>, episodesOf: (Int) -> Map<Int, Int>?): List<Item> {
        val seen = list.filter { it.watched }.map { it.key }.toSet()
        return list.filterNot { it.isBlank }
            .sortedByDescending { it.updatedAt }
            .distinctBy { it.titleId }
            .mapNotNull { p ->
                when {
                    p.hidden -> null
                    p.inProgress -> Item(p, p.season, p.episode, isNext = false)
                    p.isSeries && p.watched -> {
                        val eps = episodesOf(p.tmdbId) ?: return@mapNotNull null
                        var n = nextEpisode(eps, p.season!!, p.episode ?: 1)
                        // Los que ya se vieron sueltos se saltan
                        while (n != null && keyOf(p.tmdbId, "series", n.first, n.second) in seen)
                            n = nextEpisode(eps, n.first, n.second)
                        n?.let { Item(p, it.first, it.second, isNext = true) }
                    }
                    else -> null
                }
            }
    }

    /** El capítulo que va después, saltando de temporada; null si era el último. */
    fun nextEpisode(episodes: Map<Int, Int>, season: Int, episode: Int): Pair<Int, Int>? {
        if (episode < (episodes[season] ?: 0)) return season to episode + 1
        val s = episodes.filter { it.key > season && it.value > 0 }.keys.minOrNull() ?: return null
        return s to 1
    }

    /**
     * Lo visto y lo empezado, una entrada por título, lo último primero. Es la
     * pestaña «Mi biblioteca».
     */
    fun titles(list: List<Prog>): List<Prog> = list.filter { it.watched || it.inProgress }
        .sortedByDescending { it.updatedAt }.distinctBy { it.titleId }

    /**
     * Los nombres que se guardaron como «Título T1E3» (así se apuntaba al marcar un
     * capítulo a mano) se quedan en «Título»: el capítulo ya va en su propio campo.
     */
    fun cleanName(name: String): String = name.replace(Regex("""\s+T\d{1,2}E\d{1,3}$"""), "")
}
