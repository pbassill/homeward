package io.github.pbassill.homeward.alert

import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.fakes.FakeClock
import io.github.pbassill.homeward.core.protocol.Loc
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent

fun loc(at: Long, lat: Double = 51.5074, lon: Double = -0.1278) = Loc(lat, lon, 12.0, at = at, src = "gps", battery = 64)

class FakeSiren : Siren {
    var sounding = false
    var starts = 0
    var works = true
    var fault: Throwable? = null

    override fun start(): Boolean {
        fault?.let { throw it }
        if (!sounding) starts++
        sounding = works
        return works
    }

    override fun stop() {
        sounding = false
    }
}

class FakeOutput : AlertOutput {
    data class Shown(val acknowledged: Boolean, val insistent: Boolean)

    val showing = linkedMapOf<String, Shown>()
    val over = mutableListOf<Triple<String, Boolean, Boolean>>()
    var screens = 0
    var awake = 0
    var fault: Throwable? = null

    private fun check() = fault?.let { throw it }

    override fun show(alert: Alert, acknowledged: Boolean, insistent: Boolean) {
        check()
        showing[alert.key] = Shown(acknowledged, insistent)
    }

    var mayBeMuted = false
    var muted = false

    override fun sirenMayBeMuted(): Boolean {
        check()
        return mayBeMuted
    }

    override fun sirenIsMuted() = muted

    override fun isShowing(key: String) = key in showing

    override fun ended(alert: Alert, byThisPhone: Boolean, quietly: Boolean) {
        check()
        showing -= alert.key
        over += Triple(alert.key, byThisPhone, quietly)
    }

    override fun openScreen() {
        check()
        screens++
    }

    var sealed: Boolean? = null

    override fun showSealed(insistent: Boolean) {
        check()
        sealed = insistent
    }

    override fun hideSealed() {
        sealed = null
    }

    override fun stayAwake() {
        check()
        awake++
    }
}

/** Lets real and virtual time pass together. */
@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.pass(clock: FakeClock, millis: Long) {
    runCurrent()
    repeat((millis / 250).toInt()) {
        clock.advance(250)
        advanceTimeBy(250)
        runCurrent()
    }
}
