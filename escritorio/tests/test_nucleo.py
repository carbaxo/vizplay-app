"""
Pruebas del núcleo, sin red. Los casos de episode_fit son los nombres REALES
con los que se comprobó en Android (comentario de `Search.episodeFit`).

    .venv\\Scripts\\python -m unittest discover -s escritorio/tests
"""
import http.server
import os
import sys
import tempfile
import threading
import unittest
from unittest import mock
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
os.environ["VIZPLAY_DATA"] = tempfile.mkdtemp(prefix="vizplay-test-")

from escritorio.nucleo import (almacen, downloads, fuentes, lang, links, motores, nombres, packs, prefs, realdebrid, sync,  # noqa: E402
                               tmdb, velocidad, watch_store)
from escritorio.nucleo import search as S  # noqa: E402

prefs.init()


class EpisodeFit(unittest.TestCase):
    CASOS = [
        ("Padre De Familia Temp.11 [Cap.1101]", 11, 1, S.Fit.OK),
        ("Padre De Familia Temp.11 [Cap.1101]", 9, 1, S.Fit.NO),
        ("Peppa.Pig.S05E31", 5, 31, S.Fit.OK),
        ("Peppa.Pig.S05E31", 5, 30, S.Fit.NO),
        ("Peppa.Pig.1.Temporada.1x01.al.1x13", 1, 7, S.Fit.PACK),
        ("Peppa.Pig.1.Temporada.1x01.al.1x13", 2, 7, S.Fit.NO),
        ("Family Guy Seasons 1 to 17 Complete", 5, 3, S.Fit.PACK),
        ("Family Guy - 101 - Death Has A Shadow", 1, 1, S.Fit.OK),
        ("Bluey Temporada 1 [Cap.104_106]", 1, 5, S.Fit.PACK),
        ("Bluey Temporada 1 [Cap.104_106]", 1, 1, S.Fit.NO),
        ("Oliver y Benji Campeones 3 Temporada", 3, 4, S.Fit.PACK),
        ("Oliver y Benji Campeones 3 Temporada", 1, 4, S.Fit.NO),
    ]

    def test_casos_reales(self):
        for name, s, e, esperado in self.CASOS:
            with self.subTest(name=name, s=s, e=e):
                self.assertEqual(S.episode_fit(name, s, e), esperado)


class Idioma(unittest.TestCase):
    def test_bandera_espanola_gana(self):
        self.assertEqual(lang.detect_from_title("Torrentio 🇪🇸 🇬🇧 1080p"), "es-ES")

    def test_varias_banderas_sin_espana_es_multi(self):
        self.assertEqual(lang.detect_from_title("🇲🇽 🇺🇸"), "multi")

    def test_castellano_antes_que_dual(self):
        self.assertEqual(lang.detect("Oliver y Benji Dual Castellano Japonés"), "es-ES")

    def test_cast_no_casa_con_podcast(self):
        self.assertIsNone(lang.detect("The.Podcast.Castle.2019.mkv"))
        self.assertEqual(lang.detect("Pelicula.[CAST].1080p.mkv"), "es-ES")

    def test_rank(self):
        order = ["es-ES", "en"]
        self.assertLess(lang.rank("es-ES", order), lang.rank("en", order))
        self.assertLess(lang.rank("multi", order), lang.rank(None, order))


class Calidad(unittest.TestCase):
    def test_formas_espanolas(self):
        self.assertEqual(S.quality("Pelicula [MicroHD][1080 px]"), "1080p")
        self.assertEqual(S.quality("serie 1920x1080 x264"), "1080p")
        self.assertEqual(S.quality("Peli.2160p.HDR"), "4K")
        self.assertEqual(S.quality("Peli.IMAX.1080p.UHD.BluRay.mkv"), "1080p")
        self.assertEqual(S.quality("Peli.UHD.BluRay.mkv"), "4K")
        self.assertEqual(S.quality("cap.HDTV.avi"), "720p")
        self.assertEqual(S.quality("algo raro"), "Unknown")


class Utilidades(unittest.TestCase):
    def test_orden_natural(self):
        nombres = ["04x10.avi", "04x2.avi", "04x1.avi"]
        self.assertEqual(sorted(nombres, key=S.natural_key), ["04x1.avi", "04x2.avi", "04x10.avi"])

    def test_merge_une_motores(self):
        a = S.Result("A", "h", 5, 0, "m", engine="peerflix")
        b = S.Result("A.2020.1080p.mkv", "h", 9, 100, "m", engine="torrentio", quality="1080p")
        r = S.merge_results([a, b])
        self.assertEqual(len(r), 1)
        self.assertEqual(r[0].engine, "peerflix+torrentio")
        self.assertEqual(r[0].name, "A.2020.1080p.mkv")
        self.assertEqual(r[0].seeders, 9)

    def test_orden_motor(self):
        rs = [S.Result("t", "1", 99, 0, "", engine="torrentio"),
              S.Result("p", "2", 1, 0, "", engine="peerflix"),
              S.Result("r", "3", 0, 0, "", engine="rd")]
        self.assertEqual([r.engine for r in S.sort_by_engine_and_lang(rs, ["es-ES"])], ["rd", "peerflix", "torrentio"])

    def test_pick_info_quita_lo_repetido(self):
        detail = "Peli.2020.1080p.mkv\n👤 12 💾 4.38 GB ⚙️ Wolfmax4k\n🇪🇸"
        self.assertEqual(S.pick_info(detail, "Peli.2020.1080p.mkv"), "⚙️ Wolfmax4k  ·  🇪🇸")

    def test_human_size(self):
        self.assertEqual(S.human_size(0), "?")
        self.assertEqual(S.human_size(4.38 * 1024 ** 3), "4,4 GB")
        self.assertEqual(S.human_size(700 * 1024 ** 2), "700 MB")


class Addons(unittest.TestCase):
    def test_clean_base(self):
        for raw in ("https://x.io/abc/manifest.json", "https://x.io/abc/configure", "https://x.io/abc/"):
            self.assertEqual(motores.clean_base(raw), "https://x.io/abc")

    def test_parse_streams_lee_description(self):
        body = {"streams": [{"infoHash": "ABC", "name": "Peerflix 🇪🇸 1080p",
                             "description": "Serie.S01E02.1080p.mkv\n👤 7 💾 1.2 GB",
                             "behaviorHints": {"bingeGroup": "peerflix|1080p"}}]}
        r = motores.parse_streams(body, "peerflix")[0]
        self.assertEqual(r.name, "Serie.S01E02.1080p.mkv")
        self.assertEqual(r.seeders, 7)
        self.assertEqual(r.lang, "es-ES")
        self.assertEqual(r.quality, "1080p")
        self.assertGreater(r.size_bytes, 1024 ** 3)
        self.assertEqual(r.info_hash, "abc")

    def test_stream_path(self):
        self.assertEqual(motores.stream_path("series", "tt1", 2, 5), "/stream/series/tt1:2:5.json")
        self.assertEqual(motores.stream_path("movie", "tt1", None, None), "/stream/movie/tt1.json")


class Enlaces(unittest.TestCase):
    def test_tidy(self):
        self.assertEqual(links.tidy("dontorrent.management/serie/1#:~:text=hola"),
                         "https://dontorrent.management/serie/1")
        self.assertTrue(links.tidy(" magnet:?xt=urn:btih:abc ").startswith("magnet:"))

    def test_truncado(self):
        self.assertTrue(links.looks_truncated("02/33703/Oliver-y-Benji"))
        self.assertFalse(links.looks_truncated("https://a.b/c/d"))


class Progreso(unittest.TestCase):
    def setUp(self):
        watch_store.lista.clear()

    def test_visto_y_continuar(self):
        watch_store.record(10, "series", 1, 2, "Serie", None, 600, 1200)
        watch_store.record(20, "movie", None, None, "Peli", None, 1150, 1200)
        self.assertFalse(watch_store.is_watched_episode(10, 1, 2))
        self.assertTrue(watch_store.is_watched_title("movie", 20))
        cont = watch_store.continue_watching("series")
        self.assertEqual([p["key"] for p in cont], ["series:10:1:2"])
        self.assertEqual(watch_store.continue_watching("movie"), [])

    def test_ignora_poco_rato(self):
        watch_store.record(30, "movie", None, None, "x", None, 3, 100)
        self.assertIsNone(watch_store.progress_for("movie:30"))


    def _p(self, key, pos=0.0, visto=False, at="1", **k):
        t = key.split(":")
        serie = t[0] == "series"
        return watch_store.parse([{"key": key, "titleId": ":".join(t[:2]), "position": pos, "duration": 1000,
                                   "watched": visto, "updatedAt": at, **({"season": t[2], "episode": t[3]} if serie else {}),
                                   **k}])[0]

    def test_volver_a_ver_no_quita_el_visto(self):
        watch_store.record(20, "movie", None, None, "Peli", None, 1150, 1200)
        watch_store.record(20, "movie", None, None, "Peli", None, 60, 1200)
        self.assertTrue(watch_store.is_watched_title("movie", 20))

    def test_unir_gana_lo_reciente(self):
        m = watch_store.unir([self._p("movie:1", 100, at="2")], [self._p("movie:1", 900), self._p("movie:2", 50)])
        self.assertEqual({p["key"]: p["position"] for p in m}, {"movie:1": 100, "movie:2": 50})

    def test_continuar_una_por_serie_y_el_siguiente(self):
        eps = lambda _i: {1: 3, 2: 2}  # noqa: E731
        c = watch_store.continuar([self._p("series:7:1:1", 200), self._p("series:7:1:2", 300, at="2")], eps)
        self.assertEqual([x["episode"] for x in c], [2])
        c = watch_store.continuar([self._p("series:7:1:3", visto=True)], eps)
        self.assertEqual((c[0]["season"], c[0]["episode"], c[0]["isNext"]), (2, 1, True))
        self.assertEqual(watch_store.continuar([self._p("series:7:2:2", visto=True)], eps), [])
        self.assertEqual(watch_store.continuar([self._p("movie:1", 300, hidden=True)], eps), [])

    def test_cada_perfil_lo_suyo_y_se_junta_con_la_nube(self):
        watch_store.record(20, "movie", None, None, "Peli", None, 100, 1200)
        watch_store.abrir_perfil("u", "a", [self._p("movie:30", 300)])
        self.assertEqual({p["tmdbId"] for p in watch_store.lista}, {20, 30})
        watch_store.abrir_perfil("u", "b", [])
        self.assertEqual(watch_store.lista, [])
        watch_store.abrir_perfil("u", "a", [])
        self.assertEqual(len(watch_store.lista), 2)
        watch_store.cerrar_perfil()


class RdFalso:
    """Un Real-Debrid de mentira: con varios archivos marcados, los mete en un .rar."""
    def __init__(self, names, rar, listo=True):
        self.names, self.rar, self.listo, self.t = names, rar, listo, {}

    def __call__(self, method, path, form=None, tok=None):
        tid = path.rsplit("/", 1)[-1]
        if path.startswith("/torrents?"):
            return []
        if path == "/torrents/addMagnet":
            self.t[f"t{len(self.t) + 1}"] = []
            return {"id": f"t{len(self.t)}"}
        if "selectFiles" in path:
            self.t[tid] = [int(x) for x in form["files"].split(",")]
            return {}
        if "delete" in path:
            del self.t[tid]
            return {}
        if "info" in path:
            sel = self.t[tid]
            return {"status": ("downloaded" if self.listo else "downloading") if sel else "waiting_files_selection",
                    "progress": 12,
                    "files": [{"id": i, "path": "/" + n, "bytes": 10 ** 9, "selected": int(i in sel)}
                              for i, n in enumerate(self.names, 1)],
                    "links": ["rar"] if self.rar and len(sel) > 1 else [f"l{i}" for i in sel]}
        n = "pack.rar" if form["link"] == "rar" else self.names[int(form["link"][1:]) - 1]
        return {"download": "https://x/" + n, "filename": n}


class PacksRd(unittest.TestCase):
    EPS = [f"Serie.S01E0{n}.mkv" for n in range(1, 5)]
    MAG = "magnet:?xt=urn:btih:abc&dn=x"

    def _rd(self, *a, **k):
        falso = RdFalso(*a, **k)
        realdebrid._torrent_id_by_magnet.clear()
        for p in (mock.patch.object(realdebrid, "_raw", falso), mock.patch.object(realdebrid.time, "sleep")):
            p.start()
            self.addCleanup(p.stop)
        return falso

    def test_da_el_capitulo_pedido(self):
        self._rd(self.EPS, False)
        self.assertEqual(realdebrid.stream_magnet(self.MAG, season=1, episode=3)["filename"], self.EPS[2])

    def test_en_rar_se_pide_solo_ese(self):
        rd = self._rd(self.EPS, True)
        for _ in range(2):
            self.assertEqual(realdebrid.stream_magnet(self.MAG, season=1, episode=3)["filename"], self.EPS[2])
        self.assertEqual(list(rd.t.values())[-1], [3])
        self.assertEqual(len(rd.t), 2)

    def test_rapido_no_deja_nada(self):
        rd = self._rd(self.EPS, False, listo=False)
        self.assertEqual(realdebrid.stream_magnet(self.MAG, season=1, episode=3, rapido=True), {"progress": 12})
        self.assertEqual(rd.t, {})

    def test_varias_se_pregunta(self):
        self._rd(["Uno.mkv", "Dos.mkv"], False)
        self.assertEqual(len(realdebrid.stream_magnet(self.MAG)["pick"]), 2)
        self.assertEqual(realdebrid.stream_magnet(self.MAG, file_id=2)["filename"], "Dos.mkv")

    def test_solo_rar(self):
        self._rd(["Peli.rar"], False)
        self.assertEqual(realdebrid.stream_magnet(self.MAG)["error"], realdebrid.COMPRIMIDO)

    def test_carpeta_de_temporada(self):
        l = [{"id": n, "path": f"/Temporada {n}/05 - X.avi", "bytes": 1} for n in (1, 2)]
        self.assertEqual(packs.elegir(l, None, 2, 5), ("uno", l[1]))


class Velocidad(unittest.TestCase):
    ES = ["es-ES", "en"]

    def setUp(self):
        velocidad.ultima = None
        def r(h, q, gb, idioma="es-ES", nombre=None):
            return S.Result(nombre or f"Peli.{q}.mkv", h, 20, int(gb * 1e9), h, lang=idioma, quality=q)
        self.lista = [r("uhd", "4K", 40), r("gordo", "1080p", 25), r("normal", "1080p", 5),
                      r("ligero", "720p", 2), r("ingles", "720p", 2, "en"), r("cam", "720p", 1, nombre="Peli.CAM.mkv")]

    def test_elige_lo_que_aguanta(self):
        def primero(vel, ultimo=None):
            return fuentes.ordenar(self.lista, self.ES, ultimo or {}, vel, 120)[0].info_hash
        self.assertEqual([primero(v) for v in (300, 15, 5, 1)], ["normal", "normal", "ligero", "ligero"])
        gordo = {"hash": "gordo", "lang": "es-ES", "quality": "1080p"}
        self.assertEqual([primero(v, gordo) for v in (None, 200, 12)], ["gordo", "gordo", "normal"])

    def _ver(self, vel, lista, **kw):
        def buscar(*a):
            a[-1](lista, True)
        tam = {r.info_hash: r.size_bytes for r in lista}
        with mock.patch.object(fuentes, "buscar", buscar), \
                mock.patch.object(realdebrid, "configured", lambda: True), \
                mock.patch.object(realdebrid, "stream_magnet", lambda m, *a, **k: {"url": m}), \
                mock.patch.object(velocidad, "medir", side_effect=lambda u: (vel, tam[u])) as medir:
            d = fuentes.ver("P", "movie", 990, None, None, None, minutos=120, **kw)
        prefs.set("ultimos", {})
        return d["url"], medir.call_count

    def test_mide_con_el_video_y_baja_si_no_llega(self):
        self.assertEqual(self._ver(100, self.lista)[0], "normal")
        self.assertEqual(self._ver(4, self.lista)[0], "ligero")

    def test_si_nada_va_fluido_pone_el_mas_ligero(self):
        self.assertEqual(self._ver(1, self.lista[:3])[0], "normal")

    def test_viendo_algo_no_se_mide(self):
        self.assertEqual(self._ver(1, self.lista, medir=False)[1], 0)


class Descargas(unittest.TestCase):
    """Las mismas reglas que DownloadRules.kt y DownloadWorkerTest.kt."""

    def test_nombres(self):
        for fichero, t in (("Matrix.1999.1080p.BluRay.mkv", "Matrix"), ("El padrino (1972) [4K].mp4", "El padrino"),
                           ("Los.Protegidos.1x07.DVB.XviD.[www.DivxTotaL.com].avi", "Los Protegidos"),
                           ("RobotsM1080.www.newpct.com.mkv", "Robots"), ("1917.2019.mkv", "1917"),
                           ("The Imitation Game (2014) (1080p BluRay x265 10bit Tigole).mkv", "The Imitation Game")):
            self.assertEqual(nombres.limpio(fichero), t)

    def test_caratula_solo_si_es_el_mismo(self):
        def t(n, a, tipo="movie"):
            return tmdb.Title(1, n, n, a, None, 0, tipo)
        self.assertEqual(nombres.casar("Matrix.1999.mkv", [t("Matrix", "2021"), t("Matrix", "1999")]).year, "1999")
        self.assertIsNone(nombres.casar("1_3 El Problema de los 3 cuerpos _ Cixin Liu 2008 [Audiolibro].mp4",
                                        [t("El problema de los 3 cuerpos", "2024")]))

    def test_descarga_de_verdad(self):
        """Contra un servidor local que, pasado el final, contesta con la longitud en negativo."""
        video = bytes((i * 31 + i // 977) % 256 for i in range(600_000))

        class Srv(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                a, _, b = (self.headers.get("Range") or "bytes=0-")[6:].partition("-")
                a, b = int(a), int(b or len(video) - 1)
                self.send_response(206 if self.headers.get("Range") else 200)
                self.send_header("Content-Length", str(b + 1 - a))
                self.end_headers()
                self.wfile.write(video[a:b + 1])

            def log_message(self, *a):
                pass
        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Srv)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        with tempfile.TemporaryDirectory() as d, mock.patch.object(downloads, "_save"):
            for nombre, hay in (("nueva", b""), ("a-medias", video[:200_000]), ("el-doble", video * 2), ("otra-cosa", b"7" * 900_000)):
                f = Path(d) / nombre
                f.write_bytes(hay)
                downloads._jobs[:] = [{"id": nombre, "name": nombre, "file": str(f), "url": f"http://127.0.0.1:{srv.server_port}/v",
                                       "magnet": "", "bytes": 0, "total": 0, "state": "queued", "error": ""}]
                downloads._descargar(nombre)
                self.assertEqual(downloads.get(nombre)["state"], "done", nombre)
                self.assertEqual(f.read_bytes(), video, nombre)
        downloads._jobs.clear()
        srv.shutdown()
        srv.server_close()


class Firestore(unittest.TestCase):
    def test_ida_y_vuelta(self):
        v = {"a": [1, 2.5, True, None, "x"], "b": {"c": "d"}}
        self.assertEqual(sync._dec(sync._enc(v)), v)

    def test_bool_no_es_int(self):
        self.assertEqual(sync._enc(True), {"booleanValue": True})

    def test_ruta_con_guiones(self):
        self.assertEqual(sync._campo(["states", "1a2b-c3", "favorites"]), "states.`1a2b-c3`.favorites")


class Secretos(unittest.TestCase):
    def test_dpapi_ida_y_vuelta(self):
        almacen.guardar_secreto("prueba", "valor-secreto")
        self.assertEqual(almacen.secreto("prueba"), "valor-secreto")
        self.assertNotIn(b"valor-secreto", almacen.ruta("secretos.bin").read_bytes())
        almacen.guardar_secreto("prueba", "")
        self.assertEqual(almacen.secreto("prueba"), "")


if __name__ == "__main__":
    unittest.main()
