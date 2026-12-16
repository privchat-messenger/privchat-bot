package es.secureaudit.privchat.demonio

import es.secureaudit.p2pmsg.storage.ContentVault
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class OnionPrevistoTest {

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun desdeBase32(s: String): ByteArray {
        val alfabeto = "abcdefghijklmnopqrstuvwxyz234567"
        val out = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (c in s) {
            buffer = (buffer shl 5) or alfabeto.indexOf(c)
            bits += 5
            if (bits >= 8) {
                out.write((buffer shr (bits - 8)) and 0xff)
                bits -= 8
            }
        }
        return out.toByteArray()
    }

    @Test
    fun unOnionSeRehaceIgualDesdeSuClave() {
        // Una direccion v3 de prueba, con la suma correcta: la suma y el
        // base32 de aquí tienen que dar exactamente lo mismo.
        val onion = "tpefh2rp6r5rteiebyphsnv23gsilwauzrrzxy6nz3w42c3p4su354id.onion"
        val clave = desdeBase32(onion.removeSuffix(".onion")).copyOf(32)
        assertEquals(onion, OnionPrevisto.deClave(clave))
    }

    @Test
    fun laClaveSaleDeLaSemillaComoEnEd25519() {
        // RFC 8032 §7.1, prueba 1: semilla -> clave pública.
        val semilla = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        val publica = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        assertEquals(OnionPrevisto.deClave(publica), OnionPrevisto.deSemilla(semilla))
    }

    @Test
    fun creaLaSemillaUnaVezYLaReleeIgualQueTorTransport() {
        val dir = Files.createTempDirectory("onion").toFile()
        try {
            val clave = ByteArray(32) { 5 }
            val vault = File(dir, "tor_hsid.bin")
            val primera = OnionPrevisto.direccion(vault, clave)
            assertTrue(vault.isFile)
            assertEquals(primera, OnionPrevisto.direccion(vault, clave))
            // Lo que TorTransport lee: la semilla envuelta con la clave de contenido.
            assertEquals(primera, OnionPrevisto.deSemilla(ContentVault.unwrap(clave, vault.readBytes())))
            assertEquals(62, primera.length)
        } finally {
            dir.deleteRecursively()
        }
    }
}
