package io.github.pbassill.homeward.child

import android.content.Context
import io.github.pbassill.homeward.contract.Feature
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.LocationControl
import io.github.pbassill.homeward.contract.LocationMode
import io.github.pbassill.homeward.core.protocol.Loc
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Registration for `sos/`, `location/` and `child/`. The child team owns this file. */
object ChildFeature : Feature {
    /** Called once, when something first asks for `graph.location`. */
    fun createLocation(context: Context, graph: Graph): LocationControl = NoLocation
}

/** What is true until location is built: there is none. */
private object NoLocation : LocationControl {
    override val mode: StateFlow<LocationMode> = MutableStateFlow(LocationMode.IDLE)
    override val last: StateFlow<Loc?> = MutableStateFlow(null)

    override fun watchUntil(until: Long) = Unit

    override fun setSos(active: Boolean) = Unit
}
