package io.github.pbassill.homeward.parent

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.Message
import io.github.pbassill.homeward.contract.PeerState
import io.github.pbassill.homeward.contract.Receipt
import io.github.pbassill.homeward.contract.fakes.FakeClock
import io.github.pbassill.homeward.contract.fakes.FakeFamily
import io.github.pbassill.homeward.contract.fakes.FakeStores
import io.github.pbassill.homeward.contract.fakes.staysLoud
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.FilterState
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PhoneStatus
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ParentLogicTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val notices = context.getSystemService(NotificationManager::class.java)
    private val family = FakeFamily.of(Role.PARENT)
    private val info = family.info.value!!
    private val clock = FakeClock()
    private val now = clock.now()

    private fun phone(filter: FilterState, version: Long = 1, at: Long = now) =
        PeerState(at, PhoneStatus(at, version, filter, emptyList(), 50, "1"), at)

    @Test
    fun `a parent is told only what the phone has confirmed`() {
        val on = Policy(1, 1)
        assertEquals(InternetView(InternetNow.UNKNOWN, rulesWaiting = true), ChildSummary.internet(on, null, now))
        assertEquals(InternetView(InternetNow.ON), ChildSummary.internet(on, phone(FilterState.ON), now))
        assertEquals(InternetNow.WRONGLY_OFF, ChildSummary.internet(on, phone(FilterState.BLOCKED), now).now)
        assertEquals(InternetNow.NOT_ENFORCED, ChildSummary.internet(on, phone(FilterState.OFF), now).now)
    }

    @Test
    fun `a change of the timetable since the phone last spoke is not shown as fact`() {
        val paused = Policy(1, 1, blockUntil = now + 1_000)
        val state = phone(FilterState.BLOCKED)
        assertEquals(InternetView(InternetNow.OFF, now + 1_000), ChildSummary.internet(paused, state, now))
        assertEquals(InternetNow.SHOULD_BE_ON, ChildSummary.internet(paused, state, now + 2_000).now)
    }

    @Test
    fun `new rules count only once the phone has them`() {
        val view = ChildSummary.internet(Policy(2, 1, blockUntil = now + 1_000), phone(FilterState.ON, version = 1), now)
        assertEquals(InternetView(InternetNow.ON, rulesWaiting = true), view)
    }

    @Test
    fun `an hour without a word is called quiet`() {
        assertTrue(ChildSummary.isQuiet(null, now))
        assertFalse(ChildSummary.isQuiet(PeerState(now - ChildSummary.QUIET_MILLIS), now))
        assertTrue(ChildSummary.isQuiet(PeerState(now - ChildSummary.QUIET_MILLIS - 1), now))
    }

    @Test
    fun `each phone a message is for has its own state`() {
        val (parent2, child1, child2) = listOf(info.others[0], info.children[0], info.children[1])
        val receipts = mapOf(child1.id to Receipt(5, 9), child2.id to Receipt(6))
        val message = Message("m", info.self.id, Address.ALL, "Tea", false, 1, receipts = receipts)
        assertEquals(
            setOf(
                Delivery(parent2, DeliveryState.NOT_YET, null),
                Delivery(child1, DeliveryState.SEEN, 9),
                Delivery(child2, DeliveryState.DELIVERED, 6),
            ),
            Delivery.of(message, info).toSet(),
        )
        assertEquals(setOf(child1, child2), Delivery.of(message.copy(to = Address.CHILDREN), info).map { it.phone }.toSet())
        assertEquals(listOf(child2), Delivery.of(message.copy(to = child2.id), info).map { it.phone })
    }

    @Test
    fun `a part that ended the app is left out next time until it is asked for`() = runTest {
        val stores = FakeStores()
        val scope = TestScope(testScheduler)
        CrashGuard(stores, scope).begin(CrashGuard.MAP)

        val afterCrash = CrashGuard(stores, scope)
        assertEquals(setOf(CrashGuard.MAP), afterCrash.stopped.value)
        afterCrash.tryAgain(CrashGuard.MAP)
        assertTrue(afterCrash.stopped.value.isEmpty())
        afterCrash.begin(CrashGuard.MAP)
        afterCrash.settled(CrashGuard.MAP)
        testScheduler.advanceUntilIdle()
        assertTrue(CrashGuard(stores, scope).stopped.value.isEmpty())
    }

    @Test
    fun `ages are plain and a wrong clock is not hidden`() {
        fun ago(millis: Long) = Times.ago(context.resources, now - millis, now)
        assertEquals(
            listOf("Just now", "40 seconds ago", "1 minute ago", "2 hours ago", "3 days ago"),
            listOf(1_000L, 40_000, 60_000, 7_300_000, 260_000_000).map(::ago),
        )
        assertTrue(ago(-600_000).contains("clock is wrong"))
        assertEquals("08:53", Times.at(1_760_000_000_000, 1_760_000_000_000, ZoneOffset.UTC))
        assertEquals("Thu 9 Oct, 08:53", Times.at(1_760_000_000_000, 1_760_100_000_000, ZoneOffset.UTC))
    }

    @Test
    fun `a time in another zone is given in both`() {
        val noon = 1_760_000_000_000
        fun said(zone: String, here: String) = Times.inZone(context.resources, noon, noon, ZoneId.of(zone), ZoneId.of(here))
        assertEquals("09:53 in London, 10:53 here", said("Europe/London", "Europe/Paris"))
        assertEquals("01:53 in Los Angeles, 09:53 here", said("America/Los_Angeles", "Europe/London"))
        assertEquals("the same time by another name", "09:53", said("Europe/London", "Europe/Dublin"))
    }

    @Test
    fun `every problem a phone can report has words of its own`() {
        val texts = StatusProblem.entries.map { problemText(context.resources, it.name) }
        assertEquals(StatusProblem.entries.size, texts.toSet().size)
        assertTrue(problemText(context.resources, "from_the_future").contains("from_the_future"))
    }

    private fun incoming(payload: Payload, age: Long = 0) =
        Incoming(Ids.random(), info.others[0], Address.PARENTS, now - age, now - age, payload)

    private fun isSilent(notice: Notification) =
        notice.group != null && notice.groupAlertBehavior == Notification.GROUP_ALERT_SUMMARY

    @Test
    fun `messages are announced and old ones quietly`() {
        val messages = MessageNotices(context, family, clock, clock::now)
        messages.onMessage(incoming(Payload.Broadcast("Tea is ready", urgent = true)))
        messages.onMessage(incoming(Payload.Broadcast("Old news"), age = 3_600_000))
        val shown = notices.activeNotifications.associate { it.notification.extras.getString("android.text") to it.notification }
        assertTrue(staysLoud(shown.getValue("Tea is ready")))
        assertEquals("parent-urgent", shown.getValue("Tea is ready").channelId)
        assertEquals(Notification.VISIBILITY_PRIVATE, shown.getValue("Tea is ready").visibility)
        assertTrue(isSilent(shown.getValue("Old news")))
    }

    @Test
    fun `a warning that has settled is announced, also next to another`() {
        val messages = MessageNotices(context, family, clock, clock::now)
        info.children.forEach { messages.onSettled(it, StatusProblem.RECOVERY_CODE_NOT_SAVED) }
        messages.onSettled(info.children[0], StatusProblem.WEB_FILTER_UNCONFIRMED)
        val shown = notices.activeNotifications.map { it.notification }
        assertTrue(shown.size > 1)
        assertTrue(shown.all(::staysLoud))
        assertEquals("each on its own", shown.size, shown.map { it.group }.toSet().size)
    }

    @Test
    fun `a child's phone shows none of the parents' notices`() {
        MessageNotices(context, FakeFamily.of(Role.CHILD), clock, clock::now).apply {
            onMessage(incoming(Payload.Broadcast("Hello")))
            onCheckIn(incoming(Payload.CheckIn(now)))
        }
        assertEquals(0, notices.activeNotifications.size)
    }
}
