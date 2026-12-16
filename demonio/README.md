# privchat-bot — el demonio de bots de PrivChat

Un nodo PrivChat **sin pantalla**: la misma identidad Ed25519/X25519, las
mismas prekeys, el mismo servicio onion v3 (arti embebido), el mismo
Double Ratchet + PQXDH y los mismos canales que la app, porque es el mismo
código (`:nucleo`). En el cable un bot es indistinguible de una persona; los
clientes 1.9.0 hablan con él sin cambiar nada. **El manual de operación y
de programación, con todos los parámetros y la referencia de la API, es
[`docs/guia-bots.md`](../docs/guia-bots.md).** Ejemplos en `ejemplos/`.

Lo que **no** es: no hay directorio de bots, ni @nombres, ni API remota. Un
bot se descubre como cualquier peer (invitación en mano) y se programa por
una API **local** (socket Unix en su directorio). Lo remoto lo pone Tor.

## Requisitos

- Linux x86_64 o aarch64 (Raspberry Pi 4/5 con SO de 64 bits), o Windows
  para desarrollo. JRE **17 o superior** (`apt install openjdk-17-jre-headless`).
- ~300 MB de RAM libres (JVM + arti con el consenso; Argon2id usa 256 MiB al
  arrancar) y ~60 MB de disco más los datos.
- Salida a la red Tor (directa; puentes directos opcionales en
  `puentes.txt`, una línea por puente; sin transportes conectables en v1).

## Construir

```bash
# La biblioteca nativa de arti para Linux (desde WSL2 o un Linux con rustup):
wsl -d Ubuntu -- bash arti-jni/build-linux.sh            # -> nativo/linux-x86_64/
# En la Raspberry, con rustup instalado: bash arti-jni/build-linux.sh (aarch64)

# El paquete del demonio (scripts + jars + nativos):
./gradlew :demonio:installDist                            # -> demonio/build/install/privchat-bot/
./gradlew :demonio:distZip                                # -> demonio/build/distributions/privchat-bot.zip
```

El paquete lleva `bin/privchat-bot`, `lib/*.jar` y `lib/native/<sistema>-<arquitectura>/`;
el script de arranque elige el directorio nativo con `uname`.

## Poner en marcha

```bash
sudo unzip privchat-bot.zip -d /opt && sudo mv /opt/privchat-bot* /opt/privchat-bot
sudo useradd --system --home /var/lib/privchat-bot --shell /usr/sbin/nologin privchat-bot
sudo install -d -o privchat-bot -g privchat-bot -m 0700 /var/lib/privchat-bot

# 1. Crear el bot (pide la passphrase dos veces, o la genera con --passphrase-generada)
sudo -u privchat-bot /opt/privchat-bot/bin/privchat-bot --datos /var/lib/privchat-bot init --passphrase-generada

# 2. La passphrase, en una credencial que solo root lea (nunca en una variable de entorno)
sudo install -d -m 0700 /etc/privchat-bot
sudo install -m 0600 /dev/stdin /etc/privchat-bot/passphrase <<< 'la-passphrase-de-init'

# 3. El servicio
sudo cp /opt/privchat-bot/etc/privchat-bot.service /etc/systemd/system/
sudo systemctl enable --now privchat-bot
journalctl -u privchat-bot -f
```

Con **TPM 2.0** (lo más parecido al Keystore que tiene un servidor), la
credencial se liga a la máquina y el fichero en claro desaparece:

```bash
sudo systemd-creds encrypt --with-key=tpm2 --name=passphrase /etc/privchat-bot/passphrase /etc/privchat-bot/passphrase.cred
sudo shred -u /etc/privchat-bot/passphrase
# y en la unidad: LoadCredentialEncrypted=passphrase:/etc/privchat-bot/passphrase.cred
```

Sin TPM (una Raspberry), la opción honesta es el fichero 0600 sobre un
disco cifrado (LUKS). Lo que protege cada forma, en la tabla de
`docs/diseno-bots.md` §5.2. Con passphrase **interactiva** (sin
`LoadCredential`), el bot espera en cada reinicio a que alguien la teclee:
`sudo -u privchat-bot privchat-bot --datos /var/lib/privchat-bot run`.

## Usar

Todas las órdenes de cliente hablan con el demonio por `DIR/api.sock`
(0600: solo el usuario del servicio; con `--api-grupo GRUPO` en `run`, 0660
y ese grupo también). Opciones de `run` que conviene conocer:
`--retencion-dias N` (7), `--max-contactos N` (1000), `--sin-relleno`,
`--api-tcp PUERTO`, `--verboso`. Todas en `docs/guia-bots.md` §3.

```bash
B="sudo -u privchat-bot /opt/privchat-bot/bin/privchat-bot --datos /var/lib/privchat-bot"
$B estado                                  # peer_id, huella, onion, estado de Tor

# Un canal (la v1 de los bots: el publicador no aprende nada de sus lectores)
$B canal crear "Avisos del pueblo" "Cortes de agua y fiestas"
$B canal listar
$B canal invitacion <canal_id> --png /tmp/canal.png   # el texto pegable + un QR; repártelos
$B canal publicar <canal_id> "Mañana sin agua de 9 a 12"
$B canal publicar-foto <canal_id> /ruta/foto.jpg "El cartel"   # se recomprime: el EXIF muere aquí

# Contactos 1:1 (lee antes docs/diseno-bots.md §2 y §9.2: lo que un bot ve de quien le escribe)
$B invitacion crear "web"            # de un solo uso, como la app
$B invitacion crear "web" --publica  # multiuso, sin prekeys de un uso: para un bot abierto (§8.3)
$B invitacion crear "web" --publica --gif /var/www/bot.gif   # los cuatro QR de la invitacion en un GIF animado
$B mensaje escuchar --reponer        # eventos JSON, uno por línea; Ctrl+C para salir
$B mensaje enviar <peer_id> "Hola"
$B mensaje enviar <peer_id> "Hola" --retardo 3000   # sale en un momento al azar de los proximos 3 s
$B mensaje confirmar <msg_id>        # el bot lo olvida (retención: ≤ 7 días si nadie confirma)
$B adjunto leer <msg_id> /tmp/fichero
$B verificacion codigo --png /tmp/verificacion.png   # publícalo firmado: es como un usuario sabe que el bot es EL bot
```

Un programa lo hace igual, sin el CLI: JSON por líneas sobre el socket.

```python
import json, socket
s = socket.socket(socket.AF_UNIX); s.connect("/var/lib/privchat-bot/api.sock")
f = s.makefile("rw", encoding="utf-8")
def llamar(**p):
    f.write(json.dumps(p) + "\n"); f.flush(); return json.loads(f.readline())
print(llamar(id=1, op="estado"))
r = llamar(id=2, op="suscribir", reponer=True)   # r["eventos"]: lo no confirmado, repuesto
def eventos():
    yield from r["eventos"]
    for linea in f:                              # y despues, los nuevos segun llegan
        yield json.loads(linea)
for ev in eventos():                             # mensaje.recibido, adjunto.recibido, entregado, contacto.nuevo, conversacion.restablecida, tor
    if ev.get("evento") == "mensaje.recibido":
        llamar(id=3, op="mensaje.enviar", peer_id=ev["peer_id"], texto="eco: " + ev["texto"])
        llamar(id=4, op="mensaje.confirmar", msg_id=ev["msg_id"])
```

La superficie completa (parámetros, errores con código estable) está en
`docs/diseno-bots.md` §7.3. Los bytes van en `base64` o como `ruta`
absoluta legible por el demonio; las invitaciones y códigos son cadenas
opacas.

## Como Buzón de casa (docs/diseno-buzon.md)

Con `--buzon`, el bot guarda y entrega los mensajes de **una** persona, su
dueño: por la wifi de casa y, si el dueño enciende «Con internet», también por
Tor con su teléfono apagado. En la unidad de systemd, añade `--buzon` a
`ExecStart` (antes de `run`).

```bash
$B buzon invitar                        # el texto se pega en el teléfono: Ajustes > Mi Buzón; el primero que la usa es el dueño
$B buzon estado                         # dueño y lo que guarda
```

Guarda solo lo del dueño, cerrado, y nunca su identidad. Su dirección `.onion`
es fija desde el primer arranque, aunque no haya tenido internet nunca.

Con `--buzon --bluetooth` (solo Linux) también se deja encontrar por
Bluetooth LE: hace falta BlueZ en marcha, un adaptador y que el usuario del
servicio esté en el grupo `bluetooth`, y `ReverseServiceDiscovery = false`
en `[General]` de `/etc/bluetooth/main.conf` (sin eso BlueZ intenta
vincularse con el teléfono y el canal no arranca). Anuncia a la calle que hay
un PrivChat (no quién), así que va apagado si no se pide.

## La malla LoRa (`--malla`)

Con `--malla /dev/ttyACM0` (o `COM4`, o `host:4403`) el bot usa un nodo
Meshtastic como último recurso detrás de Tor (`docs/diseno-meshtastic.md`):
los textos a los contactos que también tengan la malla salen por radio cuando
Tor no entrega, troceados y con paridad, y se marcan `por_radio` hasta el ACK.
Sin bibliotecas nuevas (el puerto se configura con `stty`/`mode` y se abre como
fichero). Hace falta: región puesta en el nodo, el usuario en el grupo `dialout`
(Linux) y que ningún otro programa tenga el nodo (un nodo atiende a un cliente).
Evento de la API: `{"evento": "malla", "estado": "listo", "region": "EU_868"}`.

## Copias, passphrase, borrado

```bash
$B copia-seguridad /ruta/bot.zip   # lo sellado y la base. Para RESTAURAR, nunca para clonar.
$B restaurar /ruta/bot.zip         # a un directorio de datos vacío, con el original parado
$B passphrase cambiar              # re-sella; después actualiza la credencial y reinicia
$B destruir --si                   # el sello primero (todo queda ruido), después se sobrescribe
```

## Lo que hay que saber antes de operar un bot

- **De los lectores de un canal, el bot no sabe nada** y no puede saberlo:
  son anónimos por protocolo. Cuenta sondeos y bytes, no personas.
- **De quien le escribe 1:1, el bot sabe lo que sabe cualquier contacto**:
  peer_id, onion de vuelta, claves públicas, y el contenido hasta que el
  programa lo confirme. Concentrado en un servidor. Por eso canales primero.
- **Si el servidor cae en malas manos** se llevan la identidad del bot (y
  con ella la posibilidad de suplantarlo para siempre: no hay revocación),
  las claves de sus canales y su lista de contactos. No se llevan nada de
  ningún usuario ni de ningún lector. Se recupera destruyendo el bot y
  publicando la huella del nuevo fuera de banda.
- **El registro no lleva direcciones onion ni peer_id enteros**, y ninguna
  petición de canal atendida deja línea alguna. `--verboso` enciende los
  logs de arti (dicen con qué repetidores se habla): solo para depurar.
- Los sockets de dominio Unix existen también en Windows 10+, pero sin
  permisos POSIX: allí la frontera es el directorio del usuario. Para
  desarrollo en Windows hay además `--api-tcp PUERTO` con token (`api.token`).
