# PrivChat — Guía de bots: cómo funcionan, cómo se montan y cómo se programan

**Fecha:** 4 de septiembre de 2026 (paquete 2.0.0 el 8 de septiembre) · **Versión:** app 2.0.0 · demonio `privchat-bot` 2.0.0

> **2.0.0 (08-09-2026)**: el demonio comparte con la app la identidad
> post-cuántica.
> Un bot 2.0 **no habla con una app 1.x** ni al revés. Un bot que venga de
> 1.10.0 **no migra**: al arrancar sobre un `identity.bin` de la versión
> anterior se niega y lo dice; hay que hacer `init` de nuevo (identidad,
> dirección e invitaciones nuevas) — en un servidor no hay pantalla que
> confirme una despedida. `invitacion crear` da el texto completo y
> `--png` el QR compacto de un solo código.
**Para quién:** el operador que quiere poner un bot (un aviso, un canal
automático, un asistente) y el desarrollador que quiere escribir el suyo.
Esto
es el manual. Guía del usuario de la app (cómo se añade un bot desde el
teléfono): §4 y §5, y la sección «Bots» de la guía web.

> La premisa de la casa manda también aquí: un bot no rebaja nada. Es un
> peer más, con las mismas claves y el mismo cable; de sus lectores no sabe
> nada, y de sus contactos sabe lo que sabe cualquier contacto.

---

## 1. Qué es un bot de PrivChat, en cinco líneas

1. Un **nodo PrivChat sin pantalla**: un programa (`privchat-bot`) que corre
   en tu servidor, tu Raspberry o tu portátil y que tiene su propia identidad
   Ed25519/X25519, su propio servicio onion de Tor, su base SQLCipher y sus
   canales. Es literalmente el motor de la app compilado sin Android.
2. En el cable es **indistinguible de una persona**: mismos sobres, mismo
   Double Ratchet y PQXDH, mismo relleno, mismos canales. Un cliente 1.9.0 o
   posterior habla con él sin saber que es un bot.
3. **No hay directorio de bots ni @nombres.** Se le encuentra como a
   cualquiera: con su invitación (texto, QR o GIF) que el operador reparte
   donde quiera. Un directorio central sería el servidor que la app no tiene.
4. Se programa por una **API local**: un socket Unix en su directorio, JSON
   por líneas. Tu programa (Python, Go, shell, lo que sea) le dice qué
   publicar y recibe lo que le escriben. Nada remoto: lo remoto lo pone Tor.
5. Dos usos, en este orden: **canal** (el bot publica; los lectores son
   anónimos: el bot no sabe quién lee) y **1:1** (la gente le escribe; el bot
   ve de cada uno lo que ve cualquier contacto).

---

## 2. Instalar

### 2.1 Requisitos

| qué | detalle |
|---|---|
| Sistema | Linux x86_64 o aarch64 (Raspberry Pi 4/5 de 64 bits). Windows solo para desarrollar |
| Java | JRE 17 o superior (`sudo apt install openjdk-17-jre-headless`). Sin root: un Temurin de Adoptium descomprimido y `JAVA_HOME` |
| Memoria | ~300 MB libres (JVM + arti con el consenso). Argon2id usa 256 MiB al arrancar; en una placa pequeña, `init --memoria-kib 65536` |
| Disco | ~60 MB (caché de Tor) más tus datos |
| Red | Salida a Tor. Directa; puentes directos opcionales en `puentes.txt`. Sin transportes conectables en esta versión |

### 2.2 Obtener el paquete

**Publicado** (08-09-2026): `https://privchat.wiki/descargas/privchat-bot-2.0.0.zip`
(el 1.10.0 sigue publicado para quien tenga apps 1.x)
(Linux x86_64; el de aarch64 se publicará tras probarlo en la Raspberry).
SHA-256 en la página de bots de la web; la firma PGP (`.asc`), con la misma
clave de la ficha de Play, al lado del paquete.

O desde el árbol del proyecto:

```bash
wsl -d Ubuntu -- bash arti-jni/build-linux.sh      # la biblioteca nativa de arti para Linux (o en la Raspberry: bash arti-jni/build-linux.sh)
./gradlew :demonio:distZip                          # -> demonio/build/distributions/privchat-bot-<version>.zip
```

El zip trae `bin/privchat-bot` (Linux) y `bin/privchat-bot.bat` (Windows),
`lib/*.jar`, `lib/native/<sistema>-<arquitectura>/` con la biblioteca de
arti, `etc/privchat-bot.service` y `README.md`. El script de arranque elige
solo el directorio nativo de la máquina (`uname -s` y `uname -m`).

### 2.3 Poner en marcha en un servidor Linux

```bash
sudo unzip privchat-bot.zip -d /opt && sudo mv /opt/privchat-bot* /opt/privchat-bot
sudo useradd --system --home /var/lib/privchat-bot --shell /usr/sbin/nologin privchat-bot
sudo install -d -o privchat-bot -g privchat-bot -m 0700 /var/lib/privchat-bot

# Crear el bot: sello, identidad, prekeys, base. Enseña la passphrase UNA vez.
sudo -u privchat-bot /opt/privchat-bot/bin/privchat-bot --datos /var/lib/privchat-bot init --passphrase-generada

# La passphrase, en una credencial que solo root lee
sudo install -d -m 0700 /etc/privchat-bot
sudo install -m 0600 /dev/stdin /etc/privchat-bot/passphrase <<< 'la-passphrase-que-enseñó-init'

# El servicio
sudo cp /opt/privchat-bot/etc/privchat-bot.service /etc/systemd/system/
sudo systemctl enable --now privchat-bot
journalctl -u privchat-bot -f
```

Con **TPM 2.0** la passphrase se ata a la máquina y el fichero en claro
desaparece (`systemd-creds encrypt --with-key=tpm2` y
`LoadCredentialEncrypted=` en la unidad; receta en el README del demonio).
Sin TPM, el fichero 0600 sobre un disco cifrado (LUKS). Con passphrase
interactiva (sin credencial), el bot espera en cada reinicio a que alguien
la teclee: es el mismo precio que la app con PIN tras reiniciar el móvil.

### 2.4 Probarlo en el portátil (WSL2 o Linux)

```bash
mkdir -p ~/bot && echo 'una passphrase larga de pruebas 1234' > ~/bot-cred && chmod 600 ~/bot-cred
export JAVA_HOME=/ruta/al/jre17
~/pb/bin/privchat-bot --datos ~/bot --credencial ~/bot-cred init --memoria-kib 65536
~/pb/bin/privchat-bot --datos ~/bot --credencial ~/bot-cred --socket /tmp/pb.sock run &
~/pb/bin/privchat-bot --datos ~/bot --socket /tmp/pb.sock estado
```

`--socket` corto porque AF_UNIX admite unos 100 bytes de ruta; el demonio
lo dice si te pasas. En Windows funciona igual (`privchat-bot.bat`, socket
Unix en `C:\Users\...\pb.sock` o `--api-tcp PUERTO` con token), pero **si tu
antivirus intercepta TLS, Tor no arranca**: ese fue el caso de Avast en la
máquina de desarrollo.

---

## 3. Configurar: parámetros y ficheros

### 3.1 Opciones globales (van antes de la orden)

| opción | qué hace | por defecto |
|---|---|---|
| `--datos DIR` | directorio del bot | `./privchat-bot` o `$PRIVCHAT_BOT_DATOS` |
| `--credencial FICHERO` | passphrase en un fichero 0600 (primera línea) | `$CREDENTIALS_DIRECTORY/passphrase` (systemd) o la consola |
| `--socket RUTA` | socket Unix de la API | `DIR/api.sock` |
| `--api-tcp PUERTO` | además, API en `127.0.0.1:PUERTO` con token en `DIR/api.token` | apagada |
| `--api-grupo GRUPO` | el socket también lo abre ese grupo del sistema (0660) | solo el usuario (0600) |
| `--retencion-dias N` | días que vive un mensaje entrante sin confirmar por la API | 7 (máximo 30) |
| `--max-contactos N` | tope de contactos que entran por invitaciones públicas | 1000 |
| `--sin-relleno` | apaga el tráfico de relleno | encendido, como en la app |
| `--verboso` | registro detallado, incluidos los de arti (dicen con qué repetidores se habla). Solo para depurar | apagado |

### 3.2 Órdenes sin demonio (piden la passphrase)

| orden | qué hace |
|---|---|
| `init [--memoria-kib N] [--passphrase-generada]` | crea el bot. La passphrase debe tener 20 caracteres o más (sin Keystore es toda la defensa contra quien copie el disco). Con `--passphrase-generada` la genera (120 bits) y la enseña una vez |
| `passphrase cambiar` | re-sella con otra passphrase; después actualiza la credencial y reinicia |
| `copia-seguridad DESTINO.zip` | lo sellado y la base, sin Tor ni la API. **Para restaurar, nunca para clonar**: dos nodos con la misma identidad rompen las sesiones y compiten por el onion |
| `restaurar ORIGEN.zip` | a un directorio de datos vacío, con el original parado |
| `destruir --si` | borrado total: el sello primero (desde ese instante todo es ruido), luego sobrescritura. Irreversible |

### 3.3 El directorio de datos

```
datos/
  sello.bin        salt y parámetros de Argon2id + verificador de la passphrase
  db_key.bin       material de clave (formato PCDK de la app), sellado por la passphrase
  identity.bin     identidad Ed25519/X25519       ─┐ cifrados dos veces: la capa de
  prekeys.bin      prekeys, incluida la ML-KEM     ─┘ contenido y el sello
  tor_hsid.bin     semilla del onion de mensajería (la dirección es función de ella)
  canales/         material de cada canal propio (semilla onion, clave de firma, clave de lectura)
  privchat.db      SQLCipher: contactos, sesiones, cola, canales, publicaciones
  attachments/     adjuntos cifrados
  tor_state/       estado de arti: los guardias, EN CLARO (como en la app; LUKS es cosa tuya)
  tor_cache/       consenso de Tor (público, ~45 MB)
  puentes.txt      opcional: puentes directos, uno por línea
  api.sock         el socket (0600), api.token si hay API por TCP
```

Nada del contenido está en claro salvo lo que escribe arti (`tor_state`),
exactamente como en la app. No hay PIN, ni PIN de pánico, ni bloqueo de
interfaz: no hay nadie tecleando delante; su equivalente es `destruir`.

### 3.4 El registro

A stderr (journald bajo systemd). Nivel `warn` por defecto. **Nunca**
lleva direcciones onion ni identificadores enteros de peers, y **ninguna
petición de canal atendida deja línea**: un operador que quiera ver a sus
lectores descubre que el software no tiene dónde mirarlos.

---

## 4. Canales: el bot publica, nadie sabe quién lee

Es el primer uso y el más limpio: la difusión firmada de una sola
dirección que la app ya tenía. El lector pide por un circuito anónimo y sin
credencial; el bot ve **que alguien** pidió, cuándo y cuánto, y nada más.

### 4.1 Desde el operador

```bash
B="sudo -u privchat-bot /opt/privchat-bot/bin/privchat-bot --datos /var/lib/privchat-bot"
$B canal crear "Avisos del pueblo" "Cortes de agua y fiestas"     # -> canal_id
$B canal listar                                                    # id, onion, publicaciones, sondeos, bytes servidos
$B canal invitacion <canal_id> --png /var/www/avisos.png           # el texto pegable por la salida, el QR en el PNG
$B canal publicar <canal_id> "Mañana sin agua de 9 a 12"
$B canal publicar-foto <canal_id> /ruta/cartel.jpg "El cartel"     # se recomprime: el EXIF (GPS, modelo, fecha) muere aquí
$B canal recortar <canal_id> 50                                    # deja solo las 50 últimas (los lectores al día no lo notan)
$B canal borrar <canal_id>
```

Cada publicación va firmada por la clave del canal, cifrada con su clave de
lectura y encadenada a la anterior. El texto tiene un tope de 12 KB; una
foto se recomprime hasta caber en 900 KB.

### 4.2 Cómo se une una persona desde la app

Reparte el **texto** de la invitación (empieza por `UEND…`) o el **PNG**.
En el teléfono:

1. En la lista principal, botón **Nuevo** → **Unirse a un canal**.
2. Pegar el texto en el campo, o **Escanear QR** con el PNG en otra
   pantalla o impreso.
3. **Unirse**. El canal aparece en la lista; al abrirlo, **Actualizar**
   trae las publicaciones. El primer sondeo puede tardar un par de minutos
   hasta que el descriptor del onion del canal esté en los HSDir; después,
   segundos.
4. Dentro del canal, el interruptor **Actualizar en segundo plano** lo
   sondea periódicamente sin abrir la app (apagado por defecto).

La app verifica firma y cadena; si el bot recortase o reescribiera la
historia, el lector que ya la tenía se detiene y lo dice.

---

## 5. Bots conversacionales: la gente le escribe

Léelo antes de ofrecerlo: hablar 1:1 con un bot es darle a su operador lo
que se le da a cualquier contacto (tu identificador, tu dirección onion de
vuelta y lo que escribes), **concentrado en un servidor**. Por eso los
canales van primero, y por eso el bot no guarda historial.

### 5.1 Invitaciones: personal o pública

| | personal (`invitacion crear ETIQUETA`) | pública (`invitacion crear ETIQUETA --publica`) |
|---|---|---|
| quién puede usarla | **una** persona: la primera que la use; la segunda se rechaza | **cualquiera**, hasta `--max-contactos` |
| prekeys de un uso | cinco, como en la app | ninguna (repartidas entre miles no serían «de un uso») |
| lo que cuesta | nada nuevo | el primer mensaje de cada usuario al bot queda sin la protección extra de la prekey de un uso frente a un compromiso FUTURO de las claves largas del bot; el ratchet cura en cuanto el bot contesta (`diseno-bots.md` §8.3) |
| para qué | un asistente para ti, un aviso a tu familia | un bot abierto al público |

```bash
$B invitacion crear web --publica                       # el texto pegable (UENJ…)
$B invitacion crear web --publica --gif /var/www/bot.gif  # y además los cuatro QR en un GIF animado (700 ms por código)
$B invitacion crear web --enlace                        # el enlace https://privchat.wiki/i#… en vez del texto
$B invitacion crear web --enlace --idioma es            # el enlace a /es/i (es|en|ru|zh): la página que verá quien lo abra sin la app
$B invitacion listar                                    # usos, quién la usó, si es pública
$B invitacion revocar <invite_id>
```

Los contactos que entran por una invitación se llaman como su etiqueta
(«web»); renómbralos con `contacto renombrar` si quieres.

### 5.2 Cómo añade el bot una persona desde la app

1. **Nuevo** → **Nuevo contacto**.
2. Pegar el texto de la invitación, o **Escanear QR** apuntando al GIF
   animado (la app va acumulando los cuatro códigos en el orden que le
   lleguen). Poner un nombre. **Añadir**.
3. Abrir el chat y escribir. El primer mensaje lleva el handshake; cuando el
   bot lo recibe aparece como contacto suyo y contesta lo que su programa
   diga.

### 5.3 Verificar que el bot es EL bot

Nada en el cable dice que un contacto es un bot ni que es el bot que dice
ser: cualquiera puede repartir una invitación llamándola «bot del tiempo».
La única defensa es la de siempre, verificar:

```bash
$B verificacion codigo --png /var/www/verificacion.png    # el código (texto) y su QR
```

Publícalo **firmado fuera de banda** (en tu web con tu clave PGP, como
`web/donations.txt`). En la app, dentro del chat con el bot: **Más → Verificar
en persona**, y ahí **Escanear el código** (el PNG) o **Pegar su código** (el
texto). Si coincide, el contacto queda «verificado».

### 5.4 Recibir, contestar, olvidar

```bash
$B mensaje escuchar --reponer          # eventos JSON, uno por línea (repone lo no confirmado); Ctrl+C para salir
$B mensaje enviar <peer_id> "Hola"
$B mensaje enviar <peer_id> "Hola" --retardo 3000   # sale en un momento al azar de los próximos 3 s (ver §7)
$B mensaje estado <msg_id>             # en_cola | enviado | entregado | fallido | perdido
$B mensaje confirmar <msg_id>          # el bot lo olvida
$B adjunto enviar <peer_id> /ruta/fichero          # una imagen se recomprime; otro fichero va tal cual
$B adjunto leer <msg_id> /ruta/destino             # descifra a memoria y escribe donde digas
$B contacto listar | renombrar PEER NOMBRE | borrar PEER
```

Un mensaje entrante vive hasta que tu programa lo **confirma**; si nadie lo
confirma, siete días (`--retencion-dias`). Lo confirmado desaparece de la
base del bot: un servidor comprometido entrega lo que tiene, y lo que no
tiene, no.

---

## 6. Programar un bot: la API local

### 6.1 El transporte

Un socket de dominio Unix en `DIR/api.sock`, modo 0600 (o 0660 con
`--api-grupo`). Quien puede abrirlo es quien puede leer el directorio del
bot: esa es la autenticación, y es la correcta. Opcionalmente
`--api-tcp PUERTO` en `127.0.0.1` con un token de 32 bytes en `api.token`,
que el cliente envía en su primera línea: `{"token": "…"}`. **Nunca** una
interfaz de red.

### 6.2 El formato

Una petición o respuesta por línea, JSON, UTF-8, tope de 16 MB por línea.

```
→ {"id": 1, "op": "estado"}
← {"id": 1, "ok": true, "peer_id": "…", "huella": "12345 67890 …", "onion": "….onion", "tor": "online", "version": "1.10.0", "desde": 1788490000, "contactos": 3, "canales": 1, "relleno": {"enviados": 12, "recibidos": 9}}
→ {"id": 2, "op": "canal.publicar", "canal_id": "…", "texto": "Buenos días"}
← {"id": 2, "ok": true, "seq": 42}
← {"id": 3, "ok": false, "error": "canal_desconocido"}
```

- `id`: lo pones tú y vuelve en la respuesta. Los **eventos** no llevan `id`.
- `ok: false` trae `error` (código estable, minúsculas) y a veces `detalle`.
- Bytes: en `base64`, o una `ruta` absoluta que el demonio lee (nunca escribe).
- Invitaciones, códigos e identificadores son **cadenas opacas**: no
  dependas de su estructura.

### 6.3 Las operaciones

| op | parámetros | respuesta |
|---|---|---|
| `estado` | — | `peer_id`, `huella`, `onion` (null hasta que Tor está), `tor` (`arrancando` / `online` / `parado` / `fallo: …`), `version`, `desde`, `contactos`, `canales`, `relleno` |
| `suscribir` | `reponer` (bool) | `repuestos` (n) y `eventos` (los no confirmados, si `reponer`). A partir de aquí la conexión recibe eventos |
| `invitacion.crear` | `etiqueta`, `publica` (bool), `qr` (bool), `idioma` (`es`, `en`, `ru` o `zh`; opcional: el idioma de la página `/i` que verá quien abra el `enlace` sin la app; otra cosa o nada, inglés) | `invite_id`, `texto`, `enlace` (`https://privchat.wiki/i#…`, o `/es/i#…`, `/ru/i#…`, `/zh/i#…` según `idioma`), `publica`, y `qr_gif` (base64) si `qr` |
| `invitacion.listar` | — | `invitaciones[]`: `invite_id`, `etiqueta`, `creada`, `usos`, `usada_por`, `revocada`, `publica` |
| `invitacion.revocar` / `invitacion.borrar` | `invite_id` | — |
| `contacto.anadir` | `invitacion`, `nombre` | `peer_id` (el bot inicia el handshake) y `estado`: `nuevo`; desde la 2.23.1, `sesion_rehecha` o `rehaciendo` si era un contacto con la misma identidad y su invitación nueva rehace la sesión |
| `contacto.listar` | — | `contactos[]`: `peer_id`, `nombre`, `verificado`, `huella`, `via_invitacion`, `pendientes`, `sin_leer`, `estado` (2.24.0: `restableciendo` mientras la sesión con ese contacto se está curando sola, `restablecida` si se curó en los últimos 7 días, `null` si no hay nada que contar), `restablecida_en` (segundos desde 1970, o `null`) |
| `contacto.renombrar` | `peer_id`, `nombre` | — |
| `contacto.borrar` | `peer_id` | — |
| `verificacion.codigo` | — | `texto`, `qr_png` (base64) |
| `verificacion.comprobar` | `peer_id`, `codigo` | `resultado`: `coincide` / `no_coincide` / `es_otro_contacto` / `es_el_tuyo` / `codigo_invalido` |
| `mensaje.enviar` | `peer_id`, `texto`, `respuesta_a` (opcional), `retardo_ms` (opcional) | `msg_id`; con `retardo_ms`, `msg_id: null` y `programado_ms` |
| `adjunto.enviar` | `peer_id`, `nombre`, y `base64` o `ruta` | `msg_id` |
| `mensaje.estado` | `msg_id` | `estado`: `en_cola` / `enviado` / `entregado` / `fallido` / `perdido` (2.8.4: se cifró con una sesión que se rehízo y no se pudo volver a cifrar; es terminal, hay que volver a enviarlo) |
| `mensaje.confirmar` | `msg_id` | — (el mensaje entrante se borra) |
| `adjunto.leer` | `msg_id` | `nombre`, `base64` |
| `conversacion.vaciar` | `peer_id` | — |
| `canal.crear` | `nombre`, `descripcion` | `canal_id` |
| `canal.listar` | — | `canales[]`: `canal_id`, `nombre`, `onion`, `publicaciones`, `sondeos`, `bytes_servidos` |
| `canal.invitacion` | `canal_id` | `texto`, `qr_png` (base64) |
| `canal.publicar` | `canal_id`, `texto` (≤ 12 KB) | `seq` |
| `canal.publicar_foto` | `canal_id`, `pie`, y `base64` o `ruta` | `seq`, `bytes` (tras recomprimir) |
| `canal.recortar` | `canal_id`, `conservar` | — |
| `canal.borrar` | `canal_id` | — |

**Un lugar** (docs/diseno-lugar-en-mapa.md §10) es un texto: `mensaje.enviar` o
`canal.publicar` con `texto` = `"<etiqueta>\ngeo:<lat>,<lon>?z=<zoom>"` (la
etiqueta, opcional, en la primera línea y en una sola, hasta 80 caracteres; el
`geo:` en la última, con los decimales que el zoom resuelve: 3 hasta z10, 4 de
z11 a z13, 5 de z14 a z16 y 6 de z17 a z19). Las apps lo pintan como tarjeta
con «Ver en el mapa»; un cliente viejo ve dos líneas de texto. No hace falta
nada del demonio. Un aviso: un bot que manda un lugar a mucha gente está
mandando a mucha gente a mirar el mismo sitio, y quien tenga mapas en línea lo
pedirá a su servidor de teselas por Tor cuando pulse (nunca al recibir).

Errores que verás: `sin_op`, `op_desconocida`, `json_invalido`,
`falta_parametro`, `invitacion_invalida` (con el motivo en `detalle`),
`sin_sesion`, `demasiado_grande`, `canal_desconocido`, `mensaje_desconocido`,
`ruta_invalida`, `imagen_ilegible`, `interno` (solo la clase de la
excepción; el detalle va al registro, nunca al cliente).

### 6.4 Los eventos

Llegan por la conexión que hizo `suscribir`, una línea cada uno:

| evento | campos | cuándo |
|---|---|---|
| `mensaje.recibido` | `peer_id`, `msg_id`, `texto`, `fecha`, `respuesta_a`, `panico` | un texto de un contacto; `panico: true` si es su **aviso de pánico** (usó su PIN de pánico y su PrivChat se borró al mandarlo: lo que el bot le escriba después no llegará) |
| `adjunto.recibido` | `peer_id`, `msg_id`, `nombre`, `bytes`, `fecha` | un adjunto (los bytes, con `adjunto.leer`) |
| `adjunto.recibido` con `grupo_id` | los de arriba y `grupo_id` | una **nota de voz de grupo**: `peer_id` es quien la manda y `grupo_id` el grupo (los bytes, con `adjunto.leer`). **Hoy no puede darse**: el bot no tiene operación para entrar en un grupo; el evento queda puesto para cuando la tenga |
| `contacto.nuevo` | `peer_id`, `via_invitacion`, `etiqueta`, `publica` | alguien entró con una invitación del bot |
| `entregado` | `msg_id` | el otro extremo confirmó un mensaje del bot |
| `conversacion.restablecida` | `peer_id` | (2.24.0) la sesión con ese contacto se rompió y se ha curado sola; lo que se le escribió mientras tanto vuelve a salir |
| `tor` | `estado` | Tor cambió de estado |

**Al menos una vez**: un `mensaje.recibido` se repite en cada `suscribir
{reponer: true}` hasta que lo confirmes; el `msg_id` te deja deduplicar.
Si tu programa muere a mitad, al volver recupera lo que no confirmó.

### 6.5 Un bot en Python, entero

`demonio/ejemplos/eco.py` (biblioteca estándar, ~60 líneas): se conecta,
repone, y a cada texto contesta con un eco citándolo y lo confirma.

```python
import json, socket
s = socket.socket(socket.AF_UNIX); s.connect("/var/lib/privchat-bot/api.sock")
f = s.makefile("rw", encoding="utf-8")
def llamar(**p):
    f.write(json.dumps(p) + "\n"); f.flush(); return json.loads(f.readline())
r = llamar(id=1, op="suscribir", reponer=True)
for ev in list(r["eventos"]) + [json.loads(l) for l in f]:
    if ev.get("evento") == "mensaje.recibido":
        llamar(id=2, op="mensaje.enviar", peer_id=ev["peer_id"], texto="eco: " + ev["texto"], respuesta_a=ev["msg_id"])
        llamar(id=3, op="mensaje.confirmar", msg_id=ev["msg_id"])
```

(El ejemplo real separa las respuestas de los eventos que se cruzan por el
`id`, que es lo que hay que hacer en cuanto un bot contesta mientras
escucha.)

`demonio/ejemplos/rss_a_canal.py`: lee un RSS/Atom por URL o fichero y
publica en un canal cada entrada nueva, recordando las vistas. Pensado para
un temporizador cada 15 minutos.

Desde shell, sin Python:

```bash
printf '%s\n' '{"id":1,"op":"canal.publicar","canal_id":"…","texto":"hola"}' | socat - UNIX-CONNECT:/var/lib/privchat-bot/api.sock
```

### 6.6 Lo que un bot tiene que respetar

- **Confirma** lo que procesas; lo que no confirmas se te repone y a los
  7 días se borra.
- **No descargues lo que te enlacen** ni abras lo que te manden sin
  pensarlo: un bot al que se le puede hacer pedir cualquier URL es un
  bot que alguien usará para eso. `rss_a_canal.py` no descarga imágenes por
  esto.
- **Límites**: 12 KB por texto en canal, 7,5 MB por adjunto, 900 KB por foto
  de canal (se recomprime), 16 MB por línea de la API.
- **No confíes en el texto**: viene de desconocidos. Trátalo como datos.
- **Un bot con muchos contactos 1:1 escala mal**: el motor reintenta en
  serie. Cientos, sí; miles, por canal.

---

## 6 bis. El bot como Buzón de casa (docs/diseno-buzon.md)

Un bot puede hacer de **Buzón** de una persona: en su casa, guarda y entrega
los mensajes de su dueño cuando el dueño no está, sin internet o con él.

```bash
privchat-bot init
privchat-bot --buzon run           # red local de «En persona» además de Tor
privchat-bot buzon invitar          # el texto se pega en Ajustes > Mi Buzón
privchat-bot buzon estado
```

- La invitación se pega en el teléfono del dueño (**Ajustes > Mi Buzón**). El
  primero que la usa es el dueño; no hay segundo.
- El aparato tiene que estar en la misma wifi que el teléfono y que quien
  pase a dejar mensajes. Si además tiene internet y el dueño activa «Con
  internet», los contactos pueden dejarle mensajes por Tor con su teléfono
  apagado. Su dirección `.onion` es fija desde el primer arranque, aunque
  nunca haya tenido internet: la que va en la invitación es la que usarán.
- Guarda solo lo del dueño, cerrado, y las claves del día de los contactos
  que el dueño permita. Nunca la identidad del dueño. Si te lo roban, no lee
  nada y en unas 48 horas no reconoce a nadie; desempareja desde el teléfono.
- **Bluetooth (solo Linux, opcional):** con `--buzon --bluetooth` el Buzón
  también se deja encontrar por Bluetooth LE, así que un contacto que pasa
  por la puerta con «Hablar en persona» encendido para el dueño deja y
  recoge sin unirse a la wifi. Usa BlueZ (el servicio `bluetooth` en marcha
  y un adaptador) y `libprivchat_ble.so`, que va en el paquete. El usuario
  del servicio tiene que poder hablar con BlueZ (el grupo `bluetooth` en la
  mayoría de sistemas), y en `/etc/bluetooth/main.conf`, sección
  `[General]`, `ReverseServiceDiscovery = false` (y reiniciar el servicio
  `bluetooth`): sin eso, BlueZ intenta vincularse con el teléfono que entra,
  al teléfono le sale un aviso de vinculación y el canal no arranca. Ojo en
  un ordenador de uso diario: ese ajuste apaga también el cliente GATT de
  BlueZ para otros aparatos LE (ratones y teclados Bluetooth LE). El precio
  del anuncio: dice a quien escanee desde la
  calle que ahí hay un PrivChat, aunque no quién ni de quién; por eso va
  apagado si no se pide.
- **La malla LoRa (opcional, desde el bot 2.16.1):** con `--malla PUERTO`
  el bot habla con un nodo Meshtastic por USB serie (`/dev/ttyACM0` en
  Linux, `COM4` en Windows) o por TCP (`192.168.1.20:4403`, un nodo con
  wifi o `meshtasticd`), y los textos a los contactos que también tengan la
  malla salen **por radio** cuando Tor no entrega
  (`docs/diseno-meshtastic.md`). Sin bibliotecas: el puerto se configura con
  `stty` (o `mode` en Windows) y se abre como un fichero; en Linux el usuario
  del servicio tiene que estar en el grupo `dialout`. El nodo tiene que
  tener región puesta (con la herramienta de Meshtastic: `meshtastic --set
  lora.region EU_868`) y no puede tener otro cliente a la vez (ni la app del
  teléfono por Bluetooth ni la herramienta). El bot avisa por la API con el
  evento `malla` (`estado: listo`, `region`). Los mensajes enviados así
  salen con estado `por_radio` hasta que el contacto los confirma.

---

## 7. Lo que un operador debe entender de seguridad

- **Canal**: el bot sabe cuántas veces se sondeó y cuántos bytes sirvió. No
  sabe quién, y no puede: los lectores son anónimos por protocolo.
- **1:1**: de cada contacto, su identificador, su onion de vuelta, sus
  claves públicas y el contenido hasta confirmar. Retención mínima por
  eso.
- **Si el servidor cae en malas manos**: se llevan la identidad del bot
  (pueden suplantarlo para siempre: no hay revocación), las claves de sus
  canales y su lista de contactos. No se llevan nada de ningún usuario ni
  de ningún lector. Recuperación: `destruir`, bot nuevo, huella nueva
  publicada fuera de banda.
- **La passphrase es toda la defensa** contra quien copie el disco (sin
  TPM). Larga o generada; nunca en una variable de entorno; con TPM si lo
  hay.
- **El bot contesta en milisegundos** y eso dice «máquina». Si te importa,
  `retardo_ms` mete un retardo al azar por mensaje (apagado por defecto).
- **Relleno**: encendido, como en la app: un sobre de relleno cada 20–90 s a
  un contacto al azar. Cobertura para tus usuarios; quítalo con
  `--sin-relleno` si sabes por qué.
- **Copias**: `copia-seguridad` es para restaurar en OTRA máquina cuando esta
  muera, nunca para tener dos bots iguales.
- **Un onion que no se apaga nunca** es más fácil de rastrear hasta su
  guardia que un teléfono. Por eso arti va con vanguards en esta versión, y
  por eso el bot no debe correr en la misma máquina ni la misma red que
  cosas que no quieras relacionar con él.

---

## 8. Problemas frecuentes

| síntoma | causa probable | qué hacer |
|---|---|---|
| `estado` dice `tor: arrancando` durante minutos | sin red, o un antivirus/proxy que intercepta TLS («Peer cert did not authenticate» con `--verboso`) | apagar la intercepción TLS; en WSL2 suele funcionar cuando en Windows no |
| «Unix domain path too long» | la ruta del socket pasa de ~100 bytes | `--socket /tmp/pb.sock` |
| `no se encuentra libprivchat_arti` | falta la biblioteca nativa de tu plataforma en `lib/native/` | `arti-jni/build-linux.sh` en esa máquina |
| el primer sondeo desde la app no trae nada | el descriptor del onion del canal aún no está en los HSDir | esperar uno o dos minutos y Actualizar |
| un mensaje del teléfono se queda «en cola» un rato | el circuito de rendezvous tarda; el bot lo confirma en cuanto llega | esperar; si pasa de media hora, `--verboso` y mirar |
| `contacto listar` no muestra a quien acaba de añadir al bot | el bot aprende del contacto con el **primer sobre** (el handshake viaja con él) | que escriba algo |
| un bot suscrito no recibe eventos en vivo pero `--reponer` sí los trae | paquete anterior al 04-09 (tarde): la API bloqueaba las escrituras mientras el cliente leía, con JRE 17 | actualizar el paquete del demonio |
| `error` sin código en `escuchar --reponer` | idem: los repuestos iban antes de la respuesta | actualizar |
| `sin_sesion` al enviar | ese `peer_id` no es contacto o aún no hay sesión | `contacto listar` |

---

## 9. Qué queda para después

Notas de voz en canal, el bot como **lector** de canales (puentes
canal→canal), grupos, prueba de trabajo del servicio onion contra
inundaciones, transportes conectables en Linux, un envoltorio HTTP local
para quien quiera `curl`, y una cola paralela para bots con miles de
contactos 1:1. Todo con su medida delante, como en `diseno-bots.md` §11.
