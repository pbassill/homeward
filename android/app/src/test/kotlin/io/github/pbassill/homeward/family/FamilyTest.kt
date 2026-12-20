package io.github.pbassill.homeward.family

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import io.github.pbassill.homeward.child.ImOk
import io.github.pbassill.homeward.child.OkResult
import io.github.pbassill.homeward.contract.AddPhoneState
import io.github.pbassill.homeward.contract.LinkState
import io.github.pbassill.homeward.contract.LocationMode
import io.github.pbassill.homeward.contract.MediaItem
import io.github.pbassill.homeward.contract.Notices
import io.github.pbassill.homeward.contract.StartReason
import io.github.pbassill.homeward.contract.Stopping
import io.github.pbassill.homeward.core.crypto.ContentKeys
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.ParentsKey
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.encoding.HomewardJson
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Envelope
import io.github.pbassill.homeward.core.protocol.EnvelopeCrypto
import io.github.pbassill.homeward.core.protocol.MediaTrack
import io.github.pbassill.homeward.core.protocol.PairingCode
import io.github.pbassill.homeward.core.protocol.ParsedPayload
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadCodec
import io.github.pbassill.homeward.core.protocol.PayloadType
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.guard.AdminReceiver
import io.github.pbassill.homeward.guard.GuardController
import io.github.pbassill.homeward.guard.policy.BrowserPolicy
import io.github.pbassill.homeward.guard.vpn.HomewardVpnService
import io.github.pbassill.homeward.link.FakeRelay
import io.github.pbassill.homeward.parent.internet.SaveResult
import io.github.pbassill.homeward.parent.place.WatchLease
import io.github.pbassill.homeward.parent.problemText
import io.github.pbassill.homeward.sos.Sos
import io.github.pbassill.homeward.sos.SosMachine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * Whole phones, each with the real app, talking through a relay: what one phone does is checked on another.
 * Robolectric stands in for Android, so this shows that the parts fit together, not what a real phone does.
 *
 * The relay here is [FakeRelay]. [RealRelayTest] runs all of this against the real one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
open class FamilyTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val policy = app.getSystemService(DevicePolicyManager::class.java)
    private val users = app.getSystemService(UserManager::class.java)
    private val places = shadowOf(app.getSystemService(LocationManager::class.java))
    private val admin = ComponentName(app, AdminReceiver::class.java)
    /** Null runs against [FakeRelay]. */
    protected open val realRelay: RealRelay? = null
    private val relay = FakeRelay().apply { now = System::currentTimeMillis }
    private lateinit var vpn: ServiceController<HomewardVpnService>

    protected lateinit var parent1: Phone
    protected lateinit var parent2: Phone
    protected lateinit var child: Phone
    private val parents get() = listOf(parent1, parent2)
    private val phones get() = parents + child
    private var keys: ContentKeys? = null
    private var timeAt = System.nanoTime()

    @Before
    fun setUp() {
        if (realRelay == null) relay.start()
        shadowOf(policy).setDeviceOwner(admin)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        places.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        places.setLocationEnabled(true)
        val browser = ApplicationInfo().apply {
            packageName = BrowserPolicy.VANADIUM
            enabled = true
            flags = ApplicationInfo.FLAG_INSTALLED
        }
        shadowOf(app.packageManager).installPackage(
            PackageInfo().apply {
                packageName = BrowserPolicy.VANADIUM
                applicationInfo = browser
            },
        )
        vpn = Robolectric.buildService(HomewardVpnService::class.java).create()
        parent1 = Phone(app, folder.newFolder())
        parent2 = Phone(app, folder.newFolder())
        child = Phone(app, folder.newFolder())
        phones.forEach { it.start() }
    }

    @After
    fun tearDown() {
        runBlocking { phones.map { launch { it.die() } }.joinAll() }
        vpn.destroy()
        relay.close()
    }

    @Test
    fun `a day in the family, from pairing to the end of an SOS`() = inFamily {
        assertEquals(listOf("Child 1", "Parent 1", "Parent 2"), child.graph.family.info.value?.everyone?.mapNotNull { it.name }?.sorted())
        messages()
        rules()
        problems()
        map()
        emergency()
        if (realRelay == null) everyKindOfMessageWasSent()
    }

    private suspend fun messages() {
        val sent = parent1.graph.messages.send("Dinner is ready", urgent = false, to = Address.ALL)
        until("the others have the message") {
            listOf(parent2, child).all { phone -> phone.graph.messages.messages.value.any { it.text == "Dinner is ready" } }
        }
        fun receipt() = parent1.graph.messages.messages.value.single().receipts[child.id]
        until("the sender knows it was delivered") { receipt()?.deliveredAt != null }
        assertNull("but nobody has read it", receipt()?.seenAt)
        child.graph.messages.markSeen(sent.id)
        until("the sender knows it was read") { receipt()?.seenAt != null }

        assertEquals(OkResult.SENT, ImOk.send(child.graph))
        until("both parents know the child is OK") { parents.all { it.heardFrom(child)?.checkInAt != null } }
    }

    private suspend fun rules() {
        val guard = child.graph.guard as GuardController
        val later = System.currentTimeMillis() + 3_600_000
        val first = parent1.parts.policies
        val blank = first.current(child.id)
        val strict = blank.copy(blockUntil = later, installsUntil = later, allowDomains = listOf("example.org"), sosSms = listOf("+447700900123"))
        assertTrue(first.save(child.id, blank, strict) is SaveResult.Saved)
        until("the rules are in force") { guard.health.value.policyVersion == 1L }
        assertFalse("the clock", guard.dnsRules.internetOn)
        assertEquals("when it changes", later, guard.setup.value.internetChangesAt)
        assertEquals("the browser", listOf("example.org"), allowedSites())
        assertFalse("the install window is open", users.hasUserRestriction(UserManager.DISALLOW_INSTALL_APPS))

        val second = parent2.parts.policies
        until("the other parent has a copy") { second.current(child.id).version == 1L }
        val now = second.current(child.id)
        val relaxed = now.copy(blockUntil = null, installsUntil = null, allowDomains = now.allowDomains + "example.net")
        assertTrue(second.save(child.id, now, relaxed) is SaveResult.Saved)
        until("the other parent's change is in force") { guard.health.value.policyVersion == 2L }
        assertTrue(guard.dnsRules.internetOn)
        assertEquals(listOf("example.net", "example.org"), allowedSites())
        assertTrue("the install window has closed", users.hasUserRestriction(UserManager.DISALLOW_INSTALL_APPS))
        until("the first parent sees the new rules, and that the phone has them") {
            first.current(child.id).version == 2L && parent1.heardFrom(child)?.status?.policyVersion == 2L
        }
    }

    private fun allowedSites() =
        policy.getApplicationRestrictions(admin, BrowserPolicy.VANADIUM).getStringArray("URLAllowlist").orEmpty().sorted()

    private suspend fun problems() {
        until("what the guard found reaches a parent") {
            StatusProblem.WEB_FILTER_UNCONFIRMED.name in parent2.heardFrom(child)?.status?.problems.orEmpty()
        }
        val found = checkNotNull(parent2.heardFrom(child)?.status).problems
        assertTrue(StatusProblem.RECOVERY_CODE_NOT_SAVED.name in found)
        for (code in found) assertFalse("$code is said in words", code in problemText(app.resources, code))
    }

    private suspend fun map() = coroutineScope {
        assertEquals(LocationMode.IDLE, child.graph.location.mode.value)
        val watching = launch(Dispatchers.Default) { WatchLease(parent1.graph.link, parent1.graph.clock).keep(listOf(child.id)) }
        until("the child's phone looks harder") { child.graph.location.mode.value == LocationMode.WATCHED }
        until("both parents see the place") {
            childIsAt(51.5)
            parents.all { it.heardFrom(child)?.location?.lat == 51.5 }
        }
        watching.cancel()
    }

    private suspend fun emergency() {
        val sosId = raise()
        val first = checkNotNull(parent1.alert)
        assertEquals("the place it already knew goes with the alert", 51.5, first.locations.first().lat, 0.0)
        until("the child's phone follows as closely as it can") { child.graph.location.mode.value == LocationMode.SOS }
        until("the parents can follow") {
            childIsAt(51.6)
            parents.all { it.alert?.latestLocation?.lat == 51.6 }
        }

        parent1.parts.alerts.acknowledge(first)
        assertFalse("silent here", parent1.siren.sounding)
        until("the other parent knows that someone is on it") { parent1.id in parent2.alert?.seenBy.orEmpty() }
        assertTrue("but it still sounds there", parent2.siren.sounding)

        for (parent in parents) {
            val sound = untilRecorded(parent, sosId, MediaTrack.AUDIO).first()
            assertTrue(SosStandIn.MARK in parent.graph.mediaDownload.open(sound).decodeToString())
        }

        assertEquals(OkResult.SENT, ImOk.send(child.graph))
        until("the parents hear that the child is OK") { parents.all { it.alert?.safeAt != null } }
        assertTrue("which does not end it", childSos != null && parent2.alert?.isActive == true)

        endOfAnotherSosChangesNothing(sosId)

        assertTrue(parent2.parts.alerts.end(checkNotNull(parent2.alert)))
        until("it is over on every phone") { childSos == null && parent1.alert?.isActive == false && !parent2.siren.sounding }
        assertEquals(parent2.id, parent1.alert?.endedBy)
        until("the camera and the microphone are let go") { child.hardware.inUse == 0 && !child.hardware.awake }
        until("the location rests") { child.graph.location.mode.value != LocationMode.SOS }
        until("the child's phone has confirmed it to both") { parents.all { it.alert?.stopping == Stopping.CONFIRMED } }

        val picture = untilRecorded(parent1, sosId, MediaTrack.AV).first()
        assertTrue("the last file is kept too", "picture" in parent1.graph.mediaDownload.open(picture).decodeToString())
        until("nothing is left on the child's phone") {
            child.graph.mediaUpload.backlog.value.segments == 0 && child.plainRecordings().isEmpty()
        }
        assertEquals(sosId, parent2.graph.mediaDownload.recordings().single().sosId)
        parent2.graph.mediaDownload.deleteAll(sosId)
        assertTrue(parent1.graph.mediaDownload.recordings().isEmpty())
    }

    private suspend fun endOfAnotherSosChangesNothing(sosId: String) {
        parent1.graph.link.send(Payload.SosEnd(Ids.random(), 1), child.id).let { assertTrue(parent1.graph.link.awaitAccepted(it.id, 10_000)) }
        val after = parent1.graph.messages.send("Still there?", urgent = false, to = child.id)
        until("the child's phone has dealt with it") { child.graph.messages.messages.value.any { it.id == after.id } }
        assertEquals("this one goes on", sosId, childSos?.sosId)
        assertEquals("with camera and microphone", 2, child.hardware.inUse)
    }

    /** With the family's keys the test can read what the relay could not. */
    private fun everyKindOfMessageWasSent() {
        val posted = synchronized(relay) { relay.posted.toList() }
        val said = posted.map { envelope ->
            val plain = EnvelopeCrypto.open(envelope, checkNotNull(keys))
            (PayloadCodec.decode(plain, envelope.ts) as ParsedPayload.Known).payload.type
        }
        assertEquals("PROTOCOL 6", PayloadType.entries.toSet(), said.toSet())
        assertEquals("one hold of the button is one alert", 1, said.count { it == PayloadType.SOS_START })
    }

    @Test
    fun `an SOS goes on after a restart, before the PIN, and the end that comes meanwhile waits for the unlock`() = inFamily {
        val sosId = raise()
        val before = untilRecorded(parent1, sosId, MediaTrack.AUDIO, atLeast = 2).maxOf { it.seq }

        child.die()
        shadowOf(users).setUserUnlocked(false)
        child.start()
        child.graph.onStart(StartReason.BOOT_LOCKED)
        assertEquals("known at once", sosId, childSos?.sosId)
        assertNull("names are sealed until the unlock", child.graph.family.info.value?.self?.name)
        until("it records again") { recorded(parent1, sosId, MediaTrack.AUDIO).any { it.seq > before } }
        until("it looks for the child again") { child.graph.location.mode.value == LocationMode.SOS }
        assertEquals("the parents see one SOS, not two", 1, parent1.parts.alerts.alerts.value.size)
        until("it is connected before the unlock") { child.graph.link.state.value == LinkState.Connected }

        assertTrue(parent1.parts.alerts.end(checkNotNull(parent1.alert)))
        until("the end has arrived, sealed") { child.sealed().isNotEmpty() }
        assertEquals("so it cannot act on it yet", sosId, childSos?.sosId)
        letTimePass()
        val notices = shadowOf(app.getSystemService(NotificationManager::class.java))
        assertNull("nothing on the screen tells whoever took the phone", notices.getNotification(Notices.WAITING_FOR_UNLOCK))

        shadowOf(users).setUserUnlocked(true)
        child.graph.onStart(StartReason.BOOT)
        until("it ends at the unlock") { childSos == null && child.hardware.inUse == 0 }
        assertEquals("Child 1", child.graph.family.info.value?.self?.name)
    }

    @Test
    fun `a parent's phone that has restarted and is still locked sounds the siren for an SOS it cannot read`() = inFamily {
        val id = parent2.id
        parent2.die()
        shadowOf(users).setUserUnlocked(false)
        parent2.start()
        parent2.graph.onStart(StartReason.BOOT_LOCKED)
        until("it is connected before the unlock") { parent2.graph.link.state.value == LinkState.Connected }
        assertTrue(parent1.graph.link.awaitAccepted(parent1.graph.messages.send("Milk?", urgent = false, to = id).id, 10_000))
        until("a message waits") { parent2.sealed().isNotEmpty() }
        letTimePass()
        assertFalse("only a child's phone can send an SOS", parent2.siren.sounding)

        Sos.of(child.context, child.graph).engine.begin(drill = false)
        until("it sounds all the same") { parent2.siren.sounding }
        assertNull("it does not know why", parent2.alert)
        val waiting = parent2.sealed().size
        child.graph.link.send(Payload.SosSafe(checkNotNull(childSos).sosId), Address.PARENTS)
        until("more than the SOS waits") { parent2.sealed().size > waiting }

        shadowOf(users).setUserUnlocked(true)
        parent2.graph.onStart(StartReason.BOOT)
        until("it knows now") { parent2.alert?.sosId == childSos?.sosId }
        assertTrue(parent2.siren.sounding)
        parent2.parts.alerts.acknowledge(checkNotNull(parent2.alert))
        // It first reads the rest of what waited, because that might be another SOS.
        until("it is quiet") { !parent2.siren.sounding }
    }

    @Test
    fun `a child who presses again after a parent has answered is heard again`() = inFamily {
        val first = raise()
        for (parent in parents) parent.parts.alerts.acknowledge(checkNotNull(parent.alert))
        until("it is quiet") { parents.none { it.siren.sounding } }

        jump(31_000)
        val second = raise()
        assertNotEquals(first, second)
        assertEquals("both are kept", listOf(second, first), parent1.parts.alerts.alerts.value.map { it.sosId })
        until("what is recorded now belongs to the new one") { recorded(parent1, second, MediaTrack.AUDIO).isNotEmpty() }
    }

    @Test
    fun `a child who presses again before hearing that a parent ended it is heard again`() = inFamily {
        assumeTrue("the relay has to keep quiet when told to", realRelay == null)
        val first = raise()
        child.die()
        assertTrue(parent1.parts.alerts.end(checkNotNull(parent1.alert)))
        until("it is over for the parents") { parents.none { it.siren.sounding } && parent2.alert?.isActive == false }

        jump(31_000)
        // The child's phone is back, and the child presses before the end can reach it.
        relay.tellsNothingTo = child.id
        child.start()
        child.graph.onStart(StartReason.BOOT)
        val second = raise()
        relay.tellsNothingTo = null
        assertNotEquals(first, second)
        until("the late end has been dealt with") { child.graph.link.state.value == LinkState.Connected }
        assertEquals("it did not end the new one", second, childSos?.sosId)
        assertTrue(checkNotNull(parent2.alert).isActive)
    }

    @Test
    fun `an end that was lost is sent again until the child's phone has stopped`() = inFamily {
        assumeTrue("the relay has to lose a message when told to", realRelay == null)
        val sosId = raise()
        until("a place has come") {
            childIsAt(51.5)
            parent1.alert?.latest != null
        }
        relay.loses = { it.from == parent1.id && it.to == child.id }
        assertTrue(parent1.parts.alerts.end(checkNotNull(parent1.alert)))
        until("it is over for the parents") { parents.all { it.alert?.isActive == false } }
        assertEquals("it is not over where it matters", sosId, childSos?.sosId)
        relay.loses = { false }

        var lat = 51.5
        until("the child's phone has stopped, and has said so", millis = 60_000) {
            lat += 0.001
            childIsAt(lat)
            childSos == null && parents.all { it.alert?.stopping == Stopping.CONFIRMED }
        }
        until("the camera and the microphone are let go") { child.hardware.inUse == 0 }
    }

    @Test
    fun `a parents' copy of the end that is slow to go does not hide the child's answer`() = inFamily {
        assumeTrue("the relay has to be slow when told to", realRelay == null)
        raise()
        relay.interfere = { request ->
            if (request.isPost(from = parent2.id, to = Address.PARENTS)) Thread.sleep(8_000)
            null
        }
        assertTrue(parent2.parts.alerts.end(checkNotNull(parent2.alert)))
        // Before any phone would ask again.
        until("the child's phone has confirmed it to the other parent", millis = 20_000) { parent1.alert?.stopping == Stopping.CONFIRMED }
        relay.interfere = { null }
        until("and to the one who ended it") { parent2.alert?.stopping == Stopping.CONFIRMED }
    }

    @Test
    fun `an answer that was lost is asked for again`() = inFamily {
        assumeTrue("the relay has to lose a message when told to", realRelay == null)
        raise()
        relay.loses = { it.from == child.id && it.to == Address.PARENTS }
        assertTrue(parent1.parts.alerts.end(checkNotNull(parent1.alert)))
        until("it has stopped") { childSos == null && child.hardware.inUse == 0 && parents.all { it.alert?.isActive == false } }
        // Time for everything it says of its own accord to be lost.
        delay(8_000)
        assertTrue("nobody has heard", parents.all { it.alert?.stopping == Stopping.WAITING })
        relay.loses = { false }
        until("the child's phone has confirmed it to both") { parents.all { it.alert?.stopping == Stopping.CONFIRMED } }
    }

    @Test
    fun `practice ends by itself, and the parents learn it from the child's phone`() = inFamily {
        raise(drill = true)
        jump(SosMachine.PRACTICE_MILLIS)
        until("it has stopped") { childSos == null && child.hardware.inUse == 0 }
        until("the parents know") { parents.all { it.alert?.stopping == Stopping.CONFIRMED && !it.siren.sounding } }
        assertEquals(child.id, parent1.alert?.endedBy)
    }

    @Test
    fun `a parent's phone that replaces a lost one gets the rules, and nobody undoes them`() = inFamily {
        val mine = parent1.parts.policies
        assertTrue(parent2.parts.policies.let { it.save(child.id, it.current(child.id), it.current(child.id).copy(allowDomains = listOf("example.org"))) } is SaveResult.Saved)
        val guard = child.graph.guard as GuardController
        until("the rules are in force, and the other parent has them") {
            guard.health.value.policyVersion == 1L && mine.current(child.id).version == 1L
        }
        val lost = parent2.id
        parent1.graph.family.remove(lost)
        until("it has gone") { parent1.graph.family.info.value?.parents?.size == 1 }
        parent2.die()

        parent2 = newPhone()
        add(parent2, Role.PARENT, "Parent 2")
        until("the new phone has the rules in force") { parent2.parts.policies.current(child.id).version == 1L }
        assertEquals(listOf("example.org"), parent2.parts.policies.current(child.id).allowDomains)
        until("the child's phone hears of the new parent") {
            child.graph.family.info.value?.changes?.any { it.added && it.phone.id == parent2.id && it.by.id == parent1.id } == true
        }

        val theirs = parent2.parts.policies
        assertTrue(theirs.save(child.id, theirs.current(child.id), theirs.current(child.id).copy(strictDns = true)) is SaveResult.Saved)
        until("its change is in force") { guard.health.value.policyVersion == 2L }
        assertEquals("with what was there before", listOf("example.org"), allowedSites())
    }

    @Test
    fun `a phone that is removed hears nothing more, and its SOS can still be closed`() = inFamily {
        val sosId = raise()
        val gone = child.id
        parent1.graph.family.remove(gone)
        until("its connection is refused") { child.graph.link.state.value == LinkState.Waiting(LinkState.Reason.NOT_ACCEPTED) }
        until("the other parent knows") { parent2.graph.family.info.value?.children?.isEmpty() == true }

        parent1.graph.messages.send("Just us two", urgent = false, to = Address.ALL)
        until("the family goes on without it") { parent2.graph.messages.messages.value.any { it.text == "Just us two" } }
        assertFalse(child.graph.messages.messages.value.any { it.text == "Just us two" })

        assertTrue(parent1.parts.alerts.end(checkNotNull(parent1.alert)))
        until("it is closed for both parents") { parents.none { it.siren.sounding } && parent2.alert?.isActive == false }
        val end = parent1.graph.link.send(Payload.SosEnd(sosId, 1), gone)
        val accepted = withTimeout(20_000) { parent1.graph.link.awaitAccepted(end.id, 120_000) }
        assertFalse("there is nobody to take it, so it is not tried for ever", accepted)
        assertEquals("nor does the child's phone call off an SOS by itself", sosId, childSos?.sosId)
    }

    // What the tests share

    private fun RecordedRequest.isPost(from: String, to: String): Boolean {
        if (method != "POST" || !url.encodedPath.endsWith("/envelopes")) return false
        val envelope = HomewardJson.decodeFromString(Envelope.serializer(), checkNotNull(body).utf8())
        return envelope.from == from && envelope.to == to
    }

    protected fun newPhone() = Phone(app, folder.newFolder()).also { it.start() }

    /** Two parents and a child, through the real pairing. */
    protected fun inFamily(test: suspend CoroutineScope.() -> Unit) = runBlocking {
        parent1.graph.pairing.createFamily(realRelay?.url ?: relay.url, realRelay?.setupToken ?: relay.setupToken, "Parent 1")
        add(parent2, Role.PARENT, "Parent 2")
        add(child, Role.CHILD, "Child 1")
        until("everybody knows the same family") { phones.all { it.graph.family.info.value?.everyone?.size == 3 } }
        until("everybody is connected") { phones.all { it.graph.link.state.value == LinkState.Connected } }
        test()
    }

    protected suspend fun add(phone: Phone, role: Role, name: String, by: Phone = parent1) = coroutineScope {
        by.graph.pairing.addPhone(role, name).collect { state ->
            when (state) {
                is AddPhoneState.ShowCode -> {
                    if (role == Role.PARENT) keys = keysIn(state.qrText)
                    launch(Dispatchers.Default) { assertEquals(role, phone.graph.pairing.join(state.qrText)) }
                }
                is AddPhoneState.Added -> Unit
                is AddPhoneState.Failed -> throw AssertionError("pairing failed: ${state.error}")
            }
        }
    }

    private fun keysIn(qrText: String): ContentKeys {
        val code = PairingCode.parse(qrText, allowLoopbackHttp = true)
        fun bytes(text: String?) = checkNotNull(B64u.decode(checkNotNull(text)))
        return ContentKeys(bytes(code.familyKey), ParentsKey(P256.decodePublic(code.parentsPub), P256.decodePrivate(bytes(code.parentsPriv))))
    }

    private fun childIsAt(lat: Double) = places.simulateLocation(
        Location(LocationManager.GPS_PROVIDER).apply {
            latitude = lat
            longitude = -0.12
            accuracy = 8f
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        },
    )

    protected val childSos get() = child.graph.sosState.active.value

    /** From the child's hold of the button until both parents' phones sound. Returns the SOS's id. */
    protected suspend fun raise(drill: Boolean = false): String {
        Sos.of(child.context, child.graph).engine.begin(drill)
        until("both sirens sound") { parents.all { it.siren.sounding && it.alert != null } }
        val sosId = checkNotNull(childSos).sosId
        for (parent in parents) {
            val alert = checkNotNull(parent.alert)
            assertEquals(listOf(sosId, child.id, drill, true), listOf(alert.sosId, alert.child, alert.drill, alert.isActive))
        }
        return sosId
    }

    protected suspend fun recorded(by: Phone, sosId: String, track: MediaTrack): List<MediaItem> {
        // The real relay tells a phone that asks fifty times a second to wait.
        if (realRelay != null) delay(250)
        return by.graph.mediaDownload.list(sosId).filter { it.track == track }
    }

    protected suspend fun untilRecorded(by: Phone, sosId: String, track: MediaTrack, atLeast: Int = 1): List<MediaItem> {
        var found = emptyList<MediaItem>()
        until("$atLeast of $track can be had") {
            found = recorded(by, sosId, track)
            found.size >= atLeast
        }
        return found
    }

    /** Robolectric's clock stands still unless it is pushed, and the app measures its waits by that clock. */
    private fun letTimePass() {
        val now = System.nanoTime()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofNanos(now - timeAt))
        timeAt = now
    }

    /** As if this much time had gone by, on the clock that only runs forward. */
    protected fun jump(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))

    protected suspend fun until(what: String, millis: Long = 40_000, condition: suspend () -> Boolean) {
        try {
            withTimeout(millis) {
                while (!condition()) {
                    letTimePass()
                    delay(20)
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError("gave up waiting until $what", e)
        }
    }
}
