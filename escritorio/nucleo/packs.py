"""
Elegir QUÉ archivo de un torrent es el que se ha pedido, en vez de coger el
primero o hacer que la persona lo busque en una lista. Las mismas reglas que
`Packs.kt` (Android) y `lib/packs.js` (web).

Un archivo: {"id", "path", "bytes", "selected"}, con el id que le da Real-Debrid.
"""
from __future__ import annotations

import re

from . import search as S

_VIDEO = re.compile(r"\.(mp4|mkv|avi|m4v|webm|mov|wmv|mpg|mpeg|ts|m2ts|flv)$", re.I)
_COMPRIMIDO = re.compile(r"\.(rar|zip|7z|r\d\d|tar|gz)$", re.I)
_EXTRA = re.compile(r"(^|[\W_])(sample|muestra|trailer|tr[aá]iler|extras?|featurettes?|making[\W_]?of|proof)([\W_]|$)",
                    re.I)
_SUELTO = re.compile(r"\b(?:e|ep|episodio|episode|capitulo|capítulo|cap)\s*(\d{1,3})\b|^\s*(\d{1,3})\b")
_CARPETA = re.compile(r"\b(?:temporada|temp|season|s)\s*(\d{1,2})\b|\b(\d{1,2})\s*(?:ª|a)?\s*temporada\b")


def es_video(ruta: str) -> bool:
    return bool(_VIDEO.search(ruta))


def es_comprimido(ruta: str) -> bool:
    return bool(_COMPRIMIDO.search(ruta))


def _base(ruta: str) -> str:
    return ruta.rsplit("/", 1)[-1]


def videos(files: list[dict]) -> list[dict]:
    """Los vídeos de verdad: sin muestras ni tráilers y en orden natural."""
    v = [f for f in files if es_video(f["path"])]
    mayor = max((f["bytes"] for f in v), default=0)
    # Solo se aparta si además es pequeño: hay películas que se llaman «The Trailer»
    buenos = [f for f in v if not (_EXTRA.search(f["path"]) and f["bytes"] < mayor / 3)]
    return sorted(buenos or v, key=lambda f: S.natural_key(f["path"]))


def _numero(f: dict) -> tuple[int | None, int] | None:
    """«Temporada 2/05 - Título.mkv» -> (2, 5)"""
    def norm(s: str) -> str:
        return re.sub(r"[._\-\[\]()]", " ", s.lower())
    m = _SUELTO.search(norm(_base(f["path"]).rsplit(".", 1)[0]))
    if not m:
        return None
    carpeta = f["path"].rsplit("/", 1)[0] if "/" in f["path"] else ""
    t = _CARPETA.search(norm(carpeta))
    return (int(t.group(1) or t.group(2)) if t else None), int(m.group(1) or m.group(2))


def elegir(files: list[dict], file_idx: int | None = None, season: int | None = None,
           episode: int | None = None) -> tuple[str, object]:
    """("uno", archivo) | ("preguntar", [archivos]) | ("comprimido", None) | ("nada", None)

    `file_idx` es el número de archivo que da el buscador (desde 0), si lo da."""
    vids = videos(files)
    if not vids:
        return ("comprimido" if any(es_comprimido(f["path"]) for f in files) else "nada"), None
    pista = None if file_idx is None else next(
        (f for f in files if f["id"] == file_idx + 1 and es_video(f["path"])), None)

    if not season or not episode:
        if pista:
            return "uno", pista
        if len(vids) == 1:
            return "uno", vids[0]
        por_tam = sorted(vids, key=lambda f: f["bytes"], reverse=True)
        # Varias de tamaño parecido = trilogía, o la película en dos partes
        if por_tam[1]["bytes"] > por_tam[0]["bytes"] / 2:
            return "preguntar", vids
        return "uno", por_tam[0]

    def cap(f):
        return S.episode_of(_base(f["path"]))
    # Lo que manda es el nombre del archivo
    con_nombre = [f for f in vids if cap(f) == (season, episode)]
    if con_nombre:
        return "uno", max(con_nombre, key=lambda f: f["bytes"])
    if pista and cap(pista) is None:
        return "uno", pista
    por_numero = []
    for f in vids:
        n = _numero(f) if cap(f) is None else None
        if n and n[1] == episode and n[0] in (None, season):
            por_numero.append(f)
    if len(por_numero) == 1:
        return "uno", por_numero[0]
    if len(vids) == 1 and cap(vids[0]) is None:
        return "uno", vids[0]
    return "preguntar", vids
