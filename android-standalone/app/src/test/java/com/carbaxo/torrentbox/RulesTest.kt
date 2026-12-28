package com.carbaxo.torrentbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryTest {
    private fun p(
        id: Int, s: Int? = null, e: Int? = null, pos: Double = 0.0, dur: Double = 1000.0,
        watched: Boolean = false, at: String = "2026-01-01", hidden: Boolean = false
    ): History.Prog {
        val type = if (s != null) "series" else "movie"
        return History.Prog(
            History.keyOf(id, type, s, e), History.titleIdOf(id, type, s), id, type, s, e,
            "Título $id", null, pos, dur, watched, at, hidden
        )
    }

    private val eps: (Int) -> Map<Int, Int>? = { mapOf(1 to 3, 2 to 2) }

    @Test fun `al unir gana lo mas reciente de cada titulo`() {
        val m = History.merge(
            listOf(p(1, pos = 100.0, at = "2026-01-02"), p(2, pos = 50.0)),
            listOf(p(1, pos = 900.0, at = "2026-01-01"), p(3, pos = 70.0))
        )
        assertEquals(setOf(1, 2, 3), m.map { it.tmdbId }.toSet())
        assertEquals(100.0, m.first { it.tmdbId == 1 }.position, 0.0)
    }

    @Test fun `volver a ver algo no le quita el visto`() {
        val r = History.advance(p(1, watched = true), p(1, pos = 60.0))
        assertTrue(r.watched)
        assertTrue(r.inProgress)
    }

    @Test fun `a partir del 90 por ciento esta visto`() {
        assertFalse(History.advance(null, p(1, pos = 890.0)).watched)
        assertTrue(History.advance(null, p(1, pos = 900.0)).watched)
    }

    @Test fun `una tarjeta por serie, la de lo ultimo que se toco`() {
        val c = History.continueItems(
            listOf(p(7, 1, 1, 200.0, at = "2026-01-01"), p(7, 1, 2, 300.0, at = "2026-01-03"), p(8, pos = 100.0, at = "2026-01-02")), eps
        )
        assertEquals(listOf(7, 8), c.map { it.prog.tmdbId })
        assertEquals(2, c[0].episode)
    }

    @Test fun `al acabar un capitulo sale el siguiente`() {
        val c = History.continueItems(listOf(p(7, 1, 3, watched = true)), eps).single()
        assertTrue(c.isNext)
        assertEquals(2 to 1, c.season to c.episode)
    }

    @Test fun `el ultimo capitulo no ofrece nada`() =
        assertTrue(History.continueItems(listOf(p(7, 2, 2, watched = true)), eps).isEmpty())

    @Test fun `lo quitado a mano y lo borrado no salen`() = assertTrue(
        History.continueItems(listOf(p(1, pos = 100.0, hidden = true), p(2)), eps).isEmpty()
    )
}

class PacksTest {
    private fun f(id: Int, path: String, mb: Long = 1000) = Packs.F(id, path, mb shl 20)
    private val season = (1..10).map { f(it, "/Serie S02/Serie.S02E%02d.1080p.mkv".format(it)) } + f(11, "/Serie S02/leeme.txt", 0)

    @Test fun `de una temporada sale el capitulo pedido`() =
        assertEquals(Packs.Choice.One(season[6]), Packs.choose(season, null, 2, 7))

    @Test fun `si el buscador apunta a otro capitulo manda el nombre`() =
        assertEquals(Packs.Choice.One(season[6]), Packs.choose(season, 0, 2, 7))

    @Test fun `numeros sueltos dentro de la carpeta de la temporada`() {
        val l = listOf(f(1, "/Temporada 1/05 - Uno.avi"), f(2, "/Temporada 2/05 - Dos.avi"))
        assertEquals(Packs.Choice.One(l[1]), Packs.choose(l, null, 2, 5))
    }

    @Test fun `en una pelicula se ignora la muestra`() {
        val l = listOf(f(1, "/Peli/Sample.mkv", 30), f(2, "/Peli/Peli.mkv", 8000))
        assertEquals(Packs.Choice.One(l[1]), Packs.choose(l, null, null, null))
    }

    @Test fun `una trilogia se pregunta`() {
        val l = (1..3).map { f(it, "/Trilogia/Parte $it.mkv", 8000) }
        assertTrue(Packs.choose(l, null, null, null) is Packs.Choice.Ask)
    }

    @Test fun `solo comprimidos`() =
        assertEquals(Packs.Choice.Compressed, Packs.choose(listOf(f(1, "/Peli.rar")), null, null, null))
}

/** Un Real-Debrid de mentira: con varios archivos marcados, los mete en un .rar. */
private class FakeRd(val names: List<String>, val packs: Boolean, val cached: Boolean = true) {
    class T(val hash: String, var sel: Set<Int> = emptySet())
    val torrents = LinkedHashMap<String, T>()
    val calls = ArrayList<String>()

    fun api(m: String, path: String, form: Map<String, String>?): String {
        calls.add("$m $path")
        val id = path.substringAfterLast('/')
        return when {
            path.startsWith("/torrents?") -> JSONArray(torrents.map { (k, t) ->
                JSONObject().put("id", k).put("hash", t.hash).put("status", "downloaded")
            }).toString()
            path == "/torrents/addMagnet" -> "t${torrents.size + 1}".let { torrents[it] = T("abc"); """{"id":"$it"}""" }
            path.startsWith("/torrents/selectFiles") -> { torrents[id]!!.sel = form!!["files"]!!.split(",").map { it.toInt() }.toSet(); "" }
            path.startsWith("/torrents/delete") -> { torrents.remove(id); "" }
            path.startsWith("/torrents/info") -> {
                val t = torrents[id]!!
                val rar = packs && t.sel.size > 1
                val links = if (rar) listOf("rar") else t.sel.sorted().map { "l$it" }
                JSONObject().put("status", if (t.sel.isEmpty()) "waiting_files_selection" else if (cached) "downloaded" else "downloading")
                    .put("progress", if (cached) 100 else 12)
                    .put("files", JSONArray(names.mapIndexed { i, n ->
                        JSONObject().put("id", i + 1).put("path", "/$n").put("bytes", 1_000_000_000L).put("selected", if (i + 1 in t.sel) 1 else 0)
                    }))
                    .put("links", JSONArray(links)).toString()
            }
            path == "/unrestrict/link" -> {
                val l = form!!["link"]!!
                val n = if (l == "rar") "pack.rar" else names[l.drop(1).toInt() - 1]
                JSONObject().put("download", "https://x/$n").put("filename", n).put("id", l).toString()
            }
            else -> error(path)
        }
    }
}

class RdResolverTest {
    private val names = (1..4).map { "Serie.S01E0$it.mkv" }
    private val magnet = "magnet:?xt=urn:btih:abc&dn=x"
    private fun play(o: RdResolver.Out) = (o as RdResolver.Out.Play).name

    @Test fun `un pack suelto da el capitulo`() {
        val rd = FakeRd(names, packs = false)
        assertEquals(names[2], play(RdResolver(rd::api) {}.resolve(magnet, null, 1, 3)))
        assertEquals(1, rd.torrents.size)
    }

    @Test fun `si lo comprime se pide solo ese archivo`() {
        val rd = FakeRd(names, packs = true)
        val r = RdResolver(rd::api) {}
        assertEquals(names[2], play(r.resolve(magnet, null, 1, 3)))
        assertEquals(setOf(3), rd.torrents.values.last().sel)
        // Y repetirlo no llena la cuenta
        r.resolve(magnet, null, 1, 3)
        assertEquals(2, rd.torrents.size)
    }

    @Test fun `la prueba rapida no deja nada en la cuenta`() {
        val rd = FakeRd(names, packs = false, cached = false)
        assertEquals(RdResolver.Out.Wait(12), RdResolver(rd::api) {}.resolve(magnet, null, 1, 3, quick = true))
        assertTrue(rd.torrents.isEmpty())
    }

    @Test fun `elegir de la lista de un pack comprimido`() {
        val rd = FakeRd(names, packs = true)
        val r = RdResolver(rd::api) {}
        val l = (r.resolve(magnet, null, null, null, pickFile = true) as RdResolver.Out.Pick).files
        assertEquals(4, l.size)
        assertEquals(names[1], play(r.open(magnet, l[1])))
    }

    @Test fun `solo un rar se explica`() = assertEquals(
        RdResolver.Out.Fail(RdResolver.COMPRESSED),
        RdResolver(FakeRd(listOf("Peli.rar"), packs = false)::api) {}.resolve(magnet, null, null, null)
    )
}

class CastPlanTest {
    private fun infos(codec: String, vararg audio: Pair<String, String>) = JSONObject().put("duration", 5400.0).put(
        "details", JSONObject()
            .put("video", JSONObject().put("und1", JSONObject().put("codec", codec)))
            .put("audio", JSONObject().apply {
                audio.forEach { (l, c) -> put(l + "1", JSONObject().put("codec", c).put("lang_iso", l)) }
            })
    )
    private val trans = JSONObject().put("apple", JSONObject().put("full", "https://rd/x.m3u8"))
        .put("liveMP4", JSONObject().put("full", "https://rd/x.mp4"))
    private val es = listOf("es-ES", "en")

    @Test fun `lo que la tele entiende va tal cual`() =
        assertEquals(CastPlan.Kind.ORIGINAL, CastPlan.build("https://rd/a.mkv", infos("h264", "spa" to "aac"), trans, es).options[0].kind)

    @Test fun `con dolby va la version convertida`() {
        val o = CastPlan.build("https://rd/a.mkv", infos("h264", "spa" to "ac3"), trans, es).options
        assertEquals(CastPlan.Kind.HLS, o[0].kind)
        assertTrue(o.any { it.kind == CastPlan.Kind.ORIGINAL })
    }

    @Test fun `con hevc tambien`() =
        assertEquals(CastPlan.Kind.HLS, CastPlan.build("https://rd/a.mkv", infos("hevc", "spa" to "aac"), trans, es).options[0].kind)

    @Test fun `sin conversiones se avisa y se intenta`() {
        val p = CastPlan.build("https://rd/a.mkv", null, null, es)
        assertTrue(p.options.isNotEmpty())
        assertTrue(p.warning.isNotBlank())
    }

    @Test fun `capitulo siguiente`() = assertNull(History.nextEpisode(mapOf(1 to 3), 1, 3))
}

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], application = android.app.Application::class)
class SpeedTest {
    private fun r(hash: String, q: String, gb: Double, lang: String? = "es-ES", name: String = "Peli.$q.mkv", pack: Boolean = false) =
        Search.Result(name, hash, 20, (gb * 1e9).toLong(), "", lang, q, pack = pack)

    private val uhd = r("uhd", "4K", 40.0)
    private val gordo = r("gordo", "1080p", 25.0)
    private val normal = r("normal", "1080p", 5.0)
    private val ligero = r("ligero", "720p", 2.0)
    private val ingles = r("ingles", "720p", 2.0, "en")
    private val todos = listOf(uhd, gordo, normal, ligero, ingles)

    private fun first(speed: Double?, last: Sources.Last? = null) =
        Sources.rank(todos, listOf("es-ES", "en"), emptySet(), last, speed, 120).first().infoHash

    @Test fun `con buena conexion sale 1080p y no 4K`() = assertEquals("normal", first(300.0))

    @Test fun `sin saber la velocidad, un 1080p que no pese demasiado`() = assertEquals("normal", first(null))

    @Test fun `el tamano manda sobre la resolucion`() = assertEquals("normal", first(15.0))

    @Test fun `con poca conexion baja a 720p`() = assertEquals("ligero", first(5.0))

    @Test fun `con muy poca, el mas ligero, pero sin cambiar de idioma`() = assertEquals("ligero", first(1.0))

    @Test fun `el de la ultima vez no vale si hoy no llega la conexion`() {
        val last = Sources.Last("gordo", "1080p", "es-ES")
        assertEquals("gordo", first(200.0, last))
        assertEquals("normal", first(12.0, last))
        assertEquals("gordo", first(null, last))
    }

    @Test fun `una grabada en el cine no gana por pesar poco`() {
        val cam = r("cam", "720p", 1.0, name = "Peli.CAM.720p.mkv")
        assertEquals("gordo", Sources.rank(listOf(cam, gordo), listOf("es-ES"), emptySet(), null, 4.0, 120).first().infoHash)
    }

    @Test fun `el tamano de un pack entero no cuenta`() {
        assertEquals(8.0, SpeedRules.need(r("p", "1080p", 60.0, pack = true), 45), 0.0)
        assertEquals(8.0, SpeedRules.need(r("p", "1080p", 60.0), 45), 0.0)
        assertEquals(5.55, SpeedRules.need(normal, 120), 0.01)
    }

    @Test fun `no se pierde ni se repite ningun enlace`() = assertEquals(
        todos.map { it.infoHash }.toSet(),
        Sources.rank(todos, listOf("es-ES"), emptySet(), null, 6.0, 120).map { it.infoHash }.also { assertEquals(5, it.size) }.toSet()
    )

    @Test fun `un 1080p sacado de un disco 4K es 1080p`() {
        assertEquals("1080p", Search.quality("Peli.IMAX.1080p.UHD.BluRay.mkv"))
        assertEquals("4K", Search.quality("Peli.UHD.BluRay.mkv"))
        assertEquals("4K", Search.quality("Peli.2160p.mkv"))
    }

    @Test fun `la calidad que se anuncia`() =
        assertEquals(listOf("480p", "720p", "1080p", "4K"), listOf(3.0, 8.0, 20.0, 50.0).map { SpeedRules.best(it) })
}
