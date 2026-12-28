package com.carbaxo.torrentbox

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Lo visto y por dónde vas, guardado en el aparato y sincronizado con la nube
 * (states[perfil].progress, mismo esquema que la web y el escritorio).
 *
 * Las reglas (qué es «visto», qué sale en Continuar viendo, cómo se juntan dos
 * listas) están en [History]; aquí solo se guarda.
 *
 * Cada PERFIL tiene su copia en el aparato. Antes había una sola para todos, y al
 * cambiar de perfil se pisaba con la de la nube: si la última subida no había
 * llegado, se perdía.
 */
object WatchStore {

    private lateinit var appCtx: Context
    val list = mutableStateListOf<History.Prog>()

    /** De quién es la lista cargada: "uid:perfil", o vacío sin sesión. */
    private var scope = ""

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        scope = sp().getString("progressScope", "") ?: ""
        list.clear(); list.addAll(readLocal(scope))
        nextCache.clear(); loadNextCache()
    }

    private fun sp() = appCtx.getSharedPreferences("tcv_prefs", Context.MODE_PRIVATE)
    private fun prefKey(s: String) = if (s.isBlank()) "progress" else "progress:$s"

    private fun iso() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

    private fun readLocal(s: String): List<History.Prog> = runCatching {
        parse(JSONArray(sp().getString(prefKey(s), null) ?: "[]"))
    }.getOrDefault(emptyList())

    private fun persistLocal() {
        sp().edit().putString(prefKey(scope), toJson().toString()).apply()
    }

    private fun toJson(): JSONArray = JSONArray().apply { toMaps(list).forEach { put(JSONObject(it)) } }

    private fun parse(arr: JSONArray): List<History.Prog> {
        val out = ArrayList<History.Prog>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val key = o.optString("key")
            if (key.isBlank()) continue
            out.add(
                History.Prog(
                    key = key,
                    titleId = o.optString("titleId", key),
                    tmdbId = o.optInt("tmdbId", Regex("(\\d+)").find(o.optString("titleId", key))?.value?.toIntOrNull() ?: 0),
                    type = if (o.optString("type") == "series" || key.startsWith("series")) "series" else "movie",
                    season = if (o.has("season")) o.optInt("season") else null,
                    episode = if (o.has("episode")) o.optInt("episode") else null,
                    name = History.cleanName(o.optString("name", "")),
                    poster = o.optString("poster", "").takeIf { it.isNotBlank() && it != "null" },
                    position = o.optDouble("position", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                    duration = o.optDouble("duration", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                    watched = o.optBoolean("watched", false),
                    updatedAt = o.optString("updatedAt", ""),
                    hidden = o.optBoolean("hidden", false)
                )
            )
        }
        return out
    }

    /** Lo que se lee de Firestore, ya con forma de lista. */
    fun parseMaps(maps: List<Map<String, Any?>>): List<History.Prog> =
        parse(JSONArray().apply { maps.forEach { put(JSONObject(it)) } })

    /** Para escribir en Firestore (states[perfil].progress). */
    fun toMaps(ps: List<History.Prog>): List<Map<String, Any?>> = ps.map { p ->
        val m = HashMap<String, Any?>()
        m["key"] = p.key; m["titleId"] = p.titleId; m["tmdbId"] = p.tmdbId; m["type"] = p.type
        if (p.season != null) m["season"] = p.season
        if (p.episode != null) m["episode"] = p.episode
        m["name"] = p.name; if (p.poster != null) m["poster"] = p.poster
        m["position"] = p.position; m["duration"] = p.duration
        m["watched"] = p.watched; m["updatedAt"] = p.updatedAt
        if (p.hidden) m["hidden"] = true
        m
    }

    // ------------------------------------------------------------------
    //  Perfiles y nube
    // ------------------------------------------------------------------

    /**
     * Pasa a la lista de un perfil y le JUNTA lo que traiga la nube.
     *
     * Lo que se hubiera visto antes de tener cuenta (o con una versión anterior de
     * la app, que no separaba por perfil) se incorpora al primer perfil que se
     * elija, en vez de perderse.
     *
     * @return true si aquí había algo que la nube no tiene y hay que subirlo.
     */
    fun openProfile(uid: String, profileId: String, cloud: List<History.Prog>): Boolean {
        val nuevo = "$uid:$profileId"
        val anon = if (scope.isBlank()) list.toList() else readLocal("")
        val mine = if (scope == nuevo) list.toList() else readLocal(nuevo)
        val merged = History.merge(History.merge(mine, anon), cloud)
        scope = nuevo
        list.clear(); list.addAll(merged)
        sp().edit().putString("progressScope", scope).remove(prefKey("")).apply()
        persistLocal()
        val enNube = cloud.associateBy { it.key }
        return merged.any { it.updatedAt > (enNube[it.key]?.updatedAt ?: "") }
    }

    /** Junta lo que ha llegado de la nube con la lista abierta. */
    fun mergeCloud(uid: String, profileId: String, cloud: List<History.Prog>) {
        if (scope != "$uid:$profileId") return
        val merged = History.merge(list.toList(), cloud)
        if (merged == list.toList()) return
        list.clear(); list.addAll(merged); persistLocal()
    }

    /** Al cerrar sesión: lo de esa cuenta deja de verse (sigue guardado). */
    fun closeProfile() {
        scope = ""
        list.clear(); list.addAll(readLocal(""))
        sp().edit().putString("progressScope", "").apply()
    }

    /**
     * En disco se guarda siempre (es barato y local), pero a la nube no se va más
     * de una vez cada 30 s: con el autoguardado del reproductor, si no, serían seis
     * escrituras por minuto durante toda la película.
     *
     * Lo que SÍ sube en el momento es el «visto» y lo que se toca a mano.
     */
    private var ultimaNube = 0L
    private const val NUBE_MIN_MS = 30_000L

    private fun subirNube(forzar: Boolean) {
        val ahora = System.currentTimeMillis()
        if (!forzar && ahora - ultimaNube < NUBE_MIN_MS) return
        ultimaNube = ahora
        // no-op si no hay sesión o perfil activo
        runCatching { Sync.saveProgressCloud(list.toList()) }
    }

    /**
     * Sube ya lo que haya pendiente. Se llama al salir del reproductor: si no, la
     * última posición podía quedarse esperando a que pasaran los 30 s.
     */
    fun flush() = subirNube(true)

    private fun upsert(p: History.Prog, forzar: Boolean) {
        val i = list.indexOfFirst { it.key == p.key }
        if (i >= 0) list.removeAt(i)
        list.add(0, p)
        while (list.size > History.MAX) list.removeAt(list.size - 1)
        persistLocal()
        subirNube(forzar)
    }

    // ------------------------------------------------------------------
    //  Apuntar
    // ------------------------------------------------------------------

    /** Registra por dónde va la reproducción (en segundos). */
    fun record(
        tmdbId: Int, type: String, season: Int?, episode: Int?,
        name: String, poster: String?, position: Double, duration: Double
    ) {
        if (tmdbId <= 0 || position < 5) return
        val key = History.keyOf(tmdbId, type, season, episode)
        val prev = progressFor(key)
        val isSeries = type == "series" && season != null
        val p = History.advance(
            prev,
            History.Prog(
                key, History.titleIdOf(tmdbId, type, season), tmdbId,
                if (isSeries) "series" else "movie", season, episode, name, poster,
                position, duration, watched = false, updatedAt = iso()
            )
        )
        upsert(p, forzar = p.watched && prev?.watched != true)
    }

    /**
     * Marca algo como VISTO: al llegar al final del vídeo o a mano. No depende de
     * la duración, porque al terminar muchos reproductores dejan la posición en 0 o
     * no llegan a saber cuánto dura un stream.
     */
    fun markWatched(tmdbId: Int, type: String, season: Int?, episode: Int?, name: String, poster: String?) {
        if (tmdbId <= 0) return
        val key = History.keyOf(tmdbId, type, season, episode)
        val prev = progressFor(key)
        val dur = prev?.duration ?: 0.0
        val isSeries = type == "series" && season != null
        upsert(
            History.Prog(
                key, History.titleIdOf(tmdbId, type, season), tmdbId,
                if (isSeries) "series" else "movie", season, episode,
                name.ifBlank { prev?.name ?: "" }, poster ?: prev?.poster,
                // Sin duración la posición va a 0: si se quedara la que hubiera, el
                // capítulo contaría como «a medias».
                position = dur, duration = dur, watched = true, updatedAt = iso()
            ),
            forzar = true
        )
    }

    /** Marca de una vez todos los capítulos de una temporada hasta [episode]. */
    fun markUpTo(tmdbId: Int, season: Int, episode: Int, name: String, poster: String?) {
        val now = iso()
        for (e in 1..episode) {
            val key = History.keyOf(tmdbId, "series", season, e)
            val prev = progressFor(key)
            if (prev?.watched == true) continue
            val dur = prev?.duration ?: 0.0
            list.removeAll { it.key == key }
            list.add(
                0, History.Prog(
                    key, "series:$tmdbId", tmdbId, "series", season, e, name, poster ?: prev?.poster,
                    position = dur, duration = dur, watched = true, updatedAt = now
                )
            )
        }
        // El último toca el reloj otra vez: es por donde se sigue
        progressFor(History.keyOf(tmdbId, "series", season, episode))?.let { upsert(it.copy(updatedAt = iso()), true) }
    }

    /** Vuelve a dejar algo «sin ver». Queda una marca para que la nube no lo reviva. */
    fun forget(tmdbId: Int, type: String, season: Int?, episode: Int?) {
        val prev = progressFor(History.keyOf(tmdbId, type, season, episode)) ?: return
        upsert(prev.copy(position = 0.0, watched = false, hidden = false, updatedAt = iso()), forzar = true)
    }

    /**
     * Quita un título de «Continuar viendo» sin perder por dónde ibas: si lo vuelves
     * a abrir, se puede reanudar.
     */
    fun hideFromContinue(titleId: String) {
        val p = list.filter { it.titleId == titleId && !it.isBlank }.maxByOrNull { it.updatedAt } ?: return
        upsert(p.copy(hidden = true, updatedAt = iso()), forzar = true)
    }

    // ------------------------------------------------------------------
    //  Consultar
    // ------------------------------------------------------------------

    fun progressFor(key: String): History.Prog? = list.firstOrNull { it.key == key }

    fun isWatched(tmdbId: Int, type: String, season: Int?, episode: Int?): Boolean =
        progressFor(History.keyOf(tmdbId, type, season, episode))?.watched == true

    /**
     * La marca «✓ Visto» de la carátula. Solo en películas: una serie salía como
     * vista en cuanto acababas UN capítulo.
     */
    fun isWatchedTitle(type: String, tmdbId: Int): Boolean =
        type != "series" && isWatched(tmdbId, "movie", null, null)

    /** Por dónde seguir, en milisegundos; 0 si toca empezar desde el principio. */
    fun resumeMs(tmdbId: Int, type: String, season: Int?, episode: Int?): Long =
        progressFor(History.keyOf(tmdbId, type, season, episode))
            ?.takeIf { it.inProgress }?.let { (it.position * 1000).toLong() } ?: 0L

    /** Lo último que se vio de una serie, para abrir la ficha por ahí. */
    fun lastEpisodeOf(tmdbId: Int): History.Prog? =
        list.filter { it.titleId == "series:$tmdbId" && !it.isBlank }.maxByOrNull { it.updatedAt }

    fun continueWatching(): List<History.Item> =
        History.continueItems(list.toList()) { airedEpisodes(it) }

    /**
     * Semillas para recomendaciones: títulos vistos o en curso, recientes. El
     * recorte a 6 va DESPUÉS de filtrar por tipo; si no, con el filtro en Series
     * las seis últimas podían ser todas películas.
     */
    fun seeds(type: String? = null): List<Pair<Int, String>> = History.titles(list.toList())
        .filter { type == null || it.type == type }
        .map { it.tmdbId to it.type }
        .distinct()
        .filter { it.first > 0 }
        .take(6)

    // ------------------------------------------------------------------
    //  Cuántos capítulos hay emitidos (para ofrecer el siguiente)
    // ------------------------------------------------------------------

    private val nextCache = mutableStateMapOf<Int, Map<Int, Int>>()
    private val asked = HashMap<Int, Long>()
    private const val TTL_MS = 6 * 3600_000L

    /**
     * Capítulos emitidos por temporada. Contesta con lo que haya guardado y, si es
     * viejo, lo vuelve a pedir por detrás: al llegar, la pantalla se repinta sola.
     */
    private fun airedEpisodes(tmdbId: Int): Map<Int, Int>? {
        val now = System.currentTimeMillis()
        if (Tmdb.hasKey && now - (asked[tmdbId] ?: 0L) > TTL_MS) {
            asked[tmdbId] = now
            Tmdb.airedEpisodes(tmdbId) { eps ->
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (eps == null) asked.remove(tmdbId)
                    else if (nextCache[tmdbId] != eps) { nextCache[tmdbId] = eps; saveNextCache() }
                }
            }
        }
        return nextCache[tmdbId]
    }

    private fun saveNextCache() {
        val o = JSONObject()
        nextCache.forEach { (id, eps) ->
            o.put(id.toString(), JSONObject().apply { eps.forEach { (s, n) -> put(s.toString(), n) } })
        }
        sp().edit().putString("airedEpisodes", o.toString()).apply()
    }

    private fun loadNextCache() {
        runCatching {
            val o = JSONObject(sp().getString("airedEpisodes", null) ?: return)
            for (id in o.keys()) {
                val e = o.getJSONObject(id)
                nextCache[id.toInt()] = e.keys().asSequence().associate { it.toInt() to e.getInt(it) }
            }
        }
    }
}
