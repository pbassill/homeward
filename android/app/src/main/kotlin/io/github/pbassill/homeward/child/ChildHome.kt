package io.github.pbassill.homeward.child

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.LinkState
import io.github.pbassill.homeward.contract.Message
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.pairing.FamilyChanges
import io.github.pbassill.homeward.pairing.changesToShow
import io.github.pbassill.homeward.sos.PracticeRunning
import io.github.pbassill.homeward.sos.Sos
import io.github.pbassill.homeward.sos.SosActivity
import io.github.pbassill.homeward.sos.SosRed
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.PrimaryButton
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit

/**
 * The child's first screen. Somebody else may be holding the phone, so nothing on it changes during a real SOS.
 * Practice is different: nobody may be recorded for practice without knowing it, so it shows, and can be stopped here.
 */
@Composable
fun ChildHome(navigator: Navigator) {
    val graph = LocalGraph.current
    val context = LocalContext.current
    val family by graph.family.info.collectAsStateWithLifecycle()
    val messages by graph.messages.messages.collectAsStateWithLifecycle()
    val link by graph.link.state.collectAsStateWithLifecycle()
    val sos by graph.sosState.active.collectAsStateWithLifecycle()
    val name = family?.self?.name
    Page(if (name == null) stringResource(R.string.child_title) else stringResource(R.string.child_hello, name)) {
        if (sos?.drill == true) PracticeRunning { Sos.of(context, graph).engine.stopPractice() }
        // Above the messages, so that no number of them can push it off the screen.
        SosButton { context.startActivity(SosActivity.intent(context)) }
        unseen(messages).forEach { NewMessage(it, family?.peer(it.from)?.name) }
        OkButton()
        InternetCard()
        if (link !is LinkState.Connected) Notice(stringResource(R.string.child_no_connection))
        if (messages.any { it.seenHere }) {
            TextButton({ navigator.open(ChildFeature.MESSAGES) }) { Text(stringResource(R.string.child_old_messages)) }
        }
        // It neither comes nor goes during an SOS, when nothing here may change.
        var tellsChanges by remember { mutableStateOf(false) }
        LaunchedEffect(sos, family) { if (sos == null) tellsChanges = family?.changesToShow().orEmpty().isNotEmpty() }
        if (tellsChanges) FamilyChanges()
        TextButton({ context.startActivity(SosActivity.intent(context, drill = true)) }) {
            Text(stringResource(R.string.child_practise))
        }
    }
}

@Composable
private fun NewMessage(message: Message, from: String?) {
    val graph = LocalGraph.current
    val scope = rememberCoroutineScope()
    var busy by remember(message.id) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Card(if (message.urgent) colors.errorContainer else colors.primaryContainer) {
        MessageText(message, from)
        if (rememberNow().value - message.sentAt > OLD_MESSAGE_MILLIS) Text(stringResource(R.string.child_message_old))
        PrimaryButton(stringResource(R.string.child_got_it), busy = busy, onClick = {
            busy = true
            scope.launch {
                try {
                    graph.messages.markSeen(message.id)
                } catch (e: IllegalStateException) {
                    Logs.warn("could not say that a message was seen", e)
                }
                // If it worked, the message has gone from here. If not, the child can press again.
                busy = false
            }
        })
    }
}

@Composable
private fun MessageText(message: Message, from: String?) {
    Text(from ?: stringResource(R.string.child_from_parent), style = MaterialTheme.typography.labelLarge)
    if (message.urgent) {
        Text(
            stringResource(R.string.child_message_urgent),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
    }
    Text(message.text, style = MaterialTheme.typography.titleLarge)
    Text(sentText(message.sentAt, rememberNow().value), style = MaterialTheme.typography.bodyLarge)
}

/** "Come home now" from last night must not look as if it was said just now. */
@Composable
private fun sentText(sentAt: Long, now: Long): String {
    val zone = ZoneId.systemDefault()
    val sent = Instant.ofEpochMilli(sentAt).atZone(zone)
    val days = ChronoUnit.DAYS.between(sent.toLocalDate(), Instant.ofEpochMilli(now).atZone(zone).toLocalDate())
    val time = sent.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
    return when (days) {
        0L -> stringResource(R.string.child_message_today, time)
        1L -> stringResource(R.string.child_message_yesterday, time)
        else -> stringResource(R.string.child_message_day, sent.format(DateTimeFormatter.ofPattern("EEEE d MMMM")), time)
    }
}

private const val OLD_MESSAGE_MILLIS = 60 * 60_000L

@Composable
private fun rememberNow(): State<Long> {
    val clock = LocalGraph.current.clock
    return produceState(clock.now()) {
        while (true) {
            delay(15_000)
            value = clock.now()
        }
    }
}

@Composable
private fun SosButton(onClick: () -> Unit) {
    Button(
        onClick,
        Modifier.fillMaxWidth().heightIn(min = 112.dp),
        colors = ButtonDefaults.buttonColors(containerColor = SosRed, contentColor = Color.White),
        shape = RoundedCornerShape(28.dp),
    ) {
        Text(stringResource(R.string.child_sos), fontSize = 28.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun OkButton() {
    val graph = LocalGraph.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<OkResult?>(null) }
    PrimaryButton(stringResource(R.string.child_ok), busy = busy, onClick = {
        busy = true
        result = null
        scope.launch {
            result = ImOk.send(graph)
            busy = false
        }
    })
    when (result) {
        OkResult.SENT -> Notice(stringResource(R.string.child_ok_sent))
        OkResult.WAITING -> Notice(stringResource(R.string.child_ok_waiting))
        OkResult.FAILED -> Notice(stringResource(R.string.child_ok_failed), NoticeKind.PROBLEM)
        null -> Unit
    }
}

@Composable
private fun InternetCard() {
    val graph = LocalGraph.current
    val health by graph.guard.health.collectAsStateWithLifecycle()
    val rules = remember(graph) { ChildRules(graph.stores) }
    val policy by rules.policy.collectAsStateWithLifecycle()
    val now by rememberNow()
    val internet = internetNow(health, policy, now)
    Card(MaterialTheme.colorScheme.secondaryContainer) {
        val state = when (internet.on) {
            true -> R.string.child_internet_on
            false -> R.string.child_internet_off
            null -> R.string.child_internet_unknown
        }
        Text(stringResource(state), style = MaterialTheme.typography.titleLarge)
        if (internet.until != null) Body(changeText(internet))
    }
}

@Composable
private fun changeText(internet: InternetNow): String {
    val until = internet.until ?: return ""
    val time = until.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
    val on = internet.on == true
    return when (internet.day) {
        Day.TODAY -> stringResource(if (on) R.string.child_internet_off_today else R.string.child_internet_on_today, time)
        Day.TOMORROW -> stringResource(if (on) R.string.child_internet_off_tomorrow else R.string.child_internet_on_tomorrow, time)
        Day.LATER -> {
            val weekday = until.format(DateTimeFormatter.ofPattern("EEEE"))
            stringResource(if (on) R.string.child_internet_off_later else R.string.child_internet_on_later, weekday, time)
        }
    }
}

/** Messages the child has already seen. */
@Composable
fun OldMessages() {
    val graph = LocalGraph.current
    val family by graph.family.info.collectAsStateWithLifecycle()
    val messages by graph.messages.messages.collectAsStateWithLifecycle()
    Page(stringResource(R.string.child_old_messages)) {
        messages.filter { it.seenHere }.forEach { message ->
            Card(MaterialTheme.colorScheme.secondaryContainer) { MessageText(message, family?.peer(message.from)?.name) }
        }
    }
}

@Composable
private fun Card(color: Color, content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxWidth(), color = color, shape = MaterialTheme.shapes.large) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}
