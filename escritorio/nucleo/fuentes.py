"""
La búsqueda de fuentes de la ficha y el «siguiente episodio». Es la parte de
`MainActivity.kt` (DetailScreen.runSearch) y de `PlayerActivity.kt`
(Sources.kt) que no es interfaz.
"""
from __future__ import annotations

import math
import re
from concurrent.futures import ThreadPoolExecutor, as_completed
from typing import Callable

from . import motores, prefs, rd_engine, realdebrid, tmdb, watch_store
from . import search as S

_pool = ThreadPoolExecutor(max_workers=12, thread_name_prefix="motor")


def buscar(title: str, tipo: str, imdb_id: str | None, season: int | None, episode: int | None,
           parcial: Callable[[list[S.Result], bool], None]) -> str | None:
    """Pregunta a TODOS los motores a la vez y va llamando a `parcial(lista, fin)`
    conforme contesta cada uno, en vez de esperar al más lento: un addon atascado
    dejaba la ficha en blanco veinte segundos aunque los otros ya hubieran
    contestado. Devuelve un mensaje si no se pudo buscar.

    En series se pregunta además por los PACKS de temporada: en castellano lo
    normal es que una serie se publique entera y no capítulo a capítulo.
    """
    usable = imdb_id is not None and (tipo == "movie" or episode is not None)
    if not usable:
        if not realdebrid.configured():
            return "No se pudo identificar el título (sin IMDb id)" if imdb_id is None \
                else "Elige un episodio para ver sus enlaces"
        # Sin IMDb id solo se puede mirar en tu cuenta, por nombre
        parcial(S.sort_by_engine_and_lang(rd_engine.streams(title), prefs.language_order()), True)
        return None

    tareas: list[Callable[[], list[S.Result] | None]] = [
        lambda: motores.extra_streams(tipo, imdb_id, season, episode),
        lambda: motores.peerflix_streams(tipo, imdb_id, season, episode),
        lambda: motores.torrentio_streams(tipo, imdb_id, season, episode),
        # Tu propia cuenta de RD, por NOMBRE: lo añadido a mano sale aquí
        lambda: rd_engine.streams(title),
    ]
    if tipo == "series":
        tareas += [
            lambda: motores.extra_packs(imdb_id, season),
            lambda: motores.peerflix_packs(imdb_id, season),
            lambda: motores.torrentio_packs(imdb_id, season),
        ]
    acc: list[S.Result] = []
    futuros = [_pool.submit(t) for t in tareas]
    restantes = len(futuros)
    for fut in as_completed(futuros):
        restantes -= 1
        try:
            r = fut.result()
        except Exception:  # noqa: BLE001 - un motor roto no tumba la búsqueda
            r = None
        if r:
            acc.extend(S.relevantes(r, season, episode))
        parcial(S.sort_by_engine_and_lang(S.merge_results(acc), prefs.language_order()), restantes == 0)
    return None


def _puntos(r: S.Result, orden: list[str], ultimo: dict) -> float:
    """Los enlaces del mejor al peor: el de la última vez, el idioma, que ya esté en
    la cuenta y la calidad (1080p antes que 4K: pesa la cuarta parte)."""
    n = 2000 if ultimo.get("hash") and r.info_hash == ultimo["hash"] else 0
    if r.lang is None:
        n += 60
    elif r.lang == ultimo.get("lang"):
        n += 420
    elif r.lang in orden:
        n += 400 - 60 * orden.index(r.lang)
    elif r.lang == "multi":
        n += 200
    if r.info_hash in realdebrid.cached_hashes or r.from_engine(S.ENGINE_RD):
        n += 250
    if r.quality == ultimo.get("quality") and r.quality != S.QUALITY_OTHER:
        n += 130
    else:
        n += {"1080p": 110, "720p": 90, "4K": 80, "480p": 40}.get(r.quality, 0)
    if re.search(r"\b(cam|camrip|hdcam|telesync|hdts|screener|telecine)\b", r.name, re.I):
        n -= 600
    return n + min(60.0, math.log2(1 + r.seeders) * 8)


def recordar(tipo: str, tmdb_id: int, r: dict) -> None:
    ult = dict(prefs.get("ultimos") or {})
    ult.pop(f"{tipo}:{tmdb_id}", None)
    ult[f"{tipo}:{tmdb_id}"] = {"hash": r.get("infoHash"), "lang": r.get("lang"), "quality": r.get("quality")}
    prefs.set("ultimos", dict(list(ult.items())[-200:]))


def ver(title: str, tipo: str, tmdb_id: int, imdb: str | None, season: int | None, episode: int | None,
        estado: Callable[[str], None] = lambda t: None) -> dict:
    """Darle a Ver y que se vea: busca y va probando los mejores enlaces hasta que
    uno está listo. {url, filename, result} | {pick, result} | {error}."""
    if not realdebrid.configured():
        return {"error": "Conecta Real-Debrid en Ajustes para poder ver."}
    estado("Buscando…")
    items: list[S.Result] = []

    def parcial(lst, _fin):
        items[:] = lst
    err = buscar(title, tipo, imdb, season, episode, parcial)
    if not items:
        return {"error": err or "No hay enlaces para esto ahora mismo."}
    ultimo = (prefs.get("ultimos") or {}).get(f"{tipo}:{tmdb_id}") or {}
    orden = prefs.language_order()
    mejores = sorted(items, key=lambda r: _puntos(r, orden, ultimo), reverse=True)[:6]
    bajando = None
    for n, r in enumerate(mejores):
        estado("Preparando el vídeo…" if n == 0 else f"Probando otro enlace ({n + 1} de {len(mejores)})…")
        d = realdebrid.stream_magnet(r.magnet, r.file_idx, season, episode, rapido=True)
        if d.get("url"):
            recordar(tipo, tmdb_id, r.to_dict())
            return {**d, "result": r.to_dict()}
        if d.get("pick"):
            return {**d, "result": r.to_dict()}
        if "progress" in d:
            bajando = bajando if bajando is not None else d["progress"]
    if bajando is not None:
        return {"error": "Ninguno de los mejores enlaces está listo en Real-Debrid. Elige uno de la lista y "
                         "espera a que lo baje."}
    return {"error": "Ninguno de los mejores enlaces funciona. Elige otro de la lista."}


def next_episode(tmdb_id: int, title: str, season: int, episode: int) -> dict:
    """El siguiente capítulo EMITIDO, ya listo para ver."""
    try:
        sig = watch_store.siguiente(tmdb.aired(tmdb_id), season, episode)
    except Exception:  # noqa: BLE001
        return {"error": "Sin conexión: no se pudo mirar cuál es el siguiente."}
    if not sig:
        return {"error": "No hay más capítulos por ahora."}
    d = ver(title, "series", tmdb_id, tmdb.imdb_id("series", tmdb_id), *sig)
    if d.get("pick"):
        return {"error": "El siguiente viene en un pack y no está claro cuál es: elígelo en la ficha."}
    return {**d, "season": sig[0], "episode": sig[1]} if d.get("url") else d


def episode_alerts(favs: list[dict]) -> list[dict]:
    """Avisos de episodios nuevos (port de `EpisodeAlerts.kt`): se compara el
    último emitido de cada serie favorita con el de la última comprobación.
    Solo avisa si ya se conocía uno anterior distinto."""
    if not tmdb.has_key():
        return []
    vistos: dict = dict(prefs.get("lastEp") or {})
    avisos = []
    for f in [f for f in favs if f.get("type") == "series"][:12]:
        last = tmdb.last_episode(f["tmdbId"])
        if not last or last[0] <= 0 or last[1] <= 0:
            continue
        s, e, name = last
        now, prev = f"{s}:{e}", vistos.get(str(f["tmdbId"]))
        vistos[str(f["tmdbId"])] = now
        if prev is not None and prev != now:
            avisos.append({"tmdbId": f["tmdbId"], "title": f["title"], "poster": f.get("poster"),
                           "text": f"Nuevo episodio: T{s}E{e}" + (f" · {name}" if name else "")})
    prefs.set("lastEp", vistos)
    return avisos
