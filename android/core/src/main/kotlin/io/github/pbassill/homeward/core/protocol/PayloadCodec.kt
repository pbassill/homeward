package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.encoding.HomewardJson
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.requireProtocol
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** The result of reading a payload. [Unknown] is normal: newer versions may add types. */
sealed interface ParsedPayload {
    data class Known(val payload: Payload) : ParsedPayload
    data class Unknown(val type: String) : ParsedPayload
}

object PayloadCodec {
    const val MAX_BROADCAST_CHARS = 500

    fun encode(payload: Payload): ByteArray {
        val problem = problemWith(payload)
        requireProtocol(problem == null) { problem.orEmpty() }
        val members = HomewardJson.encodeToJsonElement(serializerFor(payload.type), payload) as JsonObject
        return JsonObject(mapOf("t" to JsonPrimitive(payload.type.wire)) + members).toString().toByteArray()
    }

    /** Throws [ProtocolException] for a known type that is malformed. [ts] stands in for a missing SOS start time. */
    fun decode(plain: ByteArray, ts: Long): ParsedPayload {
        val json = try {
            HomewardJson.parseToJsonElement(plain.decodeToString()) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: throw ProtocolException("payload is not a JSON object")
        val wire = (json["t"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw ProtocolException("payload has no type")
        val type = PayloadType.of(wire) ?: return ParsedPayload.Unknown(wire)
        val payload = if (type == PayloadType.SOS_START) sosStart(json, ts) else strict(type, json)
        val problem = problemWith(payload)
        requireProtocol(problem == null) { problem.orEmpty() }
        return ParsedPayload.Known(payload)
    }

    private fun strict(type: PayloadType, json: JsonObject): Payload = try {
        HomewardJson.decodeFromJsonElement(serializerFor(type), json)
    } catch (_: IllegalArgumentException) {
        // SerializationException is one of these. Its text can quote the content, so it is dropped.
        throw ProtocolException("malformed ${type.wire}")
    }

    /** An SOS alert is shown if it can be recognised at all. Anything unreadable in it counts as missing. */
    private fun sosStart(json: JsonObject, ts: Long): Payload.SosStart {
        val sosId = (json["sosId"] as? JsonPrimitive)?.contentOrNull ?: throw ProtocolException("sos.start has no id")
        val startedAt = (json["startedAt"] as? JsonPrimitive)?.longOrNull?.takeIf { it in 0..MAX_TIMESTAMP } ?: ts
        val drill = (json["drill"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: false
        return Payload.SosStart(sosId, startedAt, json["loc"]?.let(::locOrNull), drill)
    }

    private fun locOrNull(json: JsonElement): Loc? = try {
        HomewardJson.decodeFromJsonElement(Loc.serializer(), json).takeIf { it.isValid() }
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun problemWith(payload: Payload): String? {
        val ok = when (payload) {
            is Payload.Broadcast -> payload.text.isNotBlank() &&
                payload.text.codePointCount(0, payload.text.length) <= MAX_BROADCAST_CHARS
            is Payload.BroadcastAck -> Ids.isValid(payload.ref)
            is Payload.SetPolicy -> payload.policy.problems().isEmpty()
            is Payload.PolicyCopy -> Ids.isValid(payload.child) && payload.policy.problems().isEmpty()
            is Payload.CheckIn -> payload.at >= 0
            is Payload.Watch -> payload.until >= 0
            is Payload.Location -> payload.loc.isValid()
            is Payload.LocationTrack -> payload.loc.isValid()
            is Payload.Status -> payload.status.battery in 0..100 && payload.status.at >= 0 && payload.status.sos?.let { Ids.isValid(it.sosId) } != false
            is Payload.SosStart -> Ids.isValid(payload.sosId) && payload.loc?.isValid() != false
            is Payload.SosLocation -> Ids.isValid(payload.sosId) && payload.loc.isValid()
            is Payload.SosSafe -> Ids.isValid(payload.sosId)
            is Payload.SosSeen -> Ids.isValid(payload.sosId)
            is Payload.SosEnd -> Ids.isValid(payload.sosId) && payload.endedAt >= 0
        }
        return if (ok) null else "${payload.type.wire} breaks a rule in the protocol"
    }

    @Suppress("UNCHECKED_CAST")
    private fun serializerFor(type: PayloadType): KSerializer<Payload> = when (type) {
        PayloadType.BROADCAST -> Payload.Broadcast.serializer()
        PayloadType.BROADCAST_ACK -> Payload.BroadcastAck.serializer()
        PayloadType.POLICY -> Payload.SetPolicy.serializer()
        PayloadType.POLICY_COPY -> Payload.PolicyCopy.serializer()
        PayloadType.CHECKIN -> Payload.CheckIn.serializer()
        PayloadType.WATCH -> Payload.Watch.serializer()
        PayloadType.LOCATION -> Payload.Location.serializer()
        PayloadType.LOCATION_TRACK -> Payload.LocationTrack.serializer()
        PayloadType.STATUS -> Payload.Status.serializer()
        PayloadType.SOS_START -> Payload.SosStart.serializer()
        PayloadType.SOS_LOCATION -> Payload.SosLocation.serializer()
        PayloadType.SOS_SAFE -> Payload.SosSafe.serializer()
        PayloadType.SOS_SEEN -> Payload.SosSeen.serializer()
        PayloadType.SOS_END -> Payload.SosEnd.serializer()
    } as KSerializer<Payload>
}
