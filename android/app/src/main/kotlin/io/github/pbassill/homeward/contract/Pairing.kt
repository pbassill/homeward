package io.github.pbassill.homeward.contract

import io.github.pbassill.homeward.core.protocol.Role
import kotlinx.coroutines.flow.Flow

enum class PairingError {
    BAD_RELAY_ADDRESS,
    BAD_CODE,
    CODE_EXPIRED,
    ALREADY_PAIRED,

    /** The child role needs device owner. */
    NOT_DEVICE_OWNER,
    OFFLINE,
    WRONG_SETUP_TOKEN,
    RELAY_REFUSED,

    /** The phone that answered had not seen the code. */
    WRONG_PHONE,
    BAD_ROSTER,
    TOO_MANY_PHONES,
    NOT_ALLOWED,
    BAD_NAME,
    STORAGE,
}

class PairingException(val error: PairingError, cause: Throwable? = null) : Exception("pairing: $error", cause)

sealed interface AddPhoneState {
    /** Show [qrText] on screen only, with screenshots disabled. It carries the family's secrets. */
    class ShowCode(val qrText: String, val expiresAt: Long) : AddPhoneState
    data class Added(val peerId: String) : AddPhoneState
    data class Failed(val error: PairingError) : AddPhoneState
}

/** Starting, joining and leaving a family. All calls throw [PairingException]. */
interface Pairing {
    suspend fun createFamily(relayUrl: String, setupToken: String, phoneName: String)

    /** Runs one join from showing the code to the new phone being in the roster. Cancel to stop. */
    fun addPhone(role: Role, phoneName: String): Flow<AddPhoneState>

    /** Joins with the text of a scanned code, and returns the role this phone now has. */
    suspend fun join(qrText: String): Role

    /** Forgets the family on this phone. The other phones should remove it too. */
    suspend fun leave()
}
