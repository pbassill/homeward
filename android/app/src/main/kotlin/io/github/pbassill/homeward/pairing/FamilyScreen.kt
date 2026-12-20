package io.github.pbassill.homeward.pairing

import android.text.format.DateUtils
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.ConfirmDialog
import io.github.pbassill.homeward.ui.Fact
import io.github.pbassill.homeward.ui.FoundationFeature
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.PrimaryButton
import io.github.pbassill.homeward.ui.SecondaryButton
import io.github.pbassill.homeward.ui.SectionTitle
import io.github.pbassill.homeward.ui.textFor

/** The phones in the family, for a parent. */
@Composable
fun FamilyScreen(navigator: Navigator) {
    val graph = LocalGraph.current
    val family by graph.family.info.collectAsStateWithLifecycle()
    val link by graph.link.state.collectAsStateWithLifecycle()
    val alerts by graph.alerts.alerts.collectAsStateWithLifecycle()
    val action = rememberAction()
    val owner = rememberOwnerGate()
    var removing by remember { mutableStateOf<Peer?>(null) }
    var leaving by remember { mutableStateOf(false) }
    val info = family ?: return

    Page(stringResource(R.string.family_title)) {
        Fact(stringResource(R.string.connection), stringResource(textFor(link)))
        Fact(stringResource(R.string.relay), info.relayUrl.removePrefix("https://"))
        action.error?.let { Notice(stringResource(textFor(it)), NoticeKind.PROBLEM) }
        if (action.busy) Notice(stringResource(R.string.working))
        owner.Outcome()
        FamilyChanges()

        SectionTitle(stringResource(R.string.this_phone))
        Body(nameOf(info.self))

        SectionTitle(stringResource(R.string.other_phones))
        if (info.others.isEmpty()) Body(stringResource(R.string.no_other_phones))
        info.others.forEach { peer ->
            PeerRow(peer) { removing = peer }
            HorizontalDivider()
        }
        PrimaryButton(stringResource(R.string.add_phone_title), { navigator.open(FoundationFeature.ADD_PHONE) })
        SecondaryButton(stringResource(R.string.leave), { leaving = true }, danger = true)
    }

    removing?.let { peer ->
        val text = stringResource(R.string.remove_text)
        val inSos = alerts.any { it.isActive && it.child == peer.id }
        val title = stringResource(R.string.remove_title, nameOf(peer))
        ConfirmDialog(
            title,
            if (inSos) stringResource(R.string.remove_sos_text) + "\n\n" + text else text,
            stringResource(R.string.remove),
            onConfirm = {
                removing = null
                owner.ask(title) { action.run { graph.family.remove(peer.id) } }
            },
            onDismiss = { removing = null },
        )
    }
    if (leaving) {
        val title = stringResource(R.string.leave_title)
        ConfirmDialog(
            title,
            stringResource(if (info.parents.size == 1) R.string.leave_last_text else R.string.leave_text),
            stringResource(R.string.leave),
            onConfirm = {
                leaving = false
                owner.ask(title) { action.run { graph.pairing.leave() } }
            },
            onDismiss = { leaving = false },
        )
    }
}

@Composable
private fun PeerRow(peer: Peer, onRemove: () -> Unit) {
    val graph = LocalGraph.current
    val states by graph.peerStates.states.collectAsStateWithLifecycle()
    val heard = states[peer.id]?.lastHeardAt
    val role = stringResource(if (peer.role == Role.CHILD) R.string.role_child else R.string.role_parent)
    Fact(nameOf(peer), role)
    Fact(
        stringResource(R.string.last_heard),
        if (heard == null) {
            stringResource(R.string.never)
        } else {
            DateUtils.getRelativeTimeSpanString(heard, graph.clock.now(), DateUtils.MINUTE_IN_MILLIS).toString()
        },
    )
    SecondaryButton(stringResource(R.string.remove), onRemove, danger = true)
}

@Composable
private fun nameOf(peer: Peer): String = peer.name ?: stringResource(R.string.name_unknown)
