package es.secureaudit.privchat.demonio

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

/**
 * Codigos QR como imagen, para lo que un bot reparte fuera de banda.
 *
 * Un solo codigo para todo (2.0): la invitacion de un canal (~140 bytes), el
 * codigo de verificacion (36 bytes) y la invitacion 1:1 en su forma compacta
 * (115 bytes, docs/diseno-firmas-postcuanticas.md §4.2). Se codifica en
 * ISO-8859-1 —un byte por caracter— que es lo que el escaner de la app
 * espera en modo binario; para los textos pegables (base64) da lo mismo.
 */
object Qr {

    fun png(texto: String, ladoPx: Int = 512): ByteArray {
        val out = ByteArrayOutputStream()
        ImageIO.write(imagen(matriz(texto, ladoPx)), "png", out)
        return out.toByteArray()
    }

    private fun matriz(texto: String, ladoPx: Int): BitMatrix {
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "ISO-8859-1",
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 2,
        )
        return QRCodeWriter().encode(texto, BarcodeFormat.QR_CODE, ladoPx, ladoPx, hints)
    }

    private fun imagen(m: BitMatrix): BufferedImage {
        val img = BufferedImage(m.width, m.height, BufferedImage.TYPE_BYTE_BINARY)
        for (y in 0 until m.height) for (x in 0 until m.width) {
            img.setRGB(x, y, if (m.get(x, y)) 0x000000 else 0xFFFFFF)
        }
        return img
    }
}
