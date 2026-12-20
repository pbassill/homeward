package io.github.pbassill.homeward.ui

import io.github.pbassill.homeward.contract.Placement
import io.github.pbassill.homeward.contract.Screen
import io.github.pbassill.homeward.core.protocol.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationTest {
    private val parent = setOf(Role.PARENT)

    private fun screen(route: String, placement: Placement, roles: Set<Role> = parent, order: Int = 0) =
        Screen(route, 0, placement, roles, order = order) {}

    private val all = listOf(
        screen("map", Placement.TAB, order = 2),
        screen("messages", Placement.TAB, order = 1),
        screen("home", Placement.HOME),
        screen("second-home", Placement.HOME),
        screen("alert", Placement.DETAIL),
        screen("child", Placement.HOME, setOf(Role.CHILD)),
    )

    @Test
    fun `a role sees its first home and then its tabs in order`() {
        assertEquals(listOf("home", "messages", "map"), RoleScreens(all, Role.PARENT).main.map { it.route })
        assertEquals(listOf("child"), RoleScreens(all, Role.CHILD).main.map { it.route })
        assertNull(RoleScreens(all, Role.CHILD).find("alert"))
        assertThrows(IllegalArgumentException::class.java) { RoleScreens(all + all.first(), Role.PARENT) }
    }

    @Test
    fun `back goes through the details, then home, then out`() {
        val stack = BackStack(RoleScreens(all, Role.PARENT))
        assertFalse(stack.canGoBack)
        stack.open("map")
        stack.open("alert", "one")
        stack.open("alert", "two")
        stack.open("nowhere")
        assertEquals("two", stack.argument)
        stack.back()
        assertEquals("one", stack.argument)
        stack.back()
        assertEquals("map", stack.current.route)
        assertTrue(stack.canGoBack)
        stack.back()
        assertEquals("home", stack.current.route)
        assertFalse(stack.canGoBack)
    }
}
