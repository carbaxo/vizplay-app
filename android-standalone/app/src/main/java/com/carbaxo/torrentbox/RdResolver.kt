package com.carbaxo.torrentbox

import org.json.JSONArray
import org.json.JSONObject

/**
 * De un magnet a un vídeo que se pueda reproducir, pasando por Real-Debrid.
 *
 * **Los comprimidos.** Real-Debrid, cuando se le marcan varios archivos de un pack,
 * a veces no los da sueltos: los mete todos en un único `.rar`. Un `.rar` no se
 * puede reproducir ni emitir, y bajarlo entero para descomprimirlo en el móvil o en
 * la tele (que pueden ser 40 GB) no es viable. La salida es no pedirlo así: se
 * vuelve a añadir el mismo torrent marcando SOLO el capítulo que se quiere, y
 * entonces lo da suelto, listo para ver. Nunca hay nada que descomprimir.
 *
 * Todo es BLOQUEANTE: se llama desde un hilo de trabajo ([RealDebrid.resolve]).
 * No depende de Android ni de la red ([api] se le pasa), así que se puede probar.
 */
class RdResolver(
    /** (método, ruta, formulario) -> cuerpo de la respuesta. Lanza si falla. */
    private val api: (String, String, Map<String, String>?) -> String,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) }
) {
    sealed class Out {
        data class Play(val url: String, val name: String, val downloadId: String) : Out()
        data class Pick(val files: List<Item>) : Out()
        /** Real-Debrid no lo tiene y lo está bajando a sus servidores. */
        data class Wait(val percent: Int) : Out()
        data class Fail(val message: String) : Out()
    }

    /**
     * Un archivo de un pack, para elegirlo. [link] vacío = todavía no hay enlace
     * suelto (venía comprimido) y se pide al elegirlo, con [fileId].
     */
    data class Item(val name: String, val bytes: Long, val link: String, val fileId: Int)

    private class Broken(msg: String) : RuntimeException(msg)

    /** Torrents ya añadidos en esta sesión, para no repetirlos en cada reintento. */
    private val known = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun obj(method: String, path: String, form: Map<String, String>? = null): JSONObject =
        api(method, path, form).let { if (it.isBlank()) JSONObject() else JSONObject(it) }

    private fun info(id: String) = obj("GET", "/torrents/info/$id")

    private fun hashOf(magnet: String): String =
        Regex("btih:([a-zA-Z0-9]+)", RegexOption.IGNORE_CASE).find(magnet)?.groupValues?.get(1)?.lowercase() ?: magnet

    /**
     * El mismo torrent, si ya está en la cuenta (mejor si está terminado): así no se
     * añade dos veces.
     */
    private fun existing(hash: String): String? = runCatching {
        val arr = JSONArray(api("GET", "/torrents?limit=100", null).ifBlank { "[]" })
        val same = (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { it.optString("hash").equals(hash, true) && it.optString("status") !in BAD }
        (same.firstOrNull { it.optString("status") == "downloaded" } ?: same.firstOrNull())?.optString("id")
    }.getOrNull()

    private fun add(magnet: String): String {
        val id = obj("POST", "/torrents/addMagnet", mapOf("magnet" to magnet)).optString("id")
        if (id.isBlank()) throw Broken("Real-Debrid no aceptó el enlace.")
        return id
    }

    private fun filesOf(inf: JSONObject): List<Packs.F> {
        val fs = inf.optJSONArray("files") ?: return emptyList()
        return (0 until fs.length()).map { i ->
            val f = fs.getJSONObject(i)
            Packs.F(f.optInt("id"), f.optString("path"), f.optLong("bytes"), f.optInt("selected", 0) == 1)
        }
    }

    /**
     * Espera a que el torrent esté listo, marcando los archivos cuando RD lo pida.
     * @param only marcar solo este archivo; null = todos los vídeos.
     */
    private fun settle(id: String, only: Int?, tries: Int): JSONObject {
        var inf = info(id)
        var marked = false
        var n = 0
        while (true) {
            when (val st = inf.optString("status")) {
                "downloaded" -> return inf
                "waiting_files_selection" -> if (!marked) {
                    val files = filesOf(inf)
                    val vids = Packs.videos(files)
                    if (vids.isEmpty()) {
                        runCatching { api("DELETE", "/torrents/delete/$id", null) }
                        known.values.remove(id)
                        throw Broken(if (files.any { Packs.isArchive(it.path) }) COMPRESSED else NO_VIDEO)
                    }
                    val sel = only?.toString() ?: vids.joinToString(",") { it.id.toString() }
                    api("POST", "/torrents/selectFiles/$id", mapOf("files" to sel))
                    marked = true
                }
                "magnet_error", "error", "virus", "dead" -> {
                    known.values.remove(id)
                    throw Broken(
                        when (st) {
                            "dead" -> "Nadie está compartiendo este enlace. Prueba otro."
                            "virus" -> "Real-Debrid lo ha rechazado por contener un virus."
                            else -> "Real-Debrid no ha podido con este enlace. Prueba otro."
                        }
                    )
                }
            }
            if (n++ >= tries) return inf
            sleep(if (n < 4) 700L else 1500L)
            inf = info(id)
        }
    }

    /**
     * Los archivos listos con su enlace. RD da los enlaces en el MISMO orden que los
     * archivos marcados; si no hay tantos enlaces como archivos es que los ha metido
     * en un comprimido, y entonces van sin enlace.
     */
    fun items(inf: JSONObject): List<Item> {
        val sel = filesOf(inf).filter { it.selected }
        val links = inf.optJSONArray("links")
        val sueltos = links != null && links.length() == sel.size
        return sel.mapIndexed { i, f ->
            Item(f.path.trimStart('/'), f.bytes, if (sueltos) links!!.optString(i) else "", f.id)
        }.filter { Packs.isVideo(it.name) }.sortedWith { a, b -> Search.naturalCompare(a.name, b.name) }
    }

    private fun unrestrict(link: String): Out {
        val un = obj("POST", "/unrestrict/link", mapOf("link" to link))
        val url = un.optString("download")
        if (url.isBlank()) return Out.Fail("Real-Debrid no devolvió un enlace para ver.")
        return Out.Play(url, un.optString("filename").ifBlank { "video" }, un.optString("id"))
    }

    /** ¿Lo que devuelve RD es un comprimido y no el vídeo? */
    private fun packed(o: Out) = o is Out.Play && (Packs.isArchive(o.name) || Packs.isArchive(o.url.substringBefore('?')))

    /** Vuelve a añadir el torrent marcando SOLO este archivo, para que venga suelto. */
    private fun alone(magnet: String, fileId: Int, tries: Int): Out {
        val key = "${hashOf(magnet)}#$fileId"
        val id = known[key] ?: add(magnet).also { known[key] = it }
        val inf = settle(id, fileId, tries)
        if (inf.optString("status") != "downloaded") return Out.Wait(inf.optInt("progress", 0))
        val link = inf.optJSONArray("links")?.optString(0).orEmpty()
        if (link.isBlank()) return Out.Fail("Real-Debrid no devolvió ningún enlace.")
        val out = unrestrict(link)
        return if (packed(out)) Out.Fail(COMPRESSED) else out
    }

    /**
     * @param quick no esperar: si RD no lo tiene ya, se deja la cuenta como estaba y
     *   se contesta [Out.Wait]. Es para probar varios enlaces seguidos sin llenar la
     *   cuenta de descargas a medias.
     * @param pickFile abrir la lista aunque se pueda deducir el capítulo.
     */
    fun resolve(
        magnet: String, fileIdx: Int?, season: Int?, episode: Int?,
        quick: Boolean = false, pickFile: Boolean = false
    ): Out {
        val hash = hashOf(magnet)
        return guard(hash) {
            var mine = false
            val id = known[hash] ?: existing(hash)?.also { known[hash] = it }
                ?: add(magnet).also { known[hash] = it; mine = true }
            val inf = settle(id, null, if (quick) 4 else 12)
            if (inf.optString("status") != "downloaded") {
                if (quick && mine) {
                    known.remove(hash)
                    runCatching { api("DELETE", "/torrents/delete/$id", null) }
                }
                return@guard Out.Wait(inf.optInt("progress", 0))
            }
            val all = filesOf(inf)
            // Si estaba en la cuenta con solo unos archivos marcados, el que se pide
            // puede no estar entre los listos: se elige entre TODOS.
            val listos = items(inf)
            if (pickFile) return@guard if (listos.isEmpty()) Out.Fail(NO_VIDEO) else Out.Pick(listos)
            when (val c = Packs.choose(all, fileIdx, season, episode)) {
                is Packs.Choice.One -> {
                    val link = listos.firstOrNull { it.fileId == c.file.id }?.link.orEmpty()
                    val out = if (link.isNotBlank()) unrestrict(link) else null
                    if (out != null && !packed(out)) out else alone(magnet, c.file.id, if (quick) 4 else 12)
                }
                is Packs.Choice.Ask -> Out.Pick(
                    c.files.map { f ->
                        listos.firstOrNull { it.fileId == f.id } ?: Item(f.path.trimStart('/'), f.bytes, "", f.id)
                    }
                )
                Packs.Choice.Compressed -> Out.Fail(COMPRESSED)
                Packs.Choice.Nothing -> Out.Fail(NO_VIDEO)
            }
        }
    }

    /** Un archivo ya elegido de la lista de un pack. */
    fun open(magnet: String, item: Item): Out = guard("${hashOf(magnet)}#${item.fileId}") {
        val out = if (item.link.isNotBlank()) unrestrict(item.link) else null
        when {
            out != null && !packed(out) -> out
            magnet.isBlank() -> Out.Fail(COMPRESSED)
            else -> alone(magnet, item.fileId, 12)
        }
    }

    private inline fun guard(key: String, block: () -> Out): Out = try {
        block()
    } catch (e: Broken) {
        Out.Fail(e.message ?: "Error de Real-Debrid.")
    } catch (e: Throwable) {
        // Puede que lo hayan borrado de la cuenta: el próximo intento lo añade otra vez
        known.remove(key)
        Out.Fail(e.message ?: "No se pudo hablar con Real-Debrid.")
    }

    companion object {
        private val BAD = setOf("magnet_error", "error", "virus", "dead")
        const val COMPRESSED =
            "Este enlace viene comprimido (.rar o .zip) y no se puede ver directamente. Prueba otro."
        const val NO_VIDEO = "Este enlace no trae ningún vídeo."
    }
}
