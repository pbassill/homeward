package io.github.pbassill.homeward.pairing

import io.github.pbassill.homeward.SoftwareVault
import io.github.pbassill.homeward.contract.AddPhoneState
import io.github.pbassill.homeward.contract.PairingError
import io.github.pbassill.homeward.contract.PairingException
import io.github.pbassill.homeward.contract.fakes.FakeClock
import io.github.pbassill.homeward.contract.fakes.FakeOwnership
import io.github.pbassill.homeward.contract.fakes.FakeProblems
import io.github.pbassill.homeward.contract.fakes.FakeStores
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.PairingCode
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.link.Connection
import io.github.pbassill.homeward.link.FakeRelay
import io.github.pbassill.homeward.link.JoinRequest
import io.github.pbassill.homeward.link.RelayApi
import io.github.pbassill.homeward.link.RosterSync
import io.github.pbassill.homeward.link.Sessions
import io.github.pbassill.homeward.store.FamilyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real phones, apart from the Keystore, pairing through [FakeRelay] over a real socket. */
class PairingManagerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relay = FakeRelay().start()
    private val clock = FakeClock()

    private inner class Phone(deviceOwner: Boolean = false) {
        val vault = SoftwareVault()
        val stores = FakeStores()
        val store = FamilyStore(stores, FakeProblems(), scope)
        val sync = RosterSync(store, vault.signer, clock)
        var wiped = false
        private val api by lazy { RelayApi(relay.url) }
        private val sessions by lazy {
            val me = checkNotNull(store.identity.value)
            Sessions(api, me.family, me.device, vault.signer, clock)
        }
        val pairing = PairingManager(
            store, vault, FakeOwnership(deviceOwner), clock, true, ::RelayApi,
            connection = { Connection(api, sessions) },
            refreshRoster = { sync.refresh(api, sessions) },
            wipe = { wiped = true },
            pollMillis = 20,
        )

        suspend fun refresh() = sync.refresh(api, sessions)

        fun names() = store.info.value?.everyone.orEmpty().map { it.name }
    }

    @After
    fun tearDown() {
        scope.cancel()
        relay.close()
    }

    private suspend fun founder() = Phone().also { it.pairing.createFamily(relay.url, relay.setupToken, "Parent 1") }

    private class Adding(val states: MutableStateFlow<AddPhoneState?>) {
        suspend fun code(): String = withTimeout(20_000) {
            (states.filterNotNull().first { it !is AddPhoneState.Added } as AddPhoneState.ShowCode).qrText
        }

        suspend fun end(): AddPhoneState = withTimeout(20_000) { states.filterNotNull().first { it !is AddPhoneState.ShowCode } }
    }

    private fun Phone.add(role: Role, name: String): Adding {
        val states = MutableStateFlow<AddPhoneState?>(null)
        scope.launch { pairing.addPhone(role, name).collect { states.value = it } }
        return Adding(states)
    }

    private suspend fun errorOf(block: suspend () -> Unit): PairingError? = try {
        block()
        null
    } catch (e: PairingException) {
        e.error
    }

    @Test
    fun `a family of four`() = runBlocking {
        val parent1 = founder()
        val phones = listOf(
            Triple(Phone(), Role.PARENT, "Parent 2"),
            Triple(Phone(deviceOwner = true), Role.CHILD, "Child 1"),
            Triple(Phone(deviceOwner = true), Role.CHILD, "Child 2"),
        )
        for ((phone, role, name) in phones) {
            val adding = parent1.add(role, name)
            assertEquals(role, phone.pairing.join(adding.code()))
            assertEquals(AddPhoneState.Added(phone.store.identity.value!!.device), adding.end())
        }
        val all = listOf("Parent 1", "Parent 2", "Child 1", "Child 2")
        assertEquals(all, parent1.names())
        for ((phone) in phones) {
            phone.refresh()
            assertEquals(all.toSet(), phone.names().toSet())
        }
        // Only a parent's phone holds the key that opens an SOS.
        assertNotNull(phones[0].first.store.contentKeys()?.parents?.private)
        assertNull(phones[1].first.store.contentKeys()?.parents?.private)
    }

    @Test
    fun `a phone that is not prepared cannot be a child's phone`() = runBlocking {
        val adding = founder().add(Role.CHILD, "Child 1")
        val child = Phone(deviceOwner = false)
        val code = adding.code()
        assertEquals(PairingError.NOT_DEVICE_OWNER, errorOf { child.pairing.join(code) })
        assertNull(child.store.identity.value)
    }

    @Test
    fun `an answer from someone who has not seen the code is not added`() = runBlocking {
        val parent = founder()
        val adding = parent.add(Role.PARENT, "Parent 2")
        val code = PairingCode.parse(adding.code(), allowLoopbackHttp = true)
        val signPub = SoftwareVault().createSigningKey()
        RelayApi(relay.url).requestJoin(code.joinId, JoinRequest(Ids.random(), signPub, "A".repeat(43)))
        assertEquals(AddPhoneState.Failed(PairingError.WRONG_PHONE), adding.end())
        assertEquals(1, parent.store.info.value?.everyone?.size)
    }

    @Test
    fun `codes run out and cannot be used twice`() = runBlocking {
        val parent = founder()
        val adding = parent.add(Role.PARENT, "Parent 2")
        val code = adding.code()
        Phone().pairing.join(code)
        adding.end()
        assertEquals(PairingError.RELAY_REFUSED, errorOf { Phone().pairing.join(code) })
        relay.forgetJoins()
        assertEquals("the relay says when it is over", PairingError.CODE_EXPIRED, errorOf { Phone().pairing.join(code) })
        assertEquals(PairingError.BAD_CODE, errorOf { Phone().pairing.join("https://example.org") })
    }

    @Test
    fun `a new phone with a wrong clock can still join`() = runBlocking {
        val parent = founder()
        val adding = parent.add(Role.PARENT, "Parent 2")
        val code = adding.code()
        val phone = Phone()
        clock.wall += 40L * 24 * 60 * 60_000
        assertEquals(Role.PARENT, phone.pairing.join(code))
        clock.wall -= 40L * 24 * 60 * 60_000
        assertTrue(adding.end() is AddPhoneState.Added)
    }

    @Test
    fun `an answer that is lost on the way does not add the phone twice or call it failed`() = runBlocking {
        val parent1 = founder()
        val adding = parent1.add(Role.PARENT, "Parent 2")
        var lost = 1
        relay.afterwards = { request -> if (request.method == "PUT" && lost-- > 0) MockResponse(code = 502) else null }
        val parent2 = Phone()
        parent2.pairing.join(adding.code())
        assertEquals(AddPhoneState.Added(parent2.store.identity.value!!.device), adding.end())
        assertEquals(2, parent1.names().size)
        assertEquals(2, relay.rosters.size)
    }

    @Test
    fun `a change whose answer was lost counts even if the other parent has made one since`() = runBlocking {
        val parent1 = founder()
        val parent2 = Phone()
        val first = parent1.add(Role.PARENT, "Parent 2")
        parent2.pairing.join(first.code())
        first.end()
        val child = Phone(deviceOwner = true)
        val second = parent1.add(Role.CHILD, "Child 1")
        child.pairing.join(second.code())
        val childId = (second.end() as AddPhoneState.Added).peerId
        parent2.refresh()
        var lost = 1
        relay.afterwards = { request ->
            if (request.method == "PUT" && lost-- > 0) {
                runBlocking {
                    parent2.refresh()
                    parent2.pairing.remove(childId)
                }
                MockResponse(code = 502)
            } else {
                null
            }
        }
        val third = Phone()
        val adding = parent1.add(Role.PARENT, "Third")
        third.pairing.join(adding.code())
        assertTrue(adding.end() is AddPhoneState.Added)
        parent1.refresh()
        assertEquals("added once, and the child is still gone", setOf("Parent 1", "Parent 2", "Third"), parent1.names().toSet())
        assertEquals(3, parent1.names().size)
    }

    @Test
    fun `gives up waiting when the code runs out`() = runBlocking {
        val adding = founder().add(Role.PARENT, "Parent 2")
        adding.code()
        clock.advance(11 * 60_000)
        assertEquals(AddPhoneState.Failed(PairingError.CODE_EXPIRED), adding.end())
    }

    @Test
    fun `reports what went wrong when starting a family`() = runBlocking {
        val phone = Phone()
        assertEquals(PairingError.WRONG_SETUP_TOKEN, errorOf { phone.pairing.createFamily(relay.url, "wrong", "Parent 1") })
        assertEquals(PairingError.WRONG_SETUP_TOKEN, errorOf { phone.pairing.createFamily(relay.url, "not\nsafe", "Parent 1") })
        assertEquals(PairingError.BAD_RELAY_ADDRESS, errorOf { phone.pairing.createFamily("http://relay.example.org", "t", "Parent 1") })
        assertEquals(PairingError.BAD_NAME, errorOf { phone.pairing.createFamily(relay.url, "t", " ") })
        relay.interfere = { MockResponse(code = 503) }
        assertEquals(PairingError.OFFLINE, errorOf { phone.pairing.createFamily(relay.url, relay.setupToken, "Parent 1") })
        assertNull(phone.store.identity.value)
        relay.interfere = { null }
        phone.pairing.createFamily(relay.url, relay.setupToken, "Parent 1")
        assertEquals(PairingError.ALREADY_PAIRED, errorOf { phone.pairing.createFamily(relay.url, relay.setupToken, "Parent 1") })
    }

    @Test
    fun `says so when the keys cannot be saved`() = runBlocking {
        val phone = Phone()
        phone.stores.full = true
        assertEquals(PairingError.STORAGE, errorOf { phone.pairing.createFamily(relay.url, relay.setupToken, "Parent 1") })
    }

    @Test
    fun `two parents can change the family at the same time`() = runBlocking {
        val parent1 = founder()
        val parent2 = Phone()
        val first = parent1.add(Role.PARENT, "Parent 2")
        parent2.pairing.join(first.code())
        first.end()
        val here = parent1.add(Role.PARENT, "Third")
        val there = parent2.add(Role.PARENT, "Fourth")
        Phone().pairing.join(here.code())
        assertTrue(here.end() is AddPhoneState.Added)
        // This parent has not heard of the third phone, so the relay turns its first try down.
        Phone().pairing.join(there.code())
        assertTrue(there.end() is AddPhoneState.Added)
        parent1.refresh()
        assertEquals(setOf("Parent 1", "Parent 2", "Third", "Fourth"), parent1.names().toSet())
    }

    @Test
    fun `a new phone gets in even if the other parent changes the family before it has looked`() = runBlocking {
        val parent1 = founder()
        val parent2 = Phone()
        val first = parent1.add(Role.PARENT, "Parent 2")
        parent2.pairing.join(first.code())
        first.end()

        relay.interfere = { request ->
            val path = request.url.encodedPath
            if (path.startsWith("/v1/joins/") && path.endsWith("/roster")) MockResponse(code = 503) else null
        }
        val third = Phone()
        val adding = parent1.add(Role.PARENT, "Third")
        val joining = scope.async { errorOf { third.pairing.join(adding.code()) } }
        val added = adding.end() as AddPhoneState.Added
        parent2.refresh()
        parent2.pairing.remove(parent1.store.identity.value!!.device)
        relay.interfere = { null }

        assertNull(withTimeout(20_000) { joining.await() })
        assertEquals(added.peerId, third.store.identity.value?.device)
        third.refresh()
        assertEquals("the stream brings it up to date", setOf("Parent 2", "Third"), third.names().toSet())
    }

    @Test
    fun `a parent removes a phone, and a child cannot`() = runBlocking {
        val parent = founder()
        val child = Phone(deviceOwner = true)
        val adding = parent.add(Role.CHILD, "Child 1")
        child.pairing.join(adding.code())
        adding.end()
        val parentId = parent.store.identity.value!!.device
        assertEquals(PairingError.NOT_ALLOWED, errorOf { child.pairing.remove(parentId) })
        assertEquals(PairingError.NOT_ALLOWED, errorOf { parent.pairing.remove(parentId) })
        parent.pairing.remove(child.store.identity.value!!.device)
        assertEquals(listOf("Parent 1"), parent.names())
    }
}
