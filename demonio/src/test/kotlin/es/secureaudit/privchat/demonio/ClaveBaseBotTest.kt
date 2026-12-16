package es.secureaudit.privchat.demonio

import es.secureaudit.p2pmsg.storage.SelladoPassphrase
import es.secureaudit.p2pmsg.storage.AlmacenJdbc
import es.secureaudit.p2pmsg.storage.DatabaseKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * La migración de B-6 **en el bot**, que es donde más apretaba: el demonio no
 * tiene modo con PIN, así que hasta la 2.3 la passphrase de su base era el
 * secreto de dispositivo en crudo para **todos** los bots
 * (`docs/diseno-bots.md` §5.2, `docs/diseno-clave-base-derivada.md` §4).
 *
 * Argon2id con la memoria mínima: aquí se comprueba el recifrado, no el
 * estiramiento, y la suite no tiene por qué tardar medio segundo por sello.
 */
class ClaveBaseBotTest {

    private lateinit var dir: File
    private val frase = "una passphrase larga de bot para la prueba".toCharArray()

    @Before
    fun preparar() {
        dir = Files.createTempDirectory("privchat-bot-clave-base").toFile()
    }

    @After
    fun limpiar() {
        dir.deleteRecursively()
    }

    private fun sellado() = SelladoPassphrase.abrir(dir, frase)

    private fun base() = File(dir, "privchat.db")

    /** Deja el directorio como lo dejaba un bot 2.3: material v2 y base cruda. */
    private fun botDeLa23(): CharArray {
        SelladoPassphrase.crear(dir, frase, SelladoPassphrase.MEMORIA_KIB_MINIMA)
        val claves = DatabaseKey(dir, sellado())
        claves.derive(null)
        val blob = claves.exportarMaterial()
        blob[4] = 2 // la versión que escribía la 2.3
        File(dir, "db_key.bin").delete()
        DatabaseKey(dir, sellado()).importarMaterial(blob)

        val cruda = DatabaseKey(dir, sellado()).passphraseCruda()
            ?: error("un bot de la 2.3 tiene passphrase cruda")
        AlmacenJdbc.abrir(base().absolutePath, cruda).let {
            it.ejecutar("CREATE TABLE prueba (id INTEGER PRIMARY KEY, texto TEXT)")
            it.ejecutar("INSERT INTO prueba (id, texto) VALUES (1, 'de la 2.3')")
            it.cerrar()
        }
        return cruda
    }

    private fun leer(passphrase: CharArray): String? {
        val a = AlmacenJdbc.abrir(base().absolutePath, passphrase)
        try {
            a.consultar("SELECT texto FROM prueba WHERE id = 1").use { c ->
                return if (c.primera()) c.texto(0) else null
            }
        } finally {
            a.cerrar()
        }
    }

    @Test
    fun elBotDeLa23RecifraSuBaseYNoPierdeNada() {
        botDeLa23()
        val claves = DatabaseKey(dir, sellado())
        val derivada = claves.derive(null).databasePassphrase

        migrarBaseALaClaveDerivada(dir, DatabaseKey(dir, sellado()), derivada)

        assertEquals("el contenido sigue ahí", "de la 2.3", leer(derivada))
        assertNull("y ya no queda migración pendiente", DatabaseKey(dir, sellado()).passphraseCruda())
    }

    /** Llamarla dos veces no hace nada la segunda: el primer `run` ya migró. */
    @Test
    fun esIdempotente() {
        botDeLa23()
        val derivada = DatabaseKey(dir, sellado()).derive(null).databasePassphrase
        migrarBaseALaClaveDerivada(dir, DatabaseKey(dir, sellado()), derivada)
        val huella = base().readBytes().size

        migrarBaseALaClaveDerivada(dir, DatabaseKey(dir, sellado()), derivada)

        assertEquals("de la 2.3", leer(derivada))
        assertEquals(huella, base().readBytes().size)
    }

    /** Morir entre el recifrado y la escritura del material: se termina solo. */
    @Test
    fun morirAMitadSeArreglaEnElArranqueSiguiente() {
        val cruda = botDeLa23()
        val derivada = DatabaseKey(dir, sellado()).derive(null).databasePassphrase

        // Recifrado a mano, sin subir el material: aquí muere el proceso.
        AlmacenJdbc.abrir(base().absolutePath, cruda).let {
            it.cambiarPassphrase(derivada)
            it.cerrar()
        }
        assertNotNull(
            "el material tiene que seguir en v2",
            DatabaseKey(dir, sellado()).passphraseCruda(),
        )

        migrarBaseALaClaveDerivada(dir, DatabaseKey(dir, sellado()), derivada)

        assertEquals("de la 2.3", leer(derivada))
        assertNull(DatabaseKey(dir, sellado()).passphraseCruda())
    }

    /** Un bot nuevo nace en v3: `init` no paga ningún recifrado. */
    @Test
    fun unBotNuevoNaceDerivado() {
        SelladoPassphrase.crear(dir, frase, SelladoPassphrase.MEMORIA_KIB_MINIMA)
        val claves = DatabaseKey(dir, sellado())
        val derivada = claves.derive(null).databasePassphrase

        assertNull("nada que migrar", DatabaseKey(dir, sellado()).passphraseCruda())
        assertEquals("un material nuevo es v3", 3, claves.exportarMaterial()[4].toInt())

        AlmacenJdbc.abrir(base().absolutePath, derivada).let {
            it.ejecutar("CREATE TABLE prueba (id INTEGER PRIMARY KEY, texto TEXT)")
            it.ejecutar("INSERT INTO prueba (id, texto) VALUES (1, 'nuevo')")
            it.cerrar()
        }
        assertEquals("nuevo", leer(derivada))
    }

    /** Y la passphrase derivada no es el secreto: eso es todo el arreglo. */
    @Test
    fun laPassphraseYaNoEsElSecretoDeDispositivo() {
        val cruda = botDeLa23()
        val derivada = DatabaseKey(dir, sellado()).derive(null).databasePassphrase
        assertFalse(
            "si fueran iguales, B-6 seguiría abierto",
            cruda.concatToString() == derivada.concatToString(),
        )
        assertTrue("y sigue siendo hex de 64", derivada.size == 64)
    }
}
