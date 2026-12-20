package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.core.crypto.Signer
import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.Rosters
import io.github.pbassill.homeward.core.protocol.SignedRoster
import io.github.pbassill.homeward.store.FamilyStore
import io.github.pbassill.homeward.store.Identity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps the saved roster up to date, as in PROTOCOL 5.1. Only a roster that passes the chain rule is ever saved.
 *
 * @property onStuck told whether this phone's list of phones is out of date and cannot be mended from here.
 */
class RosterSync(
    private val family: FamilyStore,
    private val signer: Signer,
    private val clock: Clock,
    private val onStuck: (Boolean) -> Unit = {},
) {
    private val lock = Mutex()

    /**
     * Returns true if it took more than one step. Then envelopes may have been refused because their sender was not
     * known yet, and the stream must be read again from the start. Throws as [RelayApi] does.
     */
    suspend fun refresh(api: RelayApi, sessions: Sessions): Boolean = lock.withLock {
        val signed = sessions.with { api.roster(it) }
        val identity = family.identity.value ?: return false
        if (signed == identity.signedRoster) return settled()
        val next = try {
            Rosters.verifyNext(identity.roster, signed)
        } catch (_: ProtocolException) {
            null
        }
        if (next != null) {
            family.updateRoster(next, signed)
            return settled()
        }
        val claimed = try {
            Rosters.claimedVersion(signed)
        } catch (e: ProtocolException) {
            Logs.warn("the relay's roster makes no sense: ${e.message}")
            onStuck(true)
            return false
        }
        val held = identity.roster.version
        when {
            claimed > held -> follow(api, sessions, identity)
            claimed < held && identity.role == Role.PARENT -> repair(api, sessions, identity)
            else -> settled()
        }
    }

    private fun settled(): Boolean {
        onStuck(false)
        return false
    }

    /** Checks each roster since ours against the one before it, and saves as far as that goes. */
    private suspend fun follow(api: RelayApi, sessions: Sessions, identity: Identity): Boolean {
        var roster = identity.roster
        var signed = identity.signedRoster
        var moved = false
        while (true) {
            val steps = sessions.with { api.rosters(it, after = roster.version) }.items
            if (steps.isEmpty()) break
            val reached = Rosters.follow(roster, signed, steps)
            if (reached.roster.version > roster.version) {
                roster = reached.roster
                signed = reached.signed
                // Saved at once: it may be the removal of the parent who signed whatever comes next.
                if (!family.updateRoster(roster, signed)) break
                moved = true
            }
            if (!reached.complete) {
                Logs.warn("a roster in the chain does not follow from the one before it")
                onStuck(true)
                return moved
            }
        }
        if (!moved) Logs.warn("the relay has no roster that follows from ours")
        onStuck(!moved)
        return moved
    }

    /** The relay was restored from a backup, so it holds an older roster than this parent's phone does. */
    private suspend fun repair(api: RelayApi, sessions: Sessions, identity: Identity): Boolean {
        val refusal = put(api, sessions, identity.signedRoster)
        if (refusal == null) return settled()
        if (refusal.status != 403 || refusal.code != "roster_issuer") {
            onStuck(true)
            return false
        }
        // The relay does not know the parent who signed ours. It knows this phone, or it would not be talking to it.
        val next = identity.roster.copy(version = identity.roster.version + 1, ts = clock.now())
        val signed = Rosters.sign(next, identity.device, signer)
        if (put(api, sessions, signed) == null) {
            onStuck(!family.updateRoster(next, signed))
        } else {
            onStuck(true)
        }
        return false
    }

    private suspend fun put(api: RelayApi, sessions: Sessions, signed: SignedRoster): RelayException? = try {
        sessions.with { api.putRoster(it, signed) }
        Logs.info("gave the relay a newer roster")
        null
    } catch (e: RelayException) {
        // Anything else is a relay that is not well, and the next stream tries again.
        if (e.status !in setOf(403, 409)) throw e
        Logs.warn("the relay did not take the roster: ${e.status} ${e.code}")
        e
    }
}
