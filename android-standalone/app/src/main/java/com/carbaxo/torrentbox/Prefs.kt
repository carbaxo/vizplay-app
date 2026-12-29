package com.carbaxo.torrentbox

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Preferencias locales del dispositivo: orden de idiomas preferido para ordenar
 * las fuentes. El orden también puede venir de la nube (settings del perfil);
 * aquí se guarda la copia efectiva.
 *
 * También: dónde guardar las descargas, si valen los datos móviles, con qué
 * reproductor abrir el vídeo y cómo emitir a la TV.
 */
object Prefs {
    private const val FILE = "tcv_prefs"
    private lateinit var appCtx: Context

    // Estado observable por Compose
    val languageOrder = mutableStateListOf<String>()

    /**
     * Motor de búsqueda elegido en la ficha (Todos / Torrentio / Peerflix). Se
     * recuerda entre títulos y lo reutiliza el siguiente episodio, como Stremio.
     */
    var engine by mutableStateOf(Search.ENGINE_ALL)
        private set

    /**
     * URL propia del addon Peerflix. Vacío = se usa la pública
     * (https://peerflix.mov). Si el usuario configura el suyo en
     * config.peerflix.mov (p. ej. con su Real-Debrid), pega aquí esa URL.
     */
    var peerflixUrl by mutableStateOf("")
        private set

    /**
     * URL de un addon de Stremio **extra**, a elección del usuario. Vacío = no hay
     * addon extra y ese motor no existe. Ver [ExtraAddon] para el por qué no es un
     * addon fijo. No hace falta configurarlo con Real-Debrid: la app manda el
     * magnet a RD por su cuenta.
     */
    var extraAddonUrl by mutableStateOf("")
        private set

    /**
     * Descargar también con datos móviles (y en roaming). Activado por defecto:
     * si se desactiva, la descarga espera a tener WiFi.
     */
    var downloadOverMobile by mutableStateOf(true)
        private set

    /**
     * Carpeta elegida por el usuario para las descargas, como Uri de árbol del
     * Storage Access Framework. Vacío = la carpeta privada de la app.
     *
     * Se guarda el Uri y no una ruta porque desde Android 10 una app no puede
     * escribir por ruta fuera de lo suyo: hay que pasar por el permiso
     * persistente que concede el propio selector del sistema.
     */
    var downloadTree by mutableStateOf("")
        private set

    /**
     * Lista M3U propia de canales de TV. Vacío = los canales integrados de RTVE.
     */
    var iptvUrl by mutableStateOf("")
        private set

    fun saveIptvUrl(u: String) {
        iptvUrl = u.trim()
        sp().edit().putString("iptvUrl", iptvUrl).apply()
        Iptv.load()
    }

    /** Fuente externa de TV elegida por adultos; nunca se consulta automáticamente. */
    var liveCatalogUrl by mutableStateOf("")
        private set

    fun saveLiveCatalogUrl(u: String) {
        liveCatalogUrl = u.trim()
        sp().edit().putString("liveCatalogUrl", liveCatalogUrl).apply()
    }

    /** Mientras se ve un canal de Ace Stream, compartirlo con los demás (AceStream). */
    var aceShare by mutableStateOf(false)
        private set

    fun saveAceShare(on: Boolean) {
        aceShare = on
        sp().edit().putBoolean("aceShare", on).apply()
    }

    fun saveDownloadTree(uri: String) {
        downloadTree = uri.trim()
        sp().edit().putString("dlTree", downloadTree).apply()
    }

    fun saveDownloadOverMobile(on: Boolean) {
        downloadOverMobile = on
        sp().edit().putBoolean("dlOverMobile", on).apply()
    }

    // --- Con qué se reproduce: el reproductor de la app u otra app ---
    const val PLAYER_APP = "app"          // el reproductor propio
    const val PLAYER_VLC = "vlc"          // siempre VLC, sin preguntar
    const val PLAYER_ASK = "ask"          // preguntar cada vez
    const val PLAYER_EXTERNAL = "external" // otra app (diálogo "abrir con…")

    var playerMode by mutableStateOf(PLAYER_APP)
        private set

    fun savePlayerMode(mode: String) {
        playerMode = mode
        sp().edit().putString("playerMode", mode).apply()
    }

    /**
     * Emitir a la TV con VLC en vez de con el Chromecast de la propia app.
     * VLC transcodifica en el móvil, así que se come cualquier MKV con DTS, pero
     * el vídeo pasa por el teléfono y hay que darle al icono de emitir DENTRO de
     * VLC: no existe forma de decírselo desde fuera.
     */
    var castWithVlc by mutableStateOf(false)
        private set

    fun saveCastWithVlc(on: Boolean) {
        castWithVlc = on
        sp().edit().putBoolean("castWithVlc", on).apply()
    }

    // Nota: aquí ya no hay almacén cifrado. Lo tenía solo por el token de GitHub,
    // que desapareció al hacerse público el repositorio. El token de Real-Debrid,
    // que sí es sensible, sigue cifrado en su propio almacén (ver RealDebrid.init).

    /** Lo último que se ha buscado, para no volver a escribirlo con el mando. */
    val recentSearches = mutableStateListOf<String>()

    fun addRecentSearch(q: String) {
        val t = q.trim()
        if (t.length < 2) return
        recentSearches.removeAll { it.equals(t, true) }
        recentSearches.add(0, t)
        while (recentSearches.size > 8) recentSearches.removeAt(recentSearches.size - 1)
        sp().edit().putString("recentSearches", recentSearches.joinToString("\n")).apply()
    }

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        val sp = appCtx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val order = sp.getString("langOrder", null)
            ?.split(",")?.map { it.trim() }?.filter { Lang.byCode(it) != null }
            ?.takeIf { it.isNotEmpty() } ?: Lang.DEFAULT_ORDER
        languageOrder.clear(); languageOrder.addAll(order)
        recentSearches.clear()
        recentSearches.addAll(sp.getString("recentSearches", "").orEmpty().lines().filter { it.isNotBlank() })
        engine = sp.getString("engine", Search.ENGINE_ALL) ?: Search.ENGINE_ALL
        peerflixUrl = sp.getString("peerflixUrl", "") ?: ""
        extraAddonUrl = sp.getString("extraAddonUrl", "") ?: ""
        downloadOverMobile = sp.getBoolean("dlOverMobile", true)
        downloadTree = sp.getString("dlTree", "") ?: ""
        iptvUrl = sp.getString("iptvUrl", "") ?: ""
        liveCatalogUrl = sp.getString("liveCatalogUrl", "") ?: ""
        playerMode = sp.getString("playerMode", PLAYER_APP) ?: PLAYER_APP
        castWithVlc = sp.getBoolean("castWithVlc", false)
        aceShare = sp.getBoolean("aceShare", false)
    }

    fun savePeerflixUrl(u: String) {
        peerflixUrl = u.trim()
        sp().edit().putString("peerflixUrl", peerflixUrl).apply()
    }

    fun saveExtraAddonUrl(u: String) {
        extraAddonUrl = u.trim()
        sp().edit().putString("extraAddonUrl", extraAddonUrl).apply()
    }

    /**
     * Cambia el motor elegido y lo recuerda. No puede llamarse "setEngine":
     * la propiedad `engine` ya genera ese setter en la JVM y chocarían.
     */
    fun selectEngine(e: String) {
        engine = e
        sp().edit().putString("engine", e).apply()
    }

    private fun sp() = appCtx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun setLanguageOrder(order: List<String>) {
        languageOrder.clear(); languageOrder.addAll(order)
        sp().edit().putString("langOrder", order.joinToString(",")).apply()
        // Sube el idioma principal a la nube (settings del perfil), como la web
        runCatching { Sync.saveSettingsLanguage(primaryTmdbLang()) }
    }

    /** Idioma principal en formato TMDB (para catálogos y fichas). */
    fun primaryTmdbLang(): String =
        Lang.byCode(languageOrder.firstOrNull() ?: "es-ES")?.tmdb ?: "es-ES"
}
