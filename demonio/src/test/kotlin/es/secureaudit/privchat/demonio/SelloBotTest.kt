package es.secureaudit.privchat.demonio

import es.secureaudit.p2pmsg.storage.DatabaseKey
import es.secureaudit.p2pmsg.storage.IdentityStore
import es.secureaudit.p2pmsg.storage.SelladoPassphrase
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Lo que el **bot** hace con el sello: cambiar la frase conservando la
 * identidad y destruirlo todo. La parte que solo mira al sello se quedo en
 * `:nucleo` (`SelladoPassphraseTest`) al mudarse la clase, porque ahora la
 * comparte con el escritorio.
 */
class SelloBotTest {

    private lateinit var dir: File
    private val pass = "una-frase-larga-de-prueba".toCharArray()
    private val nueva = "otra-frase-larga-distinta".toCharArray()

    @Before
    fun preparar() {
        dir = Files.createTempDirectory("privchat-sello-bot").toFile()
    }

    @After
    fun limpiar() {
        dir.deleteRecursively()
    }

    @Test
    fun cambiarLaPassphraseConservaLaIdentidad() {
        val identidad = ServiciosBot.inicializar(dir, pass, SelladoPassphrase.MEMORIA_KIB_MINIMA)
        val nueva = "la nueva passphrase, tambien larga".toCharArray()
        ServiciosBot.cambiarPassphrase(dir, pass, nueva)

        try {
            SelladoPassphrase.abrir(dir, pass)
            fail("la passphrase vieja no puede seguir abriendo")
        } catch (e: SelladoPassphrase.PassphraseIncorrecta) {
            // esperado
        }
        val sellado = SelladoPassphrase.abrir(dir, nueva)
        val claves = DatabaseKey(dir, sellado).derive(null)
        val restaurada = IdentityStore(dir, sellado, contentKey = claves.contentKey).loadOrCreate()
        assertEquals("misma identidad tras el cambio", identidad.peerId, restaurada.peerId)
        assertTrue("sin restos del cambio", !File(dir, "cambio-passphrase").exists())
    }

    @Test
    fun destruirDejaSoloRuido() {
        ServiciosBot.inicializar(dir, pass, SelladoPassphrase.MEMORIA_KIB_MINIMA)
        assertTrue(File(dir, "identity.bin").exists())
        ServiciosBot.destruir(dir)
        assertTrue(!File(dir, SelladoPassphrase.FICHERO).exists())
        assertTrue(!File(dir, "identity.bin").exists())
        assertTrue(!File(dir, ServiciosBot.BASE).exists())
    }
}
