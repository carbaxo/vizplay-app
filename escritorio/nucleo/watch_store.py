"""
Lo visto y «Continuar viendo», en el PC y sincronizado con la nube
(states[perfil].progress). Las reglas son las mismas de `History.kt` (Android) y
`public/history.js` (web): los tres comparten la lista, así que si cambia una
tienen que cambiar todas.

    key     = "movie:<tmdb>"  |  "series:<tmdb>:<season>:<episode>"
    titleId = "movie:<tmdb>"  |  "series:<tmdb>"
"""
from __future__ import annotations

import re
import threading
from datetime import datetime, timezone
from typing import Callable

from . import almacen

VISTO = 0.9        # a partir de aquí se da por visto: los créditos no los ve casi nadie
MINIMO = 20.0      # menos de esto (s) es haberlo abierto sin querer
MAXIMO = 1000      # todo va en UN documento de Firestore

_FICHERO = "progreso.json"
lista: list[dict] = []
_ambito = ""       # "" sin cuenta; si no, "<uid>-<perfil>"
_lock = threading.RLock()
_oyentes: list[Callable[[], None]] = []
# Capítulos emitidos de cada serie {tmdbId: {temporada: n}}, para saber cuál sigue
_emitidos: dict[int, dict[int, int]] = {}
_pidiendo: set[int] = set()


def al_cambiar(fn: Callable[[], None]) -> None:
    _oyentes.append(fn)


def _avisar() -> None:
    for fn in list(_oyentes):
        fn()


def iso() -> str:
    # Con milésimas, como la web: dos cambios en el mismo segundo tienen que ordenarse
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"


# ------------------------------------------------------------------ reglas
def clave(tmdb_id: int, tipo: str, season: int | None, episode: int | None) -> str:
    return f"series:{tmdb_id}:{season}:{episode or 1}" if tipo == "series" and season else f"movie:{tmdb_id}"


def a_medias(p: dict) -> bool:
    """Empezado y sin acabar; también algo ya visto que se está volviendo a ver."""
    if p["position"] <= MINIMO:
        return False
    return p["position"] / p["duration"] < VISTO if p["duration"] > 0 else not p["watched"]


def _vacia(p: dict) -> bool:
    """La marca que deja «quitar visto»: se guarda para que otro aparato no la resucite."""
    return not p["watched"] and p["position"] <= 0


def unir(a: list[dict], b: list[dict]) -> list[dict]:
    """De cada entrada, la MÁS RECIENTE. Antes se sustituía una lista por la otra y
    lo visto sin conexión se perdía."""
    out: dict[str, dict] = {}
    for p in [*a, *b]:
        prev = out.get(p["key"])
        if prev is None or p["updatedAt"] > prev["updatedAt"]:
            out[p["key"]] = p
    return sorted(out.values(), key=lambda p: p["updatedAt"], reverse=True)[:MAXIMO]


def siguiente(emitidos: dict[int, int], season: int, episode: int) -> tuple[int, int] | None:
    if episode < emitidos.get(season, 0):
        return season, episode + 1
    luego = [s for s, n in emitidos.items() if s > season and n > 0]
    return (min(luego), 1) if luego else None


def continuar(items: list[dict], emitidos_de: Callable[[int], dict[int, int] | None]) -> list[dict]:
    """UNA tarjeta por título, la de lo último que se tocó; al acabar un capítulo,
    la del siguiente. Cada una es la entrada con `season`/`episode` del capítulo que
    toca y `isNext`."""
    vistos = {p["key"] for p in items if p["watched"]}
    titulos: set[str] = set()
    out = []
    for p in sorted((x for x in items if not _vacia(x)), key=lambda x: x["updatedAt"], reverse=True):
        if p["titleId"] in titulos:
            continue
        titulos.add(p["titleId"])
        if p.get("hidden"):
            continue
        if a_medias(p):
            out.append({**p, "isNext": False})
        elif p["type"] == "series" and p["season"] and p["watched"]:
            eps = emitidos_de(p["tmdbId"])
            if not eps:
                continue
            n = siguiente(eps, p["season"], p["episode"] or 1)
            while n and clave(p["tmdbId"], "series", *n) in vistos:
                n = siguiente(eps, *n)
            if n:
                out.append({**p, "season": n[0], "episode": n[1], "isNext": True})
    return out


# ----------------------------------------------------------------- almacén
def _fichero() -> str:
    return f"progreso-{re.sub(r'[^A-Za-z0-9_-]', '', _ambito)}.json" if _ambito else _FICHERO


def init() -> None:
    with _lock:
        lista[:] = parse(almacen.leer_json(_fichero(), []))


def _persist() -> None:
    almacen.guardar_json(_fichero(), lista)


def parse(arr) -> list[dict]:
    """Normaliza lo que venga (nube o disco): mismas claves que Android."""
    out = []
    for o in arr or []:
        if not isinstance(o, dict) or not o.get("key"):
            continue
        key = str(o["key"])
        tid = str(o.get("titleId") or key)
        m = re.search(r"(\d+)", tid)
        try:
            tmdb_id = int(o.get("tmdbId") or (m.group(1) if m else 0))
        except (TypeError, ValueError):
            tmdb_id = 0
        poster = o.get("poster")
        out.append({
            "key": key, "titleId": tid, "tmdbId": tmdb_id,
            "type": "series" if (o.get("type") == "series" or key.startswith("series")) else "movie",
            "season": int(o["season"]) if o.get("season") is not None else None,
            "episode": int(o["episode"]) if o.get("episode") is not None else None,
            "name": re.sub(r"\s+T\d{1,2}E\d{1,3}$", "", str(o.get("name") or "")),
            "poster": poster if poster and poster != "null" else None,
            "position": float(o.get("position") or 0), "duration": float(o.get("duration") or 0),
            "watched": bool(o.get("watched")), "updatedAt": str(o.get("updatedAt") or ""),
            "hidden": bool(o.get("hidden")),
        })
    return out


def a_nube(items: list[dict]) -> list[dict]:
    """Para Firestore: sin claves a None ni `hidden` a falso, como hace Android."""
    return [{k: v for k, v in p.items() if v is not None and not (k == "hidden" and not v)} for p in items]


def abrir_perfil(uid: str, pid: str, nube: list) -> None:
    """Pasa a la lista de un perfil y le JUNTA lo de la nube. Lo visto antes de
    tener cuenta se incorpora al primer perfil que se elija."""
    global _ambito
    de_nube = parse(nube)
    with _lock:
        nuevo = f"{uid}-{pid}"
        previo = list(lista) if _ambito in ("", nuevo) else parse(almacen.leer_json(_FICHERO, []))
        sin_cuenta = _ambito != nuevo and bool(previo)
        _ambito = nuevo
        lista[:] = unir(unir(parse(almacen.leer_json(_fichero(), [])), previo), de_nube)
        _persist()
        if sin_cuenta:
            almacen.guardar_json(_FICHERO, [])   # ya está en el perfil
        fechas = {p["key"]: p["updatedAt"] for p in de_nube}
        faltan = [p for p in lista if p["updatedAt"] > fechas.get(p["key"], "")]
    if faltan:
        from . import sync
        sync.save_progress_cloud(faltan)
    _avisar()


def cerrar_perfil() -> None:
    global _ambito
    with _lock:
        _ambito = ""
        lista[:] = parse(almacen.leer_json(_FICHERO, []))
    _avisar()


def _guardar(nuevas: list[dict], ya: bool = True) -> None:
    with _lock:
        lista[:] = unir(nuevas, lista)
        _persist()
    _avisar()
    from . import sync
    sync.save_progress_cloud(nuevas, ya)


def _entrada(tmdb_id: int, tipo: str, season: int | None, episode: int | None, name: str,
             poster: str | None) -> dict:
    serie = tipo == "series" and bool(season)
    key = clave(tmdb_id, tipo, season, episode)
    prev = progress_for(key)
    return {
        "key": key, "titleId": f"{'series' if serie else 'movie'}:{tmdb_id}", "tmdbId": tmdb_id,
        "type": "series" if serie else "movie",
        "season": season if serie else None, "episode": (episode or 1) if serie else None,
        "name": name or (prev or {}).get("name", ""), "poster": poster or (prev or {}).get("poster"),
        "position": 0.0, "duration": (prev or {}).get("duration", 0.0),
        "watched": bool(prev and prev["watched"]), "updatedAt": iso(), "hidden": False,
    }


def record(tmdb_id: int, tipo: str, season: int | None, episode: int | None, name: str,
           poster: str | None, position: float, duration: float, ya: bool = False) -> None:
    """Por dónde se va. El «visto» es permanente: volver a verlo no lo quita."""
    if tmdb_id <= 0 or position < 5:
        return
    p = _entrada(tmdb_id, tipo, season, episode, name, poster)
    p["position"] = float(position)
    if duration > 0:
        p["duration"] = float(duration)
        p["watched"] = p["watched"] or position / duration >= VISTO
    _guardar([p], ya)


def marcar(tmdb_id: int, tipo: str, season: int | None, episode: int | None, name: str,
           poster: str | None, visto: bool) -> None:
    p = _entrada(tmdb_id, tipo, season, episode, name, poster)
    p["watched"] = visto
    _guardar([p])


def ocultar(key: str) -> None:
    """Fuera de «Continuar viendo», sin perder lo visto ni por dónde se iba."""
    p = progress_for(key)
    if p:
        _guardar([{**p, "hidden": True, "updatedAt": iso()}])


def is_watched_title(tipo: str, tmdb_id: int) -> bool:
    """Solo películas: una serie no está vista por haber visto un capítulo."""
    p = progress_for(f"movie:{tmdb_id}") if tipo != "series" else None
    return bool(p and p["watched"])


def is_watched_episode(tmdb_id: int, season: int, episode: int) -> bool:
    p = progress_for(clave(tmdb_id, "series", season, episode))
    return bool(p and p["watched"])


def progress_for(key: str) -> dict | None:
    with _lock:
        return next((p for p in lista if p["key"] == key), None)


def recordar_emitidos(tmdb_id: int, eps: dict[int, int]) -> None:
    if _emitidos.get(tmdb_id) != eps:
        _emitidos[tmdb_id] = eps
        _avisar()


def _emitidos_de(tmdb_id: int) -> dict[int, int] | None:
    eps = _emitidos.get(tmdb_id)
    if eps is None and tmdb_id not in _pidiendo:
        _pidiendo.add(tmdb_id)

        def pedir():
            from . import tmdb
            try:
                recordar_emitidos(tmdb_id, tmdb.aired(tmdb_id))
            except Exception:  # noqa: BLE001 - sin red: se vuelve a probar al reabrir
                pass
        threading.Thread(target=pedir, daemon=True).start()
    return eps


def continue_watching(tipo: str | None = None) -> list[dict]:
    with _lock:
        items = [p for p in lista if tipo is None or p["type"] == tipo]
    return continuar(items, _emitidos_de)[:20]


def titulos() -> list[dict]:
    """Lo visto y lo empezado, una entrada por título, lo último primero."""
    with _lock:
        items = sorted((p for p in lista if p["watched"] or a_medias(p)), key=lambda p: p["updatedAt"], reverse=True)
    out: dict[str, dict] = {}
    for p in items:
        out.setdefault(p["titleId"], p)
    return list(out.values())


def seeds(tipo: str | None = None) -> list[tuple[int, str]]:
    """Semillas para recomendar. El recorte a 6 va DESPUÉS de filtrar por tipo:
    si no, las seis últimas podían ser todas películas y no quedaría ninguna."""
    return [(p["tmdbId"], p["type"]) for p in titulos()
            if (tipo is None or p["type"] == tipo) and p["tmdbId"] > 0][:6]
