package es.secureaudit.privchat.demonio

import es.secureaudit.p2pmsg.protocol.Canal
import es.secureaudit.p2pmsg.protocol.Invitation
import es.secureaudit.privchat.chat.ChatEngine
import es.secureaudit.privchat.chat.MessageState
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64

/**
 * La superficie de la API (docs/diseno-bots.md §7.3): cada `op` es una
 * llamada al motor o al gestor de canales del nucleo, con los parametros
 * validados y los errores con codigo estable. Invitaciones, codigos e
 * identificadores son cadenas opacas: la API no sabe de su estructura, y
 * asi la migracion a firmas poscuanticas no la toca.
 */
class Operaciones(private val bot: ServiciosBot, private val version: String) {

    private val engine: ChatEngine get() = bot.engine

    /** La invitación de emparejamiento del Buzón (docs/diseno-buzon.md §4): quien llegue por ella es el dueño. */
    private fun buzonInvitacion(p: JSONObject): JSONObject {
        val buzon = bot.buzon ?: throw IllegalArgumentException("este demonio no corre como Buzón: arráncalo con --buzon")
        if (buzon.dueno() != null) throw IllegalArgumentException("este Buzón ya tiene dueño")
        val texto = buzon.invitacion()
        // Sin QR: ~9 KB no caben en uno (fallo 88); se pega el texto en «Mi Buzón».
        return JSONObject().put("texto", texto)
    }

    private fun buzonEstado(): JSONObject {
        val buzon = bot.buzon ?: throw IllegalArgumentException("este demonio no corre como Buzón: arráncalo con --buzon")
        val (paraElDueno, delDueno) = buzon.guardados()
        return JSONObject()
            .put("dueno", buzon.dueno() ?: JSONObject.NULL)
            .put("guardados_para_el_dueno", paraElDueno)
            .put("guardados_del_dueno", delDueno)
            .put("ocupado_bytes", bot.storage.tamanoBuzon("entrante").second)
            .put("tope_bytes", buzon.topeBytes())
            .put("descartados_desde_el_ultimo_aviso", buzon.descartados().first)
            .put("enlaces", bot.cerca?.enlacesVivos()?.size ?: 0)
    }

    fun ejecutar(op: String, p: JSONObject, conexion: ApiLocal.Conexion): JSONObject = when (op) {
        "estado" -> estado()
        "suscribir" -> suscribir(p, conexion)

        "invitacion.crear" -> invitacionCrear(p)
        "buzon.invitacion" -> buzonInvitacion(p)
        "buzon.estado" -> buzonEstado()
        "invitacion.listar" -> invitacionListar()
        "invitacion.revocar" -> { engine.revokeInvitation(texto(p, "invite_id")); JSONObject() }
        "invitacion.borrar" -> { engine.deleteInvitation(texto(p, "invite_id")); JSONObject() }

        "contacto.anadir" -> contactoAnadir(p)
        "contacto.listar" -> contactoListar()
        "contacto.renombrar" -> { engine.renameContact(peer(p), texto(p, "nombre")); JSONObject() }
        "contacto.borrar" -> { engine.deleteContact(peer(p)); JSONObject() }

        "verificacion.codigo" -> {
            val codigo = engine.myVerificationCode()
            JSONObject().put("texto", codigo).put("qr_png", base64(Qr.png(codigo)))
        }
        "verificacion.comprobar" -> verificacionComprobar(p)

        "mensaje.enviar" -> mensajeEnviar(p)
        "adjunto.enviar" -> adjuntoEnviar(p)
        "mensaje.estado" -> mensajeEstado(p)
        "mensaje.confirmar" -> { engine.deleteMessage(texto(p, "msg_id")); JSONObject() }
        "adjunto.leer" -> adjuntoLeer(p)
        "conversacion.vaciar" -> { engine.clearConversation(peer(p)); JSONObject() }

        "canal.crear" -> JSONObject().put("canal_id", bot.canales.crearCanal(texto(p, "nombre"), p.optString("descripcion", "")))
        "canal.listar" -> canalListar()
        "canal.invitacion" -> canalInvitacion(p)
        "canal.publicar" -> canalPublicar(p)
        "canal.publicar_foto" -> canalPublicarFoto(p)
        "canal.recortar" -> { bot.canales.recortarHistoria(canal(p), entero(p, "conservar")); JSONObject() }
        "canal.borrar" -> { bot.canales.borrarCanal(canal(p)); JSONObject() }

        else -> throw ErrorApi("op_desconocida", op)
    }

    // ---------------- Estado ----------------

    private fun estado(): JSONObject {
        val relleno = engine.dummyTraffic.value
        return JSONObject()
            .put("peer_id", engine.peerId)
            .put("huella", engine.identity.publicBundle().fingerprint())
            .put("onion", engine.address.ifEmpty { JSONObject.NULL })
            .put("tor", bot.estadoTor)
            .put("version", version)
            .put("desde", bot.arrancadoEn / 1000)
            .put("contactos", engine.state.value.contacts.size)
            .put("canales", bot.canales.state.value.propios.size)
            .put("relleno", JSONObject().put("enviados", relleno.sent).put("recibidos", relleno.received))
    }

    private fun suscribir(p: JSONObject, conexion: ApiLocal.Conexion): JSONObject {
        conexion.suscrita = true
        val eventos = JSONArray()
        if (p.optBoolean("reponer", false)) {
            // Todo lo entrante que sigue en el almacen es lo no confirmado:
            // lo confirmado se borro (§5.4). Al menos una vez, deduplicable
            // por msg_id. Van DENTRO de la respuesta y no como lineas sueltas
            // antes de ella: un cliente que lee «la respuesta» leeria si no
            // el primer evento y no la respuesta (paso en el E2E).
            val estado = engine.state.value
            for (c in estado.contacts) {
                for (m in estado.messages(c.peerId)) {
                    if (m.outgoing) continue
                    bot.eventoMensaje(c.peerId, m.id)?.let { eventos.put(it) }
                }
            }
        }
        return JSONObject().put("repuestos", eventos.length()).put("eventos", eventos)
    }

    // ---------------- Invitaciones y contactos ----------------

    private fun invitacionCrear(p: JSONObject): JSONObject {
        val etiqueta = p.optString("etiqueta", "").ifBlank { "Sin nombre" }
        val publica = p.optBoolean("publica", false)
        val textoNormal = engine.createInvitation(etiqueta)
        val inviteId = ServiciosBot.inviteIdDe(textoNormal)
        val texto = if (publica) {
            bot.marcarPublica(inviteId)
            engine.invitationText(inviteId)
        } else {
            textoNormal
        }
        val r = JSONObject().put("invite_id", inviteId).put("texto", texto).put("publica", publica)
            // El enlace (docs/diseno-enlace-invitacion.md): la compacta con la dirección
            // delante. `idioma` (es|ru|zh; otra cosa o nada: inglés) elige la página /i
            // de la web que verá quien lo abra sin la app. El bot no tiene idioma propio.
            .put("enlace", engine.invitationLink(inviteId, p.optString("idioma", "").ifBlank { null }))
        // 2.2 (docs/diseno-cierre-criptografia.md §5.2): las prekeys rotan, y el
        // texto lleva las del momento. El QR compacto no caduca: quien lo
        // escanea pide al onion del bot las vigentes.
        r.put("caduca_dia_unix", engine.caducidadInvitacion())
        r.put("nota", "El texto vale 28 dias: las prekeys rotan cada semana y se conservan cuatro. El QR compacto no caduca.")
        // El QR de una invitacion 1:1 es la forma COMPACTA (2.0): un solo
        // codigo con el compromiso de la identidad del bot; quien lo escanea
        // pide el resto al onion del bot, que esta siempre en linea. Solo si
        // se pide: es un PNG.
        if (p.optBoolean("qr", false)) {
            r.put("qr_png", base64(Qr.png(engine.invitationQrPayload(inviteId))))
        }
        return r
    }

    private fun invitacionListar(): JSONObject {
        val arr = JSONArray()
        for (i in engine.state.value.invitations) {
            arr.put(
                JSONObject().put("invite_id", i.inviteId).put("etiqueta", i.label)
                    .put("creada", i.createdAt.toLong()).put("usos", i.useCount)
                    .put("usada_por", i.usedByPeerId ?: JSONObject.NULL)
                    .put("revocada", i.revoked).put("publica", bot.esPublica(i.inviteId)),
            )
        }
        return JSONObject().put("invitaciones", arr)
    }

    private fun contactoAnadir(p: JSONObject): JSONObject {
        val invitacion = texto(p, "invitacion")
        val nombre = p.optString("nombre", "")
        // 2.23.1 (A): la invitacion nueva de alguien que ya es contacto, con la
        // misma identidad, rehace la sesion en vez de dar «ya existe».
        val r = try {
            engine.anadirOReemparejar(invitacion, nombre)
        } catch (e: Invitation.InvalidInvitation) {
            throw ErrorApi("invitacion_invalida", e.motivo.name.lowercase())
        }
        val peerId = r.peerId
        // El bot inicia: retencion minima desde el primer mensaje que llegue.
        if (r is es.secureaudit.privchat.chat.ChatEngine.ResultadoAnadir.Nuevo) engine.setEphemeralTtl(peerId, bot.retencionSegundos)
        // Y un intento de entrega ya (el handshake viaja con el primer sobre;
        // sin mensaje, un relleno lo lleva cuando toque).
        val estado = when (r) {
            is es.secureaudit.privchat.chat.ChatEngine.ResultadoAnadir.Nuevo -> "nuevo"
            is es.secureaudit.privchat.chat.ChatEngine.ResultadoAnadir.Rehecha -> "sesion_rehecha"
            is es.secureaudit.privchat.chat.ChatEngine.ResultadoAnadir.Rehaciendo -> "rehaciendo"
        }
        return JSONObject().put("peer_id", peerId).put("estado", estado)
    }

    private fun contactoListar(): JSONObject {
        val arr = JSONArray()
        for (c in engine.state.value.contacts) {
            arr.put(
                JSONObject().put("peer_id", c.peerId).put("nombre", c.name).put("verificado", c.verified)
                    .put("huella", c.fingerprint).put("via_invitacion", c.viaInvitation ?: JSONObject.NULL)
                    .put("pendientes", c.pending).put("sin_leer", c.unread)
                    // 2.24.0 (docs/diseno-recuperacion-invisible.md §7.3): la curación
                    // de la sesión con este contacto. «restableciendo» con un intento
                    // abierto; «restablecida» si se curó en los últimos 7 días y no hay
                    // otro intento; null si no hay nada que contar.
                    .put("estado", estadoCuracion(c) ?: JSONObject.NULL)
                    .put("restablecida_en", c.curacion?.restablecidaEn?.toLong() ?: JSONObject.NULL),
            )
        }
        return JSONObject().put("contactos", arr)
    }

    private fun estadoCuracion(c: es.secureaudit.privchat.chat.ContactUi): String? {
        val cur = c.curacion ?: return null
        return when {
            cur.intentoEnCurso -> "restableciendo"
            cur.restablecidaEn != null -> "restablecida"
            else -> null
        }
    }

    private fun verificacionComprobar(p: JSONObject): JSONObject {
        val resultado = when (val r = engine.verifyWithScannedCode(peer(p), texto(p, "codigo"))) {
            is ChatEngine.VerificationResult.Coincide -> "coincide"
            is ChatEngine.VerificationResult.NoCoincide -> "no_coincide"
            is ChatEngine.VerificationResult.EsOtroContacto -> "es_otro_contacto"
            is ChatEngine.VerificationResult.EsMiPropioCodigo -> "es_el_tuyo"
            is ChatEngine.VerificationResult.CodigoInvalido -> "codigo_invalido"
        }
        return JSONObject().put("resultado", resultado)
    }

    // ---------------- Mensajes 1:1 ----------------

    private fun mensajeEnviar(p: JSONObject): JSONObject {
        val peerId = peer(p)
        val cuerpo = texto(p, "texto")
        if (cuerpo.toByteArray(Charsets.UTF_8).size > MAX_TEXTO) throw ErrorApi("demasiado_grande")
        val respuestaA = p.optString("respuesta_a", "").ifBlank { null }
        // Retardo aleatorio opcional (docs/diseno-bots.md §9.1): una maquina
        // contesta en milisegundos y eso se ve; quien quiera disimularlo
        // pide un tope y el envio sale en un momento al azar hasta ese tope.
        // Apagado por defecto. El mensaje no existe hasta que sale, asi que
        // no hay msg_id que devolver: llegara el evento `entregado`.
        val retardoMs = p.optInt("retardo_ms", 0)
        if (retardoMs > 0) {
            if (engine.state.value.contact(peerId) == null) throw ErrorApi("sin_sesion")
            val elegido = bot.enviarConRetardo(peerId, cuerpo, respuestaA, retardoMs)
            return JSONObject().put("msg_id", JSONObject.NULL).put("programado_ms", elegido)
        }
        val antes = engine.state.value.messages(peerId).map { it.id }.toSet()
        try {
            engine.sendText(peerId, cuerpo, respuestaA)
        } catch (e: IllegalStateException) {
            throw ErrorApi("sin_sesion", e.message)
        }
        val id = engine.state.value.messages(peerId).lastOrNull { it.outgoing && it.id !in antes }?.id
            ?: throw ErrorApi("interno", "el mensaje no aparece tras encolarlo")
        return JSONObject().put("msg_id", id)
    }

    private fun adjuntoEnviar(p: JSONObject): JSONObject {
        val peerId = peer(p)
        val nombre = texto(p, "nombre").substringAfterLast('/').substringAfterLast('\\')
        var bytes = bytesDe(p)
        if (bytes.size > MAX_ADJUNTO) throw ErrorApi("demasiado_grande")
        var nombreFinal = nombre
        if (Imagenes.esImagen(nombre)) {
            // La regla de la casa (§7.5): toda imagen se recomprime, y con
            // ello muere el EXIF. El nombre original se sustituye, como en la
            // app, porque tambien es metadato.
            bytes = try {
                Imagenes.recomprimir(bytes)
            } catch (e: Imagenes.ImagenIlegible) {
                throw ErrorApi("imagen_ilegible", e.message)
            }
            nombreFinal = "foto-${System.currentTimeMillis() / 1000}.jpg"
        }
        val antes = engine.state.value.messages(peerId).map { it.id }.toSet()
        try {
            engine.sendAttachment(peerId, nombreFinal, bytes)
        } catch (e: IllegalStateException) {
            throw ErrorApi("sin_sesion", e.message)
        }
        val id = engine.state.value.messages(peerId).lastOrNull { it.outgoing && it.id !in antes }?.id
            ?: throw ErrorApi("interno", "el adjunto no aparece tras encolarlo")
        return JSONObject().put("msg_id", id).put("nombre", nombreFinal).put("bytes", bytes.size)
    }

    private fun mensajeEstado(p: JSONObject): JSONObject {
        val id = texto(p, "msg_id")
        val estado = bot.storage.messageState(id) ?: throw ErrorApi("mensaje_desconocido")
        val nombre = when (MessageState.of(estado)) {
            MessageState.PENDING -> "en_cola"
            MessageState.SENT_UNCONFIRMED -> "enviado"
            MessageState.ACKED -> "entregado"
            MessageState.FAILED -> "fallido"
            MessageState.PROGRAMADO -> "programado"
            // Fallo 79: se cifro con una sesion que se rehizo y no se pudo
            // volver a cifrar. Terminal: hay que volver a mandarlo.
            MessageState.PERDIDO -> "perdido"
            // 2.10: congelado mientras alguien lo lleva a mano, o recogido por
            // el Buzón del contacto (docs/diseno-sin-internet.md §11, diseno-buzon.md).
            MessageState.EN_PAQUETE -> "en_paquete"
            MessageState.EN_BUZON -> "en_buzon"
            // Salió por la malla LoRa (docs/diseno-meshtastic.md §7).
            MessageState.POR_RADIO -> "por_radio"
        }
        return JSONObject().put("estado", nombre)
    }

    private fun adjuntoLeer(p: JSONObject): JSONObject {
        val id = texto(p, "msg_id")
        val estado = engine.state.value
        // Los chats 1:1 y, por las notas de voz de grupo, tambien los grupos.
        val chats = estado.contacts.asSequence().map { it.peerId } + estado.grupos.asSequence().map { it.groupId }
        val m = chats.flatMap { estado.messages(it).asSequence() }
            .firstOrNull { it.id == id && it.attachment != null } ?: throw ErrorApi("adjunto_desconocido")
        val bytes = try {
            engine.readAttachment(id)
        } catch (e: Exception) {
            throw ErrorApi("adjunto_ilegible")
        }
        return JSONObject().put("nombre", m.attachment!!.name).put("base64", base64(bytes))
    }

    // ---------------- Canales ----------------

    private fun canalListar(): JSONObject {
        // Los contadores de sondeos y bytes los escribe `servir` en la base
        // sin refrescar el estado (en la app lo refresca la pantalla al
        // abrirse): aqui la pantalla es esta llamada.
        bot.canales.refresh()
        val arr = JSONArray()
        for (c in bot.canales.state.value.propios) {
            arr.put(
                JSONObject().put("canal_id", c.canalId).put("nombre", c.nombre).put("descripcion", c.descripcion)
                    .put("onion", c.onion ?: JSONObject.NULL).put("publicaciones", c.publicaciones.size)
                    .put("ultimo_seq", c.publicaciones.lastOrNull()?.seq ?: 0)
                    .put("sondeos", c.sondeos).put("bytes_servidos", c.bytesServidos).put("creado", c.creadoEn.toLong()),
            )
        }
        return JSONObject().put("canales", arr)
    }

    private fun canalInvitacion(p: JSONObject): JSONObject {
        val inv = bot.canales.invitacionDe(canal(p))
            ?: throw ErrorApi("sin_onion", "Tor no ha publicado el canal todavia")
        val texto = Canal.encodeInvitacion(inv)
        return JSONObject().put("texto", texto).put("qr_png", base64(Qr.png(texto)))
    }

    private fun canalPublicar(p: JSONObject): JSONObject {
        val canalId = canal(p)
        val cuerpo = texto(p, "texto")
        if (cuerpo.toByteArray(Charsets.UTF_8).size > Canal.MAX_TEXTO_BYTES) throw ErrorApi("demasiado_grande")
        val antes = bot.canales.state.value.propio(canalId)?.publicaciones?.size ?: throw ErrorApi("canal_desconocido")
        bot.canales.publicar(canalId, cuerpo)
        val despues = bot.canales.state.value.propio(canalId)!!.publicaciones
        if (despues.size == antes) throw ErrorApi("no_publicado", "material del canal ilegible")
        return JSONObject().put("seq", despues.last().seq)
    }

    private fun canalPublicarFoto(p: JSONObject): JSONObject {
        val canalId = canal(p)
        bot.canales.state.value.propio(canalId) ?: throw ErrorApi("canal_desconocido")
        val pie = p.optString("pie", "")
        if (pie.toByteArray(Charsets.UTF_8).size > Canal.MAX_TEXTO_BYTES) throw ErrorApi("demasiado_grande")
        val jpeg = try {
            Imagenes.recomprimir(bytesDe(p), topeBytes = Canal.MAX_MEDIA_BYTES)
        } catch (e: Imagenes.ImagenIlegible) {
            throw ErrorApi("imagen_ilegible", e.message)
        }
        val antes = bot.canales.state.value.propio(canalId)!!.publicaciones.size
        bot.canales.publicarFoto(canalId, jpeg, pie)
        val despues = bot.canales.state.value.propio(canalId)!!.publicaciones
        if (despues.size == antes) throw ErrorApi("no_publicado")
        return JSONObject().put("seq", despues.last().seq).put("bytes", jpeg.size)
    }

    // ---------------- Parametros ----------------

    private fun texto(p: JSONObject, clave: String): String =
        p.optString(clave, "").takeIf { it.isNotEmpty() } ?: throw ErrorApi("falta_parametro", clave)

    private fun entero(p: JSONObject, clave: String): Int =
        if (p.has(clave)) p.optInt(clave) else throw ErrorApi("falta_parametro", clave)

    private fun peer(p: JSONObject): String {
        val id = texto(p, "peer_id")
        engine.state.value.contact(id) ?: throw ErrorApi("contacto_desconocido")
        return id
    }

    private fun canal(p: JSONObject): String = texto(p, "canal_id")

    /**
     * Bytes en `base64`, o en `ruta` (absoluta y legible por el demonio, que
     * nunca escribe ahi). Una ruta relativa no se acepta: apuntaria al
     * directorio de trabajo del servicio, que no es del operador.
     */
    private fun bytesDe(p: JSONObject): ByteArray {
        p.optString("base64", "").takeIf { it.isNotEmpty() }?.let {
            return try {
                Base64.getDecoder().decode(it)
            } catch (e: IllegalArgumentException) {
                throw ErrorApi("base64_invalido")
            }
        }
        val ruta = p.optString("ruta", "").takeIf { it.isNotEmpty() } ?: throw ErrorApi("falta_parametro", "base64 o ruta")
        val f = File(ruta)
        if (!f.isAbsolute || !f.isFile) throw ErrorApi("ruta_invalida")
        if (f.length() > MAX_ADJUNTO) throw ErrorApi("demasiado_grande")
        return f.readBytes()
    }

    private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    companion object {
        /** Los topes de la app: 7,5 MB de adjunto y un texto holgado. */
        const val MAX_ADJUNTO = 7_500_000
        const val MAX_TEXTO = 64 * 1024
    }
}
