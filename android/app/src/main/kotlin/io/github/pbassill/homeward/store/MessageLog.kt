package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.Link
import io.github.pbassill.homeward.contract.Message
import io.github.pbassill.homeward.contract.MessageHistory
import io.github.pbassill.homeward.contract.PayloadHandler
import io.github.pbassill.homeward.contract.Queued
import io.github.pbassill.homeward.contract.Receipt
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.Stores
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadType
import kotlinx.serialization.builtins.ListSerializer
import java.io.IOException

/** Saves broadcasts, and tells the parents when this phone has them. */
class MessageLog(
    stores: Stores,
    private val family: FamilyStore,
    private val clock: Clock,
    private val link: () -> Link,
) : MessageHistory {
    private val store = stores.open("history-messages", StoreArea.PRIVATE, ListSerializer(Message.serializer()), emptyList())
    override val messages get() = store.value

    val handlers: Map<PayloadType, PayloadHandler> = mapOf(
        PayloadType.BROADCAST to PayloadHandler(::onBroadcast),
        PayloadType.BROADCAST_ACK to PayloadHandler(::onAck),
    )

    override suspend fun send(text: String, urgent: Boolean, to: String): Queued {
        val self = checkNotNull(family.identity.value) { "this phone is not paired" }.device
        val queued = link().send(Payload.Broadcast(text, urgent), to)
        add(Message(queued.id, self, to, text, urgent, clock.now(), seenHere = true))
        return queued
    }

    override suspend fun markSeen(id: String) {
        val message = messages.value.firstOrNull { it.id == id }
        if (message == null || message.seenHere || message.receivedAt == null) return
        link().send(Payload.BroadcastAck(id, seen = true), Address.PARENTS)
        change(id) { it.copy(seenHere = true) }
    }

    private suspend fun onBroadcast(incoming: Incoming) {
        val payload = incoming.payload as Payload.Broadcast
        val message = Message(
            incoming.id, incoming.from.id, incoming.to, payload.text, payload.urgent, incoming.sentAt, incoming.receivedAt,
        )
        if (!add(message)) throw IOException("message not saved")
        link().send(Payload.BroadcastAck(incoming.id, seen = false), Address.PARENTS)
    }

    private suspend fun onAck(incoming: Incoming) {
        val payload = incoming.payload as Payload.BroadcastAck
        change(payload.ref) { message ->
            val before = message.receipts[incoming.from.id] ?: Receipt()
            val after = Receipt(
                deliveredAt = before.deliveredAt ?: incoming.receivedAt,
                seenAt = before.seenAt ?: incoming.receivedAt.takeIf { payload.seen },
            )
            message.copy(receipts = message.receipts + (incoming.from.id to after))
        }
    }

    private suspend fun add(message: Message): Boolean = store.update { all ->
        if (all.any { it.id == message.id }) all else (listOf(message) + all).take(MAX_MESSAGES)
    }

    private suspend fun change(id: String, change: (Message) -> Message) {
        store.update { all -> all.map { if (it.id == id) change(it) else it } }
    }

    private companion object {
        const val MAX_MESSAGES = 500
    }
}
