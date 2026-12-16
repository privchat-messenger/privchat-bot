package es.secureaudit.privchat.demonio

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.common.HybridBinarizer
import es.secureaudit.p2pmsg.crypto.CryptoPrimitives
import es.secureaudit.p2pmsg.crypto.IdentityKeyPair
import es.secureaudit.p2pmsg.protocol.Canal
import es.secureaudit.p2pmsg.protocol.Invitation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

/**
 * Los QR que reparte un bot tienen que leerse con el mismo decodificador
 * que usa la app (ZXing): el PNG de un canal devuelve el texto pegable tal
 * cual, y el de una invitacion 1:1 (compacta, 2.0) devuelve los bytes que
 * la app lee como invitacion compacta.
 */
class QrTest {

    /** ZXing sobre una imagen decodificada, sin el modulo javase. */
    private class Luminancia(private val img: BufferedImage) : LuminanceSource(img.width, img.height) {
        override fun getRow(y: Int, row: ByteArray?): ByteArray {
            val out = if (row != null && row.size >= width) row else ByteArray(width)
            for (x in 0 until width) out[x] = gris(x, y)
            return out
        }
        override fun getMatrix(): ByteArray {
            val out = ByteArray(width * height)
            for (y in 0 until height) for (x in 0 until width) out[y * width + x] = gris(x, y)
            return out
        }
        private fun gris(x: Int, y: Int): Byte {
            val rgb = img.getRGB(x, y)
            return (((rgb shr 16 and 0xFF) + (rgb shr 8 and 0xFF) + (rgb and 0xFF)) / 3).toByte()
        }
    }

    private fun decodificar(img: BufferedImage): String {
        val hints = mapOf(
            DecodeHintType.PURE_BARCODE to true,
            DecodeHintType.CHARACTER_SET to "ISO-8859-1",
        )
        return MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(Luminancia(img))), hints).text
    }

    @Test
    fun elPngDeUnCanalDevuelveElTextoPegable() {
        val inv = Canal.Invitacion(
            onion = "a".repeat(56) + ".onion",
            claveLectura = CryptoPrimitives.randomBytes(32),
            canalHash = CryptoPrimitives.randomBytes(32),
            nombreSugerido = "Avisos",
        )
        val texto = Canal.encodeInvitacion(inv)
        val img = ImageIO.read(ByteArrayInputStream(Qr.png(texto)))
        assertEquals(texto, decodificar(img))
        assertTrue("el escaner de la app lo enruta como canal", Canal.pareceInvitacion(decodificar(img)))
    }

    @Test
    fun elPngDeUnaInvitacionCompactaSeLeeComoTal() {
        val identidad = IdentityKeyPair.generate()
        val inviteId = CryptoPrimitives.randomBytes(Invitation.INVITE_ID_BYTES).joinToString("") { "%02x".format(it) }
        val onion = "b".repeat(56) + ".onion"
        val payload = Invitation.encodeCompactaBytes(inviteId, identidad.publicBundle(), onion)
        val texto = String(payload, Charsets.ISO_8859_1)
        val img = ImageIO.read(ByteArrayInputStream(Qr.png(texto)))
        val leido = decodificar(img)
        assertArrayEquals(payload, leido.toByteArray(Charsets.ISO_8859_1))
        assertTrue("el escaner de la app lo enruta como invitacion", Invitation.pareceInvitacion(leido))
        val compacta = (Invitation.leer(leido) as Invitation.Leida.Compacta).compacta
        assertEquals(inviteId, compacta.inviteId)
        assertEquals(identidad.peerId, compacta.peerId)
        assertEquals(onion, compacta.address)
    }
}
