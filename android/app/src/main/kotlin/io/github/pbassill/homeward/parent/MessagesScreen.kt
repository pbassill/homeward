package io.github.pbassill.homeward.parent

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.FamilyInfo
import io.github.pbassill.homeward.contract.Message
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.Fact
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.PrimaryButton
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

private const val MAX_TEXT = 500
private const val CLOCKS_DISAGREE_MILLIS = 2 * 60_000L

@Composable
fun MessagesScreen() {
    val graph = LocalGraph.current
    val info by graph.family.info.collectAsStateWithLifecycle()
    val messages by graph.messages.messages.collectAsStateWithLifecycle()
    val now by rememberNow(everyMillis = 30_000)
    val family = info ?: return
    LazyColumn(
        Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item(key = "title") {
            val title = stringResource(R.string.parent_messages_tab)
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)
        }
        item(key = "composer") { Composer(family) }
        if (messages.isEmpty()) item(key = "none") { Body(stringResource(R.string.parent_messages_none)) }
        items(messages, key = { it.id }) { MessageCard(it, family, now) }
    }
}

@Composable
private fun Composer(family: FamilyInfo) {
    val graph = LocalGraph.current
    val settings by parentParts().settings.value.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var chosen by rememberSaveable { mutableStateOf(Address.ALL) }
    var text by rememberSaveable { mutableStateOf("") }
    var urgent by rememberSaveable { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<Int?>(null) }
    val targets = listOf(
        Address.ALL to stringResource(R.string.parent_to_everyone),
        Address.CHILDREN to stringResource(R.string.parent_to_children),
    ) + family.others.map { it.id to peerName(it) }
    // A phone that has since been removed cannot be written to.
    val to = chosen.takeIf { id -> targets.any { it.first == id } } ?: Address.ALL

    fun send() {
        sending = true
        scope.launch {
            try {
                // Leaving the screen must not stop this between sending the message and listing it.
                val queued = withContext(NonCancellable) { graph.messages.send(text.trim(), urgent, to) }
                problem = if (queued.saved) null else R.string.parent_message_unsaved
                text = ""
                urgent = false
            } catch (e: IllegalStateException) {
                Logs.warn("a message could not be sent", e)
                problem = R.string.parent_message_failed
            } finally {
                sending = false
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Choice(targets, to) { chosen = it }
        Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            (settings.phrases + stringArrayResource(R.array.parent_phrases)).forEach { phrase ->
                SuggestionChip(onClick = { text = phrase }, label = { Text(phrase) })
            }
        }
        OutlinedTextField(
            text,
            { text = it.take(MAX_TEXT) },
            Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.parent_message_label)) },
            supportingText = { Text(stringResource(R.string.parent_message_count, text.length, MAX_TEXT)) },
        )
        SwitchRow(stringResource(R.string.parent_message_urgent), urgent) { urgent = it }
        PrimaryButton(stringResource(R.string.parent_message_send), ::send, enabled = text.isNotBlank(), busy = sending)
        problem?.let { Notice(stringResource(it), NoticeKind.PROBLEM) }
    }
}

@Composable
private fun MessageCard(message: Message, family: FamilyInfo, now: Long) {
    val mine = message.from == family.self.id
    if (!message.seenHere && !mine) MarkSeen(message.id)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
            val from = if (mine) stringResource(R.string.parent_message_you) else peerName(family.peer(message.from))
            val to = when (message.to) {
                Address.ALL -> stringResource(R.string.parent_to_everyone)
                Address.CHILDREN -> stringResource(R.string.parent_to_children)
                else -> peerName(family.peer(message.to))
            }
            val at = Times.at(message.receivedAt ?: message.sentAt, now)
            Text(stringResource(R.string.parent_message_heading, from, to, at), style = MaterialTheme.typography.labelLarge)
            if (message.urgent) {
                val label = stringResource(R.string.parent_message_urgent)
                Text(label, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelLarge)
            }
            Text(message.text, style = MaterialTheme.typography.bodyLarge)
            message.receivedAt?.takeIf { abs(it - message.sentAt) > CLOCKS_DISAGREE_MILLIS }?.let {
                Body(stringResource(R.string.parent_message_clock, Times.at(message.sentAt, now)))
            }
            Delivery.of(message, family).forEach { Fact(peerName(it.phone), deliveryText(it, now)) }
        }
    }
}

@Composable
private fun deliveryText(delivery: Delivery, now: Long): String {
    val at = Times.at(delivery.at ?: now, now)
    return when (delivery.state) {
        DeliveryState.NOT_YET -> stringResource(R.string.parent_delivery_not_yet)
        DeliveryState.DELIVERED -> stringResource(R.string.parent_delivery_delivered, at)
        DeliveryState.SEEN -> stringResource(R.string.parent_delivery_seen, at)
    }
}

/** The list only makes the cards that are on screen, so a message is seen once its card is, with the app in front. */
@Composable
private fun MarkSeen(id: String) {
    val messages = LocalGraph.current.messages
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(id, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                messages.markSeen(id)
            } catch (e: IllegalStateException) {
                // It stays unseen, and is tried again the next time it is on screen.
                Logs.warn("a message could not be marked as seen", e)
            }
        }
    }
}
