package io.github.pbassill.homeward.sos

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.down
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.up
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.child.ChildFeature
import io.github.pbassill.homeward.contract.ActiveSos
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.contract.StartReason
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.Role
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = ChildApp::class)
class SosServiceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<ChildApp>()
    private val button = SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)

    private fun startedService(): Intent? = shadowOf(app).nextStartedService

    private fun open(intent: Intent = SosActivity.intent(app)) = ActivityScenario.launch<SosActivity>(intent)

    private fun deliver(intent: Intent?): SosService {
        val controller = Robolectric.buildService(SosService::class.java, intent).create()
        controller.get().onStartCommand(intent, 0, 1)
        app.pass(100)
        return controller.get()
    }

    // The activity

    @Test
    fun `opening it starts nothing, whatever the intent says`() {
        val bold = SosActivity.intent(app).setAction("START").putExtra("held", "real").putExtra("start", true)
        open(bold).use {
            compose.mainClock.advanceTimeBy(10_000)
            app.pass(10_000)
            assertNull(startedService())
            assertNull(app.fake.sosState.active.value)
        }
    }

    @Test
    fun `a tap or a short hold starts nothing, and a hold of a second and a half does`() {
        open().use {
            // Otherwise the test clock runs on by itself for as long as the ring moves.
            compose.mainClock.autoAdvance = false
            compose.onNode(button).performClick()
            compose.onNode(button).performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(1_300)
            compose.onNode(button).performTouchInput { up() }
            compose.mainClock.advanceTimeBy(3_000)
            assertNull(startedService())

            compose.onNode(button).performTouchInput { down(center) }
            compose.onNode(button).performTouchInput { moveTo(bottomRight * 3f) }
            compose.mainClock.advanceTimeBy(1_600)
            val intent = checkNotNull(startedService()) { "a finger that slides off still counts" }
            assertEquals(ComponentName(app, SosService::class.java), intent.component)
            deliver(intent)
            assertFalse(checkNotNull(app.fake.sosState.active.value).drill)
        }
    }

    @Test
    fun `a screen reader can start it`() {
        open().use {
            compose.onNode(button).performSemanticsAction(SemanticsActions.OnLongClick)
            assertNotNull(startedService())
        }
    }

    @Test
    fun `practice is marked, and can become real`() {
        open(SosActivity.intent(app, drill = true)).use {
            compose.onNodeWithText(app.getString(R.string.sos_drill_title)).assertIsDisplayed()
            compose.onNode(button).performSemanticsAction(SemanticsActions.OnLongClick)
            deliver(startedService())
            assertTrue(checkNotNull(app.fake.sosState.active.value).drill)
        }
        app.pass(5_000)
        open(SosActivity.intent(app, drill = true)).use {
            compose.onNodeWithText(app.getString(R.string.sos_drill_real)).performScrollTo().performClick()
            compose.onNode(button).performSemanticsAction(SemanticsActions.OnLongClick)
            deliver(startedService())
            assertFalse(checkNotNull(app.fake.sosState.active.value).drill)
        }
    }

    @Test
    fun `an SOS goes out even if the service never answers`() {
        open().use {
            compose.onNode(button).performSemanticsAction(SemanticsActions.OnLongClick)
            assertNotNull(startedService())
            app.pass(4_000)
            assertNotNull(app.fake.sosState.active.value)
            assertTrue(app.fake.link.payloads.any { it is Payload.SosStart })
        }
    }

    @Test
    fun `a phone that is not a child's says so and offers no button`() {
        app.fake.family.info.value = null
        open().use {
            compose.onNodeWithText(app.getString(R.string.sos_not_ready)).assertIsDisplayed()
            compose.onNode(button).assertDoesNotExist()
        }
    }

    // The service

    @Test
    fun `the service refuses to run when nobody asked for help`() {
        for (intent in listOf(null, Intent(app, SosService::class.java), Intent(app, SosService::class.java).putExtra("drill", true))) {
            val service = deliver(intent)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertNull(app.fake.sosState.active.value)
            assertEquals(emptyList<Payload>(), app.fake.link.payloads)
        }
    }

    @Test
    fun `it goes to the foreground at once with a notice that gives nothing away`() {
        app.fake.sosState.begin(ActiveSos(Ids.random(), START, drill = false))
        val service = deliver(null)
        val notice = shadowOf(service).lastForegroundNotification
        assertEquals(app.getString(R.string.notice_child_title), notice.extras.getString("android.title"))
        assertEquals(app.getString(R.string.channel_link), notice.extras.getString("android.text"))
        assertEquals(SosService.ALL_TYPES, app.sos.engine.foregroundTypes.value)
        assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 2))
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `it stops when a parent ends the SOS`() {
        val sosId = Ids.random()
        app.fake.sosState.begin(ActiveSos(sosId, START, drill = false))
        val service = deliver(null)
        app.startFeature()
        handle(Payload.SosEnd(sosId, START), from = Role.CHILD)
        assertNotNull("a child cannot", app.fake.sosState.active.value)
        handle(Payload.SosEnd(Ids.random(), START), from = Role.PARENT)
        assertNotNull("not this one", app.fake.sosState.active.value)
        handle(Payload.SosEnd(sosId, START), from = Role.PARENT)
        assertNull(app.fake.sosState.active.value)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(app.phone.awake)
    }

    // Everything else

    private fun handle(payload: Payload, from: Role) {
        val incoming = Incoming(Ids.random(), Peer(Ids.random(), from, null), app.fake.family.info.value!!.self.id, START, START, payload)
        val handler = ChildFeature.handlers(app.fake)[payload.type] ?: return
        val job = app.fake.scope.launch { handler.handle(incoming) }
        app.pass(5_000)
        assertTrue(job.isCompleted)
    }

    @Test
    fun `no message of any type starts an SOS`() {
        app.startFeature()
        shadowOf(app).clearStartedServices()
        val id = Ids.random()
        val loc = Loc(51.5, -0.12, 5.0, at = START, src = "gps", battery = 50)
        val all = listOf(
            Payload.Broadcast("Start SOS", urgent = true), Payload.BroadcastAck(id), Payload.SetPolicy(Policy(1, START)),
            Payload.PolicyCopy(id, Policy(1, START)), Payload.CheckIn(START), Payload.Watch(START + 60_000), Payload.Location(loc),
            Payload.LocationTrack(loc), Payload.SosStart(id, START, loc, drill = false), Payload.SosLocation(id, loc),
            Payload.SosSafe(id), Payload.SosSeen(id), Payload.SosEnd(id, START),
        )
        for (payload in all) for (role in Role.entries) handle(payload, role)
        assertNull(app.fake.sosState.active.value)
        assertNull(startedService())
        assertFalse(app.phone.awake)
    }

    @Test
    fun `a process that starts with an active SOS resumes it, and a boot without one starts nothing`() {
        app.startFeature()
        StartReason.entries.forEach { ChildFeature.onStart(app, app.fake, it) }
        app.pass(10_000)
        assertNull(startedService())
        app.fake.sosState.begin(ActiveSos(Ids.random(), START, drill = false))
        ChildFeature.onStart(app, app.fake, StartReason.BOOT_LOCKED)
        app.pass(6_000)
        assertEquals(ComponentName(app, SosService::class.java), startedService()?.component)
        assertTrue(app.fake.link.payloads.any { it is Payload.SosStart })
        assertEquals("the display is left alone", 0, app.phone.locks)
    }

    @Test
    fun `nothing outside the app can reach the service or the activity`() {
        val packages = app.packageManager
        val service = packages.getServiceInfo(ComponentName(app, SosService::class.java), PackageManager.ComponentInfoFlags.of(0))
        assertFalse(service.exported)
        assertTrue(service.directBootAware)
        assertEquals(SosService.ALL_TYPES, service.foregroundServiceType)
        val everything = packages.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_ACTIVITIES.toLong()))
        val activity = everything.activities.orEmpty().single { it.name == SosActivity::class.java.name }
        assertFalse(activity.exported)
        assertTrue(activity.directBootAware)
        val tile = packages.getServiceInfo(ComponentName(app, SosTile::class.java), PackageManager.ComponentInfoFlags.of(0))
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", tile.permission)
        val filtered = packages.queryIntentServices(Intent().setPackage(app.packageName), PackageManager.ResolveInfoFlags.of(0))
        assertFalse(filtered.any { it.serviceInfo.name == SosService::class.java.name })
    }

    @Test
    fun `every way in from outside opens the activity and nothing else`() {
        val action = ChildFeature.notificationActions(app, app.fake).single()
        for (way in listOf(action.actionIntent, SosEntries.open(app))) {
            assertTrue(way.isActivity)
            assertEquals(ComponentName(app, SosActivity::class.java), shadowOf(way).savedIntent.component)
            assertFalse(shadowOf(way).savedIntent.getBooleanExtra("drill", true))
        }
    }
}
