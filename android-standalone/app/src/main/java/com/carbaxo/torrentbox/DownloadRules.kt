package com.carbaxo.torrentbox

/** Las cuentas y los textos de las descargas. Aparte de la pantalla para poder probarlos. */
object DownloadRules {
    /** Un vídeo «completo» más pequeño que esto no es ni una película ni un capítulo. */
    const val TOO_SMALL = 5L shl 20

    private val EXT = Regex("\\.(mkv|mp4|avi|m4v|webm|mov|wmv|mpg|mpeg|ts)$", RegexOption.IGNORE_CASE)
    private val WEB = Regex("\\[?\\(?\\bwww\\.[\\w-]+\\.\\w{2,4}\\b\\)?]?", RegexOption.IGNORE_CASE)
    /** Donde acaba el título y empieza la jerga del nombre del fichero. */
    private val JERGA = Regex(
        "([\\s(\\[]+((19|20)\\d\\d|s\\d{1,2}\\s?e\\d{1,3}|\\d{1,2}x\\d{2,3}|cap\\s?\\d{3,4}|temporada|\\d{3,4}p|4k|uhd|bluray|brrip|bdrip|" +
            "microhd|web|webrip|hdtv|dvb|dvdrip|hdrip|remux|xvid|x26[45])\\b|\\[).*",
        RegexOption.IGNORE_CASE
    )
    /** «RobotsM1080»: la calidad pegada al título. */
    private val PEGADA = Regex("(?<=[a-zñáéíóú])M?(2160|1080|720)p?$")
    private val YEAR = Regex("[\\s(\\[]((19|20)\\d\\d)\\b")

    private fun plain(file: String) = file.replace(EXT, "").replace(WEB, " ").replace(Regex("[._\\s]+"), " ").trim()

    /** «Matrix.1999.1080p.BluRay.mkv» se lee «Matrix». */
    fun cleanName(file: String): String {
        val n = plain(file)
        // Los dibujos con los que algunos adornan el nombre no son parte del título
        val t = n.replace(JERGA, "").replace(PEGADA, "").replace(Regex("[^\\p{L}\\p{N}\\p{P}\\s]"), "")
        return t.trim(' ', '-', '(', '[').ifBlank { n.ifBlank { "Vídeo" } }
    }

    fun year(file: String): Int? = YEAR.find(plain(file))?.groupValues?.get(1)?.toIntOrNull()

    private fun key(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("[^a-z0-9]"), "")

    /**
     * De qué película o serie es un fichero suelto. Solo si el nombre es IGUAL (y el año, si
     * lo trae): mejor sin carátula que con la de otra.
     */
    fun match(file: String, found: List<Tmdb.Title>): Tmdb.Title? {
        val n = key(cleanName(file)).ifBlank { return null }
        val y = year(file)
        return found.firstOrNull { t ->
            (key(t.title) == n || key(t.originalTitle) == n) &&
                (y == null || t.type == "series" || t.year.toIntOrNull()?.let { kotlin.math.abs(it - y) <= 1 } == true)
        }
    }

    fun title(j: Downloads.Job): String = j.ctx.name.ifBlank { cleanName(j.name) }

    /** Temporada y capítulo: los que se sabían al descargarlo o los que dice el nombre. */
    fun number(j: Downloads.Job): Pair<Int, Int>? = when {
        j.ctx.season > 0 && j.ctx.episode > 0 -> j.ctx.season to j.ctx.episode
        j.ctx.tmdbId > 0 && j.ctx.type == "movie" -> null
        else -> Search.episodeOf(j.name)
    }

    /** «T1 E2», o vacío si no es un capítulo. */
    fun episode(j: Downloads.Job): String = number(j)?.let { "T${it.first} E${it.second}" } ?: ""

    /** «Breaking Bad · T1 E2». */
    fun label(j: Downloads.Job): String = listOf(title(j), episode(j)).filter { it.isNotBlank() }.joinToString(" · ")

    /** «5 min», «1 h 10 min»: lo que falta a la velocidad de ahora. */
    fun left(bytes: Long, total: Long, speed: Long): String {
        if (speed <= 0 || total <= bytes) return ""
        val s = (total - bytes) / speed
        return when {
            s < 60 -> "menos de 1 min"
            s < 3600 -> "${(s + 59) / 60} min"
            s < 48 * 3600 -> "${s / 3600} h ${s % 3600 / 60} min"
            else -> ""
        }
    }

    /** La línea de debajo de la barra. [waitingWifi]: solo se baja con wifi y no la hay. */
    fun status(j: Downloads.Job, waitingWifi: Boolean = false): String {
        val pct = "${(j.pct * 100).toInt()} %"
        val size = if (j.known) "${Search.humanSize(j.bytes.coerceAtLeast(1))} de ${Search.humanSize(j.total)}" else Search.humanSize(j.bytes)
        return when {
            j.broken -> "Incompleta: solo hay ${Search.humanSize(j.total)}"
            j.done -> Search.humanSize(j.total)
            j.failed -> j.error.takeIf { it.isNotBlank() && "byteCount" !in it } ?: "Se ha parado. Pulsa para continuar."
            j.paused -> if (j.known) "En pausa  ·  $pct  ·  $size" else "En pausa"
            j.state == Downloads.QUEUED -> if (waitingWifi) "Esperando a que haya wifi" else "En cola"
            j.error.isNotBlank() -> j.error
            j.known -> listOf(pct, left(j.bytes, j.total, j.speed).let { if (it.isBlank()) "" else "quedan $it" }, size)
                .filter { it.isNotBlank() }.joinToString("  ·  ")
            j.bytes > 0 -> "Descargando  ·  $size"
            else -> "Empezando"
        }
    }

    enum class Kind { SERIES, MOVIE, OTHER }

    /** Lo que va junto: los capítulos de una serie son UNA carátula. */
    class Group(val key: String, val kind: Kind, val jobs: List<Downloads.Job>) {
        val first get() = jobs.first()
        val series get() = kind == Kind.SERIES
        val done get() = jobs.filter { it.done }
        val active get() = jobs.filter { !it.done }
    }

    /** Lo último, primero; dentro de una serie, por orden de capítulo. */
    fun groups(all: List<Downloads.Job>): List<Group> =
        all.asReversed().groupBy { j ->
            when {
                j.ctx.tmdbId > 0 && j.ctx.type == "series" -> "s${j.ctx.tmdbId}"
                j.ctx.tmdbId > 0 -> j.id
                number(j) != null -> "n" + key(title(j))
                else -> j.id
            }
        }.map { (k, l) ->
            val kind = when {
                number(l[0]) != null || l[0].ctx.type == "series" -> Kind.SERIES
                l[0].ctx.tmdbId > 0 -> Kind.MOVIE
                else -> Kind.OTHER
            }
            Group(k, kind, if (kind == Kind.SERIES) l.sortedWith(compareBy({ number(it)?.first ?: 0 }, { number(it)?.second ?: 0 })) else l)
        }

    /** Desde dónde se escribe y cuánto ocupa el fichero entero (0 = no se sabe). */
    data class Resume(val at: Long, val total: Long) { fun tooMuch(have: Long) = total in 1 until have }

    private val RANGE = Regex("bytes\\s+(?:(\\d+)-\\d+|\\*)/(\\d+|\\*)")

    /**
     * Qué hacer con la respuesta al pedir «desde el byte [have]». No basta con mirar el 206:
     * hay servidores que mandan el fichero entero igualmente, y al añadirlo detrás de lo
     * que ya había se quedaba con el doble de tamaño y no se podía ni acabar ni continuar.
     */
    fun resume(code: Int, contentRange: String?, length: Long, have: Long): Resume {
        val r = contentRange?.let { RANGE.find(it) }
        val size = r?.groupValues?.get(2)?.toLongOrNull()
        val at = if (code == 206 || code == 416) r?.groupValues?.get(1)?.toLongOrNull() ?: have else 0L
        // Sin Content-Range, y pidiendo más allá del final, la longitud llega en negativo
        val guess = if (length == -1L || code == 416) 0L else at + length
        return Resume(at, (size ?: guess).coerceAtLeast(0L))
    }
}
