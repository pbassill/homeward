package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.Rosters
import io.github.pbassill.homeward.core.protocol.SignedRoster
import io.github.pbassill.homeward.store.FamilyStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Keeps the saved roster up to date. Only a roster that passes the chain rule is ever saved. */
class RosterSync(private val family: FamilyStore) {
    private val lock = Mutex()

    /** Throws as [RelayApi] does. A roster that fails the rules is refused, and the old one stays. */
    suspend fun refresh(api: RelayApi, sessions: Sessions): Unit = lock.withLock {
        val signed = sessions.with { api.roster(it) }
        val identity = family.identity.value ?: return
        if (signed == identity.signedRoster) return
        val next = try {
            Rosters.verifyNext(identity.roster, signed)
        } catch (e: ProtocolException) {
            Logs.warn("refused the relay's roster: ${e.message}")
            if (identity.role == Role.PARENT) restore(api, sessions, identity.signedRoster)
            return
        }
        family.updateRoster(next, signed)
    }

    /** A relay restored from a backup holds an old roster. It takes ours only if ours is newer. */
    private suspend fun restore(api: RelayApi, sessions: Sessions, ours: SignedRoster) {
        try {
            sessions.with { api.putRoster(it, ours) }
            Logs.info("gave the relay a newer roster")
        } catch (e: RelayException) {
            Logs.warn("the relay kept its own roster: ${e.status} ${e.code}")
        }
    }
}
