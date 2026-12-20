@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.pbassill.homeward.sos

import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Link
import io.github.pbassill.homeward.contract.Queued
import io.github.pbassill.homeward.contract.SosState
import io.github.pbassill.homeward.contract.fakes.FakeLink
import io.github.pbassill.homeward.contract.fakes.FakeLocation
import io.github.pbassill.homeward.contract.fakes.FakeMediaUpload
import io.github.pbassill.homeward.contract.fakes.FakeProblems
import io.github.pbassill.homeward.contract.fakes.FakeSosState
import io.github.pbassill.homeward.contract.fakes.FakeStores
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.Payload
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeoutOrNull

const val START = 1_760_000_000_000L

/** Both clocks follow the test's own time. */
class VirtualClock(private val scheduler: TestCoroutineScheduler) : Clock {
    override fun now() = START + scheduler.currentTime
    override fun elapsed() = 1_000_000 + scheduler.currentTime
}

/** A link whose relay may be out of reach, with the waiting that the real one does. */
class SlowLink(private val log: MutableList<String>, val fake: FakeLink = FakeLink()) : Link by fake {
    val reachable = MutableStateFlow(true)

    override suspend fun send(payload: Payload, to: String): Queued {
        val queued = fake.send(payload, to)
        log += payload.type.wire
        return queued
    }

    override suspend fun awaitAccepted(id: String, timeoutMillis: Long) =
        withTimeoutOrNull(timeoutMillis) { reachable.first { it } } != null

    inline fun <reified T : Payload> sent() = fake.payloads.filterIsInstance<T>()
}

/** A part that does as it is told. */
class ScriptedPart(private val name: String, private val log: MutableList<String>) : SosPart {
    var starts = 0
    var running = false

    /** Thrown as soon as it starts, for as many starts as [failures] says. */
    var atStart: Throwable? = null
    var failures = Int.MAX_VALUE

    /** Thrown once, this long after a start. */
    var midwayAfter: Long? = null

    override suspend fun run(session: SosSession, working: () -> Unit) {
        starts++
        log += name
        running = true
        try {
            atStart?.let { if (failures-- > 0) throw it }
            working()
            midwayAfter?.let {
                midwayAfter = null
                delay(it)
                error("$name stopped")
            }
            awaitCancellation()
        } finally {
            running = false
        }
    }
}

class FakePhone(private val log: MutableList<String>) : SosPhone {
    var awake = false
    var locks = 0
    var refusesToLock = false
    var onStrain: ((Strain) -> Unit)? = null

    override fun displayOff() {
        log += "display off"
        if (refusesToLock) throw SecurityException("not device owner")
        locks++
    }

    override fun stayAwake() {
        awake = true
    }

    override fun watchStrain(onChange: (Strain) -> Unit) {
        onStrain = onChange
    }

    override fun release() {
        awake = false
        onStrain = null
    }
}

/** One child phone with a real engine, alert, track and texts, and scripted hardware. It can be restarted. */
class SosWorld(private val test: TestScope, var state: SosState = FakeSosState()) {
    val log = mutableListOf<String>()
    val clock = VirtualClock(test.testScheduler)
    val link = SlowLink(log)
    val location = FakeLocation()
    val upload = FakeMediaUpload()
    val problems = FakeProblems()
    val stores = FakeStores()
    val phone = FakePhone(log)
    val numbers = mutableListOf("+447700900123", "+447700900456")
    val texts = mutableListOf<Pair<String, String>>()
    var textWorks: (String) -> Boolean = { true }
    val service = ScriptedPart("service", log)
    val audio = ScriptedPart("audio", log)
    val video = ScriptedPart("video", log)

    private var process: Job = SupervisorJob()
    var engine = launchEngine()
        private set

    private fun launchEngine(): SosEngine {
        process = SupervisorJob(test.backgroundScope.coroutineContext[Job])
        return SosEngine(
            CoroutineScope(test.backgroundScope.coroutineContext + process), state, clock, { location }, phone, problems,
            mapOf(
                Part.SERVICE to service,
                Part.ALERT to AlertPart(link, state, { location }, problems),
                Part.LOCATION to TrackPart(link, { location }, clock),
                Part.TEXT to TextPart(
                    { numbers },
                    { number, text -> textWorks(number).also { if (it) texts += number to text } },
                    { sos, loc -> "drill=${sos.drill} place=${loc?.lat}" },
                    { location }, clock, problems, stores,
                ),
                Part.AUDIO to audio,
                Part.VIDEO to video,
            ),
        )
    }

    /** The process dies and starts again, as Android does it. */
    fun restart(reload: SosState = state) {
        process.cancel()
        test.runCurrent()
        log.clear()
        state = reload
        engine = launchEngine()
        engine.resume()
        test.runCurrent()
    }

    fun hold(drill: Boolean = false) {
        engine.begin(drill)
        test.runCurrent()
    }

    fun pass(millis: Long) {
        test.advanceTimeBy(millis)
        test.runCurrent()
    }

    fun place(lat: Double = 51.5, lon: Double = -0.12) =
        Loc(lat, lon, 8.0, at = clock.now(), src = "gps", battery = 60).also { location.last.value = it }

    val sosId: String get() = checkNotNull(state.active.value).sosId
}
