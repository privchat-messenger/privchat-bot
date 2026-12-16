#!/usr/bin/env python3
"""Bot de eco: el «hola mundo» de un bot de PrivChat.

Se conecta a la API local del demonio (docs/guia-bots.md §6), se suscribe a
los eventos reponiendo lo que quedara sin confirmar, y a cada mensaje de
texto contesta con un eco y lo confirma para que el demonio lo olvide.

Uso:
    python3 eco.py /var/lib/privchat-bot/api.sock

Sin dependencias fuera de la biblioteca estandar. Solo Linux/macOS (socket
Unix); en Windows se usa la API por TCP con token (ver la guia).
"""
import json
import socket
import sys

RUTA = sys.argv[1] if len(sys.argv) > 1 else "privchat-bot/api.sock"


class Bot:
    """Una conexion a la API: peticiones con id y eventos por la misma linea."""

    def __init__(self, ruta):
        self.s = socket.socket(socket.AF_UNIX)
        self.s.connect(ruta)
        self.f = self.s.makefile("rw", encoding="utf-8")
        self.n = 0
        self.pendientes = []  # eventos leidos mientras se esperaba una respuesta

    def llamar(self, op, **params):
        self.n += 1
        params.update(id=self.n, op=op)
        self.f.write(json.dumps(params) + "\n")
        self.f.flush()
        # La respuesta lleva nuestro id; lo que llegue sin id es un evento
        # que se cruzo y se guarda para no perderlo.
        while True:
            linea = self.f.readline()
            if not linea:
                raise ConnectionError("el demonio cerro la conexion")
            r = json.loads(linea)
            if r.get("id") == self.n:
                if not r.get("ok"):
                    raise RuntimeError(f"{op}: {r.get('error')} {r.get('detalle', '')}")
                return r
            self.pendientes.append(r)

    def eventos(self):
        """Primero lo repuesto, luego lo que vaya llegando."""
        r = self.llamar("suscribir", reponer=True)
        yield from r["eventos"]
        while True:
            if self.pendientes:
                yield self.pendientes.pop(0)
                continue
            linea = self.f.readline()
            if not linea:
                return
            yield json.loads(linea)


bot = Bot(RUTA)
estado = bot.llamar("estado")
print(f"bot {estado['peer_id'][:8]}… tor={estado['tor']} contactos={estado['contactos']}", file=sys.stderr)

for ev in bot.eventos():
    tipo = ev.get("evento")
    if tipo == "contacto.nuevo":
        print(f"contacto nuevo {ev['peer_id'][:8]} (invitacion {ev.get('etiqueta')})", file=sys.stderr)
    elif tipo == "mensaje.recibido":
        bot.llamar("mensaje.enviar", peer_id=ev["peer_id"], texto="eco: " + ev["texto"], respuesta_a=ev["msg_id"])
        bot.llamar("mensaje.confirmar", msg_id=ev["msg_id"])
    elif tipo == "adjunto.recibido":
        bot.llamar("mensaje.enviar", peer_id=ev["peer_id"], texto=f"recibido {ev['nombre']} ({ev['bytes']} bytes)")
        bot.llamar("mensaje.confirmar", msg_id=ev["msg_id"])
    elif tipo == "entregado":
        print(f"entregado {ev['msg_id'][:8]}", file=sys.stderr)
    elif tipo == "tor":
        print(f"tor: {ev['estado']}", file=sys.stderr)
