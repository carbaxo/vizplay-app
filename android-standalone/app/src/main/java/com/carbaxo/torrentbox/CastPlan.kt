package com.carbaxo.torrentbox

import org.json.JSONObject

/**
 * Qué se le manda a la tele, y en qué orden se prueba.
 *
 * HBO va fino al emitir porque manda siempre un formato que la tele entiende. Un
 * archivo suelto no: el receptor de Google Cast **no decodifica Dolby (AC3/EAC3) ni
 * DTS**, y casi todo lo que se baja lleva uno de los dos, así que se veía sin sonido
 * o no arrancaba. Se manda en este orden:
 *
 *  1. El archivo ORIGINAL, solo si por dentro lleva algo que la tele sabe
 *     reproducir (H.264 + AAC/MP3…). Es lo más estable: no hay conversión y se
 *     puede adelantar y retroceder sin esperas.
 *  2. La conversión de Real-Debrid a H.264 + AAC en HLS, que es el mismo formato
 *     que usa HBO, con la pista de audio en el idioma preferido.
 *  3. Las otras conversiones (MP4 y WebM).
 *  4. El original aunque no pinte bien, como último recurso.
 *
 * Sin Android dentro, para poder probarlo.
 */
object CastPlan {

    enum class Kind { ORIGINAL, HLS, MP4, WEBM }

    data class Option(
        val url: String, val mime: String, val kind: Kind,
        /** Hay que ponerla desde el principio aunque se fuera por la mitad. */
        val fromStart: Boolean = false,
        /** La tele la coge a través del móvil ([CastProxy]), no directamente de [url]. */
        val viaPhone: Boolean = false,
        /** HLS con trozos MP4 en vez de TS. */
        val fmp4: Boolean = false,
        /** Lista HLS que aún crece mientras Real-Debrid convierte. */
        val grows: Boolean = false
    ) {
        /** Va convertida a AAC: suena seguro. */
        val converted: Boolean get() = kind != Kind.ORIGINAL
        /** Se puede empezar por la mitad. Las conversiones en MP4/WebM son al vuelo. */
        val seekable: Boolean get() = !fromStart && (kind == Kind.ORIGINAL || kind == Kind.HLS)
        val label: String get() = when (kind) {
            Kind.ORIGINAL -> "archivo original"
            Kind.HLS -> "versión para la tele"
            Kind.MP4 -> "versión MP4"
            Kind.WEBM -> "versión WebM"
        } + (if (viaPhone) " a través del móvil" else "") + if (fromStart) " desde el principio" else ""
    }

    data class Plan(
        val options: List<Option>,
        /** Duración real en segundos; 0 si no se sabe. */
        val duration: Double,
        /** Algo que conviene avisar (puede quedarse sin sonido), o vacío. */
        val warning: String,
        /** Qué lleva el vídeo por dentro, para los detalles del envío. */
        val about: String = ""
    )

    /**
     * Una versión, con sus repuestos detrás: la misma a través del móvil, por si la tele
     * no llega a Real-Debrid, y la misma desde el principio, por si no puede empezar por
     * la mitad ([resume]).
     */
    fun withBackups(o: Option, resume: Boolean, phone: Boolean): List<Option> = buildList {
        add(o)
        if (phone && !o.viaPhone) add(o.copy(viaPhone = true))
        if (resume && o.kind == Kind.HLS && !o.fromStart) add(o.copy(fromStart = true))
    }

    const val HLS = "application/x-mpegURL"

    private val TV_AUDIO = setOf("aac", "mp3", "opus", "vorbis", "flac")
    private val TV_VIDEO = setOf("h264", "avc", "avc1", "vp8", "vp9")

    /** Idioma nuestro -> prefijos de la clave de pista de Real-Debrid ("spa1"). */
    private val ISO = mapOf(
        "es-ES" to listOf("spa", "es", "cas"), "es-LA" to listOf("lat", "spa", "es"),
        "en" to listOf("eng", "en")
    )

    private data class Track(val id: String, val codec: String, val lang: String)

    private fun tracks(infos: JSONObject?, kind: String): List<Track> {
        // Sin pistas, la API manda un array vacío en vez de un objeto
        val o = infos?.optJSONObject("details")?.optJSONObject(kind) ?: return emptyList()
        return o.keys().asSequence().mapNotNull { k ->
            o.optJSONObject(k)?.let { Track(k, it.optString("codec").lowercase(), it.optString("lang_iso").lowercase()) }
        }.toList()
    }

    /** De {full, 1080p, 720p…} la mejor disponible. */
    private fun best(o: JSONObject?): String? {
        if (o == null) return null
        for (k in listOf("full", "1080p", "720p", "480p")) o.optString(k).takeIf { it.startsWith("http") }?.let { return it }
        return o.keys().asSequence().map { o.optString(it) }.firstOrNull { it.startsWith("http") }
    }

    private fun group(trans: JSONObject?, name: String): JSONObject? =
        trans?.keys()?.asSequence()?.firstOrNull { it.equals(name, true) }?.let { trans.optJSONObject(it) }

    /** La pista de audio en el idioma preferido; null = la que venga por defecto. */
    private fun audioTrack(audio: List<Track>, order: List<String>): Track? {
        for (code in order) for (iso in ISO[code].orEmpty())
            audio.firstOrNull { it.lang == iso || it.id.lowercase().trimEnd { c -> c.isDigit() } == iso }?.let { return it }
        return null
    }

    /**
     * Lo que dice el nombre de si la tele podrá con el archivo tal cual. Así se puede
     * retomar y adelantar sin esperas; una conversión hay que verla según sale.
     */
    fun nameScore(name: String): Int {
        val n = name.lowercase()
        fun has(re: String) = Regex("(^|[^a-z0-9])($re)([^a-z0-9]|$)").containsMatchIn(n)
        return when {
            has("x265|h ?265|h\\.265|hevc|xvid|divx|av1") -> -30
            has("aac([ .]?[257]\\.[01])?") -> 60
            has("ac3|e-?ac-?3|ddp?(\\+|p)?([ .]?[257]\\.[01])?|dts(-hd)?|truehd|atmos") -> -15
            else -> 0
        }
    }

    fun mimeFor(url: String): String {
        val last = url.substringBefore('?').substringAfterLast('/').lowercase()
        return when (last.substringAfterLast('.', "")) {
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "ts", "m2ts" -> "video/mp2t"
            "avi" -> "video/x-msvideo"
            "m3u8" -> HLS
            else -> "video/mp4"
        }
    }

    fun build(url: String, infos: JSONObject?, trans: JSONObject?, order: List<String>): Plan {
        val real = mimeFor(url)
        if (real == HLS) return Plan(listOf(Option(url, HLS, Kind.HLS)), 0.0, "")

        val video = tracks(infos, "video")
        val audio = tracks(infos, "audio")
        val wanted = audioTrack(audio, order)
        val first = audio.firstOrNull()
        // La tele reproduce la PRIMERA pista del archivo: si el idioma preferido está
        // en otra, el original sonaría en el idioma que no es.
        val native = real != "video/x-msvideo" &&
            video.isNotEmpty() && video.all { it.codec in TV_VIDEO } &&
            first != null && first.codec in TV_AUDIO && (wanted == null || wanted == first)

        // Se anuncia como MP4 aunque sea MKV: el receptor mira el contenido, y con
        // «video/x-matroska» lo rechaza sin intentarlo.
        val original = Option(url, if (real == "video/webm") real else "video/mp4", Kind.ORIGINAL)
        val out = ArrayList<Option>()
        if (native) out.add(original)

        // Conversión con el audio elegido, si RD da la plantilla de la dirección
        val model = infos?.optString("modelUrl").orEmpty()
        val need = listOf("{audio}", "{subtitles}", "{audioCodec}", "{quality}", "{format}")
        if (wanted != null && wanted != first && model.startsWith("http") && need.all { it in model }) {
            val u = model.replace("{audio}", wanted.id).replace("{subtitles}", "none")
                .replace("{audioCodec}", "aac").replace("{quality}", "full")
            out.add(Option(u.replace("{format}", "m3u8"), HLS, Kind.HLS))
        }
        best(group(trans, "apple"))?.let { out.add(Option(it, HLS, Kind.HLS)) }
        best(group(trans, "liveMP4"))?.let { out.add(Option(it, "video/mp4", Kind.MP4)) }
        best(group(trans, "h264WebM"))?.let { out.add(Option(it, "video/webm", Kind.WEBM)) }
        if (!native) {
            out.add(original)
            if (real != original.mime) out.add(original.copy(mime = real))
        }
        val about = if (infos == null) "Real-Debrid no dice qué lleva dentro" else
            (video.map { it.codec } + audio.map { "${it.lang} ${it.codec}".trim() }).joinToString(", ")
        val warning = if (native || out.any { it.converted }) "" else
            "Real-Debrid no ofrece una versión para la tele de este enlace. Si no se oye, prueba otro."
        return Plan(out.distinct(), infos?.optDouble("duration", 0.0)?.takeIf { !it.isNaN() } ?: 0.0, warning, about)
    }
}
