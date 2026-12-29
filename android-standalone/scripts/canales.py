#!/usr/bin/env python3
"""Mira si abren los canales de serie de Iptv.kt: lista, sublista y un trozo de vídeo."""
import re, urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.parse import urljoin

SRC = Path(__file__).resolve().parent.parent / "app/src/main/java/com/carbaxo/torrentbox/Iptv.kt"
CANALES = re.findall(r'Channel\("([^"]+)", "(https?://[^"]+)"', SRC.read_text(encoding="utf-8"))


def get(url, n=2_000_000):
    r = urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 VizPlay"}), timeout=15)
    return r.geturl(), r.read(n)


def mira(c):
    url = c[1]
    try:
        for _ in range(3):
            url, data = get(url)
            if not data.lstrip().startswith(b"#EXTM3U"):
                return f"{len(data)} bytes de vídeo" if len(data) > 1000 else "no es un canal"
            url = urljoin(url, [l for l in data.decode("utf-8", "replace").splitlines() if l.strip() and l[0] != "#"][-1].strip())
        return f"{len(get(url)[1])} bytes de vídeo"
    except Exception as e:
        return f"FALLA: {e}"


with ThreadPoolExecutor(8) as ex:
    for (nombre, _), r in zip(CANALES, ex.map(mira, CANALES)):
        print(f"{nombre:26} {r}")
