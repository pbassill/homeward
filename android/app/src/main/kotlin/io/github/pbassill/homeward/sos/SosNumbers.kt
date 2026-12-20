package io.github.pbassill.homeward.sos

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.Stores
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.protocol.Payload
import kotlinx.serialization.Serializable

@Serializable
data class SavedNumbers(val version: Long = 0, val numbers: List<String> = emptyList()) {
    override fun toString() = "SavedNumbers(version=$version)"
}

/** The parents' numbers for text messages, from the newest policy. Readable before the first unlock. */
class SosNumbers(stores: Stores) {
    private val store = stores.open("sos-numbers", StoreArea.DEVICE, SavedNumbers.serializer(), SavedNumbers())
    val current: List<String> get() = store.value.value.numbers

    suspend fun onPolicy(incoming: Incoming) {
        val policy = (incoming.payload as? Payload.SetPolicy)?.policy ?: return
        val numbers = policy.sosSms.filter(Policy::isPhoneNumber).distinct().take(Policy.MAX_SMS_NUMBERS)
        val saved = store.update { if (policy.version > it.version) SavedNumbers(policy.version, numbers) else it }
        // They are in use all the same. Throwing would hold up what comes after, which could be the end of an SOS.
        if (!saved) Logs.warn("the numbers for an SOS are in use but not saved")
    }
}
