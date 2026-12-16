package es.secureaudit.privchat.demonio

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
import java.util.Random

/**
 * La API local por socket Unix, con un despacho falso: peticion/respuesta,
 * eventos a las conexiones suscritas, errores con codigo, y —lo que mas
 * importa— que la basura no tumbe el demonio (docs/diseno-bots.md §7.6).
 */
class ApiLocalTest {

    private lateinit var dir: File
    private lateinit var api: ApiLocal
    private val eventos = mutableListOf<ApiLocal.Conexion>()

    @Before
    fun arrancar() {
        dir = Files.createTempDirectory("privchat-api").toFile()
        api = ApiLocal(
            despacho = { op, p, c ->
                when (op) {
                    "eco" -> JSONObject().put("texto", p.optString("texto"))
                    "suscribir" -> { c.suscrita = true; eventos.add(c); JSONObject() }
                    "falla" -> throw ErrorApi("falta_parametro", "texto")
                    "revienta" -> throw IllegalStateException("ruta /secreta/del/servidor")
                    else -> throw ErrorApi("op_desconocida", op)
                }
            },
            socket = File(dir, "api.sock").toPath(),
            tcpPuerto = null,
            ficheroToken = null,
        )
        api.arrancar()
    }

    @After
    fun parar() {
        api.parar()
        dir.deleteRecursively()
    }

    private class Cliente(dir: File) : AutoCloseable {
        val canal: SocketChannel = SocketChannel.open(UnixDomainSocketAddress.of(File(dir, "api.sock").toPath()))
        private val salida = Channels.newOutputStream(canal)
        private val entrada = Channels.newInputStream(canal).bufferedReader(Charsets.UTF_8)
        fun enviar(linea: String) { salida.write((linea + "\n").toByteArray(Charsets.UTF_8)); salida.flush() }
        fun leer(): JSONObject = JSONObject(entrada.readLine() ?: throw AssertionError("conexion cerrada"))
        override fun close() = canal.close()
    }

    @Test
    fun peticionRespuestaYErrores() {
        Cliente(dir).use { c ->
            c.enviar("""{"id": 7, "op": "eco", "texto": "hola"}""")
            val r = c.leer()
            assertEquals(7, r.getInt("id"))
            assertTrue(r.getBoolean("ok"))
            assertEquals("hola", r.getString("texto"))

            c.enviar("""{"id": 8, "op": "falla"}""")
            val e = c.leer()
            assertTrue(!e.getBoolean("ok"))
            assertEquals("falta_parametro", e.getString("error"))
            assertEquals("texto", e.getString("detalle"))

            // Un error interno no filtra el texto de la excepcion (llevaba una ruta).
            c.enviar("""{"id": 9, "op": "revienta"}""")
            val i = c.leer()
            assertEquals("interno", i.getString("error"))
            assertTrue(!i.toString().contains("secreta"))

            c.enviar("esto no es json")
            assertEquals("json_invalido", c.leer().getString("error"))
            c.enviar("""{"id": 10}""")
            assertEquals("sin_op", c.leer().getString("error"))
        }
    }

    @Test
    fun losEventosLleganSoloALosSuscritos() {
        Cliente(dir).use { suscrito ->
            Cliente(dir).use { ajeno ->
                suscrito.enviar("""{"id": 1, "op": "suscribir"}""")
                assertTrue(suscrito.leer().getBoolean("ok"))
                api.emitir(JSONObject().put("evento", "prueba").put("n", 1))
                val ev = suscrito.leer()
                assertEquals("prueba", ev.getString("evento"))
                // El ajeno sigue respondiendo a lo suyo y no ha recibido el evento.
                ajeno.enviar("""{"id": 2, "op": "eco", "texto": "x"}""")
                assertEquals("x", ajeno.leer().getString("texto"))
            }
        }
    }

    /** Basura de todas las formas por el socket: el demonio sigue vivo despues. */
    @Test
    fun laBasuraNoTumbaElDemonio() {
        val rnd = Random(0x5ECA11)
        repeat(200) {
            Cliente(dir).use { c ->
                val bytes = ByteArray(rnd.nextInt(600)).also { rnd.nextBytes(it) }
                runCatching { c.enviar(String(bytes, Charsets.ISO_8859_1).replace("\n", " ")) }
                runCatching { c.leer() }
            }
        }
        // Una linea que supera el tope se corta sin excepcion suelta.
        Cliente(dir).use { c ->
            runCatching { c.enviar("x".repeat(17 * 1024 * 1024)) }
        }
        Cliente(dir).use { c ->
            c.enviar("""{"id": 3, "op": "eco", "texto": "sigo vivo"}""")
            assertEquals("sigo vivo", c.leer().getString("texto"))
        }
    }
}
