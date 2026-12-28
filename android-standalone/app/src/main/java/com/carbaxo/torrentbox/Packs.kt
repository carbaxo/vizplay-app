package com.carbaxo.torrentbox

/**
 * Elegir QUÉ archivo de un torrent es el que se ha pedido.
 *
 * Es la mitad de lo que hacía incómodos los packs: con un torrent de varios
 * archivos se cogía el primero (que en una temporada es siempre el capítulo 1, y
 * en una película puede ser el tráiler) o se abría una lista para buscarlo a mano.
 *
 * Sin nada de Android dentro, para poder probarlo. Las mismas reglas están en el
 * escritorio (`nucleo/packs.py`) y en la web (`lib/packs.js`).
 */
object Packs {

    /** Un archivo del torrent. [id] es el número que le da Real-Debrid, desde 1. */
    data class F(val id: Int, val path: String, val bytes: Long, val selected: Boolean = true) {
        val name: String get() = path.substringAfterLast('/')
    }

    sealed class Choice {
        /** Está claro cuál es. */
        data class One(val file: F) : Choice()
        /** Hay varios y ningún nombre lo aclara: que elija la persona. */
        data class Ask(val files: List<F>) : Choice()
        /** Solo trae .rar o .zip: no hay vídeo que reproducir. */
        object Compressed : Choice()
        /** No hay ningún vídeo. */
        object Nothing : Choice()
    }

    private val VIDEO = Regex("""\.(mp4|mkv|avi|m4v|webm|mov|wmv|mpg|mpeg|ts|m2ts|flv)$""", RegexOption.IGNORE_CASE)
    private val ARCHIVE = Regex("""\.(rar|zip|7z|r\d\d|tar|gz)$""", RegexOption.IGNORE_CASE)
    private val EXTRA = Regex(
        """(^|[\W_])(sample|muestra|trailer|tr[aá]iler|extras?|featurettes?|making[\W_]?of|proof)([\W_]|$)""",
        RegexOption.IGNORE_CASE
    )

    fun isVideo(path: String) = VIDEO.containsMatchIn(path)
    fun isArchive(path: String) = ARCHIVE.containsMatchIn(path)

    /**
     * Los vídeos de verdad, sin muestras ni tráilers y ordenados como los vería una
     * persona. Si resulta que TODO parece un extra, se devuelve todo.
     */
    fun videos(files: List<F>): List<F> {
        val v = files.filter { isVideo(it.path) }
        val biggest = v.maxOfOrNull { it.bytes } ?: 0L
        // Una película puede llamarse «The Trailer»: solo se aparta si además es
        // pequeña al lado de lo demás.
        val good = v.filterNot { EXTRA.containsMatchIn(it.path) && it.bytes < biggest / 3 }
        return good.ifEmpty { v }.sortedWith { a, b -> Search.naturalCompare(a.path, b.path) }
    }

    private val LOOSE = Regex("""\b(?:e|ep|episodio|episode|capitulo|capítulo|cap)\s*(\d{1,3})\b|^\s*(\d{1,3})\b""")
    private val FOLDER_SEASON = Regex("""\b(?:temporada|temp|season|s)\s*(\d{1,2})\b|\b(\d{1,2})\s*(?:ª|a)?\s*temporada\b""")

    /**
     * Capítulo de un archivo que no lleva temporada en el nombre: «05 - Título.mkv»
     * dentro de «Temporada 2», o «Capitulo 5.avi». Devuelve (temporada o null si no
     * se sabe, capítulo).
     */
    private fun loose(f: F): Pair<Int?, Int>? {
        fun norm(s: String) = s.lowercase().replace(Regex("""[._\-\[\]()]"""), " ")
        val base = norm(f.name.substringBeforeLast('.'))
        val m = LOOSE.find(base) ?: return null
        val ep = m.groupValues.drop(1).first { it.isNotBlank() }.toInt()
        val s = FOLDER_SEASON.find(norm(f.path.substringBeforeLast('/', "")))
            ?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }?.toIntOrNull()
        return s to ep
    }

    /**
     * @param fileIdx número de archivo que da el buscador (desde 0), si lo da.
     * @param season,episode el capítulo pedido; null en una película.
     */
    fun choose(files: List<F>, fileIdx: Int?, season: Int?, episode: Int?): Choice {
        val vids = videos(files)
        if (vids.isEmpty())
            return if (files.any { isArchive(it.path) }) Choice.Compressed else Choice.Nothing
        val hinted = fileIdx?.let { i -> files.firstOrNull { it.id == i + 1 && isVideo(it.path) } }

        if (season == null || episode == null) {
            if (hinted != null) return Choice.One(hinted)
            if (vids.size == 1) return Choice.One(vids[0])
            val bySize = vids.sortedByDescending { it.bytes }
            // Varias de tamaño parecido = trilogía, o la película en dos partes
            return if (bySize[1].bytes > bySize[0].bytes / 2) Choice.Ask(vids) else Choice.One(bySize[0])
        }

        // Lo que manda es el nombre del archivo
        vids.filter { Search.episodeOf(it.name) == (season to episode) }
            .maxByOrNull { it.bytes }?.let { return Choice.One(it) }
        // Luego lo que diga el buscador, si el nombre no dice que es OTRO
        if (hinted != null && Search.episodeOf(hinted.name) == null) return Choice.One(hinted)
        // Y si no, «05 - Título.mkv»
        val porNumero = vids.filter { f ->
            Search.episodeOf(f.name) == null && loose(f)?.let { (s, e) -> e == episode && (s == null || s == season) } == true
        }
        if (porNumero.size == 1) return Choice.One(porNumero[0])
        // Un solo vídeo: es ese, salvo que su nombre diga que es otro capítulo
        if (vids.size == 1 && Search.episodeOf(vids[0].name) == null) return Choice.One(vids[0])
        return Choice.Ask(vids)
    }
}
