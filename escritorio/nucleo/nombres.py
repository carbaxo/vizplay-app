"""De qué título es un vídeo descargado. Port de `DownloadRules.kt`: si cambia una, la otra."""
from __future__ import annotations

import re
import unicodedata

from . import search as S

# Un vídeo «completo» más pequeño que esto no es ni una película ni un capítulo
MINIMO = 5 << 20

_EXT = re.compile(r"\.(mkv|mp4|avi|m4v|webm|mov|wmv|mpg|mpeg|ts)$", re.I)
_WEB = re.compile(r"\[?\(?\bwww\.[\w-]+\.\w{2,4}\b\)?]?", re.I)
# Donde acaba el título y empieza la jerga del nombre del fichero
_JERGA = re.compile(
    r"([\s(\[]+((19|20)\d\d|s\d{1,2}\s?e\d{1,3}|\d{1,2}x\d{2,3}|cap\s?\d{3,4}|temporada|\d{3,4}p|4k|uhd|bluray|brrip|bdrip|"
    r"microhd|web|webrip|hdtv|dvb|dvdrip|hdrip|remux|xvid|x26[45])\b|\[).*", re.I)
_PEGADA = re.compile(r"(?<=[a-zñáéíóú])M?(2160|1080|720)p?$")
_ANO = re.compile(r"[\s(\[]((19|20)\d\d)\b")
_RANGO = re.compile(r"bytes\s+(?:(\d+)-\d+|\*)/(\d+|\*)")


def _plano(nombre: str) -> str:
    return re.sub(r"[._\s]+", " ", _WEB.sub(" ", _EXT.sub("", nombre))).strip()


def limpio(nombre: str) -> str:
    """«Matrix.1999.1080p.BluRay.mkv» se lee «Matrix»."""
    n = _plano(nombre)
    t = _PEGADA.sub("", _JERGA.sub("", n))
    t = "".join(c for c in t if c.isspace() or unicodedata.category(c)[0] in "LNP")
    return t.strip(" -([") or n or "Vídeo"


def _clave(s: str) -> str:
    return re.sub(r"[^a-z0-9]", "", unicodedata.normalize("NFD", s.lower()))


def casar(nombre: str, titulos: list) -> object | None:
    """Solo si el nombre es IGUAL (y el año, si lo trae): mejor sin carátula que con la de otra."""
    n = _clave(limpio(nombre))
    m = _ANO.search(_plano(nombre))
    ano = int(m[1]) if m else None
    for t in titulos:
        if n and n in (_clave(t.title), _clave(t.originalTitle)) and (
                ano is None or t.type == "series" or (t.year.isdigit() and abs(int(t.year) - ano) <= 1)):
            return t
    return None


def _ctx(j: dict) -> dict:
    return j.get("ctx") or {}


def titulo(j: dict) -> str:
    return _ctx(j).get("name") or limpio(j["name"])


def numero(j: dict) -> tuple[int, int] | None:
    """Temporada y capítulo: los que se sabían al descargarlo o los que dice el nombre."""
    c = _ctx(j)
    if (c.get("season") or 0) > 0 and (c.get("episode") or 0) > 0:
        return c["season"], c["episode"]
    if (c.get("tmdbId") or 0) > 0 and c.get("type") == "movie":
        return None
    return S.episode_of(j["name"])


def ficha(j: dict) -> dict:
    """Lo que necesita la pantalla para agrupar: título, capítulo, grupo y clase."""
    c, n = _ctx(j), numero(j)
    tid = c.get("tmdbId") or 0
    serie = n is not None or (tid > 0 and c.get("type") == "series")
    if tid > 0 and c.get("type") == "series":
        grupo = f"s{tid}"
    elif serie:
        grupo = "n" + _clave(titulo(j))
    else:
        grupo = j["id"]
    return {"titulo": titulo(j), "s": n[0] if n else 0, "e": n[1] if n else 0, "grupo": grupo,
            "clase": "serie" if serie else "peli" if tid > 0 else "otro",
            "rota": j["state"] == "done" and j["total"] < MINIMO}


def continuar(codigo: int, rango: str | None, largo: int | None, hay: int) -> tuple[int, int]:
    """(desde dónde se escribe, cuánto ocupa entero; 0 = no se sabe) al pedir «desde el byte `hay`».

    No basta con mirar el 206: hay servidores que mandan el fichero entero igualmente, y al
    añadirlo detrás de lo que ya había se quedaba con el doble de tamaño."""
    m = _RANGO.search(rango or "")
    desde = (int(m[1]) if m and m[1] else hay) if codigo in (206, 416) else 0
    if m and m[2] != "*":
        return desde, int(m[2])
    # Pidiendo más allá del final, la longitud llega en negativo
    return desde, 0 if largo is None or codigo == 416 else max(0, desde + largo)
