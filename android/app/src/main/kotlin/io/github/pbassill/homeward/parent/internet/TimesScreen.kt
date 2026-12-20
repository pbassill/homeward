package io.github.pbassill.homeward.parent.internet

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.policy.Schedule
import io.github.pbassill.homeward.parent.SwitchRow
import io.github.pbassill.homeward.parent.rememberNow
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.PrimaryButton
import io.github.pbassill.homeward.ui.SecondaryButton
import io.github.pbassill.homeward.ui.SectionTitle
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/** The weekly times when the internet is off, and what they come to over the next seven days. */
@Composable
fun TimesScreen(navigator: Navigator) {
    var editing by remember { mutableStateOf<Schedule?>(null) }
    Page(stringResource(R.string.parent_times_title)) {
        EditRules(navigator.argument, "times", { into, from -> into.copy(schedules = from.schedules, tz = from.tz) }) { draft ->
            Body(stringResource(R.string.parent_times_text))
            val policy = draft.policy
            if (policy.schedules.isEmpty()) Body(stringResource(R.string.parent_times_none))
            policy.schedules.forEach { schedule ->
                ScheduleCard(
                    schedule,
                    onSwitch = { on -> draft.policy = policy.with(schedule.copy(enabled = on)) },
                    onEdit = { editing = schedule },
                    onDelete = { draft.policy = policy.copy(schedules = policy.schedules - schedule) },
                )
            }
            editing?.let { schedule ->
                ScheduleEditor(
                    schedule,
                    onDone = {
                        draft.policy = policy.with(it)
                        editing = null
                    },
                    onCancel = { editing = null },
                )
            } ?: SecondaryButton(stringResource(R.string.parent_times_add), { editing = newSchedule() })
            Zone(policy) { draft.policy = policy.copy(tz = it) }
            Preview(policy)
        }
    }
}

private fun newSchedule() = Schedule(Ids.random(), "", listOf(1, 2, 3, 4, 7), "20:00", "07:00")

private fun Policy.with(schedule: Schedule): Policy =
    if (schedules.any { it.id == schedule.id }) {
        copy(schedules = schedules.map { if (it.id == schedule.id) schedule else it })
    } else {
        copy(schedules = schedules + schedule)
    }

@Composable
private fun ScheduleCard(schedule: Schedule, onSwitch: (Boolean) -> Unit, onEdit: () -> Unit, onDelete: () -> Unit) {
    Card {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
            SwitchRow(schedule.label.ifBlank { stringResource(R.string.parent_times_unnamed) }, schedule.enabled, onSwitch)
            Body(daysText(schedule.days))
            Body(timesText(schedule))
            SecondaryButton(stringResource(R.string.parent_times_edit), onEdit)
            SecondaryButton(stringResource(R.string.remove), onDelete, danger = true)
        }
    }
}

@Composable
private fun ScheduleEditor(schedule: Schedule, onDone: (Schedule) -> Unit, onCancel: () -> Unit) {
    var edited by remember(schedule.id) { mutableStateOf(schedule) }
    var choosing by remember { mutableStateOf<Boolean?>(null) }
    Card {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                edited.label,
                { edited = edited.copy(label = it.take(MAX_LABEL)) },
                Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.parent_times_label)) },
                singleLine = true,
            )
            Body(stringResource(R.string.parent_times_days))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DayOfWeek.entries.forEach { day ->
                    val on = day.value in edited.days
                    FilterChip(
                        selected = on,
                        onClick = {
                            val days = if (on) edited.days - day.value else edited.days + day.value
                            edited = edited.copy(days = days.sorted())
                        },
                        label = { Text(shortName(day)) },
                    )
                }
            }
            SecondaryButton(stringResource(R.string.parent_times_start, edited.start), { choosing = true })
            SecondaryButton(stringResource(R.string.parent_times_end, edited.end), { choosing = false })
            Body(timesText(edited))
            if (edited.days.isEmpty()) Notice(stringResource(R.string.parent_times_no_days), NoticeKind.PROBLEM)
            PrimaryButton(stringResource(R.string.done), { onDone(edited) }, enabled = edited.days.isNotEmpty())
            SecondaryButton(stringResource(R.string.cancel), onCancel)
        }
    }
    choosing?.let { start ->
        TimeDialog(
            LocalTime.parse(if (start) edited.start else edited.end),
            onChoose = {
                val text = hourAndMinute.format(it)
                edited = if (start) edited.copy(start = text) else edited.copy(end = text)
                choosing = null
            },
            onDismiss = { choosing = null },
        )
    }
}

@Composable
private fun timesText(schedule: Schedule): String = when {
    schedule.start == schedule.end -> stringResource(R.string.parent_times_whole_day, schedule.start)
    schedule.end < schedule.start -> stringResource(R.string.parent_times_overnight, schedule.start, schedule.end)
    else -> stringResource(R.string.parent_times_same_day, schedule.start, schedule.end)
}

@Composable
private fun daysText(days: List<Int>): String = when (days.toSet()) {
    emptySet<Int>() -> stringResource(R.string.parent_times_no_days)
    (1..7).toSet() -> stringResource(R.string.parent_times_every_day)
    else -> days.sorted().joinToString(", ") { shortName(DayOfWeek.of(it)) }
}

/** Times are the child's wall clock, wherever this parent happens to be. */
@Composable
private fun Zone(policy: Policy, onChange: (String) -> Unit) {
    Body(stringResource(R.string.parent_times_zone, policy.tz))
    val here = ZoneId.systemDefault().id
    if (here != policy.tz) SecondaryButton(stringResource(R.string.parent_times_zone_use, here), { onChange(here) })
}

@Composable
private fun Preview(policy: Policy) {
    val now by rememberNow(everyMillis = 60_000)
    SectionTitle(stringResource(R.string.parent_preview_title))
    val valid = policy.copy(version = 1)
    if (valid.problems().isNotEmpty()) {
        Notice(stringResource(R.string.parent_rules_not_valid), NoticeKind.PROBLEM)
        return
    }
    val days = remember(policy, now) { WeekPreview.of(valid, now) }
    if (days.all { it.off.isEmpty() }) Notice(stringResource(R.string.parent_preview_always_on))
    if (days.all { it.isOffAllDay }) Notice(stringResource(R.string.parent_preview_always_off), NoticeKind.PROBLEM)
    days.forEach { DayRow(it) }
    Body(stringResource(R.string.parent_preview_key))
}

@Composable
private fun DayRow(day: DayPreview) {
    val off = day.off.map { part ->
        val to = part.to?.let(hourAndMinute::format) ?: stringResource(R.string.parent_midnight)
        stringResource(R.string.parent_preview_part, hourAndMinute.format(part.from), to)
    }
    val text = when {
        day.off.isEmpty() -> stringResource(R.string.parent_preview_on)
        day.isOffAllDay -> stringResource(R.string.parent_preview_off)
        else -> stringResource(R.string.parent_preview_off_at, off.joinToString(", "))
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.parent_preview_day, dayFormat.format(day.date), text), style = MaterialTheme.typography.bodyLarge)
        DayBar(day)
    }
}

/** The same thing drawn from midnight to midnight, for a glance. The words above say it all, so a screen reader skips this. */
@Composable
private fun DayBar(day: DayPreview) {
    val on = MaterialTheme.colorScheme.primaryContainer
    val off = MaterialTheme.colorScheme.error
    Row(Modifier.fillMaxWidth().height(14.dp).clip(MaterialTheme.shapes.small).background(on)) {
        var at = 0f
        day.off.forEach { part ->
            if (part.start > at) Box(Modifier.weight(part.start - at))
            Box(Modifier.weight(part.end - part.start).fillMaxHeight().background(off))
            at = part.end
        }
        if (at < 1f) Box(Modifier.weight(1f - at))
    }
}

private const val MAX_LABEL = 40
private val hourAndMinute = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val dayFormat = DateTimeFormatter.ofPattern("EEE d MMM", Locale.UK)

private fun shortName(day: DayOfWeek): String = day.getDisplayName(TextStyle.SHORT, Locale.UK)
