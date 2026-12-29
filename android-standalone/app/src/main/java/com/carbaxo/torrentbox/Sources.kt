package com.carbaxo.torrentbox

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/**
 * Buscar enlaces de un título en TODOS los motores a la vez y elegir el mejor.
 *
 * Estaba repartido entre la ficha (que buscaba y juntaba) y el reproductor (que
 * para el siguiente capítulo preguntaba a un solo motor). Junto aquí, el botón de
 * reproducir, el «siguiente capítulo» del reproductor y el de la tele eligen igual.
 */
object Sources {

    private val main = Handler(Looper.getMainLooper())

    // ------------------------------------------------------------------
    //  Juntar lo que devuelven los motores (sin Android: se puede probar)
    // ------------------------------------------------------------------

    /**
     * Deja fuera lo que NO es del episodio pedido. Lo que el nombre no permita juzgar
     * se deja pasar; y un pack del que el addon dice qué archivo es este capítulo deja
     * de tratarse como pack.
     */
    fun relevant(l: List<Search.Result>, season: Int?, episode: Int?): List<Search.Result> {
        if (season == null || episode == null) return l
        return l.mapNotNull { r ->
            when (Search.episodeFit("${r.name} ${r.info}", season, episode)) {
                Search.Fit.NO -> null
                Search.Fit.PACK -> r.copy(pack = r.fileIdx == null)
                Search.Fit.OK -> r
            }
        }
    }

    /**
     * Un mismo torrent puede venir de varios motores: se queda el que trae más
     * semillas, recordando que lo dieron todos y cogiendo de cada uno el dato que
     * informe.
     */
    fun combine(all: List<Search.Result>, order: List<String>): List<Search.Result> {
        val byHash = LinkedHashMap<String, Search.Result>()
        for (r in all) {
            val prev = byHash[r.dedupKey]
            byHash[r.dedupKey] = if (prev == null) r
            else (if (r.seeders > prev.seeders) r else prev).copy(
                engine = Search.mergeEngines(prev.engine, r.engine),
                name = Search.bestName(prev.name, r.name),
                sizeBytes = maxOf(prev.sizeBytes, r.sizeBytes),
                seeders = maxOf(prev.seeders, r.seeders),
                quality = if (prev.quality != Search.QUALITY_OTHER) prev.quality else r.quality,
                lang = prev.lang ?: r.lang,
                info = prev.info.ifBlank { r.info },
                fileIdx = prev.fileIdx ?: r.fileIdx,
                // Es un pack solo si ninguno sabe qué archivo es el capítulo
                pack = (prev.pack || r.pack) && prev.fileIdx == null && r.fileIdx == null
            )
        }
        // Un pack de la cuenta ya repartido por capítulos no se enseña además entero
        val split = byHash.values.filter { it.engine == Search.ENGINE_RD && it.fileIdx != null }
            .map { it.infoHash }.toSet()
        return Search.sortByEngineAndLang(
            byHash.values.filterNot { it.infoHash in split && !(it.engine == Search.ENGINE_RD && it.fileIdx != null) },
            order
        )
    }

    /** Con qué se vio un título la última vez. */
    data class Last(val hash: String = "", val quality: String = "", val lang: String? = null)

    private val CAM = Regex("""\b(cam|camrip|hdcam|telesync|hdts|ts screener|screener|telecine)\b""")
    private fun cam(r: Search.Result) = CAM.containsMatchIn(r.name.lowercase().replace('.', ' '))

    /**
     * Los enlaces del mejor al peor para darle al botón y que se vea. Pesa, por este
     * orden: que sea el mismo de la última vez, el idioma, que ya esté en la cuenta
     * (sale al instante) y la calidad. 1080p va por delante de 4K a propósito: pesa
     * la cuarta parte y se ve en cualquier tele y con cualquier wifi.
     *
     * Si se sabe la velocidad ([speed], en Mbps), lo que no vaya a ir fluido pasa
     * detrás de lo que sí, aunque sea el de la última vez.
     */
    fun rank(
        list: List<Search.Result>, order: List<String>, cached: Set<String>, last: Last?,
        speed: Double? = null, minutes: Int = 0, tv: Boolean = false
    ): List<Search.Result> {
        fun score(r: Search.Result): Int {
            var n = 0
            if (last != null && last.hash.isNotBlank() && r.infoHash == last.hash) n += 2000
            n += when {
                r.lang == null -> 60
                last?.lang != null && r.lang == last.lang -> 420
                r.lang in order -> 400 - 60 * order.indexOf(r.lang)
                r.lang == "multi" -> 200
                else -> 0
            }
            if (r.infoHash in cached || r.engine.contains(Search.ENGINE_RD)) n += 250
            n += when {
                last != null && last.quality == r.quality && r.quality != Search.QUALITY_OTHER -> 130
                r.quality == "1080p" -> 110
                r.quality == "720p" -> 90
                r.quality == "4K" -> 70
                r.quality == Search.QUALITY_OTHER -> 40
                r.quality == "480p" -> 30
                else -> 0
            }
            if (cam(r)) n -= 600
            // Lo que va por cualquier wifi (también al enviarlo a la tele), y lo que va
            // sobrado con la velocidad que hay: se notan menos los bajones
            val need = SpeedRules.need(r, minutes)
            if (need <= 12) n += 10
            if (speed != null && need * 3 <= speed) n += 15
            if (r.pack) n -= 40
            n += when { r.seeders >= 50 -> 30; r.seeders >= 10 -> 20; r.seeders > 0 -> 10; else -> 0 }
            return n
        }
        val sorted = list.sortedByDescending { score(it) }
        val out = if (speed == null) sorted else SpeedRules.order(sorted, minutes, speed) { cam(it) }
        return if (tv) forTv(out, cached) else out
    }

    /**
     * Para una tele que ya ha rechazado las conversiones, y solo entonces: si hay otro
     * enlace IGUAL de bueno (idioma, calidad, peso parecido, igual de inmediato) que ella
     * entienda sin convertir, va primero. Si no lo hay, la elección no cambia.
     */
    private fun forTv(l: List<Search.Result>, cached: Set<String>): List<Search.Result> {
        val top = l.firstOrNull() ?: return l
        if (CastPlan.nameScore(top.name) > 0) return l
        fun ready(r: Search.Result) = r.infoHash in cached || r.engine.contains(Search.ENGINE_RD)
        val alt = l.firstOrNull {
            CastPlan.nameScore(it.name) > 0 && it.lang == top.lang && it.quality == top.quality && !cam(it) &&
                ready(it) == ready(top) && it.pack == top.pack && top.sizeBytes > 0 &&
                it.sizeBytes >= top.sizeBytes * 0.6 && it.sizeBytes <= top.sizeBytes * 1.5
        } ?: return l
        return listOf(alt) + (l - alt)
    }

    // ------------------------------------------------------------------
    //  Lo que se recuerda de cada título, en este aparato
    // ------------------------------------------------------------------

    private var ctx: Context? = null
    fun init(c: Context) { ctx = c.applicationContext }
    private fun sp() = ctx?.getSharedPreferences("vizplay_last", Context.MODE_PRIVATE)

    fun last(titleId: String): Last? = runCatching {
        val o = JSONObject(sp()?.getString(titleId, null) ?: return null)
        Last(o.optString("hash"), o.optString("quality"), o.optString("lang").ifBlank { null })
    }.getOrNull()

    fun remember(titleId: String, r: Search.Result) {
        val o = JSONObject().put("hash", r.infoHash).put("quality", r.quality).put("lang", r.lang ?: "")
        sp()?.edit()?.putString(titleId, o.toString())?.apply()
    }

    // ------------------------------------------------------------------
    //  Buscar
    // ------------------------------------------------------------------

    /**
     * Pregunta a todos los motores. [onUpdate] llega en el hilo principal cada vez que
     * contesta uno (lista, ¿ya están todos?, fallos), para ir pintando sin esperar al
     * más lento. Devuelve una función que cancela.
     */
    fun search(
        type: String, title: String, imdbId: String?, season: Int?, episode: Int?,
        onUpdate: (List<Search.Result>, Boolean, List<String>) -> Unit
    ): () -> Unit {
        var alive = true
        val acc = ArrayList<Search.Result>()
        val errs = LinkedHashSet<String>()
        val byId = imdbId != null && (type == "movie" || episode != null)
        val packs = byId && type == "series"
        var left = 1 + (if (byId) 3 else 0) + (if (packs) 3 else 0)

        fun part(list: List<Search.Result>?, err: String?) = main.post {
            if (!alive) return@post
            if (list != null) acc.addAll(relevant(list, season, episode)) else err?.let { errs.add(it) }
            left--
            onUpdate(combine(acc, Prefs.languageOrder), left <= 0, errs.toList())
        }
        // La cuenta de Real-Debrid se busca por nombre: funciona hasta sin IMDb id
        RdEngine.streams(title) { l, e -> part(l, e) }
        if (byId) {
            ExtraAddon.streams(type, imdbId!!, season, episode) { l, e -> part(l, e) }
            Peerflix.streams(type, imdbId, season, episode) { l, e -> part(l, e) }
            Torrentio.streams(type, imdbId, season, episode) { l, e -> part(l, e) }
        }
        if (packs) {
            // En castellano las series suelen publicarse enteras: hay que preguntar
            // también por los packs. Si esto falla, simplemente no hay packs.
            ExtraAddon.packs(imdbId!!, season) { l -> part(l, null) }
            Peerflix.packs(imdbId, season) { l -> part(l, null) }
            Torrentio.packs(imdbId, season) { l -> part(l, null) }
        }
        return { alive = false }
    }

    // ------------------------------------------------------------------
    //  Darle al botón y que se vea
    // ------------------------------------------------------------------

    /** Cuántos enlaces se prueban antes de rendirse. */
    private const val MAX_TRIES = 6

    /**
     * Encuentra algo que se pueda ver YA: busca, ordena y va probando enlaces hasta
     * que uno funciona. Si el primero está bloqueado, viene comprimido o Real-Debrid
     * no lo tiene, pasa al siguiente solo, en vez de enseñar un error.
     *
     * Antes de darlo por bueno mide a qué velocidad llega ESE vídeo. Si no da para
     * verlo sin parones, busca otro más ligero en el mismo idioma; si no lo hay, pone
     * el más ligero de los que han salido.
     *
     * @param minutes lo que dura, para saber cuánto pide cada enlace; 0 = no se sabe.
     * @param measure falso mientras se está viendo algo: medir le quitaría la línea y
     *   saldría una velocidad que no es. Se usa la última conocida.
     * @param have enlaces ya encontrados (la ficha abierta); null = buscarlos.
     * @param onStatus qué está haciendo, para pintarlo.
     * @param onDone (url, enlace, null) o (null, null, motivo). En el hilo principal.
     * @return función que cancela.
     */
    fun autoPlay(
        type: String, title: String, tmdbId: Int, imdbId: String?, season: Int?, episode: Int?,
        have: List<Search.Result>? = null, minutes: Int = 0, measure: Boolean = true,
        onStatus: (String) -> Unit = {},
        onDone: (String?, Search.Result?, String?) -> Unit
    ): () -> Unit {
        var alive = true
        var stopSearch: () -> Unit = {}
        val titleId = History.titleIdOf(tmdbId, type, season)

        val mins = if (minutes > 0) minutes else if (type == "series") 45 else 110
        /** El más ligero de los que funcionan pero van justos: (lo que pide, url, enlace). */
        var spare: Triple<Double, String, Search.Result>? = null

        fun play(url: String, r: Search.Result) { remember(titleId, r); onDone(url, r, null) }

        fun attempt(list: List<Search.Result>, i: Int, lastErr: String?) {
            if (!alive) return
            val r = list.getOrNull(i)
            if (r == null || i >= MAX_TRIES) {
                spare?.let { (_, url, s) -> play(url, s); return }
                onDone(null, null, lastErr ?: "No hay ningún enlace listo para ver. Elige uno de la lista.")
                return
            }
            onStatus(if (i == 0) "Preparando el vídeo…" else "Probando otro enlace (${i + 1})…")
            RealDebrid.resolve(r.magnet, r.fileIdx, season, episode, quick = true) { out ->
                main.post {
                    if (!alive) return@post
                    when (out) {
                        is RdResolver.Out.Play -> {
                            if (!measure || Speed.current()?.real == true) return@post play(out.url, r)
                            onStatus("Comprobando tu velocidad…")
                            Speed.check(out.url) { s, bytes ->
                                if (!alive) return@check
                                val need = if (bytes > 0) SpeedRules.mbps(bytes, mins) else SpeedRules.need(r, mins)
                                if (s == null || need * 1.2 <= s.mbps) return@check play(out.url, r)
                                if (spare == null || need < spare!!.first) spare = Triple(need, out.url, r)
                                val lighter = rank(
                                    list.drop(i + 1).filter { it.lang == r.lang && !cam(it) && SpeedRules.need(it, mins) < need },
                                    Prefs.languageOrder, RealDebrid.cachedHashes, null, s.mbps, mins, CastManager.pickyTv
                                )
                                onStatus("Tu internet va a ${SpeedRules.text(s.mbps)}. Buscando una versión más ligera…")
                                attempt(lighter, 0, null)
                            }
                        }
                        is RdResolver.Out.Fail -> attempt(list, i + 1, out.message)
                        else -> attempt(list, i + 1, lastErr)
                    }
                }
            }
        }

        fun go(list: List<Search.Result>, errs: List<String>) {
            // No se cuela un enlace en un idioma que no se ha pedido mientras haya otro
            val speed = Speed.current(if (measure) 30 * 60_000L else 6 * 3600_000L)?.mbps
            val ranked = rank(list, Prefs.languageOrder, RealDebrid.cachedHashes, last(titleId), speed, mins, tv = CastManager.pickyTv)
            val mine = ranked.filter { it.lang == null || it.lang == "multi" || it.lang in Prefs.languageOrder }
            attempt(mine.ifEmpty { ranked }, 0, errs.firstOrNull() ?: if (list.isEmpty()) "No se han encontrado enlaces." else null)
        }

        if (!RealDebrid.configured) {
            onDone(null, null, "Conecta Real-Debrid en Ajustes para poder ver.")
            return {}
        }
        if (!have.isNullOrEmpty()) go(have, emptyList())
        else {
            onStatus("Buscando la mejor versión…")
            var fired = false
            var late = false
            var latest: List<Search.Result> = emptyList()
            fun fire(errs: List<String>) { if (!fired && alive) { fired = true; stopSearch(); go(latest, errs) } }
            stopSearch = search(type, title, imdbId, season, episode) { l, done, errs ->
                latest = l
                if (done || (late && l.isNotEmpty())) fire(errs)
            }
            // El motor más lento no puede tener a nadie esperando
            main.postDelayed({ late = true; if (latest.isNotEmpty()) fire(emptyList()) }, 6000)
        }
        return { alive = false; stopSearch() }
    }

    /**
     * El capítulo siguiente a este, listo para ver (con el mismo pack, idioma y
     * calidad si se puede). [onDone] recibe null si no hay.
     */
    fun next(c: PlayCtx, onStatus: (String) -> Unit, onDone: (String?, PlayCtx?, String?) -> Unit): () -> Unit {
        var cancel: () -> Unit = {}
        var alive = true
        Tmdb.airedEpisodes(c.tmdbId) { eps ->
            val n = eps?.let { History.nextEpisode(it, c.season, c.episode) }
            Tmdb.imdbId("series", c.tmdbId) { imdb ->
                main.post {
                    if (!alive) return@post
                    if (n == null) {
                        onDone(null, null, if (eps == null) "Sin conexión." else "No hay más capítulos por ahora.")
                        return@post
                    }
                    cancel = autoPlay("series", c.name, c.tmdbId, imdb, n.first, n.second, measure = false, onStatus = onStatus) { url, r, err ->
                        if (url == null || r == null) onDone(null, null, err)
                        else onDone(url, c.copy(season = n.first, episode = n.second, resumeMs = 0L).withSource(r), null)
                    }
                }
            }
        }
        return { alive = false; cancel() }
    }
}
