package es.secureaudit.privchat.demonio

import es.secureaudit.p2pmsg.crypto.IdentityKeyPair
import es.secureaudit.p2pmsg.crypto.PrekeyBundle
import es.secureaudit.p2pmsg.storage.AlmacenJdbc
import es.secureaudit.p2pmsg.storage.SecureStorage
import es.secureaudit.p2pmsg.transport.LoopbackTransport
import es.secureaudit.p2pmsg.transport.RoutingTransport
import es.secureaudit.p2pmsg.transport.TorStatus
import es.secureaudit.p2pmsg.transport.TorTransport
import es.secureaudit.p2pmsg.transport.TransporteCerca
import es.secureaudit.privchat.buzon.ClienteBuzon
import es.secureaudit.privchat.chat.ChatEngine
import es.secureaudit.privchat.chat.MessageState
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * La fase 3b del Buzón por **Tor de verdad** contra un **Buzón de verdad**
 * (el demonio con `--buzon`, ya arrancado aparte): docs/diseno-buzon.md §6.
 *
 * Berta es la dueña (el mismo [ClienteBuzon] que la app) y Ana, un contacto;
 * cada una con su propio arti. Berta empareja el Buzón por Tor, enciende «Con
 * internet» y apaga su Tor; Ana le escribe, el envío falla y lo deja en el
 * Buzón; Berta vuelve y lo recibe, y Ana lo ve entregado.
 *
 * No corre sola: tarda lo que tarden tres arranques de Tor.
 *
 *     PRIVCHAT_BUZON_TOR=<fichero con la invitación del Buzón>
 *     PRIVCHAT_BUZON_CLI=<ruta a privchat-bot(.bat)>  PRIVCHAT_BUZON_SOCKET=<socket del Buzón>
 *     gradlew :demonio:test --tests '*BuzonTorRealTest*'
 */
class BuzonTorRealTest {

    private class Extremo(val engine: ChatEngine, val tor: TorTransport, val cerca: TransporteCerca, val storage: SecureStorage)

    private val raiz: File = Files.createTempDirectory("buzon-tor").toFile()

    private fun extremo(nombre: String): Extremo {
        val identity = IdentityKeyPair.generate()
        val storage = SecureStorage(AlmacenJdbc.abrir(File(raiz, "$nombre.db").absolutePath, "clave-de-prueba".toCharArray()))
        val tor = TorTransport(
            stateDir = File(raiz, "${nombre}_tor_state"),
            cacheDir = File(raiz, "${nombre}_tor_cache"),
            onionKeyVault = File(raiz, "${nombre}_hsid.bin"),
            contentKey = ByteArray(32) { 3 },
        )
        val cerca = TransporteCerca(identity.peerId)
        val engine = ChatEngine(
            identity = identity,
            prekeys = PrekeyBundle.generate(identity),
            storage = storage,
            transport = RoutingTransport(LoopbackTransport("loopback://$nombre-${identity.peerId.take(6)}"), tor, cerca),
            displayName = nombre,
            attachmentsDir = File(raiz, "att_$nombre"),
            contentKey = ByteArray(32) { 1 },
        ).also { it.start() }
        return Extremo(engine, tor, cerca, storage)
    }

    private fun arrancarTor(e: Extremo, nombre: String) {
        val t0 = System.currentTimeMillis()
        val estado = e.tor.start()
        println(">>> $nombre: Tor $estado en ${(System.currentTimeMillis() - t0) / 1000} s")
        assertTrue("Tor de $nombre no arrancó: $estado", estado is TorStatus.Online)
    }

    private fun espera(que: String, ms: Long, paso: () -> Unit = {}, condicion: () -> Boolean) {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < ms) {
            if (condicion()) {
                println(">>> OK en ${(System.currentTimeMillis() - t0) / 1000} s: $que")
                return
            }
            paso()
            Thread.sleep(2_000)
        }
        assertTrue("tiempo agotado: $que", condicion())
    }

    private fun mensajes(e: Extremo, peer: String) = e.engine.state.value.messages(peer)

    private fun estadoBuzon(): String {
        val cli = System.getenv("PRIVCHAT_BUZON_CLI") ?: return ""
        val sock = System.getenv("PRIVCHAT_BUZON_SOCKET") ?: return ""
        val p = ProcessBuilder(
            if (cli.endsWith(".bat")) listOf("cmd", "/c", cli, "--socket", sock, "buzon", "estado") else listOf(cli, "--socket", sock, "buzon", "estado"),
        ).redirectErrorStream(true).start()
        return p.inputStream.bufferedReader().readText().also { p.waitFor() }
    }

    @Test
    fun anaDejaPorTorEnElBuzonDeBertaYBertaLoRecibeAlVolver() {
        val fichero = System.getenv("PRIVCHAT_BUZON_TOR")
        assumeTrue("solo con PRIVCHAT_BUZON_TOR", fichero != null)
        es.secureaudit.p2pmsg.Registro.sumidero = es.secureaudit.p2pmsg.SumideroConsola(es.secureaudit.p2pmsg.Registro.Nivel.INFO)
        val invitacionBuzon = File(fichero!!).readText().trim()

        val ana = extremo("ana")
        val berta = extremo("berta")
        try {
            val hilos = listOf(Thread { arrancarTor(ana, "Ana") }, Thread { arrancarTor(berta, "Berta") })
            hilos.forEach { it.start() }
            hilos.forEach { it.join() }

            // 1. Ana y Berta, contactos por Tor, con la clave del par renovada.
            berta.engine.addContactFromInvitation(ana.engine.createInvitation("berta"), "Ana")
            berta.engine.sendText(ana.engine.peerId, "hola")
            espera("Ana recibe el saludo por Tor", 600_000, { berta.engine.retryNow(ana.engine.peerId) }) {
                mensajes(ana, berta.engine.peerId).any { it.body == "hola" }
            }
            ana.engine.sendText(berta.engine.peerId, "hola a ti")
            espera("Berta recibe la respuesta", 600_000, { ana.engine.retryNow(berta.engine.peerId) }) {
                mensajes(berta, ana.engine.peerId).any { it.body == "hola a ti" }
            }

            // 2. Berta empareja su Buzón por Tor, como en la app.
            val cliente = ClienteBuzon(berta.storage, berta.engine, berta.cerca).also { it.arrancar() }
            val peerBuzon = berta.engine.addContactFromInvitation(invitacionBuzon, "Mi Buzón")
            cliente.emparejar(peerBuzon)
            espera("el Buzón reconoce a su dueña", 900_000, { berta.engine.sendDummy(peerBuzon, porEnlace = true) }) {
                estadoBuzon().let { it.isEmpty() || it.contains(berta.engine.peerId) }
            }
            // Ana no está verificada en persona: Berta la deja pasar a mano, como en «Mi Buzón».
            cliente.setPermitido(ana.engine.peerId, true)
            cliente.setInternet(true)
            val onionBuzon = berta.storage.getOnionAddress(peerBuzon)
            espera("Ana aprende dónde está el Buzón de Berta", 600_000, { berta.engine.sendDummy(ana.engine.peerId) }) {
                ana.storage.buzonDeContacto(berta.engine.peerId) == onionBuzon
            }

            // 3. El teléfono de Berta se apaga: su onion deja de contestar.
            berta.tor.stop()
            println(">>> Berta apagada")
            ana.engine.sendText(berta.engine.peerId, "por tor a tu buzon")
            espera("Ana lo ve «en su Buzón»", 900_000, { ana.engine.retryNow(berta.engine.peerId) }) {
                mensajes(ana, berta.engine.peerId).firstOrNull { it.body == "por tor a tu buzon" }?.state == MessageState.EN_BUZON
            }
            println(">>> Buzón: " + estadoBuzon().replace("\n", " "))

            // 4. Berta vuelve a tener internet (lejos de casa) y lo recibe.
            arrancarTor(berta, "Berta (vuelta)")
            espera("Berta lo recibe por Tor desde su Buzón", 900_000, { cliente.sincronizarPorTor() }) {
                mensajes(berta, ana.engine.peerId).any { it.body == "por tor a tu buzon" }
            }
            espera("y Ana lo ve entregado", 900_000, { ana.engine.retryNow(berta.engine.peerId) }) {
                mensajes(ana, berta.engine.peerId).first { it.body == "por tor a tu buzon" }.state == MessageState.ACKED
            }
            espera("el Buzón se vacía", 600_000) { estadoBuzon().let { it.isEmpty() || it.contains("\"guardados_para_el_dueno\": 0") } }
        } finally {
            for (e in listOf(ana, berta)) {
                runCatching { e.engine.close() }
                runCatching { e.tor.stop() }
            }
            raiz.deleteRecursively()
        }
    }
}
