package io.github.pbassill.homeward.ui

import androidx.annotation.StringRes
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.LinkState

/** What to tell a person about the connection. */
@StringRes
fun textFor(state: LinkState): Int = when (state) {
    LinkState.Connected -> R.string.link_connected
    LinkState.Connecting -> R.string.link_connecting
    LinkState.NotPaired -> R.string.link_not_paired
    is LinkState.Waiting -> when (state.reason) {
        LinkState.Reason.NO_CONNECTION -> R.string.link_no_connection
        LinkState.Reason.RELAY_ERROR -> R.string.link_relay_error
        LinkState.Reason.NOT_ACCEPTED -> R.string.link_not_accepted
    }
}
