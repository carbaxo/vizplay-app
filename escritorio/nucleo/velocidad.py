"""
Qué vídeo aguanta cada conexión, y medirla. Las mismas reglas que `Speed.kt`
(Android) y `public/speed.js` (web).

Lo que necesita un vídeo es su tamaño entre lo que dura; no la resolución. Hay
1080p de 2 GB que van con cualquier wifi y otros de 30 GB que piden fibra.
"""
from __future__ import annotations

import threading
import time
from typing import Callable

import requests

from . import search as S
from .red import sesion

MARGEN = 1.4        # un vídeo no gasta siempre lo mismo y el wifi tampoco
_TIPICO = {"4K": 25.0, "1080p": 8.0, "720p": 4.0, "480p": 2.0, "SD": 2.0}

_PRUEBA = "https://speed.cloudflare.com/__down?bytes=40000000"
_VALE = 30 * 60
_DURA, _ARRANQUE, _TOPE = 2.2, 0.4, 40_000_000

# {"mbps", "cuando", "real"}; real = medida con un vídeo de Real-Debrid
ultima: dict | None = None
midiendo = False
_uno = threading.Lock()
_avisar: Callable[[], None] = lambda: None


def al_cambiar(f: Callable[[], None]) -> None:
    global _avisar
    _avisar = f


# ------------------------------------------------------------------ reglas
def tipico(calidad: str) -> float:
    return _TIPICO.get(calidad, 5.0)


def mbps(octetos: float, minutos: float) -> float:
    return octetos * 8 / (minutos * 60) / 1e6


def pide(r: S.Result, minutos: float) -> float:
    """Megabits por segundo que pide un enlace."""
    if r.size_bytes <= 0 or minutos <= 0 or r.pack:
        return tipico(r.quality)
    m = mbps(r.size_bytes, minutos)
    # Fuera de lo normal es que el tamaño es el del pack entero, o está mal
    return tipico(r.quality) if m < 0.3 or m > (110 if r.quality == "4K" else 45) else m


def cabe(n: float, vel: float) -> bool:
    return n * MARGEN <= vel


def mejor(vel: float) -> str:
    return next((q for q in ("4K", "1080p", "720p") if cabe(tipico(q), vel)), "480p")


def texto(v: float) -> str:
    return (f"{v:.1f}".replace(".", ",") if v < 10 else str(round(v))) + " Mbps"


def puntos(n: float, vel: float | None) -> int:
    """De más para lo que va por cualquier wifi, y para lo que va sobrado con la
    velocidad que hay: se notan menos los bajones."""
    return (10 if n <= 12 else 0) + (15 if vel and n * 3 <= vel else 0)


def ordenar(lista: list[S.Result], minutos: float, vel: float, mala: Callable[[S.Result], bool]) -> list[S.Result]:
    """De la lista ya ordenada, dentro de CADA idioma pone delante lo que la conexión
    aguanta y detrás lo que no, de menos a más pesado. No mezcla idiomas."""
    colas = {}
    for idioma in {r.lang for r in lista}:
        suyos = [r for r in lista if r.lang == idioma]
        colas[idioma] = iter(sorted(suyos, key=lambda r: (2, 0) if mala(r) else
                                    (0, 0) if cabe(pide(r, minutos), vel) else (1, pide(r, minutos))))
    return [next(colas[r.lang]) for r in lista]


# ------------------------------------------------------------------ medir
def actual(vale: float = _VALE) -> dict | None:
    return ultima if ultima and time.monotonic() - ultima["cuando"] < vale else None


def medir(url: str | None = None) -> tuple[float | None, int]:
    """Baja durante un par de segundos: del vídeo que se va a ver si se da su `url`,
    que es lo que más vale, o de un servidor de pruebas. (Mbps o None, tamaño)."""
    global ultima, midiendo
    with _uno:
        midiendo = True
        _avisar()
        try:
            v, total = _bajar(url or _PRUEBA, url is not None)
            if v:
                ultima = {"mbps": v, "cuando": time.monotonic(), "real": url is not None}
            return v, total
        except requests.RequestException:
            return None, 0
        finally:
            midiendo = False
            _avisar()


def _bajar(url: str, trozo: bool) -> tuple[float | None, int]:
    cab = {"Accept-Encoding": "identity", **({"Range": "bytes=0-"} if trozo else {})}
    with sesion.get(url, headers=cab, stream=True, timeout=(5, 4)) as r:
        if not r.ok:
            return None, 0
        total = r.headers.get("Content-Range", "").rpartition("/")[2] or r.headers.get("Content-Length") or "0"
        t0 = ahora = time.perf_counter()
        todo = antes = 0
        desde = None
        for b in r.iter_content(64 * 1024):
            todo += len(b)
            ahora = time.perf_counter()
            if desde is None and ahora - t0 >= _ARRANQUE:
                desde, antes = ahora, todo      # el arranque es lento y no cuenta
            if todo >= _TOPE or ahora - t0 >= _DURA:
                break
        if desde is not None and ahora - desde > 0.3:
            todo, t0 = todo - antes, desde
        s = ahora - t0
        return (todo * 8 / s / 1e6 if todo >= 20_000 and s > 0 else None), int(total) if total.isdigit() else 0
