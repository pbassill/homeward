package io.github.pbassill.homeward.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Screen
import io.github.pbassill.homeward.core.protocol.Role

/** A request to show a screen, from a notification. */
data class OpenRequest(val route: String, val argument: String?)

/** The frame around every screen once the phone is in a family. */
@Composable
fun Shell(all: List<Screen>, role: Role, request: OpenRequest?, onRequestDone: () -> Unit) {
    val screens = remember(all, role) { RoleScreens(all, role) }
    val stack = rememberSaveable(role, saver = BackStack.saver(screens)) { BackStack(screens) }
    LaunchedEffect(request) {
        if (request != null) {
            stack.open(request.route, request.argument)
            onRequestDone()
        }
    }
    BackHandler(stack.canGoBack) { stack.back() }
    Scaffold(
        topBar = { if (role == Role.CHILD) ManagedBanner() },
        bottomBar = { if (screens.main.size > 1 && stack.current in screens.main) Tabs(screens.main, stack) },
    ) { padding ->
        Column(Modifier.padding(padding)) {
            if (stack.current !in screens.main) {
                TextButton(stack::back, Modifier.padding(start = 8.dp)) { Text(stringResource(R.string.back)) }
            }
            key(stack.current.route, stack.argument) { stack.current.content(stack) }
        }
    }
}

@Composable
private fun Tabs(screens: List<Screen>, stack: BackStack) {
    NavigationBar {
        screens.forEach { screen ->
            NavigationBarItem(
                selected = screen == stack.current,
                onClick = { stack.open(screen.route) },
                icon = { Icon(painterResource(screen.icon ?: R.drawable.ic_notice), contentDescription = null) },
                label = { Text(stringResource(screen.title)) },
            )
        }
    }
}

/** A child's phone always says that it is managed. This is in the frame so that no screen can leave it out. */
@Composable
private fun ManagedBanner() {
    Surface(color = MaterialTheme.colorScheme.primaryContainer) {
        Box(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 6.dp)) {
            Text(stringResource(R.string.managed_banner), style = MaterialTheme.typography.labelLarge)
        }
    }
}
