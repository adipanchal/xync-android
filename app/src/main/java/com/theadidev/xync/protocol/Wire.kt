package com.theadidev.xync.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull

/** JSON encoding rules from PROTOCOL.md §1 / §7 (omit nulls, keep defaults, ignore unknown keys). */
object Wire {
    val json = Json {
        classDiscriminator = "type"
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    @OptIn(ExperimentalSerializationApi::class)
    val knownTypes: Set<String> by lazy {
        val sealed = Msg.serializer().descriptor
        val subclasses = sealed.getElementDescriptor(1)
        (0 until subclasses.elementsCount).map { subclasses.getElementName(it) }.toSet()
    }

    fun encode(msg: Msg): ByteArray = json.encodeToString(Msg.serializer(), msg).toByteArray(Charsets.UTF_8)

    fun encodeToString(msg: Msg): String = json.encodeToString(Msg.serializer(), msg)

    /** Parsed message: [msg] is null when the type is unknown (receivers ignore those). */
    data class Parsed(val type: String, val msg: Msg?, val obj: JsonObject)

    fun decode(jsonBytes: ByteArray): Parsed = decode(String(jsonBytes, Charsets.UTF_8))

    fun decode(text: String): Parsed {
        val obj = json.parseToJsonElement(text).jsonObject
        val type = obj["type"]?.jsonPrimitive?.content ?: throw ProtocolException("message without type")
        if (type !in knownTypes) return Parsed(type, null, obj)
        return Parsed(type, json.decodeFromJsonElement(Msg.serializer(), obj), obj)
    }

    /** The wire `type` of a message (its @SerialName), without reflection. */
    fun typeOf(msg: Msg): String =
        json.encodeToJsonElement(Msg.serializer(), msg).jsonObject["type"]!!.jsonPrimitive.content

    fun payloadSizeOf(obj: JsonObject): Int = obj["payloadSize"]?.jsonPrimitive?.intOrNull ?: 0
}

class ProtocolException(message: String) : Exception(message)

/** Per-type delivery rules (PROTOCOL.md §5.2, §5.3; mirrors schema.json ack/queue/ttlMs/dedupe). */
data class Policy(val ack: Boolean, val queue: Boolean, val ttlMs: Long?, val dedupe: Boolean)

object Policies {
    private val NONE = Policy(ack = false, queue = false, ttlMs = null, dedupe = true)
    private val table = mapOf(
        "call.action" to Policy(true, true, 10_000, true),
        "call.dial" to Policy(true, true, 10_000, true),
        "sms.send" to Policy(true, true, 600_000, true),
        "sms.read" to Policy(true, true, 86_400_000, true),
        "calls.read" to Policy(true, true, 86_400_000, true),
        "notif.reply" to Policy(true, true, 120_000, true),
        "notif.dismiss" to Policy(true, true, 120_000, true),
        "dnd.set" to Policy(true, true, 120_000, true),
        "file.offer" to Policy(true, true, 120_000, true),
        "file.accept" to Policy(true, true, 120_000, true),
        "file.reject" to Policy(true, true, 120_000, true),
        "file.done" to Policy(true, true, 120_000, true),
        "file.cancel" to Policy(true, true, 120_000, true),
        "file.chunk" to Policy(true, false, null, false),
        "mirror.start" to Policy(true, false, 60_000, true),
        "mirror.frame" to NONE.copy(dedupe = false),
        "input.tap" to NONE.copy(dedupe = false),
        "input.swipe" to NONE.copy(dedupe = false),
        "input.key" to NONE.copy(dedupe = false),
        "input.touch" to NONE.copy(dedupe = false),
        "ping" to NONE.copy(dedupe = false),
        "pong" to NONE.copy(dedupe = false),
    )

    fun of(type: String): Policy = table[type] ?: NONE
}
