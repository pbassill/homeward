package io.github.pbassill.homeward.pairing

import androidx.annotation.StringRes
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.PairingError

/** What went wrong, and what to do about it. */
@StringRes
fun textFor(error: PairingError): Int = when (error) {
    PairingError.BAD_RELAY_ADDRESS -> R.string.error_bad_relay_address
    PairingError.BAD_CODE -> R.string.error_bad_code
    PairingError.CODE_EXPIRED -> R.string.error_code_expired
    PairingError.ALREADY_PAIRED -> R.string.error_already_paired
    PairingError.NOT_DEVICE_OWNER -> R.string.error_not_device_owner
    PairingError.OFFLINE -> R.string.error_offline
    PairingError.WRONG_SETUP_TOKEN -> R.string.error_wrong_setup_token
    PairingError.RELAY_REFUSED -> R.string.error_relay_refused
    PairingError.WRONG_PHONE -> R.string.error_wrong_phone
    PairingError.BAD_ROSTER -> R.string.error_bad_roster
    PairingError.TOO_MANY_PHONES -> R.string.error_too_many_phones
    PairingError.NOT_ALLOWED -> R.string.error_not_allowed
    PairingError.BAD_NAME -> R.string.error_bad_name
    PairingError.STORAGE -> R.string.error_storage
}
