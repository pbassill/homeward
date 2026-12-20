@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.pbassill.homeward.sos

import android.app.Application
import io.github.pbassill.homeward.child.ChildFeature
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.GraphOwner
import io.github.pbassill.homeward.contract.fakes.FakeGraph
import io.github.pbassill.homeward.core.protocol.Role
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.robolectric.shadows.ShadowLooper.idleMainLooper

/** An application for Robolectric with the child's real feature code on a fake graph. Use it with `@Config`. */
class ChildApp : Application(), GraphOwner {
    val scheduler = TestCoroutineScheduler()
    val fake = FakeGraph(CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler)), Role.CHILD)
    val log = mutableListOf<String>()
    val phone = FakePhone(log)
    override val graph: Graph get() = fake

    val sos: Sos by lazy {
        val hardware = SosHardware(
            phone, { _, _ -> true }, { throw UnsupportedOperationException("no microphone") }, { throw UnsupportedOperationException("no camera") },
        )
        Sos.of(this, fake) { Sos(this, fake, hardware) }
    }

    override fun onCreate() {
        super.onCreate()
        sos
    }

    fun startFeature() {
        ChildFeature.onProcessStart(this, fake)
        pass(0)
    }

    /** Lets both the main thread and the background do what they have to. */
    fun pass(millis: Long) {
        repeat(3) {
            idleMainLooper()
            scheduler.runCurrent()
        }
        scheduler.advanceTimeBy(millis)
        scheduler.runCurrent()
        idleMainLooper()
    }
}
