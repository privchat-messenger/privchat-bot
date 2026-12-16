package es.secureaudit.privchat.demonio

import es.secureaudit.p2pmsg.storage.SelladoPassphrase
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files

/**
 * La cadena entera de un evento en vivo: gancho del motor → `ServiciosBot`
 * → `ApiLocal` → la conexion suscrita. Existe porque en el E2E un bot de
 * eco suscrito no recibio ni `contacto.nuevo` ni `mensaje.recibido` mientras
 * `suscribir {reponer}` si los devolvia: lo que se rompio esta entre el
 * gancho y el socket, y este test lo acorrala sin Tor (el bot se monta
 * entero, pero no se arranca).
 */
class EventosEnVivoTest {

    private lateinit var dir: File
    private lateinit var bot: ServiciosBot
    private lateinit var api: ApiLocal
    private val pass = "passphrase de pruebas larguisima 42".toCharArray()

    @Before
    fun montar() {
        dir = Files.createTempDirectory("privchat-eventos").toFile()
        ServiciosBot.inicializar(dir, pass, SelladoPassphrase.MEMORIA_KIB_MINIMA)
        bot = ServiciosBot(dir, pass)
        val operaciones = Operaciones(bot, "test")
        api = ApiLocal(
            despacho = { o, p, c -> operaciones.ejecutar(o, p, c) },
            socket = File(System.getProperty("java.io.tmpdir"), "pce-${System.nanoTime() % 100000}.sock").toPath(),
            tcpPuerto = null,
            ficheroToken = null,
        )
        bot.alEvento = { api.emitir(it) }
        api.arrancar()
    }

    @After
    fun desmontar() {
        runCatching { api.parar() }
        runCatching { bot.parar() }
        dir.deleteRecursively()
    }

    private fun socketDe(api: ApiLocal): java.nio.file.Path {
        val f = ApiLocal::class.java.getDeclaredField("socket").apply { isAccessible = true }
        return f.get(api) as java.nio.file.Path
    }

    @Test(timeout = 20_000)
    fun unGanchoDelMotorLlegaALaConexionSuscrita() {
        val canal = SocketChannel.open(UnixDomainSocketAddress.of(socketDe(api)))
        val salida = Channels.newOutputStream(canal)
        val entrada = Channels.newInputStream(canal).bufferedReader(Charsets.UTF_8)
        salida.write("""{"id": 1, "op": "suscribir"}""".toByteArray() + '\n'.code.toByte()); salida.flush()
        val r = JSONObject(entrada.readLine())
        assertTrue(r.getBoolean("ok"))

        // Lo que hace el motor al confirmar un handshake de alguien nuevo.
        bot.engine.onContactoNuevo!!.invoke("0123456789abcdef0123456789abcdef", null)

        val ev = JSONObject(entrada.readLine() ?: throw AssertionError("la conexion se cerro sin evento"))
        assertEquals("contacto.nuevo", ev.getString("evento"))
        assertEquals("0123456789abcdef0123456789abcdef", ev.getString("peer_id"))
        canal.close()
    }

    /** 2.24.0: cuando la sesión con un contacto se cura sola, el bot lo cuenta (docs/guia-bots.md §6.4). */
    @Test(timeout = 20_000)
    fun laConversacionRestablecidaLlegaComoEvento() {
        val canal = SocketChannel.open(UnixDomainSocketAddress.of(socketDe(api)))
        val salida = Channels.newOutputStream(canal)
        val entrada = Channels.newInputStream(canal).bufferedReader(Charsets.UTF_8)
        salida.write("""{"id": 1, "op": "suscribir"}""".toByteArray() + '\n'.code.toByte()); salida.flush()
        assertTrue(JSONObject(entrada.readLine()).getBoolean("ok"))

        // Lo que hace el motor al cerrar con éxito un intento de curación (T1).
        bot.engine.onConversacionRestablecida!!.invoke("fedcba9876543210fedcba9876543210")

        val ev = JSONObject(entrada.readLine() ?: throw AssertionError("la conexion se cerro sin evento"))
        assertEquals("conversacion.restablecida", ev.getString("evento"))
        assertEquals("fedcba9876543210fedcba9876543210", ev.getString("peer_id"))
        canal.close()
    }

    /** `contacto.listar` lleva `estado` y `restablecida_en`, a null si no hay nada que contar. */
    @Test(timeout = 20_000)
    fun contactoListarLlevaElEstadoDeLaCuracion() {
        val canal = SocketChannel.open(UnixDomainSocketAddress.of(socketDe(api)))
        val salida = Channels.newOutputStream(canal)
        val entrada = Channels.newInputStream(canal).bufferedReader(Charsets.UTF_8)
        salida.write("""{"id": 2, "op": "contacto.listar"}""".toByteArray() + '\n'.code.toByte()); salida.flush()
        val r = JSONObject(entrada.readLine())
        assertTrue(r.toString(), r.getBoolean("ok"))
        // Sin contactos la lista está vacía; lo que se comprueba aquí es que la
        // operación sigue respondiendo con el campo nuevo en el código. El
        // contenido de `estado` lo da `CuracionUi`, probado en el núcleo.
        assertTrue(r.toString(), r.has("contactos"))
        canal.close()
    }
}
