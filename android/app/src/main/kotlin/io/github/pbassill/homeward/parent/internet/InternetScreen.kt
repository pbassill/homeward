package io.github.pbassill.homeward.parent.internet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.parent.ChildSummary
import io.github.pbassill.homeward.parent.Choice
import io.github.pbassill.homeward.parent.Routes
import io.github.pbassill.homeward.parent.timeIn
import io.github.pbassill.homeward.parent.childrenOfFamily
import io.github.pbassill.homeward.parent.internetText
import io.github.pbassill.homeward.parent.parentParts
import io.github.pbassill.homeward.parent.peerName
import io.github.pbassill.homeward.parent.rememberNow
import io.github.pbassill.homeward.parent.zone
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.Fact
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.PrimaryButton
import io.github.pbassill.homeward.ui.SecondaryButton
import io.github.pbassill.homeward.ui.SectionTitle

/** Turning the internet off or on now, and the way to the weekly times and the websites. */
@Composable
fun InternetScreen(navigator: Navigator) {
    val parts = parentParts()
    val children = childrenOfFamily()
    val rules by parts.policies.rules.collectAsStateWithLifecycle()
    val ready by parts.policies.ready.collectAsStateWithLifecycle()
    val behind by parts.policies.behind.collectAsStateWithLifecycle(emptySet())
    val now by rememberNow(everyMillis = 10_000)
    var only by rememberSaveable { mutableStateOf<String?>(null) }
    val saver = rememberSaver()
    val chosen = children.filter { only == null || it.id == only }.ifEmpty { children }

    Page(stringResource(R.string.parent_internet_tab)) {
        if (children.isEmpty()) {
            Body(stringResource(R.string.parent_no_children))
            return@Page
        }
        if (!ready) {
            Notice(stringResource(R.string.parent_rules_not_ready), NoticeKind.PROBLEM)
            return@Page
        }
        if (children.size > 1) {
            Choice(listOf<Pair<String?, String>>(null to stringResource(R.string.parent_all_children)) + children.map { it.id to peerName(it) }, only) {
                only = it
            }
        }
        chosen.forEach { child -> ChildRulesNow(child, rules[child.id], child.id in behind, saver, now) }
        SaveOutcome(saver, children)
        if (chosen.any { it.id in behind }) return@Page
        QuickControls(chosen, chosen.map { rules[it.id]?.current ?: PolicyBook.BLANK }, saver, now)

        val ids = chosen.joinToString(",") { it.id }
        SectionTitle(stringResource(R.string.parent_rules_more))
        SecondaryButton(stringResource(R.string.parent_times_title), { navigator.open(Routes.TIMES, ids) })
        SecondaryButton(stringResource(R.string.parent_sites_title), { navigator.open(Routes.SITES, ids) })
        SecondaryButton(stringResource(R.string.parent_numbers_title), { navigator.open(Routes.NUMBERS, ids) })
        Body(stringResource(R.string.parent_internet_always))
    }
}

@Composable
private fun ChildRulesNow(child: Peer, rules: ChildRules?, isBehind: Boolean, saver: RulesSaver, now: Long) {
    val graph = LocalGraph.current
    val states by graph.peerStates.states.collectAsStateWithLifecycle()
    val family by graph.family.info.collectAsStateWithLifecycle()
    val state = states[child.id]
    SectionTitle(peerName(child))
    Fact(stringResource(R.string.parent_internet_now), internetText(ChildSummary.internet(rules?.current, state, now), rules?.current, now))
    if (isBehind) return RulesBehind(child, saver)
    if (rules == null) {
        Notice(stringResource(R.string.parent_rules_none))
        return
    }
    if (rules.current.categories.isEmpty() && rules.current.allowDomains.isEmpty()) {
        Notice(stringResource(R.string.parent_rules_no_sites))
    }
    val lost = rules.overruled(now)
    if (lost.isNotEmpty()) {
        val by = peerName(family?.peer(rules.from))
        Notice(stringResource(R.string.parent_overruled, by, sectionsText(lost)), NoticeKind.PROBLEM)
        PrimaryButton(stringResource(R.string.parent_overruled_back), { saver.putBack(child.id) })
        SecondaryButton(stringResource(R.string.parent_overruled_keep), { saver.acceptTheirs(child.id) })
    }
}

private enum class Asking { OFF, ON, INSTALLS }

@Composable
private fun QuickControls(children: List<Peer>, policies: List<Policy>, saver: RulesSaver, now: Long) {
    val ids = children.map { it.id }
    val zone = policies.first().zone
    var asking by remember { mutableStateOf<Asking?>(null) }
    SecondaryButton(stringResource(R.string.parent_off_until_button), { asking = Asking.OFF })
    SecondaryButton(stringResource(R.string.parent_on_until_button), { asking = Asking.ON })
    if (policies.any { it.isPaused(now) }) {
        SecondaryButton(
            stringResource(R.string.parent_back_to_times),
            { saver.save(ids) { it.copy(blockUntil = null, allowUntil = null) } },
        )
    }

    SectionTitle(stringResource(R.string.parent_installs_title))
    val open = policies.mapNotNull { it.installsUntil }.filter { it > now }
    Body(
        when {
            open.isEmpty() -> stringResource(R.string.parent_installs_closed)
            open.size < policies.size -> stringResource(R.string.parent_installs_some, timeIn(zone, open.max(), now))
            else -> stringResource(R.string.parent_installs_open, timeIn(zone, open.max(), now))
        },
    )
    SecondaryButton(stringResource(R.string.parent_installs_allow), { asking = Asking.INSTALLS })
    if (open.isNotEmpty()) {
        SecondaryButton(stringResource(R.string.parent_installs_stop), { saver.save(ids) { it.copy(installsUntil = null) } })
    }

    asking?.let { what ->
        val title = when (what) {
            Asking.OFF -> R.string.parent_off_until_button
            Asking.ON -> R.string.parent_on_until_button
            Asking.INSTALLS -> R.string.parent_installs_allow
        }
        UntilDialog(
            stringResource(title), zone,
            onChoose = { until ->
                asking = null
                saver.save(ids) { policy ->
                    when (what) {
                        Asking.OFF -> policy.copy(blockUntil = until, allowUntil = null)
                        // "Off until" beats "on until", so it has to go for this to do anything.
                        Asking.ON -> policy.copy(blockUntil = null, allowUntil = until)
                        Asking.INSTALLS -> policy.copy(installsUntil = until)
                    }
                }
            },
            onDismiss = { asking = null },
        )
    }
}

private fun Policy.isPaused(now: Long) = listOfNotNull(blockUntil, allowUntil).any { it > now }
