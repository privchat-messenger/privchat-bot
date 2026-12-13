package es.secureaudit.privchat.demonio

import es.secureaudit.p2pmsg.crypto.CryptoPrimitives
import java.io.File

/**
 * De donde sale la passphrase del bot, por orden (docs/diseno-bots.md §5.2):
 *
 *  1. `--credencial FICHERO`: un fichero 0600 con la passphrase (o lo que
 *     systemd deje en `$CREDENTIALS_DIRECTORY` con `LoadCredential=` /
 *     `LoadCredentialEncrypted=`, que es la via del TPM).
 *  2. `$CREDENTIALS_DIRECTORY/passphrase`, si systemd lo puso.
 *  3. La consola, si hay una: se teclea y no aparece.
 *  4. La entrada estandar, una linea, si no hay consola (tuberia).
 *
 * Nunca una variable de entorno: `/proc/<pid>/environ` la enseña a
 * cualquier proceso del mismo usuario y a todo `ps` con permisos.
 */
object Passphrase {

    fun obtener(credencial: File?, aviso: String = "Passphrase del bot: "): CharArray {
        credencial?.let { return leerFichero(it) }
        System.getenv("CREDENTIALS_DIRECTORY")?.let { dir ->
            val f = File(dir, "passphrase")
            if (f.isFile) return leerFichero(f)
        }
        val consola = System.console()
        if (consola != null) {
            return consola.readPassword(aviso) ?: throw IllegalStateException("Sin passphrase")
        }
        System.err.println(aviso.trimEnd())
        val linea = readLine() ?: throw IllegalStateException("Sin passphrase")
        return linea.trimEnd('\r', '\n').toCharArray()
    }

    /** Pide dos veces al crear, para no sellar un bot con una errata. */
    fun pedirNueva(): CharArray {
        val consola = System.console()
        if (consola == null) {
            System.err.println("Nueva passphrase (una linea):")
            return (readLine() ?: "").trimEnd('\r', '\n').toCharArray()
        }
        while (true) {
            val a = consola.readPassword("Nueva passphrase: ") ?: return CharArray(0)
            val b = consola.readPassword("Repite la passphrase: ") ?: return CharArray(0)
            if (a.contentEquals(b)) return a
            System.err.println("No coinciden; otra vez.")
        }
    }

    /**
     * Una passphrase generada: seis grupos de cuatro caracteres de un
     * alfabeto de 32 (a-z sin las ambiguas, y digitos) = 120 bits. Es lo que
     * `init` propone si el operador no trae la suya; se enseña una sola vez.
     */
    fun generar(): String {
        val alfabeto = "abcdefghjkmnpqrstuvwxyz23456789"
        val bytes = CryptoPrimitives.randomBytes(24)
        return bytes.indices.joinToString("") { i ->
            val c = alfabeto[(bytes[i].toInt() and 0xFF) % alfabeto.length]
            if (i % 4 == 3 && i != 23) "$c-" else "$c"
        }
    }

    private fun leerFichero(f: File): CharArray {
        require(f.isFile) { "No se puede leer la credencial ${f.path}" }
        // Solo la primera linea: un editor deja un salto final, y ese salto
        // no es parte de la passphrase.
        val texto = f.readText(Charsets.UTF_8).lineSequence().firstOrNull().orEmpty().trimEnd('\r')
        require(texto.isNotEmpty()) { "La credencial ${f.path} esta vacia" }
        return texto.toCharArray()
    }
}
