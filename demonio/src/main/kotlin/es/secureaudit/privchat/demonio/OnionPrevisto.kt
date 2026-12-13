package es.secureaudit.privchat.demonio

import es.secureaudit.p2pmsg.storage.ContentVault
import org.bouncycastle.crypto.digests.SHA3Digest
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import java.io.File
import java.security.SecureRandom

/**
 * La dirección `.onion` del bot sin esperar a Tor (docs/diseno-buzon.md).
 *
 * Un Buzón de casa puede no haber tenido internet nunca, y su invitación
 * tiene que llevar su dirección de verdad: con la de reserva
 * (`loopback://…`) el teléfono la rechaza y el emparejamiento por la red
 * local no llega a empezar. Esa dirección es una función fija de la semilla
 * que `TorTransport` guarda cifrada en `tor_hsid.bin` (arti la usa como
 * semilla ed25519, `arti-jni/src/lib.rs`), así que se calcula aquí igual que
 * la calcula arti: rend-spec-v3 §6, base32(clave ‖ suma ‖ 0x03).
 *
 * Si la semilla aún no existe (primer arranque), se crea con el mismo formato
 * que `TorTransport.onionSeed()`, que después la encuentra y la usa.
 */
internal object OnionPrevisto {
    private const val SEMILLA_BYTES = 32
    private const val VERSION: Byte = 3

    fun direccion(vault: File, contentKey: ByteArray?): String = deSemilla(semilla(vault, contentKey))

    fun deSemilla(semilla: ByteArray): String {
        require(semilla.size == SEMILLA_BYTES) { "la semilla del onion son 32 bytes" }
        val clave = Ed25519PrivateKeyParameters(semilla, 0).generatePublicKey().encoded
        return deClave(clave)
    }

    fun deClave(clave: ByteArray): String {
        val suma = ByteArray(32)
        SHA3Digest(256).run {
            val prefijo = ".onion checksum".toByteArray(Charsets.US_ASCII)
            update(prefijo, 0, prefijo.size)
            update(clave, 0, clave.size)
            update(VERSION)
            doFinal(suma, 0)
        }
        return base32(clave + suma.copyOf(2) + VERSION) + ".onion"
    }

    private fun semilla(vault: File, contentKey: ByteArray?): ByteArray {
        if (vault.exists()) return ContentVault.unwrap(contentKey, vault.readBytes())
        val semilla = ByteArray(SEMILLA_BYTES).also { SecureRandom().nextBytes(it) }
        val envuelta = ContentVault.wrap(contentKey, semilla)
        vault.parentFile?.mkdirs()
        val tmp = File(vault.parentFile, "${vault.name}.tmp")
        tmp.writeBytes(envuelta)
        if (!tmp.renameTo(vault)) {
            vault.writeBytes(envuelta)
            tmp.delete()
        }
        return semilla
    }

    private fun base32(datos: ByteArray): String {
        val alfabeto = "abcdefghijklmnopqrstuvwxyz234567"
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in datos) {
            buffer = (buffer shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                sb.append(alfabeto[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) sb.append(alfabeto[(buffer shl (5 - bits)) and 31])
        return sb.toString()
    }
}
