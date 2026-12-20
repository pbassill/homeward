package io.github.pbassill.homeward.parent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.alert.key
import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.DISAGREE_MILLIS
import io.github.pbassill.homeward.contract.LinkState
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.contract.PeerState
import io.github.pbassill.homeward.contract.Stopping
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.parent.internet.ChildRules
import io.github.pbassill.homeward.parent.internet.sectionsText
import io.github.pbassill.homeward.pairing.FamilyChanges
import io.github.pbassill.homeward.ui.Body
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
import java.time.ZoneId
import kotlin.math.abs

/** How every child is, and anything that needs a parent. */
@Composable
fun HomeScreen(navigator: Navigator) {
    val graph = LocalGraph.current
    val parts = parentParts()
    val children = childrenOfFamily()
    val states by graph.peerStates.states.collectAsStateWithLifecycle()
    val rules by parts.policies.rules.collectAsStateWithLifecycle()
    val alerts by parts.alerts.alerts.collectAsStateWithLifecycle()
    val link by graph.link.state.collectAsStateWithLifecycle()
    val now by rememberNow(everyMillis = 10_000)

    Page(stringResource(R.string.parent_home_title)) {
        alerts.filter { it.isActive }.forEach { ActiveAlert(it, children, navigator) }
        alerts.filter { it.isStillWaitedFor(now) }.forEach { UnstoppedAlert(it, children, navigator) }
        if (link != LinkState.Connected) {
            Notice(stringResource(R.string.parent_not_connected, stringResource(textFor(link))), NoticeKind.PROBLEM)
        }
        FamilyChanges(onPhones = { navigator.open(Routes.FAMILY) })
        HealthNotice(navigator)
        if (children.isEmpty()) {
            Body(stringResource(R.string.parent_no_children))
            PrimaryButton(stringResource(R.string.add_phone_title), { navigator.open(FoundationFeature.ADD_PHONE) })
        }
        children.forEach { child ->
            ChildCard(child, states[child.id], rules[child.id]?.current, now)
            rules[child.id]?.let { Overruled(child, it, now, navigator) }
        }
        SecondaryButton(stringResource(R.string.alert_history_title), { navigator.open(Routes.HISTORY) })
        SecondaryButton(stringResource(R.string.parent_settings_title), { navigator.open(Routes.SETTINGS) })
    }
}

@Composable
private fun ActiveAlert(alert: Alert, children: List<Peer>, navigator: Navigator) {
    val name = peerName(children.firstOrNull { it.id == alert.child })
    Notice(stringResource(if (alert.drill) R.string.alert_notice_drill else R.string.alert_notice_sos, name), NoticeKind.PROBLEM)
    PrimaryButton(stringResource(R.string.alert_open), { navigator.open(Routes.ALERT, alert.key) })
}

/** Ended, but the child's phone has not said that it has stopped. After a few days without a word that is no news. */
private fun Alert.isStillWaitedFor(now: Long): Boolean =
    stopping == Stopping.STILL_RECORDING || (stopping == Stopping.WAITING && now - checkNotNull(endedAt) < WAITED_FOR_MILLIS)

private const val WAITED_FOR_MILLIS = 3 * 24 * 60 * 60_000L

@Composable
private fun UnstoppedAlert(alert: Alert, children: List<Peer>, navigator: Navigator) {
    val name = peerName(children.firstOrNull { it.id == alert.child })
    val still = alert.stopping == Stopping.STILL_RECORDING
    Notice(stringResource(if (still) R.string.alert_home_still else R.string.alert_stop_waiting, name), NoticeKind.PROBLEM)
    SecondaryButton(stringResource(R.string.alert_open), { navigator.open(Routes.ALERT, alert.key) })
}

@Composable
private fun HealthNotice(navigator: Navigator) {
    val problems by LocalGraph.current.problems.current.collectAsStateWithLifecycle()
    val bad = rememberHealth().count { it.health == Health.BAD } + problems.size
    if (bad == 0) return
    Notice(pluralStringResource(R.plurals.parent_health_bad, bad, bad), NoticeKind.PROBLEM)
    SecondaryButton(stringResource(R.string.parent_health_title), { navigator.open(Routes.HEALTH) })
}

@Composable
private fun ChildCard(child: Peer, state: PeerState?, policy: Policy?, now: Long) {
    Card {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(12.dp)) {
            SectionTitle(peerName(child))
            if (state == null) {
                Notice(stringResource(R.string.parent_never_heard), NoticeKind.PROBLEM)
                return@Column
            }
            Fact(stringResource(R.string.last_heard), agoText(state.lastHeardAt, now))
            if (ChildSummary.isQuiet(state, now)) Notice(stringResource(R.string.parent_quiet), NoticeKind.PROBLEM)
            Fact(stringResource(R.string.parent_internet_tab), internetText(ChildSummary.internet(policy, state, now), policy, now))
            val battery = state.status?.battery ?: state.location?.battery
            Fact(
                stringResource(R.string.parent_battery),
                battery?.let { stringResource(R.string.parent_percent, it) } ?: stringResource(R.string.parent_not_known),
            )
            Fact(
                stringResource(R.string.parent_place),
                state.location?.let { agoText(it.at, now) } ?: stringResource(R.string.parent_not_known),
            )
            state.checkInAt?.let { Fact(stringResource(R.string.parent_checkin), checkInText(state.checkInPressedAt ?: it, it, now)) }
            PhoneProblems(state)
        }
    }
}

/** Otherwise a parent would believe that a change is in force which the other parent's save has undone. */
@Composable
private fun Overruled(child: Peer, rules: ChildRules, now: Long, navigator: Navigator) {
    val lost = rules.overruled(now)
    if (lost.isEmpty()) return
    val family by LocalGraph.current.family.info.collectAsStateWithLifecycle()
    val by = peerName(family?.peer(rules.from))
    Notice(stringResource(R.string.parent_overruled_for, peerName(child), by, sectionsText(lost)), NoticeKind.PROBLEM)
    SecondaryButton(stringResource(R.string.parent_internet_tab), { navigator.open(Routes.INTERNET) })
}

@Composable
private fun checkInText(pressed: Long, received: Long, now: Long): String =
    if (abs(received - pressed) > DISAGREE_MILLIS) {
        stringResource(R.string.parent_checkin_late, Times.at(pressed, now), Times.at(received, now))
    } else {
        Times.at(pressed, now)
    }

@Composable
private fun PhoneProblems(state: PeerState) {
    val problems = state.status?.problems ?: return
    if (problems.isEmpty()) {
        Fact(stringResource(R.string.parent_problems), stringResource(R.string.parent_problems_none))
        return
    }
    val resources = LocalResources.current
    val lines = problems.map { "• " + problemText(resources, it) }
    Notice(stringResource(R.string.parent_problems_title) + "\n" + lines.joinToString("\n"), NoticeKind.PROBLEM)
}

@Composable
fun internetText(view: InternetView, policy: Policy?, now: Long): String {
    val until = view.until?.let { timeIn(policy?.zone ?: ZoneId.systemDefault(), it, now) }
    val state = when (view.now) {
        InternetNow.UNKNOWN -> stringResource(R.string.parent_not_known)
        InternetNow.ON -> until?.let { stringResource(R.string.parent_on_until, it) } ?: stringResource(R.string.parent_on)
        InternetNow.OFF -> until?.let { stringResource(R.string.parent_off_until, it) } ?: stringResource(R.string.parent_off)
        InternetNow.SHOULD_BE_ON -> stringResource(R.string.parent_should_be_on)
        InternetNow.SHOULD_BE_OFF -> stringResource(R.string.parent_should_be_off)
        InternetNow.WRONGLY_ON -> stringResource(R.string.parent_wrongly_on)
        InternetNow.WRONGLY_OFF -> stringResource(R.string.parent_wrongly_off)
        InternetNow.NOT_ENFORCED -> stringResource(R.string.parent_not_enforced)
    }
    return if (view.rulesWaiting) state + "\n" + stringResource(R.string.parent_rules_waiting) else state
}

/** The zone the rules are written in. A policy from another phone might name one that this phone does not know. */
val Policy.zone: ZoneId
    get() = try {
        ZoneId.of(tz)
    } catch (_: java.time.DateTimeException) {
        ZoneId.systemDefault()
    }
