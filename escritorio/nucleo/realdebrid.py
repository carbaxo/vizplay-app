"""
Real-Debrid desde el propio PC (mismo flujo que Android y la web):
addMagnet -> selectFiles -> poll -> unrestrict -> URL HTTPS directa.
Port de `RealDebrid.kt`.

El token es privado: se guarda cifrado con DPAPI (ver almacen.py) y, si hay
sesión, va con la CUENTA en Firestore (account.rdToken), no con el aparato.
"""
from __future__ import annotations

import re
import threading
import time
from dataclasses import dataclass
from typing import Callable

import requests

from . import almacen, packs
from . import search as S
from .red import sesion

API = "https://api.real-debrid.com/rest/1.0"
_BAD = ("magnet_error", "error", "virus", "dead")

token: str = ""
account: str | None = None
info: dict | None = None
info_error = ""
info_loading = False
cached_hashes: set[str] = set()

# Torrent RD ya creado por magnet: los reintentos (mientras RD lo baja a sus
# servidores) no deben añadir el mismo torrent una y otra vez.
_torrent_id_by_magnet: dict[str, str] = {}
_oyentes: list[Callable[[], None]] = []
_lock = threading.Lock()


class ErrorRD(RuntimeError):
    pass


def al_cambiar(fn: Callable[[], None]) -> None:
    _oyentes.append(fn)


def _avisar() -> None:
    for fn in list(_oyentes):
        fn()


def init() -> None:
    global token
    token = almacen.secreto("rd_token")


def configured() -> bool:
    return bool(token)


def _save() -> None:
    almacen.guardar_secreto("rd_token", token)


def error_es(code: str) -> str:
    """Los códigos de error de RD, en castellano y **con la salida**.

    El que más sale es `infringing_file`: RD tiene una lista de torrents
    bloqueados por copyright, y el bloqueo va **por torrent concreto, no por
    título**, así que la salida es probar otra versión del mismo capítulo.
    """
    return {
        "infringing_file": "Real-Debrid ha rechazado ese torrent: está en su lista de bloqueados por "
                           "copyright. El bloqueo es de ese torrent concreto, no del título, así que "
                           "prueba con otra versión del mismo capítulo.",
        "hoster_unavailable": "Ese servidor no está disponible ahora mismo en Real-Debrid.",
        "hoster_not_free": "Real-Debrid no admite ese servidor.",
        "hoster_unsupported": "Real-Debrid no admite ese servidor.",
        "too_many_active_downloads": "Demasiadas descargas activas en Real-Debrid; espera un momento.",
        "active_downloads_exceeded": "Has llegado al máximo de descargas a la vez de Real-Debrid.",
        "torrent_too_big": "El torrent es demasiado grande para tu cuenta de Real-Debrid.",
        "magnet_invalid": "Real-Debrid no ha podido leer ese torrent (fichero o magnet no válido).",
        "torrent_file_invalid": "Real-Debrid no ha podido leer ese torrent (fichero o magnet no válido).",
        "no_server": "Real-Debrid no tiene servidor libre para eso ahora.",
        "permission_denied": "Tu cuenta de Real-Debrid no tiene permiso para eso (¿sin premium?).",
        "bad_token": "Token de Real-Debrid inválido o caducado.",
        "ip_not_allowed": "Real-Debrid no permite esta IP (¿VPN o red compartida?).",
        "traffic_exhausted": "Se ha agotado el tráfico de tu cuenta de Real-Debrid.",
        "action_already_done": "Eso ya estaba hecho.",
        "unknown_ressource": "Real-Debrid no encuentra eso (¿borrado de la cuenta?).",
    }.get(code.strip().lower(), f"Real-Debrid: {code}")


def status_es(st: str) -> str:
    """El estado de RD, en castellano y sin jerga."""
    return {
        "magnet_conversion": "leyendo el magnet",
        "waiting_files_selection": "esperando a elegir archivos",
        "queued": "en cola",
        "downloading": "descargando en Real-Debrid",
        "downloaded": "listo",
        "compressing": "comprimiendo",
        "uploading": "subiendo",
        "magnet_error": "el magnet no vale",
        "error": "error",
        "virus": "rechazado (virus)",
        "dead": "sin semillas: nadie lo comparte",
    }.get(st, st or "desconocido")


def _raw(method: str, path: str, form: dict | None = None, tok: str | None = None):
    """Llamada cruda. Cuando RD falla suele explicar el motivo en `error`: se
    propaga, que es mucho más útil que un "respondió 400" a secas."""
    try:
        r = sesion.request(method, API + path, data=form,
                           headers={"Authorization": f"Bearer {tok if tok is not None else token}"},
                           timeout=(10, 20))
    except requests.RequestException as e:
        raise ErrorRD(f"Sin conexión con Real-Debrid ({e.__class__.__name__}).") from e
    if r.ok or r.status_code == 204:
        return r.json() if r.content else {}
    try:
        why = str(r.json().get("error", ""))
    except ValueError:
        why = ""
    if r.status_code == 401:
        raise ErrorRD("Token de Real-Debrid inválido o caducado.")
    if r.status_code == 403 and not why:
        raise ErrorRD("Real-Debrid rechaza la cuenta (¿sin premium?).")
    raise ErrorRD(error_es(why) if why else f"Real-Debrid respondió {r.status_code}.")


# ------------------------------------------------------------------ cuenta
def refresh_info() -> None:
    """Relee cuenta y límites. Los huecos de torrent van en otra ruta y pueden
    fallar por su cuenta: si no se leen, el resto sigue siendo útil."""
    global info, info_error, info_loading
    if not configured():
        info, info_error = None, ""
        _avisar()
        return
    info_loading = True
    _avisar()
    try:
        u = _raw("GET", "/user")
        used = limit = -1
        try:
            a = _raw("GET", "/torrents/activeCount")
            used, limit = int(a.get("nb", -1)), int(a.get("limit", -1))
        except ErrorRD:
            pass
        secs = int(u.get("premium") or 0)
        exp = str(u.get("expiration") or "")
        try:
            y, m, d = exp[:10].split("-")
            bonita = f"{d}/{m}/{y}"
        except ValueError:
            bonita = exp
        info = {
            "username": u.get("username", ""), "email": u.get("email", ""),
            "premium": u.get("type") == "premium", "days": secs // 86400,
            "expiration": exp, "expiresPretty": bonita, "points": int(u.get("points") or 0),
            "slotsUsed": used, "slotsLimit": limit,
            "slotsKnown": limit > 0, "slotsFull": limit > 0 and used >= limit,
        }
        info_error = ""
    except ErrorRD as e:
        info_error = str(e)
    finally:
        info_loading = False
        _avisar()


def connect(new_token: str) -> tuple[bool, str]:
    """Valida con el token CANDIDATO y solo lo guarda si vale: así un token
    malo no deja la app a medias ni rompe llamadas en curso."""
    global token, account
    cand = new_token.strip()
    try:
        u = _raw("GET", "/user", tok=cand)
    except ErrorRD as e:
        return False, str(e)
    token, account = cand, u.get("username", "")
    _save()
    _avisar()
    threading.Thread(target=refresh_info, daemon=True).start()
    return True, account if u.get("type") == "premium" else f"{account} (SIN premium)"


def adopt_token(t: str) -> None:
    """Adopta el token de la CUENTA: si en este PC había otro, se sustituye. Si
    el de la nube no vale, connect falla y se queda el actual."""
    cand = t.strip()
    if cand and cand != token:
        connect(cand)


def disconnect() -> None:
    global token, account, info, info_error, cached_hashes
    token, account, info, info_error = "", None, None, ""
    cached_hashes = set()
    _save()
    _avisar()


# --------------------------------------------------------------- streaming
COMPRIMIDO = "Este enlace viene comprimido (.rar o .zip) y no se puede ver directamente. Prueba otro."
SIN_VIDEO = "Este enlace no trae ningún vídeo."


def _archivos(inf: dict) -> list[dict]:
    return [{"id": int(f.get("id") or 0), "path": str(f.get("path") or ""), "bytes": int(f.get("bytes") or 0),
             "selected": int(f.get("selected") or 0) == 1} for f in inf.get("files") or []]


def _select_video_files(tid: str, inf: dict, solo: int | None = None) -> None:
    """Marca los vídeos del torrent (o solo uno); sin esto se queda parado para siempre."""
    files = _archivos(inf)
    vids = packs.videos(files)
    if not vids:
        try:
            _raw("DELETE", f"/torrents/delete/{tid}")
        except ErrorRD:
            pass
        raise ErrorRD(COMPRIMIDO if any(packs.es_comprimido(f["path"]) for f in files) else SIN_VIDEO)
    _raw("POST", f"/torrents/selectFiles/{tid}",
         {"files": str(solo) if solo else ",".join(str(f["id"]) for f in vids)})


def _hash(magnet: str) -> str:
    m = re.search(r"btih:([a-z0-9]+)", magnet, re.I)
    return m.group(1).lower() if m else magnet


def _torrent_for(magnet: str, clave: str, nuevo: bool = False) -> tuple[str, bool]:
    """(id del torrent en la cuenta, ¿lo acabo de añadir yo?). Si ya estaba, se
    aprovecha, salvo que se pida uno `nuevo`."""
    tid = _torrent_id_by_magnet.get(clave)
    if tid:
        return tid, False
    if not nuevo:
        try:
            iguales = [t for t in _raw("GET", "/torrents?limit=100") or []
                       if str(t.get("hash") or "").lower() == clave and t.get("status") not in _BAD]
            tid = next((t["id"] for t in iguales if t.get("status") == "downloaded"),
                       iguales[0]["id"] if iguales else "")
        except ErrorRD:
            tid = ""
    mio = not tid
    if not tid:
        tid = str(_raw("POST", "/torrents/addMagnet", {"magnet": magnet}).get("id", ""))
    if not tid:
        raise ErrorRD("Real-Debrid no aceptó el enlace.")
    _torrent_id_by_magnet[clave] = tid
    return tid, mio


def _wait_downloaded(tid: str, tries: int = 12, solo: int | None = None) -> dict:
    inf = _raw("GET", f"/torrents/info/{tid}")
    selected = False
    for n in range(tries):
        st = inf.get("status")
        if st == "downloaded":
            break
        if st in _BAD:
            raise ErrorRD(f"Real-Debrid no pudo con el torrent: {status_es(st)}.")
        # Puede pasar antes por magnet_conversion/queued
        if st == "waiting_files_selection" and not selected:
            _select_video_files(tid, inf, solo)
            selected = True
        else:
            time.sleep(0.7 if n < 4 else 1.5)
        inf = _raw("GET", f"/torrents/info/{tid}")
    return inf


def _directa(link: str) -> dict:
    un = _raw("POST", "/unrestrict/link", {"link": link})
    if not un.get("download"):
        raise ErrorRD("No se pudo generar el enlace directo.")
    return {"url": un["download"], "filename": un.get("filename") or "video"}


def _en_rar(d: dict) -> bool:
    return packs.es_comprimido(d["filename"]) or packs.es_comprimido(d["url"].split("?")[0])


def _suelto(magnet: str, file_id: int, tries: int) -> dict:
    """Con varios archivos marcados, Real-Debrid a veces los mete en un .rar. En vez
    de bajarlo entero y descomprimirlo, se le pide SOLO ese archivo, y entonces lo da
    tal cual: no hay nada que descomprimir."""
    clave = f"{_hash(magnet)}#{file_id}"
    try:
        tid, _ = _torrent_for(magnet, clave, nuevo=True)
        inf = _wait_downloaded(tid, tries, file_id)
        if inf.get("status") != "downloaded":
            return {"progress": int(inf.get("progress") or 0)}
        if not inf.get("links"):
            raise ErrorRD("Real-Debrid no devolvió enlaces.")
        d = _directa(inf["links"][0])
    except ErrorRD:
        _torrent_id_by_magnet.pop(clave, None)
        raise
    return {"error": COMPRIMIDO} if _en_rar(d) else d


def stream_magnet(magnet: str, file_idx: int | None = None, season: int | None = None,
                  episode: int | None = None, file_id: int | None = None, rapido: bool = False) -> dict:
    """magnet -> el vídeo pedido. Devuelve {url, filename}; {progress} si RD aún lo
    está bajando; {pick: [archivos]} si hay varios y no está claro cuál; o {error}.

    `rapido`: para probar varios enlaces seguidos; si no está listo, no se deja a
    medias en la cuenta."""
    tries, h = (4 if rapido else 12), _hash(magnet)
    try:
        if file_id:
            return _suelto(magnet, file_id, tries)
        tid, mio = _torrent_for(magnet, h)
        inf = _wait_downloaded(tid, tries)
        if inf.get("status") != "downloaded":
            if rapido and mio:
                _torrent_id_by_magnet.pop(h, None)
                _raw("DELETE", f"/torrents/delete/{tid}")
            return {"progress": int(inf.get("progress") or 0)}
        que, sel = packs.elegir(_archivos(inf), file_idx, season, episode)
        if que in ("comprimido", "nada"):
            return {"error": COMPRIMIDO if que == "comprimido" else SIN_VIDEO}
        if que == "preguntar":
            return {"pick": [_ficha_archivo(f) for f in sel]}
        link = next((f["link"] for f in _files_from(inf) if f["id"] == sel["id"]), "")
        if link:
            d = _directa(link)
            if not _en_rar(d):
                return d
        return _suelto(magnet, sel["id"], tries)
    except ErrorRD as e:
        # Si el torrent recordado ya no existe en RD, que el próximo intento lo re-añada
        _torrent_id_by_magnet.pop(h, None)
        return {"error": str(e)}


def _ficha_archivo(f: dict, link: str = "") -> dict:
    name = f["path"].lstrip("/")
    return {"id": f["id"], "name": name, "short": name.rsplit("/", 1)[-1], "bytes": f["bytes"],
            "size": S.human_size(f["bytes"]), "link": link}


def _files_from(inf: dict) -> list[dict]:
    """Los vídeos listos de un torrent, en orden natural (04x02 antes de 04x10).
    RD da los enlaces en el MISMO orden que los archivos marcados; si no hay tantos
    como archivos es que los ha comprimido, y entonces van sin enlace."""
    sel = [f for f in _archivos(inf) if f["selected"]]
    links = inf.get("links") or []
    sueltos = len(links) == len(sel)
    out = [_ficha_archivo(f, links[i] if sueltos else "") for i, f in enumerate(sel)]
    out = [f for f in out if packs.es_video(f["name"])]
    out.sort(key=lambda f: S.natural_key(f["name"]))
    return out


def unrestrict(link: str) -> dict:
    """Enlace de RD (o de hoster: 1fichier, Mega…) -> URL directa."""
    try:
        un = _raw("POST", "/unrestrict/link", {"link": link.strip()})
    except ErrorRD as e:
        return {"error": str(e)}
    dl = un.get("download", "")
    if not dl:
        return {"error": "Real-Debrid no devolvió un enlace directo."}
    return {"url": dl, "filename": un.get("filename") or "video"}


# --------------------------------------------------- gestión de la cuenta
def add_magnet(magnet: str) -> dict:
    """Mete un magnet en la cuenta y le marca los vídeos. NO espera a que
    termine: el progreso se ve luego en la lista."""
    m = magnet.strip()
    if not m.lower().startswith("magnet:"):
        return {"error": "Eso no es un magnet (tiene que empezar por «magnet:?xt=…»)."}
    try:
        tid = str(_raw("POST", "/torrents/addMagnet", {"magnet": m}).get("id", ""))
        if not tid:
            return {"error": "Real-Debrid no aceptó el magnet."}
        for _ in range(10):
            inf = _raw("GET", f"/torrents/info/{tid}")
            st = inf.get("status")
            if st == "waiting_files_selection":
                _select_video_files(tid, inf)
                break
            if st in _BAD:
                return {"error": f"Real-Debrid no pudo con el torrent: {status_es(st)}."}
            if st not in ("magnet_conversion", "queued"):
                break
            time.sleep(1.2)
        return {"id": tid}
    except ErrorRD as e:
        return {"error": str(e)}


def torrents() -> list[dict]:
    """Los torrents de la cuenta, del más reciente al más antiguo. De paso se
    apuntan los listos: es lo que marca en la ficha qué se ve al instante."""
    global cached_hashes
    out = []
    for t in _raw("GET", "/torrents?limit=50") or []:
        st = t.get("status", "")
        size = int(t.get("bytes") or 0)
        out.append({
            "id": t.get("id", ""),
            "name": t.get("filename") or t.get("original_filename") or "torrent",
            "hash": str(t.get("hash") or "").lower(),
            "status": st, "statusEs": status_es(st),
            "progress": int(t.get("progress") or 0),
            "bytes": size, "size": S.human_size(size),
            "links": len(t.get("links") or []),
            "speed": int(t.get("speed") or 0),
            "seeders": int(t.get("seeders") or 0),
            "ready": st == "downloaded",
            "working": st in ("magnet_conversion", "queued", "downloading", "compressing", "uploading"),
        })
    cached_hashes = {t["hash"] for t in out if t["ready"] and t["hash"]}
    _avisar()
    return out


def refresh_cached() -> None:
    if not configured():
        return
    try:
        torrents()
    except ErrorRD:
        pass


def torrent_files(tid: str) -> dict:
    try:
        inf = _raw("GET", f"/torrents/info/{tid}")
    except ErrorRD as e:
        return {"error": str(e)}
    files = _files_from(inf)
    if not files:
        return {"error": f"Todavía no hay nada listo: {status_es(inf.get('status', ''))}."}
    return {"files": files, "magnet": S.build_magnet(str(inf.get("hash") or "").lower(), str(inf.get("filename") or ""))}


def delete_torrent(tid: str) -> str | None:
    try:
        _raw("DELETE", f"/torrents/delete/{tid}")
        return None
    except ErrorRD as e:
        return str(e)
