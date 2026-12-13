package es.secureaudit.privchat.demonio

import es.secureaudit.p2pmsg.storage.SelladoPassphrase
import es.secureaudit.p2pmsg.Registro
import es.secureaudit.p2pmsg.SumideroConsola
import es.secureaudit.p2pmsg.transport.ArtiNative
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.security.Security
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.system.exitProcess

/**
 * `privchat-bot`: el demonio (`run`) y su cliente de linea de ordenes, que es
 * un cliente fino de la API local (docs/diseno-bots.md §7.6), mas las
 * ordenes que trabajan sin demonio y con la passphrase en la mano: `init`,
 * `passphrase cambiar`, `copia-seguridad`, `restaurar`, `destruir`.
 */
object Cli {

    const val VERSION = "2.36.1"

    private val AYUDA = """privchat-bot — un nodo PrivChat sin pantalla (docs/diseno-bots.md)

Uso: privchat-bot [opciones] <orden> [argumentos]

Opciones:
  --datos DIR          directorio del bot (por defecto ./privchat-bot o ${'$'}PRIVCHAT_BOT_DATOS)
  --credencial FICHERO passphrase en un fichero 0600 (si no, ${'$'}CREDENTIALS_DIRECTORY/passphrase o la consola)
  --verboso            registro detallado, incluidos los de arti (nunca en produccion)
  --api-tcp PUERTO     ademas del socket Unix, API en 127.0.0.1:PUERTO con token (api.token)
  --socket RUTA        ruta del socket de la API (por defecto DIR/api.sock)
  --retencion-dias N   dias que vive un mensaje entrante sin confirmar (7; maximo 30)
  --sin-relleno        apaga el trafico de relleno (encendido por defecto, como en la app)
  --max-contactos N    tope de contactos que aceptan las invitaciones publicas (1000)
  --api-grupo GRUPO    el socket tambien lo abre ese grupo del sistema (0660 en vez de 0600)
  --buzon              hace de Buzón de su dueño en la red local de casa (docs/diseno-buzon.md)
  --bluetooth          con --buzon, también por Bluetooth LE (solo Linux, BlueZ): anuncia a la calle que hay un PrivChat
  --buzon-tope MB      con --buzon, cuánto disco puede ocupar lo guardado (por defecto el menor de 2 GB y el 20 % del libre)
  --malla PUERTO       la malla LoRa (docs/diseno-meshtastic.md): un nodo Meshtastic por USB (/dev/ttyACM0, COM4) o por TCP (host:4403);
                       los textos salen por radio cuando Tor no entrega
  --copia-carpeta DIR  la copia de seguridad periodica (docs/diseno-copia-periodica.md) en esa carpeta, si algo cambio
  --copia-cada-horas N cada cuantas horas (24 por defecto; 168 = semanal)

Sin demonio (piden la passphrase):
  init [--memoria-kib N] [--passphrase-generada]   crea el bot: sello, identidad, prekeys, base
  passphrase cambiar                               re-sella con otra passphrase
  copia-seguridad DESTINO.zip                      lo sellado y la base (nunca clonar: solo restaurar)
  restaurar ORIGEN.zip                             a un directorio de datos vacio
  copia frase                                      genera la frase de copia (13 palabras) y guarda la mitad publica; el bot no puede abrir sus copias
  copia hacer DIR                                  una copia ahora en DIR (cifrada a la frase; sin efimeros ni peer de prueba)
  copia probar DIR                                 abre la ultima copia de DIR con la frase y comprueba que esta entera
  restaurar-copia FICHERO                          a un directorio de datos vacio, con una passphrase nueva (pide la frase y el PIN de origen si lo habia)
  destruir --si                                    borrado total, irreversible

Demonio:
  run                                              arranca y se queda

Cliente (hablan con el demonio por el socket):
  estado
  invitacion crear ETIQUETA [--publica] [--png FICHERO] [--enlace [--idioma es|en|ru|zh]] | listar | revocar ID | borrar ID
  contacto listar | anadir INVITACION NOMBRE | renombrar PEER NOMBRE | borrar PEER
  verificacion codigo [--png FICHERO] | comprobar PEER CODIGO
  mensaje enviar PEER TEXTO | estado ID | confirmar ID | escuchar [--reponer]
  adjunto enviar PEER FICHERO | leer ID DESTINO
  canal crear NOMBRE [DESCRIPCION] | listar | publicar ID TEXTO | publicar-foto ID FICHERO [PIE]
        invitacion ID [--png FICHERO] | recortar ID N | borrar ID
  buzon invitar | estado                           emparejar el Buzón con su dueño (el texto se pega en el teléfono), y qué guarda
  api OP [JSON]                                    una operacion cruda, para programas
"""

    class Opciones(
        var datos: File = File(System.getenv("PRIVCHAT_BOT_DATOS") ?: "privchat-bot"),
        var credencial: File? = null,
        var verboso: Boolean = false,
        var apiTcp: Int? = null,
        var socket: File? = null,
        var retencionDias: Int = 7,
        var relleno: Boolean = true,
        var maxContactos: Int = 1000,
        var apiGrupo: String? = null,
        var buzon: Boolean = false,
        var bluetooth: Boolean = false,
        var buzonTopeMb: Int = 0,
        var malla: String? = null,
        /** La copia periodica (docs/diseno-copia-periodica.md): la carpeta y cada cuantas horas (0 = las de los ajustes). */
        var copiaCarpeta: File? = null,
        var copiaCadaHoras: Int = 0,
    ) {
        val socketReal: File get() = socket ?: File(datos, "api.sock")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        // BouncyCastle en la posicion 1 de JCA, como la app: el codigo del
        // nucleo se escribio contra BC (fallo 1 de implementacion.md) y un
        // proveedor distinto se comporta distinto justo en los bordes.
        Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
        Security.insertProviderAt(BouncyCastleProvider(), 1)

        val resto = ArrayList<String>()
        val op = Opciones()
        var i = 0
        while (i < args.size) {
            when (val a = args[i]) {
                "--datos" -> op.datos = File(args.getOrNull(++i) ?: fallo("--datos necesita un directorio"))
                "--credencial" -> op.credencial = File(args.getOrNull(++i) ?: fallo("--credencial necesita un fichero"))
                "--verboso" -> op.verboso = true
                "--api-tcp" -> op.apiTcp = args.getOrNull(++i)?.toIntOrNull() ?: fallo("--api-tcp necesita un puerto")
                "--socket" -> op.socket = File(args.getOrNull(++i) ?: fallo("--socket necesita una ruta"))
                "--retencion-dias" -> op.retencionDias = args.getOrNull(++i)?.toIntOrNull()?.coerceIn(1, 30) ?: fallo("--retencion-dias necesita un numero")
                "--sin-relleno" -> op.relleno = false
                "--max-contactos" -> op.maxContactos = args.getOrNull(++i)?.toIntOrNull()?.coerceAtLeast(0) ?: fallo("--max-contactos necesita un numero")
                "--api-grupo" -> op.apiGrupo = args.getOrNull(++i) ?: fallo("--api-grupo necesita un grupo")
                "--buzon" -> op.buzon = true
                "--bluetooth" -> op.bluetooth = true
                "--buzon-tope" -> op.buzonTopeMb = args.getOrNull(++i)?.toIntOrNull()?.coerceAtLeast(0) ?: fallo("--buzon-tope necesita un numero de MB")
                "--malla" -> op.malla = args.getOrNull(++i) ?: fallo("--malla necesita un puerto (/dev/ttyACM0, COM4) o host:puerto")
                "--copia-carpeta" -> op.copiaCarpeta = File(args.getOrNull(++i) ?: fallo("--copia-carpeta necesita un directorio"))
                "--copia-cada-horas" -> op.copiaCadaHoras = args.getOrNull(++i)?.toIntOrNull()?.coerceIn(1, 24 * 30) ?: fallo("--copia-cada-horas necesita un numero de horas")
                "-h", "--help", "ayuda" -> { println(AYUDA); return }
                else -> resto.add(a)
            }
            i++
        }
        Registro.sumidero = SumideroConsola(if (op.verboso) Registro.Nivel.INFO else Registro.Nivel.AVISO)
        if (resto.isEmpty()) { println(AYUDA); return }

        try {
            when (resto[0]) {
                "init" -> init(op, resto.drop(1))
                "run" -> run(op)
                "passphrase" -> passphrase(op, resto.drop(1))
                "copia-seguridad" -> copiaSeguridad(op, resto.getOrNull(1) ?: fallo("copia-seguridad DESTINO.zip"))
                "restaurar" -> restaurar(op, resto.getOrNull(1) ?: fallo("restaurar ORIGEN.zip"))
                "copia" -> copia(op, resto.drop(1))
                "restaurar-copia" -> restaurarCopia(op, resto.getOrNull(1) ?: fallo("restaurar-copia FICHERO"))
                "destruir" -> destruir(op, resto.drop(1))
                else -> cliente(op, resto)
            }
        } catch (e: SelladoPassphrase.PassphraseIncorrecta) {
            fallo("passphrase incorrecta")
        } catch (e: SelladoPassphrase.SelloAusente) {
            fallo("no hay ningun bot en ${op.datos}: usa `init`")
        } catch (e: IllegalArgumentException) {
            fallo(e.message ?: e.toString())
        }
    }

    private fun fallo(msg: String, codigo: Int = 2): Nothing {
        System.err.println("privchat-bot: $msg")
        exitProcess(codigo)
    }

    // ---------------- Sin demonio ----------------

    private fun init(op: Opciones, args: List<String>) {
        var memoriaKib = SelladoPassphrase.MEMORIA_KIB_SERVIDOR
        var generada = false
        var j = 0
        while (j < args.size) {
            when (args[j]) {
                "--memoria-kib" -> memoriaKib = args.getOrNull(++j)?.toIntOrNull() ?: fallo("--memoria-kib N")
                "--passphrase-generada" -> generada = true
                else -> fallo("init no entiende ${args[j]}")
            }
            j++
        }
        if (SelladoPassphrase.existe(op.datos)) fallo("ya hay un bot en ${op.datos}")
        val passphrase: CharArray = when {
            op.credencial != null -> Passphrase.obtener(op.credencial)
            generada -> Passphrase.generar().also {
                println("Passphrase generada (guardala: no se vuelve a enseñar y no hay forma de recuperarla):")
                println("  $it")
            }.toCharArray()
            else -> Passphrase.pedirNueva()
        }
        if (passphrase.size < SelladoPassphrase.MINIMO_CARACTERES) {
            fallo("la passphrase debe tener al menos ${SelladoPassphrase.MINIMO_CARACTERES} caracteres (sin Keystore, es toda la defensa: docs/diseno-bots.md §5.2)")
        }
        op.datos.mkdirs()
        runCatching { Files.setPosixFilePermissions(op.datos.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")) }
        val identidad = ServiciosBot.inicializar(op.datos, passphrase, memoriaKib)
        println("Bot creado en ${op.datos.absolutePath}")
        println("  peer_id: ${identidad.peerId}")
        println("  huella:  ${identidad.publicBundle().fingerprint()}")
        println("La direccion onion aparece en `estado` tras el primer `run` con Tor en linea.")
    }

    // ---------------- Copia de seguridad periodica (docs/diseno-copia-periodica.md) ----------------

    private fun leerLinea(aviso: String): String {
        val consola = System.console()
        if (consola != null) return consola.readLine(aviso) ?: ""
        print(aviso)
        return readLine() ?: ""
    }

    private fun copia(op: Opciones, args: List<String>) {
        if (!SelladoPassphrase.existe(op.datos)) fallo("no hay ningun bot en ${op.datos}")
        val bot = ServiciosBot(op.datos, Passphrase.obtener(op.credencial), versionApp = VERSION)
        try {
            when (args.getOrNull(0)) {
                "frase" -> {
                    val (frase, privada) = es.secureaudit.p2pmsg.storage.Copia.generar(es.secureaudit.p2pmsg.storage.Copia.medirParametros())
                    bot.copia.ajustes.publica = privada.publica
                    privada.borrar()
                    bot.copia.ajustes.configuradaEn = System.currentTimeMillis() / 1000
                    println("Frase de copia (13 palabras):")
                    println()
                    frase.split(" ").forEachIndexed { i, p -> println("  ${i + 1}. $p") }
                    println()
                    println("Apuntala y guardala aparte de este equipo. Es lo unico que abre las copias: el bot solo conserva")
                    println("la mitad publica (huella ${bot.copia.ajustes.publica!!.huella()}), que cifra y no abre. Si se pierde, no hay recuperacion.")
                }
                "hacer" -> {
                    val carpeta = File(args.getOrNull(1) ?: fallo("copia hacer DIR"))
                    carpeta.mkdirs()
                    if (!bot.copia.ajustes.configurada) fallo("primero `copia frase`")
                    bot.copia.ajustes.carpeta = carpeta.absolutePath
                    bot.copia.ajustes.carpetaNombre = carpeta.name
                    when (val r = bot.copia.hacer(es.secureaudit.privchat.copia.DestinoCarpeta(carpeta), forzar = true)) {
                        is es.secureaudit.privchat.copia.ResultadoCopia.Hecha ->
                            println("Copia ${r.nombre} en ${carpeta.absolutePath}: ${r.bytes} B, ${r.adjuntos} adjuntos (${r.excluidos} fuera, ${r.bytesExcluidos} B), ${r.ms} ms")
                        es.secureaudit.privchat.copia.ResultadoCopia.SinDireccionAun -> fallo("el bot aun no tiene direccion onion: arrancalo con red una vez")
                        is es.secureaudit.privchat.copia.ResultadoCopia.Fallo -> fallo("la copia fallo: ${r.error.message}")
                        else -> fallo("no se hizo la copia: $r")
                    }
                }
                "probar" -> {
                    val carpeta = File(args.getOrNull(1) ?: fallo("copia probar DIR"))
                    val frase = leerLinea("Frase de copia (13 palabras): ")
                    val c = bot.copia.probar(es.secureaudit.privchat.copia.DestinoCarpeta(carpeta), frase)
                    println("La copia ${c.nombre} del ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(java.util.Date(c.fechaSegundos * 1000))} abre y esta entera: ${c.ficheros} ficheros, ${c.bytes} B.")
                }
                else -> fallo("copia frase | copia hacer DIR | copia probar DIR")
            }
        } catch (e: es.secureaudit.p2pmsg.storage.Copia.FraseIncorrecta) {
            fallo("esa frase no abre esta copia")
        } catch (e: es.secureaudit.p2pmsg.storage.Copia.FraseMalFormada) {
            fallo("una frase de copia son 13 palabras de la lista")
        } finally {
            runCatching { bot.parar() }
        }
    }

    /**
     * Restaura una copia periodica (de cualquier plataforma) en un directorio
     * de datos vacio, con una passphrase nueva para el bot. Al arrancar, el
     * motor entra en modo restaurado: cuarentena, revocacion, prekeys rotadas,
     * canales propios cortados (docs/diseno-copia-periodica.md §5.1).
     */
    private fun restaurarCopia(op: Opciones, origen: String) {
        val fichero = File(origen)
        if (!fichero.isFile) fallo("no existe $origen")
        if (op.datos.exists() && (op.datos.listFiles()?.isNotEmpty() == true)) fallo("${op.datos} no esta vacio: restaurar exige un directorio vacio")
        val frase = leerLinea("Frase de copia (13 palabras): ")
        val vista = try {
            fichero.inputStream().use { es.secureaudit.privchat.copia.Restaurador.mirar(it, frase) }
        } catch (e: es.secureaudit.p2pmsg.storage.Copia.FraseIncorrecta) {
            fallo("esa frase no abre esta copia")
        } catch (e: es.secureaudit.p2pmsg.storage.Copia.FraseMalFormada) {
            fallo("una frase de copia son 13 palabras de la lista")
        }
        val m = vista.manifiesto
        println("Copia del ${java.text.SimpleDateFormat("yyyy-MM-dd").format(java.util.Date(m.fechaSegundos * 1000))}, de PrivChat ${m.versionApp} en ${m.plataforma}: identidad ${m.peerId.take(8)}, ${m.recuento.contactos} contactos, ${m.recuento.mensajes} mensajes, ${m.recuento.adjuntos} adjuntos (${m.adjuntosExcluidos} fuera).")
        println("AVISO: el aparato de origen tiene que haber dejado de existir. Dos aparatos con la misma identidad se rompen la conversacion a sus contactos.")
        val pin = if (m.conPin) leerLinea("PIN del aparato de origen: ") else null
        val nueva = op.credencial?.let { Passphrase.obtener(it, "Passphrase nueva del bot: ") } ?: Passphrase.pedirNueva()
        if (nueva.size < SelladoPassphrase.MINIMO_CARACTERES) fallo("la passphrase nueva debe tener al menos ${SelladoPassphrase.MINIMO_CARACTERES} caracteres")
        op.datos.mkdirs()
        val temporal = File(op.datos, "copia_tmp")
        try {
            val manifiesto = fichero.inputStream().use { es.secureaudit.privchat.copia.Restaurador.extraer(it, frase, temporal) }
            val sellado = SelladoPassphrase.crear(op.datos, nueva, SelladoPassphrase.MEMORIA_KIB_SERVIDOR)
            es.secureaudit.privchat.copia.ColocadorDeDirectorio.colocar(op.datos, temporal, manifiesto, sellado, pin) { ruta, pass -> es.secureaudit.p2pmsg.storage.AlmacenJdbc.abrir(ruta, pass) }
            // El bot no tiene modo PIN: lo protege la passphrase nueva del sello.
            if (pin != null) es.secureaudit.privchat.copia.ColocadorDeDirectorio.quitarPinTrasColocar(op.datos, sellado, pin) { ruta, pass -> es.secureaudit.p2pmsg.storage.AlmacenJdbc.abrir(ruta, pass) }
        } catch (e: Throwable) {
            es.secureaudit.privchat.copia.ColocadorDeDirectorio.deshacer(op.datos)
            SelladoPassphrase.destruirTodo(op.datos)
            throw e
        } finally {
            es.secureaudit.privchat.copia.Restaurador.triturar(temporal)
            java.util.Arrays.fill(nueva, ' ')
        }
        println("Restaurado en ${op.datos.absolutePath}. Al arrancar, el bot rehace las sesiones que puede y toca a los demas; sus canales propios cortan y necesitan invitacion nueva.")
    }

    private fun passphrase(op: Opciones, args: List<String>) {
        if (args.firstOrNull() != "cambiar") fallo("passphrase cambiar")
        val vieja = Passphrase.obtener(op.credencial, "Passphrase actual: ")
        val nueva = Passphrase.pedirNueva()
        if (nueva.size < SelladoPassphrase.MINIMO_CARACTERES) fallo("la passphrase nueva debe tener al menos ${SelladoPassphrase.MINIMO_CARACTERES} caracteres")
        ServiciosBot.cambiarPassphrase(op.datos, vieja, nueva)
        println("Passphrase cambiada. Si el bot corre como servicio, actualiza su credencial y reinicialo.")
    }

    private fun copiaSeguridad(op: Opciones, destino: String) {
        if (!SelladoPassphrase.existe(op.datos)) fallo("no hay ningun bot en ${op.datos}")
        val zip = File(destino)
        ZipOutputStream(zip.outputStream()).use { z ->
            fun meter(f: File, nombre: String) {
                z.putNextEntry(ZipEntry(nombre))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
            for (n in ServiciosBot.FICHEROS_COPIA) File(op.datos, n).takeIf { it.isFile }?.let { meter(it, n) }
            for (d in ServiciosBot.DIRECTORIOS_COPIA) {
                File(op.datos, d).listFiles()?.filter { it.isFile }?.forEach { meter(it, "$d/${it.name}") }
            }
        }
        println("Copia en ${zip.absolutePath}: lo sellado y la base, nada de Tor ni de la API.")
        println("AVISO: una copia es para RESTAURAR, nunca para clonar. Dos nodos con la misma identidad")
        println("son dos ratchets divergiendo sobre las mismas sesiones y dos onions peleando por los HSDir.")
    }

    private fun restaurar(op: Opciones, origen: String) {
        val zip = File(origen)
        if (!zip.isFile) fallo("no existe $origen")
        if (op.datos.exists() && (op.datos.listFiles()?.isNotEmpty() == true)) fallo("${op.datos} no esta vacio: restaurar exige un directorio vacio")
        op.datos.mkdirs()
        val base = op.datos.canonicalFile
        ZipInputStream(zip.inputStream()).use { z ->
            var e = z.nextEntry
            while (e != null) {
                val f = File(base, e.name).canonicalFile
                if (!f.path.startsWith(base.path)) fallo("entrada fuera del directorio: ${e.name}")
                f.parentFile.mkdirs()
                f.outputStream().use { z.copyTo(it) }
                e = z.nextEntry
            }
        }
        println("Restaurado en ${op.datos.absolutePath}. Comprueba que el original ya NO corre antes de arrancar este.")
    }

    private fun destruir(op: Opciones, args: List<String>) {
        if (args.firstOrNull() != "--si") fallo("destruir es irreversible: repite con `destruir --si`")
        ServiciosBot.destruir(op.datos)
        println("Bot destruido: el sello se trituro primero; lo demas es ruido y se sobrescribio.")
    }

    // ---------------- Demonio ----------------

    private fun run(op: Opciones) {
        if (!SelladoPassphrase.existe(op.datos)) fallo("no hay ningun bot en ${op.datos}: usa `init`")
        if (!ArtiNative.load()) {
            fallo("no se encuentra libprivchat_arti (java.library.path=${System.getProperty("java.library.path")}). Ver README.")
        }
        val passphrase = Passphrase.obtener(op.credencial)
        val bot = try {
            ServiciosBot(
                dir = op.datos,
                passphrase = passphrase,
                verboso = op.verboso,
                retencionSegundos = (op.retencionDias * 86400).coerceAtMost(ServiciosBot.RETENCION_MAXIMA),
                maxContactos = op.maxContactos,
                relleno = op.relleno,
                modoBuzon = op.buzon,
                bluetooth = op.buzon && op.bluetooth,
                topeBuzonMb = op.buzonTopeMb,
                malla = op.malla,
                versionApp = VERSION,
            )
        } catch (e: es.secureaudit.p2pmsg.storage.IdentidadDeVersionAnterior) {
            // Un nodo sin pantalla no archiva ni se despide: regenerar a
            // espaldas del operador dejaria sin aviso las invitaciones que
            // haya publicado (docs/diseno-firmas-postcuanticas.md §6.5).
            fallo(
                "los datos de ${op.datos} son de PrivChat 1.x y esa identidad ya no vale en la 2.0: " +
                    "mueve o borra ese directorio, vuelve a arrancar (se creara una identidad nueva) " +
                    "y reparte las invitaciones nuevas del bot y de sus canales",
                codigo = 3,
            )
        }
        java.util.Arrays.fill(passphrase, ' ')
        // La copia periodica (docs/diseno-copia-periodica.md §4.2): con carpeta, en el tick.
        op.copiaCarpeta?.let { carpeta ->
            carpeta.mkdirs()
            bot.carpetaCopia = carpeta
            bot.copia.ajustes.carpeta = carpeta.absolutePath
            bot.copia.ajustes.carpetaNombre = carpeta.name
            if (op.copiaCadaHoras > 0) bot.copia.ajustes.frecuenciaHoras = op.copiaCadaHoras
            if (!bot.copia.ajustes.configurada) System.err.println("AVISO: --copia-carpeta sin frase de copia: ejecuta antes `privchat-bot copia frase`")
        }
        val operaciones = Operaciones(bot, VERSION)
        val api = ApiLocal(
            despacho = { o, p, c -> operaciones.ejecutar(o, p, c) },
            socket = op.socketReal.toPath(),
            tcpPuerto = op.apiTcp,
            ficheroToken = File(op.datos, "api.token"),
            grupo = op.apiGrupo,
        )
        bot.alEvento = { api.emitir(it) }
        val fin = CountDownLatch(1)
        Runtime.getRuntime().addShutdownHook(Thread {
            Registro.i("Bot", "Parando…")
            runCatching { api.parar() }
            runCatching { bot.parar() }
            fin.countDown()
        })
        bot.arrancar()
        api.arrancar()
        System.err.println("privchat-bot ${VERSION}: peer ${bot.identity.peerId.take(8)}…, API en ${op.socketReal}. Tor arrancando.")
        fin.await()
    }

    // ---------------- Cliente ----------------

    private fun cliente(op: Opciones, args: List<String>) {
        val (peticion, tras) = construir(args)
        conectar(op).use { c ->
            val r = c.llamar(peticion)
            tras(r, c)
        }
    }

    /** Traduce la orden a la peticion JSON y a que hacer con la respuesta. */
    private fun construir(a: List<String>): Pair<JSONObject, (JSONObject, Conexion) -> Unit> {
        fun arg(n: Int, que: String) = a.getOrNull(n) ?: fallo("falta $que")
        val p = JSONObject()
        var tras: (JSONObject, Conexion) -> Unit = { r, _ -> println(r.toString(2)) }
        when (a[0]) {
            "estado" -> p.put("op", "estado")
            "buzon" -> when (arg(1, "invitar|estado")) {
                // Sin --png: la invitación del Buzón (~9 KB) no cabe en un QR (fallo 88) y
                // «Mi Buzón» se empareja pegando el texto.
                "invitar" -> { p.put("op", "buzon.invitacion")
                    tras = { r, _ -> comprobar(r); println(r.getString("texto"))
                        System.err.println("Añádela en tu teléfono (Ajustes > Mi Buzón). Quien llegue por ella es el dueño de este Buzón.") } }
                "estado" -> p.put("op", "buzon.estado")
                else -> fallo("buzon invitar | estado")
            }
            "api" -> {
                p.put("op", arg(1, "OP"))
                a.getOrNull(2)?.let { j -> val extra = JSONObject(j); for (k in extra.keys()) p.put(k, extra.get(k)) }
            }
            "invitacion" -> when (arg(1, "crear|listar|revocar|borrar")) {
                "crear" -> { p.put("op", "invitacion.crear").put("etiqueta", arg(2, "ETIQUETA")).put("publica", a.contains("--publica")).put("qr", a.contains("--png"))
                    // --idioma XX: la página /i de la web que verá quien abra el enlace sin la app (sin él, inglés).
                    a.indexOf("--idioma").takeIf { it >= 0 }?.let { p.put("idioma", arg(it + 1, "IDIOMA tras --idioma")) }
                    // --enlace (docs/diseno-enlace-invitacion.md): el enlace en vez del texto pegable.
                    tras = { r, _ -> comprobar(r); println(if (a.contains("--enlace")) r.getString("enlace") else r.getString("texto")); guardarPng(a, r); if (r.optBoolean("publica")) System.err.println("Invitacion PUBLICA: multiuso y sin prekeys de un uso. El coste esta en docs/diseno-bots.md §8.3.") } }
                "listar" -> p.put("op", "invitacion.listar")
                "revocar" -> p.put("op", "invitacion.revocar").put("invite_id", arg(2, "ID"))
                "borrar" -> p.put("op", "invitacion.borrar").put("invite_id", arg(2, "ID"))
                else -> fallo("invitacion crear|listar|revocar|borrar")
            }
            "contacto" -> when (arg(1, "listar|anadir|renombrar|borrar")) {
                "listar" -> p.put("op", "contacto.listar")
                "anadir" -> p.put("op", "contacto.anadir").put("invitacion", arg(2, "INVITACION")).put("nombre", a.getOrNull(3) ?: "")
                "renombrar" -> p.put("op", "contacto.renombrar").put("peer_id", arg(2, "PEER")).put("nombre", arg(3, "NOMBRE"))
                "borrar" -> p.put("op", "contacto.borrar").put("peer_id", arg(2, "PEER"))
                else -> fallo("contacto listar|anadir|renombrar|borrar")
            }
            "verificacion" -> when (arg(1, "codigo|comprobar")) {
                "codigo" -> { p.put("op", "verificacion.codigo"); tras = { r, _ -> comprobar(r); println(r.getString("texto")); guardarPng(a, r) } }
                "comprobar" -> p.put("op", "verificacion.comprobar").put("peer_id", arg(2, "PEER")).put("codigo", arg(3, "CODIGO"))
                else -> fallo("verificacion codigo|comprobar")
            }
            "mensaje" -> when (arg(1, "enviar|estado|confirmar|escuchar")) {
                "enviar" -> p.put("op", "mensaje.enviar").put("peer_id", arg(2, "PEER")).put("texto", a.drop(3).joinToString(" ").ifBlank { fallo("falta TEXTO") })
                "estado" -> p.put("op", "mensaje.estado").put("msg_id", arg(2, "ID"))
                "confirmar" -> p.put("op", "mensaje.confirmar").put("msg_id", arg(2, "ID"))
                "escuchar" -> {
                    p.put("op", "suscribir").put("reponer", a.contains("--reponer"))
                    tras = { r, c ->
                        comprobar(r)
                        System.err.println("Escuchando (Ctrl+C para salir)…")
                        // Los repuestos vienen en la respuesta; los nuevos, por lineas.
                        // flush tras cada linea: con la salida redirigida a un fichero
                        // o una tuberia, System.out no la suelta sola y el programa del
                        // operador esperaria eventos que ya estan en un buffer.
                        val repuestos = r.optJSONArray("eventos")
                        if (repuestos != null) for (i in 0 until repuestos.length()) { println(repuestos.get(i).toString()); System.out.flush() }
                        while (true) { println(c.leer() ?: break); System.out.flush() }
                    }
                }
                else -> fallo("mensaje enviar|estado|confirmar|escuchar")
            }
            "adjunto" -> when (arg(1, "enviar|leer")) {
                "enviar" -> { val f = File(arg(3, "FICHERO")); p.put("op", "adjunto.enviar").put("peer_id", arg(2, "PEER")).put("nombre", f.name).put("ruta", f.absolutePath) }
                "leer" -> { p.put("op", "adjunto.leer").put("msg_id", arg(2, "ID")); val destino = File(arg(3, "DESTINO"))
                    tras = { r, _ -> comprobar(r); destino.writeBytes(Base64.getDecoder().decode(r.getString("base64"))); println("${r.getString("nombre")} -> ${destino.absolutePath}") } }
                else -> fallo("adjunto enviar|leer")
            }
            "canal" -> when (arg(1, "crear|listar|publicar|publicar-foto|invitacion|recortar|borrar")) {
                "crear" -> p.put("op", "canal.crear").put("nombre", arg(2, "NOMBRE")).put("descripcion", a.drop(3).joinToString(" "))
                "listar" -> p.put("op", "canal.listar")
                "publicar" -> p.put("op", "canal.publicar").put("canal_id", arg(2, "ID")).put("texto", a.drop(3).joinToString(" ").ifBlank { fallo("falta TEXTO") })
                "publicar-foto" -> p.put("op", "canal.publicar_foto").put("canal_id", arg(2, "ID")).put("ruta", File(arg(3, "FICHERO")).absolutePath).put("pie", a.drop(4).filter { !it.startsWith("--") }.joinToString(" "))
                "invitacion" -> { p.put("op", "canal.invitacion").put("canal_id", arg(2, "ID")); tras = { r, _ -> comprobar(r); println(r.getString("texto")); guardarPng(a, r) } }
                "recortar" -> p.put("op", "canal.recortar").put("canal_id", arg(2, "ID")).put("conservar", arg(3, "N").toIntOrNull() ?: fallo("N debe ser un numero"))
                "borrar" -> p.put("op", "canal.borrar").put("canal_id", arg(2, "ID"))
                else -> fallo("canal crear|listar|publicar|publicar-foto|invitacion|recortar|borrar")
            }
            else -> fallo("orden desconocida: ${a[0]} (prueba --help)")
        }
        p.put("id", 1)
        return p to tras
    }

    private fun comprobar(r: JSONObject) {
        if (!r.optBoolean("ok", false)) fallo("${r.optString("error", "error")}${r.optString("detalle", "").let { if (it.isEmpty()) "" else ": $it" }}")
    }

    private fun guardarPng(a: List<String>, r: JSONObject) {
        val i = a.indexOf("--png")
        if (i < 0) return
        val f = File(a.getOrNull(i + 1) ?: fallo("--png necesita un fichero"))
        f.writeBytes(Base64.getDecoder().decode(r.getString("qr_png")))
        System.err.println("QR en ${f.absolutePath}")
    }

    class Conexion(private val canal: SocketChannel) : AutoCloseable {
        private val salida = Channels.newOutputStream(canal)
        private val entrada = Channels.newInputStream(canal).bufferedReader(Charsets.UTF_8)
        fun llamar(p: JSONObject): JSONObject {
            salida.write((p.toString() + "\n").toByteArray(Charsets.UTF_8))
            salida.flush()
            return JSONObject(leer() ?: fallo("el demonio cerro la conexion"))
        }
        fun leer(): String? = entrada.readLine()
        override fun close() = canal.close()
    }

    private fun conectar(op: Opciones): Conexion {
        val tcp = op.apiTcp
        val canal = if (tcp != null) {
            SocketChannel.open(InetSocketAddress("127.0.0.1", tcp)).also { ch ->
                val token = File(op.datos, "api.token").takeIf { it.isFile }?.readText()?.trim() ?: fallo("sin api.token en ${op.datos}")
                val s = Channels.newOutputStream(ch)
                s.write((JSONObject().put("token", token).toString() + "\n").toByteArray()); s.flush()
            }
        } else {
            val ruta = op.socketReal
            if (!ruta.exists()) fallo("el demonio no esta escuchando en $ruta (¿esta en marcha `run`?)")
            SocketChannel.open(UnixDomainSocketAddress.of(ruta.toPath()))
        }
        return Conexion(canal)
    }
}
