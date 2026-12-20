package io.github.pbassill.homeward.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Feature
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.Placement
import io.github.pbassill.homeward.contract.Screen
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.pairing.AddPhoneScreen
import io.github.pbassill.homeward.pairing.FamilyChangeNotices
import io.github.pbassill.homeward.pairing.FamilyScreen
import kotlinx.coroutines.launch

/** Screens that belong to no single team. Registered last, so that any team's home comes before this one. */
object FoundationFeature : Feature {
    const val ADD_PHONE = "family-add"

    override val screens = listOf(
        Screen("family", R.string.family_title, Placement.TAB, setOf(Role.PARENT), R.drawable.ic_family, order = 90) {
            FamilyScreen(it)
        },
        Screen(ADD_PHONE, R.string.add_phone_title, Placement.DETAIL, setOf(Role.PARENT)) { AddPhoneScreen(it) },
        Screen("child-plain-home", R.string.app_name, Placement.HOME, setOf(Role.CHILD)) { PlainChildHome() },
    )

    override fun onProcessStart(context: Context, graph: Graph) {
        val notices = FamilyChangeNotices(context.applicationContext, graph)
        graph.scope.launch { notices.run() }
    }
}

@Composable
private fun PlainChildHome() {
    val graph = LocalGraph.current
    val link by graph.link.state.collectAsStateWithLifecycle()
    val problems by graph.problems.current.collectAsStateWithLifecycle()
    Page(stringResource(R.string.child_home_title)) {
        Body(stringResource(R.string.child_home_text))
        Fact(stringResource(R.string.connection), stringResource(textFor(link)))
        if (problems.isNotEmpty()) Notice(stringResource(R.string.child_home_problems), NoticeKind.PROBLEM)
    }
}
