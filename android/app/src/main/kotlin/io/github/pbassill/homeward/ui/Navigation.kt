package io.github.pbassill.homeward.ui

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.contract.Placement
import io.github.pbassill.homeward.contract.Screen
import io.github.pbassill.homeward.core.protocol.Role

/** The screens one role can reach. */
class RoleScreens(all: List<Screen>, role: Role) {
    private val mine = all.filter { role in it.roles }

    init {
        val twice = all.groupBy { it.route }.filterValues { it.size > 1 }.keys
        require(twice.isEmpty()) { "routes used twice: $twice" }
    }

    /** The first registered home, then the tabs. */
    val main: List<Screen> = listOfNotNull(mine.firstOrNull { it.placement == Placement.HOME }) +
        mine.filter { it.placement == Placement.TAB }.sortedBy { it.order }

    fun find(route: String): Screen? =
        (main + mine.filter { it.placement == Placement.DETAIL }).firstOrNull { it.route == route }
}

/** Where the person is, and the way back. The bottom of the stack is always one of [RoleScreens.main]. */
class BackStack(private val screens: RoleScreens, saved: List<Entry> = emptyList()) : Navigator {
    data class Entry(val route: String, val argument: String?)

    private val entries = mutableStateListOf<Entry>().apply {
        addAll(saved.filter { screens.find(it.route) != null })
        if (isEmpty()) add(Entry(screens.main.first().route, null))
    }

    val current: Screen get() = checkNotNull(screens.find(entries.last().route))
    val canGoBack: Boolean get() = entries.size > 1 || current != screens.main.first()
    override val argument: String? get() = entries.last().argument

    /** An unknown route is ignored: it can come from a notification made before an update. */
    override fun open(route: String, argument: String?) {
        val screen = screens.find(route) ?: return
        val entry = Entry(route, argument)
        if (screen in screens.main) entries.clear()
        if (entries.lastOrNull() != entry) entries.add(entry)
    }

    override fun back() {
        if (entries.size > 1) entries.removeAt(entries.lastIndex) else open(screens.main.first().route)
    }

    companion object {
        fun saver(screens: RoleScreens): Saver<BackStack, Any> = listSaver(
            save = { stack -> stack.entries.flatMap { listOf(it.route, it.argument) } },
            restore = { saved ->
                BackStack(screens, saved.chunked(2).map { (route, argument) -> Entry(checkNotNull(route), argument) })
            },
        )
    }
}
