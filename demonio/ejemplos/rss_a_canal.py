#!/usr/bin/env python3
"""RSS -> canal de PrivChat: el bot publicador de manual.

Lee un feed RSS o Atom (por URL o fichero), y publica en un canal del bot
cada entrada que no haya publicado ya. Guarda los identificadores vistos
en un fichero al lado para no repetir entre ejecuciones; pensado para un
cron o un temporizador de systemd cada 15 minutos.

Uso:
    python3 rss_a_canal.py /var/lib/privchat-bot/api.sock CANAL_ID https://ejemplo.org/feed.xml
    python3 rss_a_canal.py /var/lib/privchat-bot/api.sock CANAL_ID /ruta/feed.xml

Sin dependencias fuera de la biblioteca estandar. Recuerda lo que dice la
guia: el bot publica, pero NO sabe quien lee. Si el feed lleva imagenes no
se descargan: un bot que descargara enlaces a ciegas es un bot al que se le
puede hacer descargar cualquier cosa.
"""
import json
import socket
import sys
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path

if len(sys.argv) != 4:
    sys.exit("uso: rss_a_canal.py SOCKET CANAL_ID URL_O_FICHERO")
RUTA, CANAL, FUENTE = sys.argv[1:4]
VISTOS = Path(FUENTE.replace("/", "_").replace(":", "_") + ".vistos")
TOPE_TEXTO = 12 * 1024  # Canal.MAX_TEXTO_BYTES


def llamar(f, op, **params):
    params.update(id=1, op=op)
    f.write(json.dumps(params) + "\n")
    f.flush()
    r = json.loads(f.readline())
    if not r.get("ok"):
        raise RuntimeError(f"{op}: {r.get('error')} {r.get('detalle', '')}")
    return r


def leer_feed(fuente):
    if fuente.startswith(("http://", "https://")):
        with urllib.request.urlopen(fuente, timeout=30) as resp:
            datos = resp.read()
    else:
        datos = Path(fuente).read_bytes()
    raiz = ET.fromstring(datos)
    ns = {"a": "http://www.w3.org/2005/Atom"}
    entradas = []
    for item in raiz.iter("item"):  # RSS 2.0
        entradas.append((
            (item.findtext("guid") or item.findtext("link") or item.findtext("title") or "").strip(),
            (item.findtext("title") or "").strip(),
            (item.findtext("link") or "").strip(),
        ))
    for entry in raiz.findall(".//a:entry", ns):  # Atom
        enlace = entry.find("a:link", ns)
        entradas.append((
            (entry.findtext("a:id", namespaces=ns) or "").strip(),
            (entry.findtext("a:title", namespaces=ns) or "").strip(),
            (enlace.get("href") if enlace is not None else "").strip(),
        ))
    # Del mas antiguo al mas nuevo: el canal es una cronologia.
    return list(reversed([e for e in entradas if e[0]]))


vistos = set(VISTOS.read_text(encoding="utf-8").split("\n")) if VISTOS.exists() else set()
nuevas = [e for e in leer_feed(FUENTE) if e[0] not in vistos]
if not nuevas:
    sys.exit(0)

s = socket.socket(socket.AF_UNIX)
s.connect(RUTA)
f = s.makefile("rw", encoding="utf-8")
for guid, titulo, enlace in nuevas:
    texto = titulo if not enlace else f"{titulo}\n{enlace}"
    texto = texto.encode("utf-8")[:TOPE_TEXTO].decode("utf-8", "ignore")
    r = llamar(f, "canal.publicar", canal_id=CANAL, texto=texto)
    print(f"publicada #{r['seq']}: {titulo[:60]}", file=sys.stderr)
    vistos.add(guid)
    VISTOS.write_text("\n".join(sorted(vistos)), encoding="utf-8")
