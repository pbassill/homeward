package io.github.pbassill.homeward.parent.internet

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Family
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.Link
import io.github.pbassill.homeward.contract.PeerStates
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.Stores
import io.github.pbassill.homeward.core.encoding.HomewardJson
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.web.SiteCategories
import io.github.pbassill.homeward.core.web.WebAllowListBuilder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/** Changes made on this phone: the rules they started from, and what they came to. */
@Serializable
data class Edit(val base: Policy, val mine: Policy)

/**
 * The newest rules this phone knows for one child.
 *
 * @property from the parent phone that saved them.
 * @property edits this phone's latest changes, and any earlier ones that newer rules left out.
 * @property unshared the other parent has not been sent these rules yet.
 */
@Serializable
data class ChildRules(
    val current: Policy,
    val from: String,
    val edits: List<Edit> = emptyList(),
    val unshared: Boolean = false,
) {
    /** What I changed that is not in the rules now. A pause that has run out no longer matters. */
    fun overruled(now: Long): Set<Section> = edits.flatMapTo(LinkedHashSet()) { edit ->
        val ends = listOfNotNull(edit.mine.blockUntil, edit.mine.allowUntil)
        val over = if (ends.isNotEmpty() && ends.all { it <= now }) setOf(Section.PAUSE) else emptySet()
        PolicyMerge.missing(edit.base, edit.mine, current) - over
    }
}

enum class RulesProblem { TOO_MANY_SITES, TOO_MANY_TIMES, BAD_NUMBER, NOT_VALID }

sealed interface SaveResult {
    /** @property shared false if the other parent's phone could not be told yet. It is tried again. */
    data class Saved(val version: Long, val shared: Boolean) : SaveResult

    /** The other parent changed the same thing since the screen was opened. Nothing was sent. */
    data class Conflict(val sections: Set<Section>, val by: String) : SaveResult
    data class Invalid(val problem: RulesProblem) : SaveResult

    /** The child's phone has newer rules than this one knows, so a save would undo them unseen. Nothing was sent. */
    data object NotArrived : SaveResult

    /** Nothing was sent. */
    data object Failed : SaveResult
}

/**
 * Every child's internet rules, as this parent phone knows them. Two parents may save at the same
 * moment: the higher version wins, and whoever lost something is told and can put it back.
 */
class PolicyBook(
    stores: Stores,
    private val family: Family,
    private val link: Link,
    private val phones: PeerStates,
    private val clock: Clock,
) {
    private val store = stores.open(
        "parent-policies", StoreArea.PRIVATE, MapSerializer(String.serializer(), ChildRules.serializer()), emptyMap(),
    )
    private val lock = Mutex()

    /** Rules that a parent has chosen to replace without having seen them, by child. */
    private val givenUp = MutableStateFlow(emptyMap<String, Long>())

    /** By child device id. A child with no entry has not been given rules that this phone knows of. */
    val rules get() = store.value
    val ready get() = store.ready

    fun current(child: String): Policy = rules.value[child]?.current ?: BLANK

    /** Children whose phones have newer rules than this one knows. */
    val behind: Flow<Set<String>> = combine(store.value, phones.states, givenUp) { _, states, _ -> states.keys.filterTo(HashSet(), ::isBehind) }

    fun isBehind(child: String): Boolean = applied(child) > maxOf(current(child).version, givenUp.value[child] ?: 0)

    /** The parent would rather go on from what this phone knows than wait for the rules in force. */
    suspend fun startOver(child: String): Boolean = lock.withLock {
        givenUp.update { it + (child to applied(child)) }
        !isBehind(child)
    }

    /**
     * Saves what a screen changed from [base] to [edited]. Anything the other parent changed meanwhile is
     * kept. If both changed the same thing the result is [SaveResult.Conflict], unless [replace].
     */
    suspend fun save(child: String, base: Policy, edited: Policy, replace: Boolean = false): SaveResult = lock.withLock {
        if (!store.ready.value) return SaveResult.Failed
        if (isBehind(child)) return SaveResult.NotArrived
        val known = rules.value[child]
        val current = current(child)
        val merge = PolicyMerge.merge(base, edited, current)
        if (merge.conflicts.isNotEmpty() && !replace) {
            return SaveResult.Conflict(merge.conflicts, known?.from.orEmpty())
        }
        problemIn(merge.policy)?.let { return SaveResult.Invalid(it) }
        if (known != null && PolicyMerge.differences(merge.policy, current).isEmpty()) {
            return SaveResult.Saved(current.version, shared = !known.unshared)
        }
        send(child, merge.policy)
    }

    /** Puts back everything of mine that newer rules left out. */
    suspend fun putBack(child: String): SaveResult = lock.withLock {
        val known = rules.value[child] ?: return SaveResult.Failed
        if (isBehind(child)) return SaveResult.NotArrived
        val merged = known.edits.fold(known.current) { now, edit -> PolicyMerge.merge(edit.base, edit.mine, now).policy }
        problemIn(merged)?.let { return SaveResult.Invalid(it) }
        send(child, merged)
    }

    /** The parent is content with the rules as they are. */
    suspend fun acceptTheirs(child: String) = lock.withLock {
        change(child) { it?.copy(edits = emptyList()) }
    }

    /** A copy of what another parent phone sent to a child. Throws if it must be offered again. */
    suspend fun receive(incoming: Incoming): Unit = lock.withLock {
        val copy = incoming.payload as Payload.PolicyCopy
        val from = incoming.from.id
        val known = rules.value[copy.child]
        when {
            known == null || copy.policy.version > known.current.version -> adopt(copy, from)
            copy.policy.version < known.current.version || from == known.from -> Unit
            PolicyMerge.differences(copy.policy, known.current).isEmpty() -> Unit
            // Both were saved at once under one number, and the child took whichever came first. Every phone
            // picks the same winner, and the winner sends both sets of changes again under a higher number.
            from < known.from -> adopt(copy, from)
            known.from == self() -> settle(copy, known)
        }
    }

    /** Tells the other parent about rules that could not be shared when they were saved. */
    suspend fun shareAgain() = lock.withLock {
        for ((child, known) in rules.value.filterValues { it.unshared }) {
            if (share(child, known.current)) change(child) { it?.copy(unshared = false) }
        }
    }

    /**
     * Everything again in this phone's name, under the same version. A parent who has just joined has none of it, and
     * the relay and every phone drop what came from a parent who has left. Throws if something could not be queued.
     */
    suspend fun sendAgain() = lock.withLock {
        val children = family.info.value?.children.orEmpty().mapTo(HashSet()) { it.id }
        for ((child, known) in rules.value.filterKeys { it in children }) {
            link.send(Payload.PolicyCopy(child, known.current), Address.PARENTS)
            if (applied(child) < known.current.version) link.send(Payload.SetPolicy(known.current), child)
        }
    }

    private suspend fun settle(copy: Payload.PolicyCopy, known: ChildRules) {
        val base = known.edits.lastOrNull()?.base ?: known.current
        val merged = PolicyMerge.merge(base, known.current, copy.policy).policy
        val result = send(copy.child, if (problemIn(merged) == null) merged else known.current)
        check(result is SaveResult.Saved) { "could not settle two sets of rules" }
    }

    private suspend fun adopt(copy: Payload.PolicyCopy, from: String) {
        val saved = change(copy.child) { known ->
            val lost = known?.edits.orEmpty().filter { PolicyMerge.missing(it.base, it.mine, copy.policy).isNotEmpty() }
            ChildRules(copy.policy, from, lost)
        }
        check(saved) { "the other parent's rules could not be saved" }
    }

    private suspend fun send(child: String, wanted: Policy): SaveResult {
        val self = self() ?: return SaveResult.Failed
        val known = rules.value[child]
        val before = current(child)
        val next = wanted.copy(version = nextVersion(child), updatedAt = clock.now())
        if (HomewardJson.encodeToString(Policy.serializer(), next).toByteArray().size > MAX_BYTES) {
            return SaveResult.Invalid(RulesProblem.TOO_MANY_SITES)
        }
        try {
            link.send(Payload.SetPolicy(next), child)
        } catch (e: IllegalStateException) {
            Logs.warn("the rules could not be sent", e)
            return SaveResult.Failed
        }
        val shared = share(child, next)
        // Changes made one after another count as one, from the last rules that somebody else saved. So an earlier
        // one is not forgotten, and what I have undone myself is not lost.
        val last = known?.edits?.lastOrNull()?.takeIf { known.from == self && it.mine == before }
        val stillLost = (known?.edits.orEmpty() - listOfNotNull(last).toSet()).filter {
            PolicyMerge.missing(it.base, it.mine, before).isNotEmpty() && PolicyMerge.missing(it.base, it.mine, next).isNotEmpty()
        }
        val edits = (stillLost + Edit(last?.base ?: before, next)).takeLast(MAX_EDITS)
        change(child) { ChildRules(next, self, edits, unshared = !shared) }
        return SaveResult.Saved(next.version, shared)
    }

    private suspend fun share(child: String, policy: Policy): Boolean = try {
        link.send(Payload.PolicyCopy(child, policy), Address.PARENTS)
        true
    } catch (e: IllegalStateException) {
        Logs.warn("the other parent could not be told about the rules", e)
        false
    }

    private suspend fun change(child: String, change: (ChildRules?) -> ChildRules?): Boolean = store.update { all ->
        val next = change(all[child])
        if (next == null) all - child else all + (child to next)
    }

    /** Above anything the child's phone has applied, even if this phone has forgotten its own rules. */
    private fun nextVersion(child: String): Long = maxOf(current(child).version, applied(child)) + 1

    /** What the child's phone says it has. */
    private fun applied(child: String): Long =
        phones.states.value[child]?.status?.policyVersion?.takeIf { it in 0..HIGHEST_BELIEVABLE } ?: 0

    private fun problemIn(policy: Policy): RulesProblem? = when {
        policy.schedules.size > Policy.MAX_SCHEDULES -> RulesProblem.TOO_MANY_TIMES
        policy.sosSms.size > Policy.MAX_SMS_NUMBERS || !policy.sosSms.all(Policy::isPhoneNumber) -> RulesProblem.BAD_NUMBER
        policy.copy(version = 1).problems().isNotEmpty() -> RulesProblem.NOT_VALID
        WebAllowListBuilder.build(policy, SiteCategories.builtIn).list == null -> RulesProblem.TOO_MANY_SITES
        else -> null
    }

    private fun self(): String? = family.info.value?.self?.id

    companion object {
        /** What a child's phone has before any rules are made: no times, and no websites. */
        val BLANK = Policy(version = 0, updatedAt = 0)
        private const val MAX_EDITS = 5
        private const val MAX_BYTES = 60 * 1024
        private const val HIGHEST_BELIEVABLE = 1_000_000_000_000L
    }
}
