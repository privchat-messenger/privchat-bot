package es.secureaudit.privchat.demonio

import es.secureaudit.p2pmsg.Registro
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

private const val TAG = "ApiLocal"

/**
 * La API local del bot (docs/diseno-bots.md §7): un socket de dominio Unix
 * con permisos 0600 en el directorio del bot, JSON por lineas, y los
 * eventos empujados por la misma conexion tras `suscribir`.
 *
 * La autenticacion ES el sistema de ficheros: quien puede abrir el socket es
 * quien puede leer el directorio de datos, y ese es exactamente el nivel de
 * confianza que ya tiene. TCP en 127.0.0.1 solo opt-in y con token: un
 * puerto local lo alcanza cualquier proceso del mismo usuario y cualquier
 * navegador con un truco de DNS; el token cierra lo segundo, lo primero es
 * el modelo de confianza de un host compartido y se dice. Nunca una
 * interfaz de red: lo remoto lo pone Tor.
 *
 * Sin HTTP a proposito: un servidor HTTP en localhost es superficie
 * conocida para un cliente que siempre es un programa del propio operador.
 */
class ApiLocal(
    private val despacho: (op: String, params: JSONObject, conexion: Conexion) -> JSONObject,
    private val socket: Path?,
    private val tcpPuerto: Int?,
    private val ficheroToken: File?,
    /**
     * Grupo del sistema que tambien puede abrir el socket (0660). Para
     * cuando el programa del operador corre con otro usuario que el
     * demonio; sin el, solo el usuario del servicio (0600).
     */
    private val grupo: String? = null,
) {

    /** Una linea nunca pasa de aqui: un adjunto de 7,5 MB en base64 cabe; un cliente roto, no. */
    private val MAX_LINEA = 16 * 1024 * 1024

    /** Lo que cabe en `sun_path` con margen; el limite real es 108 en Linux y 260 en Windows, pero Java corta antes. */
    private val MAX_RUTA_SOCKET = 100

    private val conexiones = CopyOnWriteArrayList<Conexion>()
    private val servidores = mutableListOf<ServerSocketChannel>()
    private val hilos = mutableListOf<Thread>()

    @Volatile
    private var parando = false

    inner class Conexion(private val canal: SocketChannel, private val etiqueta: String) {
        private val cerrojo = Any()

        /**
         * Lectura y escritura DIRECTAS sobre el canal, no por
         * `Channels.newInputStream/newOutputStream`. En JDK 17 el flujo de
         * entrada retiene el `blockingLock` del canal mientras espera bytes y
         * el de salida lo necesita para escribir: con el cliente parado
         * leyendo (que es lo que hace un bot suscrito), el demonio no podia
         * empujarle ni un evento hasta que el cliente enviara algo. Se vio
         * en el E2E: `suscribir {reponer}` funcionaba (se responde en el
         * mismo hilo tras leer) y los eventos en vivo, nunca. Con
         * `SocketChannel.read` y `write` los cerrojos son independientes.
         */
        private val entrada: ByteBuffer = ByteBuffer.allocate(8192).apply { flip() }
        private val acumulado = ByteArrayOutputStream()

        @Volatile
        var suscrita = false

        /** Escribe una linea JSON. Sincronizado: eventos y respuestas comparten el flujo. */
        fun enviar(obj: JSONObject) {
            val bb = ByteBuffer.wrap((obj.toString() + "\n").toByteArray(Charsets.UTF_8))
            synchronized(cerrojo) {
                while (bb.hasRemaining()) canal.write(bb)
            }
        }

        fun cerrar() {
            runCatching { canal.close() }
            conexiones.remove(this)
        }

        internal fun atender() {
            try {
                while (!parando) {
                    val linea = leerLinea() ?: return
                    if (linea.isBlank()) continue
                    val respuesta = responder(linea)
                    enviar(respuesta)
                }
            } catch (e: Exception) {
                if (!parando) Registro.i(TAG, "Conexion $etiqueta cerrada: ${e.javaClass.simpleName}")
            } finally {
                cerrar()
            }
        }

        private fun responder(linea: String): JSONObject {
            val peticion = try {
                JSONObject(linea)
            } catch (e: JSONException) {
                return JSONObject().put("ok", false).put("error", "json_invalido")
            }
            val id = peticion.opt("id")
            val op = peticion.optString("op", "")
            val respuesta = JSONObject()
            if (id != null) respuesta.put("id", id)
            if (op.isEmpty()) return respuesta.put("ok", false).put("error", "sin_op")
            return try {
                val resultado = despacho(op, peticion, this)
                for (k in resultado.keys()) respuesta.put(k, resultado.get(k))
                respuesta.put("ok", true)
            } catch (e: ErrorApi) {
                respuesta.put("ok", false).put("error", e.codigo).also { r ->
                    e.detalle?.let { r.put("detalle", it) }
                }
            } catch (e: Exception) {
                // Un error interno no lleva la pila al cliente ni el texto de
                // la excepcion (puede llevar rutas o direcciones): solo la
                // clase, y el detalle al registro.
                Registro.w(TAG, "Operacion $op fallida", e)
                respuesta.put("ok", false).put("error", "interno").put("detalle", e.javaClass.simpleName)
            }
        }

        /**
         * Siguiente linea (sin el salto) o null cuando el otro lado cierra.
         * Con tope: `BufferedReader.readLine` no lo tiene y aqui no puede
         * faltar. Lo que sobra del ultimo `read` se queda en [entrada] para
         * la linea siguiente.
         */
        internal fun leerLinea(tope: Int = MAX_LINEA): String? {
            while (true) {
                while (entrada.hasRemaining()) {
                    val b = entrada.get()
                    if (b == '\n'.code.toByte()) {
                        val s = String(acumulado.toByteArray(), Charsets.UTF_8)
                        acumulado.reset()
                        return s
                    }
                    acumulado.write(b.toInt())
                    if (acumulado.size() > tope) throw IllegalStateException("linea de mas de $tope bytes")
                }
                entrada.clear()
                val n = canal.read(entrada)
                if (n < 0) {
                    if (acumulado.size() == 0) return null
                    val s = String(acumulado.toByteArray(), Charsets.UTF_8)
                    acumulado.reset()
                    return s
                }
                entrada.flip()
            }
        }
    }

    fun arrancar() {
        socket?.let { arrancarUnix(it) }
        tcpPuerto?.let { arrancarTcp(it) }
        require(servidores.isNotEmpty()) { "La API necesita un socket Unix o un puerto TCP" }
    }

    private fun arrancarUnix(ruta: Path) {
        // AF_UNIX guarda la ruta en ~108 bytes (Linux) y Windows anda cerca:
        // una ruta larga falla al hacer bind con un error que no dice por que.
        // Se dice aqui, y la salida es `--socket` con una ruta corta.
        val bytes = ruta.toAbsolutePath().toString().toByteArray(Charsets.UTF_8).size
        require(bytes <= MAX_RUTA_SOCKET) {
            "La ruta del socket mide $bytes bytes y el sistema admite ~$MAX_RUTA_SOCKET: usa --socket con una ruta corta"
        }
        Files.deleteIfExists(ruta)
        // El socket nace con el umask del proceso y solo despues se cierra a
        // 0600; para que no haya ventana, el directorio que lo contiene se
        // cierra ANTES a 0700 si es nuestro (auditoria 2026-09, B-5). Un
        // directorio compartido (/tmp) se deja como esta y se avisa.
        val directorio = ruta.toAbsolutePath().parent
        if (directorio != null && !Files.isSameFile(directorio, java.nio.file.Paths.get(System.getProperty("java.io.tmpdir")))) {
            runCatching { Files.setPosixFilePermissions(directorio, PosixFilePermissions.fromString("rwx------")) }
                .onFailure { Registro.w(TAG, "No se pudo cerrar a 0700 el directorio del socket: ${it.message}") }
        }
        val servidor = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        servidor.bind(UnixDomainSocketAddress.of(ruta))
        // 0600 en cuanto existe. En Windows no hay POSIX y el directorio del
        // usuario es la frontera; se dice en el README, y aqui se avisa.
        runCatching { Files.setPosixFilePermissions(ruta, PosixFilePermissions.fromString("rw-------")) }
            .onFailure { Registro.w(TAG, "No se pudieron fijar los permisos 0600 del socket: ${it.message}") }
        if (grupo != null) {
            val vista = Files.getFileAttributeView(ruta, java.nio.file.attribute.PosixFileAttributeView::class.java)
                ?: throw IllegalArgumentException("--api-grupo necesita un sistema de ficheros POSIX")
            val principal = try {
                ruta.fileSystem.userPrincipalLookupService.lookupPrincipalByGroupName(grupo)
            } catch (e: java.nio.file.attribute.UserPrincipalNotFoundException) {
                throw IllegalArgumentException("--api-grupo: el grupo '$grupo' no existe")
            }
            vista.setGroup(principal)
            Files.setPosixFilePermissions(ruta, PosixFilePermissions.fromString("rw-rw----"))
        }
        servidores.add(servidor)
        aceptar(servidor, "unix", autenticar = null)
        Registro.i(TAG, "API en $ruta")
    }

    private fun arrancarTcp(puerto: Int) {
        val fichero = ficheroToken ?: throw IllegalStateException("La API por TCP exige fichero de token")
        val token = tokenOCrear(fichero)
        val servidor = ServerSocketChannel.open()
        servidor.bind(InetSocketAddress("127.0.0.1", puerto))
        servidores.add(servidor)
        aceptar(servidor, "tcp") { primera ->
            // La primera linea es {"token": "..."}; en tiempo constante.
            val enviado = runCatching { JSONObject(primera).optString("token", "") }.getOrDefault("")
            MessageDigest.isEqual(enviado.toByteArray(), token.toByteArray())
        }
        Registro.i(TAG, "API por TCP en 127.0.0.1:$puerto (con token)")
    }

    private fun aceptar(servidor: ServerSocketChannel, etiqueta: String, autenticar: ((String) -> Boolean)?) {
        val hilo = Thread({
            while (!parando) {
                val canal = try {
                    servidor.accept()
                } catch (e: Exception) {
                    if (!parando) Registro.w(TAG, "accept fallido en $etiqueta", e)
                    return@Thread
                }
                val conexion = Conexion(canal, etiqueta)
                conexiones.add(conexion)
                Thread({
                    if (autenticar != null) {
                        val primera = runCatching { conexion.leerLinea(4096) }.getOrNull()
                        if (primera == null || !autenticar(primera)) {
                            Registro.w(TAG, "Conexion TCP rechazada: token invalido")
                            conexion.cerrar()
                            return@Thread
                        }
                    }
                    conexion.atender()
                }, "api-$etiqueta").apply { isDaemon = true; start() }
            }
        }, "api-accept-$etiqueta").apply { isDaemon = true; start() }
        hilos.add(hilo)
    }

    /** Emite un evento a todas las conexiones suscritas. Nunca lanza. */
    fun emitir(evento: JSONObject) {
        for (c in conexiones) {
            if (!c.suscrita) continue
            runCatching { c.enviar(evento) }.onFailure { c.cerrar() }
        }
    }

    fun parar() {
        parando = true
        for (s in servidores) runCatching { s.close() }
        for (c in conexiones) c.cerrar()
        socket?.let { runCatching { Files.deleteIfExists(it) } }
    }

    private fun tokenOCrear(fichero: File): String {
        if (fichero.isFile) {
            // Un fichero vacio o recortado daria un token que cualquiera
            // adivina (auditoria 2026-09, B-5): mejor no arrancar.
            val leido = fichero.readText().trim()
            require(leido.length >= 32) { "El token de ${fichero.name} mide ${leido.length} caracteres; borralo para generar otro" }
            return leido
        }
        val token = es.secureaudit.p2pmsg.crypto.CryptoPrimitives.randomBytes(32).joinToString("") { "%02x".format(it) }
        fichero.writeText(token + "\n")
        runCatching { Files.setPosixFilePermissions(fichero.toPath(), PosixFilePermissions.fromString("rw-------")) }
        return token
    }
}

/** Un error con codigo estable para el cliente; el texto para humanos lo pone el CLI. */
class ErrorApi(val codigo: String, val detalle: String? = null) : Exception(codigo)
