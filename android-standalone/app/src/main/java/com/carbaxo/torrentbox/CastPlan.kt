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
        val grows: Boolean = false,
        /** Ya se ha mirado con [HlsProbe]. */
        val checked: Boolean = false,
        /** Diciéndole a la tele qué trozos son, en vez de dejar que lo adivine. */
        val hint: Boolean = false
    ) {
        /** Para recordar qué versión le va bien a cada tele. */
        val key: String get() = kind.name + (if (hint) "+ts" else "") + if (viaPhone) "+movil" else ""
        /** Va convertida a AAC: suena seguro. */
        val converted: Boolean get() = kind != Kind.ORIGINAL
        /** Se puede empezar por la mitad. Las conversiones en MP4/WebM son al vuelo. */
        val seekable: Boolean get() = !fromStart && (kind == Kind.ORIGINAL || kind == Kind.HLS)
        val label: String get() = when (kind) {
            Kind.ORIGINAL -> "archivo original"
            Kind.HLS -> "versión para la tele"
            Kind.MP4 -> "versión MP4"
            Kind.WEBM -> "versión WebM"
        } + (if (hint) " (segundo modo)" else "") + (if (viaPhone) " a través del móvil" else "") + if (fromStart) " desde el principio" else ""
    }

    data class Plan(
        val options: List<Option>,
        /** Duración real en segundos; 0 si no se sabe. */
        val duration: Double,
        /** Algo que conviene avisar (puede quedarse sin sonido), o vacío. */
        val warning: String,
        /** Qué lleva el vídeo por dentro, para los detalles del envío. */
        val about: String = "",
        /** Vídeo y audio que lleva: con los mismos, la tele se porta igual. */
        val sig: String = "",
        /** Para elegir desde el móvil; vacío si no se puede. */
        val audios: List<Pick> = emptyList(),
        val subs: List<Pick> = emptyList(),
        /** Audio que va a sonar y subtítulo puesto (vacío = ninguno). */
        val audio: String = "", val sub: String = ""
    )

    /** Una pista, con el nombre que se enseña. */
    data class Pick(val id: String, val name: String)

    private fun picks(l: List<Track>): List<Pick> {
        val seen = HashMap<String, Int>()
        return l.map { t ->
            val n = runCatching { java.util.Locale(t.lang).getDisplayLanguage(java.util.Locale("es")) }.getOrDefault(t.lang)
                .takeIf { it.isNotBlank() && t.lang != "und" }?.replaceFirstChar { it.uppercase() } ?: "Sin nombre"
            val k = (seen[n] ?: 0) + 1
            seen[n] = k
            Pick(t.id, if (k > 1) "$n $k" else n)
        }
    }

    /**
     * Los envíos en el orden en que se prueban: primero lo que la tele coge sola, y a
     * través del móvil solo cuando no queda otra, porque obliga a tenerlo cerca. Con
     * VPN en el móvil es al revés: los enlaces pueden valer solo para él.
     */
    fun queue(options: List<Option>, vpn: Boolean): List<Option> {
        // El original que no pinta bien va el último de todos
        val best = options.firstOrNull()?.kind == Kind.ORIGINAL
        val (raw, conv) = options.partition { it.kind == Kind.ORIGINAL }
        val main = (if (best) options.take(1) else emptyList()) +
            conv.flatMap { if (it.kind == Kind.HLS) listOf(it, it.copy(hint = true)) else listOf(it) }
        val phone = main.filter { !it.hint && (it.kind == Kind.HLS || it.kind == Kind.ORIGINAL) }.map { it.copy(viaPhone = true) }
        val rest = if (best) raw.drop(1) else raw
        return if (vpn) main.flatMap { o -> listOf(o) + phone.filter { it.url == o.url && !o.hint } } + rest else main + phone + rest
    }

    /**
     * Versiones que esta tele no puede con vídeos como este, según lo apuntado ([memory],
     * con claves «mal|tele|vídeo/audio/archivo|versión» y «bien|…»). Una conversión depende
     * del vídeo y no del audio, que siempre se rehace: lo aprendido con una película HEVC
     * vale para las demás, salvo que alguna haya ido. Lo apuntado antes de [since] caduca.
     */
    fun badFor(memory: Map<String, Any?>, tv: String, sig: String, since: Long): Set<String> {
        val video = sig.substringBefore('/')
        fun keys(k: String) = memory.entries.mapNotNull { (key, v) ->
            val f = key.split('|')
            if (f.size != 4 || f[0] != k || f[1] != tv || (v is Long && v <= since)) null else f[2] to f[3]
        }
        val bad = keys("mal")
        val fine = keys("bien").filter { it.first.substringBefore('/') == video }.map { it.second }.toSet()
        return bad.filter { (s, kind) ->
            s == sig || (video.isNotBlank() && s.substringBefore('/') == video && !kind.startsWith("ORIGINAL") && kind !in fine)
        }.map { it.second }.toSet()
    }

    /**
     * Lo que se sabe de otras veces: primero la versión que funcionó con este mismo vídeo
     * ([good]) y al final las que esta tele no puede con vídeos así ([bad]).
     */
    fun learned(q: List<Option>, good: String?, bad: Set<String>): List<Option> =
        q.sortedBy { if (it.key == good) 0 else if (it.key in bad) 2 else 1 }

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

    fun build(url: String, infos: JSONObject?, trans: JSONObject?, order: List<String>, pickAudio: String = "", pickSub: String = ""): Plan {
        val real = mimeFor(url)
        if (real == HLS) return Plan(listOf(Option(url, HLS, Kind.HLS)), 0.0, "")

        val video = tracks(infos, "video")
        val audio = tracks(infos, "audio")
        val text = tracks(infos, "subtitles")
        val wanted = audio.firstOrNull { it.id == pickAudio } ?: audioTrack(audio, order)
        val sub = text.firstOrNull { it.id == pickSub }
        val first = audio.firstOrNull()
        // La tele reproduce la PRIMERA pista del archivo: si el idioma preferido está
        // en otra, el original sonaría en el idioma que no es.
        val native = sub == null && real != "video/x-msvideo" &&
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
        val can = model.startsWith("http") && need.all { it in model }
        if (can && wanted != null && (wanted != first || sub != null)) {
            val u = model.replace("{audio}", wanted.id).replace("{subtitles}", sub?.id ?: "none")
                .replace("{audioCodec}", "aac").replace("{quality}", "full")
            out.add(Option(u.replace("{format}", "m3u8"), HLS, Kind.HLS))
            // También en MP4: si no, al cambiar de versión cambiaría el idioma
            out.add(Option(u.replace("{format}", "mp4"), "video/mp4", Kind.MP4))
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
        return Plan(out.distinct(), infos?.optDouble("duration", 0.0)?.takeIf { !it.isNaN() } ?: 0.0, warning, about,
            sig = listOf(video.firstOrNull()?.codec.orEmpty(), first?.codec.orEmpty(), real.substringAfter('/')).joinToString("/"),
            audios = if (can) picks(audio) else emptyList(), subs = if (can) picks(text) else emptyList(),
            audio = (wanted ?: first)?.id.orEmpty(), sub = if (can) sub?.id.orEmpty() else "")
    }
}
