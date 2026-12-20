package io.github.pbassill.homeward.parent

import io.github.pbassill.homeward.contract.FamilyInfo
import io.github.pbassill.homeward.contract.Message
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Role

enum class DeliveryState { NOT_YET, DELIVERED, SEEN }

/** @property at relay time. Null while [state] is [DeliveryState.NOT_YET]. */
data class Delivery(val phone: Peer, val state: DeliveryState, val at: Long?) {
    companion object {
        /** One entry for each phone, other than this one, that should get [message], whether or not it has answered. */
        fun of(message: Message, family: FamilyInfo): List<Delivery> = family.others
            .filter { it.id != message.from && covers(message.to, it) }
            .map { phone ->
                val receipt = message.receipts[phone.id]
                val (seenAt, deliveredAt) = receipt?.seenAt to receipt?.deliveredAt
                when {
                    seenAt != null -> Delivery(phone, DeliveryState.SEEN, seenAt)
                    deliveredAt != null -> Delivery(phone, DeliveryState.DELIVERED, deliveredAt)
                    else -> Delivery(phone, DeliveryState.NOT_YET, null)
                }
            }

        private fun covers(to: String, phone: Peer): Boolean = when (to) {
            Address.ALL -> true
            Address.CHILDREN -> phone.role == Role.CHILD
            else -> to == phone.id
        }
    }
}
