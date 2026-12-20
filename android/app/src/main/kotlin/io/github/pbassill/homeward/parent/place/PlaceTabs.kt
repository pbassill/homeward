package io.github.pbassill.homeward.parent.place

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.core.geo.OsGrid
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.parent.Times
import io.github.pbassill.homeward.parent.agoText
import io.github.pbassill.homeward.parent.parentParts
import io.github.pbassill.homeward.parent.rememberNow
import io.github.pbassill.homeward.parent.tryToOpen
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.Fact
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.SecondaryButton
import kotlinx.coroutines.flow.conflate
import kotlin.math.ceil

val Loc.point: Point get() = Point(lat, lon)

/**
 * Where a phone is, in words. The what3words licence forbids showing its words beside coordinates or
 * a grid reference, so only one of the two tabs is ever made.
 */
@Composable
fun PlaceTabs(loc: Loc) {
    var words by rememberSaveable { mutableStateOf(false) }
    val now by rememberNow()
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SecondaryTabRow(selectedTabIndex = if (words) 1 else 0) {
            Tab(selected = !words, onClick = { words = false }, text = { Text(stringResource(R.string.parent_place_grid_tab)) })
            Tab(selected = words, onClick = { words = true }, text = { Text(stringResource(R.string.parent_place_words_tab)) })
        }
        if (words) WordsTab(loc.point) else GridTab(loc)
        Fact(stringResource(R.string.parent_place_accuracy), stringResource(R.string.parent_place_metres, ceil(loc.acc).toInt()))
        Fact(
            stringResource(R.string.parent_place_age),
            stringResource(R.string.parent_place_age_value, agoText(loc.at, now), Times.exactly(loc.at)),
        )
    }
}

@Composable
private fun GridTab(loc: Loc) {
    val grid = OsGrid.fromWgs84(loc.lat, loc.lon)?.reference()
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.parent_place_grid), style = MaterialTheme.typography.labelLarge)
            Text(grid ?: stringResource(R.string.parent_place_no_grid), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.parent_place_coordinates), style = MaterialTheme.typography.labelLarge)
            Text(Geo.coordinates(loc.point), style = MaterialTheme.typography.titleLarge)
        }
    }
}

@Composable
private fun WordsTab(point: Point) {
    val context = LocalContext.current
    val parts = parentParts()
    val settings by parts.settings.value.collectAsStateWithLifecycle()
    var noBrowser by remember { mutableStateOf(false) }
    val key = settings.what3wordsKey
    if (key == null) Body(stringResource(R.string.parent_words_no_key)) else LiveWords(point, key)
    SecondaryButton(
        stringResource(R.string.parent_words_website),
        { noBrowser = !context.tryToOpen(Intent(Intent.ACTION_VIEW, What3Words.website(point))) },
    )
    Body(stringResource(R.string.parent_words_shares))
    if (noBrowser) Notice(stringResource(R.string.parent_no_app), NoticeKind.PROBLEM)
}

@Composable
private fun LiveWords(point: Point, key: String) {
    val finder = parentParts().words
    val answer by finder.answer.collectAsStateWithLifecycle()
    val latest by rememberUpdatedState(point)
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(key, attempt) {
        snapshotFlow { latest }.conflate().collect { finder.find(it, key) }
    }
    // Only an answer about this very place is shown. Until it comes there is nothing to read out.
    when (val result = answer?.at(point)) {
        null -> Notice(stringResource(R.string.parent_words_finding))
        is WordsResult.Words -> {
            SelectionContainer {
                Text(stringResource(R.string.parent_words_value, result.words), style = MaterialTheme.typography.headlineSmall)
            }
            Body(stringResource(R.string.parent_words_what))
        }
        WordsResult.KeyRefused -> Notice(stringResource(R.string.parent_words_refused), NoticeKind.PROBLEM)
        WordsResult.Unavailable -> {
            Notice(stringResource(R.string.parent_words_unavailable), NoticeKind.PROBLEM)
            SecondaryButton(stringResource(R.string.parent_try_again), { attempt++ })
        }
    }
}
