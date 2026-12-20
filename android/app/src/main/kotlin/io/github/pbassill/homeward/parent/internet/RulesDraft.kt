package io.github.pbassill.homeward.parent.internet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.parent.childrenOfFamily
import io.github.pbassill.homeward.parent.parentParts
import io.github.pbassill.homeward.parent.peerName
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.ConfirmDialog
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.PrimaryButton
import io.github.pbassill.homeward.ui.SecondaryButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** One change, for one or more children, and what became of it. It is finished even if the screen is left. */
class RulesSaver(private val book: PolicyBook, private val scope: CoroutineScope) {
    /** Two parents changed the same thing. [again] saves this parent's version over the other's. */
    class Clash(val children: Map<String, SaveResult.Conflict>, val again: () -> Unit)

    var busy by mutableStateOf(false)
        private set
    var results by mutableStateOf(emptyMap<String, SaveResult>())
        private set
    var clash by mutableStateOf<Clash?>(null)
        private set

    /** @param base what each child's rules were when the parent began. */
    fun save(
        children: List<String>,
        base: (String) -> Policy = book::current,
        replace: Boolean = false,
        onSaved: () -> Unit = {},
        change: (Policy) -> Policy,
    ) {
        if (busy) return
        busy = true
        clash = null
        val before = children.associateWith(base)
        scope.launch {
            try {
                val outcome = before.mapValues { (child, policy) -> book.save(child, policy, change(policy), replace) }
                results = outcome
                val conflicts = outcome.mapNotNull { (child, result) -> (result as? SaveResult.Conflict)?.let { child to it } }.toMap()
                if (conflicts.isNotEmpty()) {
                    clash = Clash(conflicts) { save(conflicts.keys.toList(), before::getValue, replace = true, onSaved, change) }
                }
                if (outcome.values.all { it is SaveResult.Saved }) onSaved()
            } finally {
                busy = false
            }
        }
    }

    fun startOver(child: String) {
        scope.launch { book.startOver(child) }
    }

    fun putBack(child: String) {
        scope.launch { results = mapOf(child to book.putBack(child)) }
    }

    fun acceptTheirs(child: String) {
        scope.launch { book.acceptTheirs(child) }
    }

    fun dismissClash() {
        clash = null
        results = emptyMap()
    }
}

@Composable
fun rememberSaver(): RulesSaver {
    val parts = parentParts()
    return remember(parts) { RulesSaver(parts.policies, parts.graph.scope) }
}

/** The rules in force have not reached this phone. Saving now would undo them, so the parent has to choose that. */
@Composable
fun RulesBehind(child: Peer, saver: RulesSaver) {
    var asking by remember(child.id) { mutableStateOf(false) }
    val name = peerName(child)
    Notice(stringResource(R.string.parent_rules_behind, name), NoticeKind.PROBLEM)
    SecondaryButton(stringResource(R.string.parent_rules_start_over), { asking = true }, danger = true)
    if (asking) {
        ConfirmDialog(
            stringResource(R.string.parent_rules_start_over), stringResource(R.string.parent_rules_start_over_text, name),
            stringResource(R.string.parent_rules_start_over),
            onConfirm = {
                asking = false
                saver.startOver(child.id)
            },
            onDismiss = { asking = false },
        )
    }
}

/** Says what became of a save, and asks when both parents changed the same thing. */
@Composable
fun SaveOutcome(saver: RulesSaver, children: List<Peer>, onKeepTheirs: () -> Unit = {}) {
    saver.results.forEach { (child, result) ->
        val name = peerName(children.firstOrNull { it.id == child })
        when (result) {
            is SaveResult.Saved ->
                if (result.shared) {
                    Notice(stringResource(R.string.parent_rules_sent, name))
                } else {
                    Notice(stringResource(R.string.parent_rules_not_shared, name), NoticeKind.PROBLEM)
                }
            is SaveResult.Invalid -> Notice(stringResource(textFor(result.problem)), NoticeKind.PROBLEM)
            SaveResult.Failed -> Notice(stringResource(R.string.parent_rules_failed, name), NoticeKind.PROBLEM)
            SaveResult.NotArrived -> Notice(stringResource(R.string.parent_rules_behind, name), NoticeKind.PROBLEM)
            is SaveResult.Conflict -> Unit
        }
    }
    saver.clash?.let { clash ->
        val family by LocalGraph.current.family.info.collectAsStateWithLifecycle()
        val lines = clash.children.map { (child, conflict) ->
            stringResource(
                R.string.parent_clash_line,
                peerName(family?.peer(conflict.by)), sectionsText(conflict.sections), peerName(family?.peer(child)),
            )
        }
        ConfirmDialog(
            stringResource(R.string.parent_clash_title),
            lines.joinToString("\n") + "\n\n" + stringResource(R.string.parent_clash_text),
            stringResource(R.string.parent_clash_mine),
            onConfirm = clash.again,
            onDismiss = {
                saver.dismissClash()
                onKeepTheirs()
            },
        )
    }
}

@Composable
fun sectionsText(sections: Set<Section>): String = sections.map {
    stringResource(
        when (it) {
            Section.PAUSE -> R.string.parent_section_pause
            Section.TIMES -> R.string.parent_section_times
            Section.CATEGORIES -> R.string.parent_section_categories
            Section.EXTRA_SITES -> R.string.parent_section_extra
            Section.BLOCKED_SITES -> R.string.parent_section_blocked
            Section.STRICT -> R.string.parent_section_strict
            Section.INSTALLS -> R.string.parent_section_installs
            Section.NUMBERS -> R.string.parent_section_numbers
            Section.TIME_ZONE -> R.string.parent_section_zone
        },
    )
}.joinToString(", ")

private fun textFor(problem: RulesProblem): Int = when (problem) {
    RulesProblem.TOO_MANY_SITES -> R.string.parent_rules_too_many_sites
    RulesProblem.TOO_MANY_TIMES -> R.string.parent_rules_too_many_times
    RulesProblem.BAD_NUMBER -> R.string.parent_number_bad
    RulesProblem.NOT_VALID -> R.string.parent_rules_not_valid
}

/** An unsaved edit. Kept for as long as the app runs, so that leaving the screen does not lose it. */
class Draft(val base: Map<String, Policy>) {
    private val start = base.values.first()
    var policy by mutableStateOf(start)
    val isChanged: Boolean get() = policy != start
}

/** @property copy puts the part that this screen edits into a child's rules. */
class DraftScreen(val draft: Draft, val children: List<Peer>, val saver: RulesSaver, private val copy: (Policy, Policy) -> Policy) {
    fun save(onSaved: () -> Unit) =
        saver.save(children.map { it.id }, draft.base::getValue, onSaved = onSaved) { copy(it, draft.policy) }
}

/**
 * The frame of a screen that edits one part of the rules of one or more children: the draft, the save button
 * and what came of it. [argument] is their ids, joined by commas.
 */
@Composable
fun EditRules(argument: String?, name: String, copy: (into: Policy, from: Policy) -> Policy, content: @Composable (Draft) -> Unit) {
    val parts = parentParts()
    val ids = argument.orEmpty().split(',')
    val children = childrenOfFamily().filter { it.id in ids }
    val ready by parts.policies.ready.collectAsStateWithLifecycle()
    if (children.isEmpty() || !ready) {
        Notice(stringResource(R.string.parent_rules_not_ready), NoticeKind.PROBLEM)
        return
    }
    val place = "$name:${children.joinToString(",") { it.id }}"
    fun fresh() = Draft(children.associate { it.id to parts.policies.current(it.id) })
    var draft by remember(place) { mutableStateOf(parts.drafts.getOrPut(place, ::fresh)) }
    fun startAgain() {
        draft = fresh()
        parts.drafts[place] = draft
    }

    val saver = rememberSaver()
    val behind by parts.policies.behind.collectAsStateWithLifecycle(emptySet())
    children.filter { it.id in behind }.forEach { RulesBehind(it, saver) }
    val rules by parts.policies.rules.collectAsStateWithLifecycle()
    // Nothing has been typed yet, so show the newest rules, including any that the other parent has just saved.
    LaunchedEffect(rules) { if (!draft.isChanged) startAgain() }

    Body(stringResource(R.string.parent_rules_for, children.map { peerName(it) }.joinToString(", ")))
    val different = children.drop(1).any { copy(draft.base.getValue(children[0].id), draft.base.getValue(it.id)) != draft.base.getValue(children[0].id) }
    if (different) Notice(stringResource(R.string.parent_rules_differ, peerName(children[0])), NoticeKind.PROBLEM)
    key(draft) { content(draft) }
    if (draft.isChanged) Notice(stringResource(R.string.parent_rules_unsaved))
    val screen = DraftScreen(draft, children, saver, copy)
    PrimaryButton(
        stringResource(R.string.parent_rules_save), { screen.save(::startAgain) },
        enabled = (draft.isChanged || different) && children.none { it.id in behind }, busy = saver.busy,
    )
    if (draft.isChanged) SecondaryButton(stringResource(R.string.parent_rules_discard), ::startAgain)
    SaveOutcome(saver, children, onKeepTheirs = ::startAgain)
}
