package es.secureaudit.privchat.demonio

import es.secureaudit.p2pmsg.Registro
import es.secureaudit.p2pmsg.crypto.IdentityKeyPair
import es.secureaudit.p2pmsg.protocol.Invitation
import es.secureaudit.p2pmsg.storage.SelladoPassphrase
import es.secureaudit.p2pmsg.storage.AlmacenJdbc
import es.secureaudit.p2pmsg.storage.ClaveBaseDerivada
import es.secureaudit.p2pmsg.storage.ContentVault
import es.secureaudit.p2pmsg.storage.DatabaseKey
import es.secureaudit.p2pmsg.storage.IdentityStore
import es.secureaudit.p2pmsg.storage.PrekeyStore
import es.secureaudit.p2pmsg.storage.SecureDelete
import es.secureaudit.p2pmsg.storage.SecureStorage
import es.secureaudit.p2pmsg.transport.TorStatus
import es.secureaudit.p2pmsg.transport.TorTransport
import es.secureaudit.p2pmsg.transport.VigilanteOnion
import es.secureaudit.privchat.chat.Canales
import es.secureaudit.privchat.chat.ChatEngine
import es.secureaudit.privchat.chat.DummyTrafficScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val TAG = "Bot"

/**
 * Pasa la base del bot a la passphrase derivada si todavía está con el
 * secreto de dispositivo en crudo (auditoría 2026-09, B-6;
 * `docs/diseno-clave-base-derivada.md`).
 *
 * En el bot importa más que en la app: sin PIN es su **único** modo, y un
 * servidor es justo donde un volcado de proceso puede acabar escrito en el
 * disco. Bloquea el primer arranque lo que tarde el `PRAGMA rekey` + `VACUUM`
 * —segundos por cada cien MB— y lo dice por el registro, para que el operador
 * sepa por qué tarda. `init` no paga nada: nace ya en v3.
 */
internal fun migrarBaseALaClaveDerivada(dir: File, claves: DatabaseKey, derivada: CharArray) {
    val cruda = claves.passphraseCruda() ?: return
    val fichero = File(dir, "privchat.db")
    try {
        if (fichero.isFile) {
            Registro.i(TAG, "Recifrando la base con la clave derivada (una sola vez)")
            val (almacen, recifrada) = ClaveBaseDerivada.abrirMigrando(derivada, cruda) {
                AlmacenJdbc.abrir(fichero.absolutePath, it)
            }
            almacen.cerrar()
            if (recifrada) Registro.i(TAG, "Base recifrada")
        }
        claves.commitDerivada()
    } finally {
        java.util.Arrays.fill(cruda, ' ')
    }
}

/**
 * El montaje del bot: lo que `PrivChatServices` + `PrivChatService` son en
 * la app, sin Android (docs/diseno-bots.md §5.1). Mismo orden de arranque y
 * por los mismos motivos: sello → material de clave → identidad (que nunca
 * se regenera sola) → prekeys → almacen → transporte → motor → canales.
 *
 * Lo que la app tenia por Android y aqui no existe: wakelock, Doze,
 * `specialUse`, WorkManager, `BootReceiver`. Sus equivalentes son de systemd
 * (`Restart=always`) y de la credencial (arranque desatendido, §5.2).
 */
class ServiciosBot(
    val dir: File,
    passphrase: CharArray,
    private val verboso: Boolean = false,
    /** Cuanto vive un mensaje entrante sin confirmar por la API (§5.4). */
    val retencionSegundos: Int = RETENCION_POR_DEFECTO,
    /** Tope de contactos que aceptan las invitaciones publicas (§9.4). */
    val maxContactos: Int = 1000,
    /** Relleno de trafico, encendido por defecto como en la app (§5.5). */
    private val relleno: Boolean = true,
    /**
     * Hace de Buzón de su dueño (docs/diseno-buzon.md): además de Tor, la red
     * local de «En persona», y guarda y entrega solo lo de su dueño.
     */
    val modoBuzon: Boolean = false,
    /** Con [modoBuzon], también por Bluetooth LE en Linux (fase 3c). */
    val bluetooth: Boolean = false,
    /** Con [modoBuzon], el tope de disco en MB (0 = automático: el menor de 2 GB y el 20 % del libre). */
    val topeBuzonMb: Int = 0,
    /**
     * La malla LoRa (docs/diseno-meshtastic.md §11): el nodo Meshtastic por
     * USB serie (`/dev/ttyACM0`, `COM4`) o por TCP (`host:4403`). Null = sin
     * malla. Con ella, los textos a quien tenga la clave del par renovada
     * salen por radio cuando Tor no entrega.
     */
    val malla: String? = null,
    /** La version del bot, para el manifiesto de la copia. */
    private val versionApp: String = "bot",
) {

    val sellado: SelladoPassphrase = SelladoPassphrase.abrir(dir, passphrase)
    private val claves: DatabaseKey.Keys = DatabaseKey(dir, sellado).derive(null).also {
        // El bot NO tiene modo con PIN: es el unico que hay, y por eso B-6 le
        // apretaba mas que a la app. Si la base viene de la 2.3 o anterior,
        // sigue cifrada con el secreto de dispositivo en crudo y se recifra
        // aqui, antes de abrirla para trabajar
        // (docs/diseno-clave-base-derivada.md §4).
        migrarBaseALaClaveDerivada(dir, DatabaseKey(dir, sellado), it.databasePassphrase)
    }
    val identity: IdentityKeyPair =
        IdentityStore(dir, sellado, contentKey = claves.contentKey).loadOrCreate()
    private val prekeys = PrekeyStore(dir, sellado, contentKey = claves.contentKey).cargar(identity)
    val storage: SecureStorage = SecureStorage(
        AlmacenJdbc.abrir(File(dir, BASE).absolutePath, claves.databasePassphrase),
    )
    val tor: TorTransport = TorTransport(
        stateDir = File(dir, "tor_state"),
        cacheDir = File(dir, "tor_cache"),
        onionKeyVault = File(dir, "tor_hsid.bin"),
        contentKey = claves.contentKey,
        // Los logs internos de arti solo con --verboso: cuentan con que
        // repetidores se habla, y journald no es sitio para eso.
        logFilter = if (verboso) "info" else "",
        // Puentes directos, una linea por puente, si el operador los deja en
        // puentes.txt (v1 sin transportes conectables: §5.7).
        bridges = { File(dir, "puentes.txt").takeIf { it.isFile }?.readText().orEmpty() },
        ptBinary = "",
    )
    /** «En persona» por la red local: solo en modo Buzón. */
    val cerca: es.secureaudit.p2pmsg.transport.TransporteCerca? = if (!modoBuzon) null else
        es.secureaudit.p2pmsg.transport.TransporteCerca(identity.peerId).also {
            it.anadirMedio(es.secureaudit.p2pmsg.transport.MedioRedLocal())
            // Si no hay adaptador o falta la biblioteca, el transporte registra
            // el fallo del medio y sigue con la red local.
            if (bluetooth) it.anadirMedio(es.secureaudit.p2pmsg.transport.MedioBleLinux())
        }

    /** Las mallas propias de este bot (§21 del diseño): por ahora solo lo que haya en el almacén. */
    val mallasPropias: es.secureaudit.privchat.malla.MallasPropias by lazy { es.secureaudit.privchat.malla.MallasPropias(storage) { transporteMalla?.radio } }

    /** El transporte de la malla, si se pidió con `--malla`; su tubo se abre en [arrancar]. */
    val transporteMalla: es.secureaudit.privchat.malla.TransporteMalla? =
        malla?.let { es.secureaudit.privchat.malla.TransporteMalla(identity.peerId).also { t -> t.encendido = true } }

    val engine: ChatEngine = ChatEngine(
        identity = identity,
        prekeys = prekeys,
        storage = storage,
        // En modo Buzón (o con malla), el enrutador: el enlace cercano delante
        // de Tor, como en la app, y la malla detrás. La dirección de reserva es
        // su .onion calculado de la semilla: sin internet, la invitación tiene
        // que llevar la de verdad (OnionPrevisto).
        transport = if (cerca == null && transporteMalla == null) tor else es.secureaudit.p2pmsg.transport.RoutingTransport(
            es.secureaudit.p2pmsg.transport.LoopbackTransport(OnionPrevisto.direccion(File(dir, "tor_hsid.bin"), claves.contentKey)),
            tor,
            cerca,
            transporteMalla,
        ),
        displayName = "",
        attachmentsDir = File(dir, "attachments"),
        contentKey = claves.contentKey,
    )
    val canales: Canales = Canales(File(dir, "canales"), storage, tor, claves.contentKey).also {
        tor.manejadorCanales = it::servir
    }

    /** A quien avisar de lo que pasa (la API local). Null = nadie escucha. */
    @Volatile
    var alEvento: ((JSONObject) -> Unit)? = null

    /**
     * Los eventos salen por un hilo propio: los ganchos del motor corren
     * dentro de su cerrojo de sesion o en el hilo de entrada de sobres, y un
     * cliente de la API lento no puede frenar ni uno ni otro.
     */
    private val eventos = Executors.newSingleThreadExecutor { r -> Thread(r, "bot-eventos").apply { isDaemon = true } }

    /** Envios con retardo aleatorio (`mensaje.enviar {retardo_ms}`). */
    private val programador = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "bot-retardo").apply { isDaemon = true } }

    /**
     * Programa un texto para dentro de un momento al azar en [0, topeMs] y
     * devuelve el retardo elegido. `SecureRandom` y no `Random`: el retardo
     * existe para no ser predecible.
     */
    fun enviarConRetardo(peerId: String, texto: String, respuestaA: String?, topeMs: Int): Int {
        val elegido = java.security.SecureRandom().nextInt(topeMs + 1)
        programador.schedule({
            runCatching { engine.sendText(peerId, texto, respuestaA) }
                .onFailure { Registro.w(TAG, "Envio con retardo a ${peerId.take(8)} fallido", it) }
        }, elegido.toLong(), TimeUnit.MILLISECONDS)
        return elegido
    }
    private val ambito = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var rellenador: DummyTrafficScheduler? = null
    private var bucle: Thread? = null
    private var torHilo: Thread? = null

    @Volatile
    var torListo: Boolean = false
        private set

    val arrancadoEn: Long = System.currentTimeMillis()

    init {
        // Politica de invitaciones publicas (docs/diseno-bots.md §8): la
        // decide el receptor del handshake, y este receptor es el bot.
        engine.invitacionMultiuso = { inviteId ->
            esPublica(inviteId) && storage.listContacts().size < maxContactos
        }
        engine.onContactoNuevo = { peerId, inviteId ->
            // Retencion minima desde el primer sobre: el TTL se copia en cada
            // mensaje al guardarlo, asi que tiene que estar puesto ANTES de
            // que llegue el primero — y este gancho corre antes (§5.4).
            runCatching { engine.setEphemeralTtl(peerId, retencionSegundos) }
                .onFailure { Registro.w(TAG, "No se pudo fijar la retencion de ${peerId.take(8)}", it) }
            val etiqueta = inviteId?.let { storage.invitation(it)?.label }
            emitir(
                JSONObject().put("evento", "contacto.nuevo").put("peer_id", peerId)
                    .put("via_invitacion", inviteId ?: JSONObject.NULL)
                    .put("etiqueta", etiqueta ?: JSONObject.NULL)
                    .put("publica", inviteId?.let { esPublica(it) } ?: false),
            )
        }
        engine.onMensajeEntrante = { peerId, msgId -> emitir(eventoMensaje(peerId, msgId)) }
        // Nota de voz de grupo (docs/diseno-llamadas-grupo-y-directos.md §8 y
        // §13.1): se entrega como un adjunto mas, con el grupo del que viene.
        engine.alNotaVozGrupo = { groupId, remitente, msgId -> emitir(eventoNotaVozGrupo(groupId, remitente, msgId)) }
        engine.onEntregado = { msgId -> emitir(JSONObject().put("evento", "entregado").put("msg_id", msgId)) }
        // 2.24.0: la sesión con un contacto se ha curado sola (T1 de las apps).
        engine.onConversacionRestablecida = { peerId ->
            emitir(JSONObject().put("evento", "conversacion.restablecida").put("peer_id", peerId))
        }
    }

    /** true si la invitacion se creo como publica (multiuso). Vive en `settings`, sin tocar el esquema. */
    fun esPublica(inviteId: String): Boolean = storage.getSetting("$AJUSTE_PUBLICA$inviteId") == "1"

    fun marcarPublica(inviteId: String) = storage.setSetting("$AJUSTE_PUBLICA$inviteId", "1")

    /**
     * El evento de un mensaje entrante, con lo que la API necesita: el id
     * (para confirmar y para leer el adjunto), el texto o el nombre del
     * adjunto, y la fecha. Los bytes del adjunto no van: se piden con
     * `adjunto.leer`, que descifra a memoria bajo demanda.
     */
    fun eventoMensaje(peerId: String, msgId: String): JSONObject? {
        val m = engine.state.value.messages(peerId).firstOrNull { it.id == msgId } ?: return null
        val o = JSONObject()
            .put("peer_id", peerId)
            .put("msg_id", m.id)
            .put("fecha", m.createdAt.toLong())
        return if (m.attachment != null) {
            o.put("evento", "adjunto.recibido")
                .put("nombre", m.attachment!!.name)
                .put("bytes", m.attachment!!.sizeBytes)
        } else {
            o.put("evento", "mensaje.recibido")
                .put("texto", m.body)
                .put("respuesta_a", m.replyTo ?: JSONObject.NULL)
                // Aviso de pánico (docs/diseno-panico-y-voz.md §3.8): el contacto
                // usó su PIN de pánico y su PrivChat se borró al mandarlo.
                .put("panico", m.esPanico)
        }
    }

    /**
     * Una nota de voz de grupo, como `adjunto.recibido`: `peer_id` es quien la
     * manda y `grupo_id` el grupo. Los bytes, con `adjunto.leer`, como los de
     * cualquier adjunto. (Hoy el demonio no tiene operacion para entrar en un
     * grupo, asi que este evento no puede darse todavia: queda puesto para
     * cuando la tenga.)
     */
    fun eventoNotaVozGrupo(groupId: String, remitente: String, msgId: String): JSONObject? {
        val m = engine.state.value.messages(groupId).firstOrNull { it.id == msgId } ?: return null
        val adjunto = m.attachment ?: return null
        return JSONObject()
            .put("evento", "adjunto.recibido")
            .put("peer_id", remitente)
            .put("grupo_id", groupId)
            .put("msg_id", m.id)
            .put("fecha", m.createdAt.toLong())
            .put("nombre", adjunto.name)
            .put("bytes", adjunto.sizeBytes)
    }

    private fun emitir(evento: JSONObject?) {
        if (evento == null) return
        val destino = alEvento ?: return
        eventos.execute {
            runCatching { destino(evento) }.onFailure { Registro.w(TAG, "Evento no entregado", it) }
        }
    }

    /**
     * Arranca todo. Tor va en su hilo porque el bootstrap bloquea decenas de
     * segundos; el bucle de mantenimiento es el tick de 30 s de
     * `PrivChatService` sin la parte de Android.
     */
    /** El Buzón, si el demonio corre en ese modo (docs/diseno-buzon.md). */
    val buzon: es.secureaudit.privchat.buzon.ServidorBuzon? =
        cerca?.let {
            // El disco donde vive el almacén: con él se calcula el tope automático (2.21.0).
            es.secureaudit.privchat.buzon.ServidorBuzon(storage, engine, it, espacioLibre = { runCatching { dir.usableSpace }.getOrNull() })
                .also { b -> if (topeBuzonMb > 0) b.setTope(topeBuzonMb.toLong() * 1024 * 1024) }
        }

    /**
     * Abre (o reabre) el tubo hacia el nodo de la malla: USB serie o TCP. Se
     * llama al arrancar y desde el tick si se perdió. Los contactos que
     * pueden hablar por radio: los que tengan dirección y clave del par
     * renovada (§5 del diseño).
     */
    private fun conectarMalla() {
        val t = transporteMalla ?: return
        val direccion = malla ?: return
        if (t.nodoConectado) return
        t.contactos = {
            engine.state.value.contacts.mapNotNull { c ->
                val dir = c.address ?: return@mapNotNull null
                es.secureaudit.privchat.malla.TransporteMalla.Contacto(c.peerId, dir, { engine.clavesMallaCon(c.peerId) }, canal = mallasPropias.canalDe(c.peerId))
            }
        }
        // Por radio solo con quien se ha oído por radio (fallo 105): el Buzón no tiene pantalla donde marcar a nadie.
        t.soloCon = { storage.getSetting("malla_con_$it") == "1" }
        t.alContactoOido = { if (storage.getSetting("malla_con_$it") != "1") storage.setSetting("malla_con_$it", "1") }
        t.alOidoEnCanal = { peerId, canal -> runCatching { mallasPropias.anotarOido(peerId, canal) } }
        var cliente: es.secureaudit.privchat.malla.RadioMalla? = null
        val tubo: es.secureaudit.privchat.malla.TuboMalla? = if (es.secureaudit.privchat.malla.TuboSerie.esPuerto(direccion)) {
            // Meshtastic o MeshCore: el tubo pregunta antes de crear el cliente (docs/diseno-meshcore.md §3).
            es.secureaudit.privchat.malla.TuboSerie.abrir(direccion) { cliente?.recibir(it) }?.also { it.detectar() }
        } else {
            val host = direccion.substringBeforeLast(':')
            val puerto = direccion.substringAfterLast(':', "").toIntOrNull() ?: 4403
            es.secureaudit.privchat.malla.TuboTcp.conectar(host, puerto, { cliente?.recibir(it) })
        }
        if (tubo == null) {
            Registro.w(TAG, "Sin nodo de la malla en $direccion; se reintenta en el siguiente tick")
            return
        }
        val c = es.secureaudit.privchat.malla.RadioMalla.para(tubo)
        cliente = c
        c.alListo = {
            val region = (c as? es.secureaudit.privchat.malla.ClienteMalla)?.lora?.region ?: 0
            val nombreRegion = if (c is es.secureaudit.privchat.malla.ClienteMeshCore) "MeshCore ${c.frecuenciaMhz} MHz"
                else es.secureaudit.privchat.malla.Meshtastic.nombreDeRegion(region)
            Registro.i(TAG, "Nodo de la malla listo en $direccion: ${nombreRegion.ifEmpty { "región SIN PONER" }}")
            emitir(JSONObject().put("evento", "malla").put("estado", "listo").put("red", c.red.name.lowercase()).put("region", nombreRegion))
            if (c.red == es.secureaudit.privchat.malla.RadioMalla.Red.MESHCORE) mallasPropias.reponerEnNodo()
        }
        t.conectar(c)
        c.arrancar()
    }

    // ---------------- Copia de seguridad periodica (docs/diseno-copia-periodica.md §4.2) ----------------

    /** Hace, rota, prueba y tritura copias; la mitad publica y los topes en `settings`. */
    val copia: es.secureaudit.privchat.copia.GestorCopia by lazy {
        es.secureaudit.privchat.copia.GestorCopia(
            storage,
            es.secureaudit.privchat.copia.FuentesCopiaDeDirectorio(
                dir, sellado, storage, { claves }, identity.peerId, plataforma = "bot", versionApp = versionApp,
                abrirAlmacen = { ruta, pass -> AlmacenJdbc.abrir(ruta, pass) },
            ),
            File(dir, "copia_cache"),
        )
    }

    /** La carpeta de `--copia-carpeta`; null = solo a mano con `copia hacer`. */
    var carpetaCopia: File? = null

    /** Si toca (cada `frecuenciaHoras`) y algo cambio, escribe una copia en [carpetaCopia]. */
    fun copiaSiToca(forzar: Boolean = false): es.secureaudit.privchat.copia.ResultadoCopia? {
        val carpeta = carpetaCopia ?: return null
        if (!copia.ajustes.configurada) return null
        if (!forzar && !copia.toca()) return null
        return copia.hacer(es.secureaudit.privchat.copia.DestinoCarpeta(carpeta), forzar = forzar)
    }

    /** Restaurado de una copia (§2.5): los canales propios cortan, una vez, al primer arranque. */
    private fun cortarCanalesSiRestaurado() {
        val fase = es.secureaudit.privchat.chat.Restauracion.fase(storage) ?: return
        if (fase == es.secureaudit.privchat.chat.Restauracion.FASE_COLOCADA) return
        if (storage.getSetting(es.secureaudit.privchat.chat.Restauracion.CANALES) != null) return
        val fecha = storage.getSetting(es.secureaudit.privchat.chat.Restauracion.FECHA)?.toLongOrNull() ?: 0L
        val texto = java.text.SimpleDateFormat("yyyy-MM-dd").format(java.util.Date(fecha * 1000))
        val n = runCatching { canales.cortarTrasRestaurar("Restaurado de una copia del $texto; lo publicado después de esa fecha puede faltar") }
            .onFailure { Registro.w(TAG, "Corte de canales tras restaurar fallido", it) }.getOrDefault(0)
        storage.setSetting(es.secureaudit.privchat.chat.Restauracion.CANALES, n.toString())
    }

    fun arrancar() {
        engine.start()
        runCatching { cortarCanalesSiRestaurado() }.onFailure { Registro.w(TAG, "Restauracion de canales fallida", it) }
        buzon?.arrancar()
        runCatching { conectarMalla() }.onFailure { Registro.w(TAG, "La malla no arrancó", it) }
        torHilo = Thread({
            val estado = try {
                tor.start()
            } catch (e: Throwable) {
                Registro.e(TAG, "arti no pudo arrancar", e)
                return@Thread
            }
            val resumen = when (estado) {
                is TorStatus.Online -> "online"
                is TorStatus.Bootstrapping -> "arrancando"
                is TorStatus.Stopped -> "parado"
                is TorStatus.Unavailable -> "sin biblioteca nativa (java.library.path)"
                is TorStatus.Failed -> "fallo: ${estado.reason}"
            }
            Registro.i(TAG, "Tor tras el arranque: $resumen")
            if (estado is TorStatus.Online) {
                torListo = true
                // Como el servicio de la app: adelantar la cola, republicar
                // los canales (misma semilla, mismo onion) y ponerse al dia.
                runCatching { engine.retryEverythingNow() }.onFailure { Registro.w(TAG, "Reintento inicial fallido", it) }
                runCatching { canales.arrancarServicios() }.onFailure { Registro.w(TAG, "Arranque de canales fallido", it) }
                runCatching { canales.sondearTodos(soloFondo = false) }.onFailure { Registro.w(TAG, "Sondeo inicial fallido", it) }
                if (relleno) rellenador = DummyTrafficScheduler(engine).also { it.start(ambito) }
                emitir(JSONObject().put("evento", "tor").put("estado", "online"))
                // La primera autoprueba, ya: «online» sale de la cache y no
                // demuestra nada (fallo 80). El resultado va como evento.
                autoprobar()
            } else {
                emitir(JSONObject().put("evento", "tor").put("estado", resumen))
            }
        }, "bot-tor").apply { isDaemon = true; start() }

        bucle = Thread({
            var ultimaAutoprueba = System.nanoTime()
            while (!Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(TICK_MILLIS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                try {
                    // Los latidos y los plazos del enlace cercano del Buzón.
                    cerca?.mantenimiento()
                    // La malla: pedir lo que falta, olvidar lo viejo, y volver al nodo si se perdió.
                    transporteMalla?.mantenimiento()
                    runCatching { conectarMalla() }.onFailure { Registro.w(TAG, "La malla no reconectó", it) }
                    engine.processRetryTick()
                    engine.purgeEphemeral()
                    canales.purgeEphemeral()
                    // Si el bot ademas lee canales (v2), el sondeo de fondo
                    // ocupa el hueco de este tick, como en la app.
                    canales.sondearTodos(soloFondo = true)
                    // La copia periodica, si el operador dio una carpeta (§4.2).
                    runCatching { copiaSiToca() }
                        .onSuccess { r -> if (r is es.secureaudit.privchat.copia.ResultadoCopia.Hecha) Registro.i(TAG, "Copia ${r.nombre}: ${r.bytes} B") }
                        .onFailure { Registro.w(TAG, "Copia periodica fallida", it) }
                } catch (e: Exception) {
                    Registro.w(TAG, "Fallo en el tick de mantenimiento", e)
                }
                // El vigilante del onion, como en la app y el escritorio
                // (fallo 80): hasta ahora el bot no tenia ninguno y podia
                // quedarse horas publicado en cache y sin una sola conexion.
                if (torListo && (System.nanoTime() - ultimaAutoprueba) / 1_000_000 >= VIGILANTE_MILLIS) {
                    ultimaAutoprueba = System.nanoTime()
                    vigilar()
                }
            }
        }, "bot-tick").apply { isDaemon = true; start() }
    }

    /** Una sola autoprueba a la vez: `selfTest` guarda un unico nonce. */
    private val candadoAutoprueba = Any()
    private val vigilante = VigilanteOnion()
    private val reiniciando = java.util.concurrent.atomic.AtomicBoolean(false)

    /** La autoprueba del circuito onion, de una en una, con el resultado como evento. */
    private fun autoprobar(): Boolean {
        val ok = synchronized(candadoAutoprueba) { runCatching { tor.selfTest() }.getOrDefault(false) }
        emitir(JSONObject().put("evento", "tor").put("estado", if (ok) "alcanzable" else "no_responde"))
        return ok
    }

    /**
     * La escalera del vigilante: dos fallidas seguidas, reinicio (que ya
     * rehabilita a los guardianes que arti hubiera deshabilitado para
     * siempre); dos mas tras el reinicio, arranque de cero, sin guardianes ni
     * cache de directorio. En su propio hilo: `start()` bloquea hasta que el
     * bootstrap termina y el tick no puede quedarse esperando.
     */
    private fun vigilar() {
        val accion = vigilante.tras(autoprobar())
        if (accion == VigilanteOnion.Accion.NADA) return
        if (reiniciando.getAndSet(true)) return
        val deCero = accion == VigilanteOnion.Accion.REINICIAR_DE_CERO
        Registro.w(
            TAG,
            if (deCero) "Reiniciando Tor DE CERO: el reinicio anterior no devolvio la autoprueba"
            else "Reiniciando Tor para volver a publicar el servicio onion",
        )
        Thread({
            try {
                torListo = false
                runCatching { tor.stop() }
                if (deCero) tor.pedirArranqueDeCero()
                val estado = runCatching { tor.start() }.getOrNull()
                if (estado is TorStatus.Online) {
                    torListo = true
                    runCatching { canales.arrancarServicios() }
                    runCatching { engine.retryEverythingNow() }
                    emitir(JSONObject().put("evento", "tor").put("estado", "online"))
                    autoprobar()
                } else {
                    emitir(JSONObject().put("evento", "tor").put("estado", "fallo: no volvio tras el reinicio"))
                }
            } finally {
                reiniciando.set(false)
            }
        }, "bot-tor-reinicio").apply { isDaemon = true; start() }
    }

    /** Parada ordenada: primero dejar de escuchar, luego el motor, luego Tor. */
    fun parar() {
        bucle?.interrupt()
        rellenador?.stop()
        ambito.cancel()
        programador.shutdownNow()
        eventos.shutdown()
        runCatching { eventos.awaitTermination(2, TimeUnit.SECONDS) }
        // engine.close() cierra el almacen; parar Tor bloquea hasta que tokio
        // suelta sus hilos, y aqui, sin onDestroy de por medio, se espera.
        runCatching { transporteMalla?.parar() }
        runCatching { cerca?.parar() }
        runCatching { tor.stop() }.onFailure { Registro.w(TAG, "Tor no paro limpio", it) }
        runCatching { engine.close() }.onFailure { Registro.w(TAG, "El motor no cerro limpio", it) }
        // Cero sobre la passphrase y la clave de contenido (lote de endurecimiento, punto 5).
        claves.borrar()
    }

    val estadoTor: String
        get() = when (val s = tor.status.value) {
            is TorStatus.Online -> "online"
            is TorStatus.Bootstrapping -> "arrancando"
            is TorStatus.Stopped -> "parado"
            is TorStatus.Unavailable -> "sin_biblioteca_nativa"
            is TorStatus.Failed -> "fallo: ${s.reason}"
        }

    companion object {
        const val BASE = "privchat.db"
        const val TICK_MILLIS = 30_000L

        /** Cada cuanto se comprueba que el onion sigue respondiendo: como la app y el escritorio. */
        const val VIGILANTE_MILLIS = 20 * 60 * 1000L
        const val RETENCION_POR_DEFECTO = 7 * 24 * 3600
        const val RETENCION_MAXIMA = 30 * 24 * 3600
        private const val AJUSTE_PUBLICA = "bot.invitacion.publica."

        /** Los alias de sellado, los mismos que la app (PrivChatServices.KEY_ALIASES). */
        private val ALIAS_IDENTIDAD = "privchat_identity_master_v1"
        private val ALIAS_PREKEYS = "privchat_prekeys_master_v1"
        private val ALIAS_DB = "privchat_db_master_v1"

        /** Lo que hay que copiar para restaurar el bot: lo sellado y la base. Nada de Tor ni de la API. */
        val FICHEROS_COPIA = listOf(
            SelladoPassphrase.FICHERO, "db_key.bin", "identity.bin", "prekeys.bin", "tor_hsid.bin", BASE,
        )
        val DIRECTORIOS_COPIA = listOf("canales", "attachments")

        /**
         * Inicializa un bot nuevo en [dir]: sello, material de clave,
         * identidad y prekeys (sin Tor). Devuelve la identidad creada.
         */
        fun inicializar(dir: File, passphrase: CharArray, memoriaKib: Int): IdentityKeyPair {
            require(!SelladoPassphrase.existe(dir)) { "Ya hay un bot en $dir" }
            val sellado = SelladoPassphrase.crear(dir, passphrase, memoriaKib)
            val claves = DatabaseKey(dir, sellado).derive(null)
            val identidad = IdentityStore(dir, sellado, contentKey = claves.contentKey).loadOrCreate()
            PrekeyStore(dir, sellado, contentKey = claves.contentKey).loadOrCreate(identidad)
            // La base se crea al abrirla: asi `init` deja el esquema hecho y
            // el primer `run` no paga nada.
            SecureStorage(AlmacenJdbc.abrir(File(dir, BASE).absolutePath, claves.databasePassphrase)).close()
            return identidad
        }

        /**
         * Cambia la passphrase: re-sella los tres blobs que dependen de ella
         * (`db_key.bin`, y la capa interior de `identity.bin` y `prekeys.bin`)
         * y escribe el sello nuevo AL FINAL, cuando todo lo demas ya esta con
         * la clave nueva. La base y los adjuntos no se tocan: sus claves
         * derivan del secreto de dispositivo, no de la passphrase (§5.2).
         */
        fun cambiarPassphrase(dir: File, vieja: CharArray, nueva: CharArray) {
            val viejo = SelladoPassphrase.abrir(dir, vieja)
            val claves = DatabaseKey(dir, viejo).derive(null)
            val temporal = File(dir, "cambio-passphrase")
            temporal.mkdirs()
            val nuevo = SelladoPassphrase.crear(temporal, nueva, viejo.memoriaKib)

            fun resellar(nombre: String, alias: String, conContenido: Boolean) {
                val f = File(dir, nombre)
                if (!f.exists()) return
                val bytes = f.readBytes()
                val interior = if (conContenido) ContentVault.unwrap(claves.contentKey, bytes) else bytes
                val claro = viejo.abrir(alias, interior)
                val resellado = nuevo.sellar(alias, claro)
                val salida = if (conContenido) ContentVault.wrap(claves.contentKey, resellado) else resellado
                val tmp = File(dir, "$nombre.tmp")
                tmp.writeBytes(salida)
                if (!tmp.renameTo(f)) {
                    f.writeBytes(salida)
                    tmp.delete()
                }
            }
            resellar("db_key.bin", ALIAS_DB, conContenido = false)
            resellar("identity.bin", ALIAS_IDENTIDAD, conContenido = true)
            resellar("prekeys.bin", ALIAS_PREKEYS, conContenido = true)
            // Y el sello, lo ultimo: hasta aqui, la vieja seguia abriendo
            // el sello y ya no abria los blobs; a partir de aqui, al reves.
            val selloNuevo = File(temporal, SelladoPassphrase.FICHERO).readBytes()
            File(dir, SelladoPassphrase.FICHERO).writeBytes(selloNuevo)
            SecureDelete.wipeDirectory(temporal)
        }

        /**
         * El borrado total, en el orden de implementacion.md §4.13: el sello
         * primero (desde ese instante todo lo sellado es ruido), despues la
         * sobrescritura de todo lo demas.
         */
        fun destruir(dir: File) {
            SelladoPassphrase.destruirTodo(dir)
            for (nombre in FICHEROS_COPIA + listOf("db_key.bin.tmp", "identity.bin.tmp", "prekeys.bin.tmp", "$BASE-wal", "$BASE-shm", "$BASE-journal", "api.token", "puentes.txt")) {
                SecureDelete.wipe(File(dir, nombre))
            }
            for (nombre in DIRECTORIOS_COPIA + listOf("tor_state", "tor_cache", "cambio-passphrase")) {
                SecureDelete.wipeDirectory(File(dir, nombre))
            }
            File(dir, "api.sock").delete()
        }

        /** El id de una invitacion a partir de su texto (lo que `createInvitation` no devuelve). */
        fun inviteIdDe(texto: String): String = Invitation.decode(texto).inviteId
    }
}
