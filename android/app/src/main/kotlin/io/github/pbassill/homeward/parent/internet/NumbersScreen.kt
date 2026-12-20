package io.github.pbassill.homeward.parent.internet

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.SecondaryButton

object BackupNumber {
    private val punctuation = Regex("[\\s().-]")
    private val british = Regex("0[1-9][0-9]{8,9}")

    /** The international form of what a parent typed, or null. "07700 900123" becomes "+447700900123". */
    fun parse(typed: String): String? {
        val bare = typed.replace(punctuation, "")
        val full = when {
            british.matches(bare) -> "+44" + bare.drop(1)
            bare.startsWith("00") -> "+" + bare.drop(2)
            else -> bare
        }
        // "+44 (0)7700 900123" is often written, and cannot be dialled.
        return full.replaceFirst(Regex("^\\+440"), "+44").takeIf(Policy::isPhoneNumber)
    }
}

/** Numbers that the child's phone texts its place to, if an SOS cannot reach the relay. */
@Composable
fun NumbersScreen(navigator: Navigator) {
    Page(stringResource(R.string.parent_numbers_title)) {
        EditRules(navigator.argument, "numbers", { into, from -> into.copy(sosSms = from.sosSms) }) { draft ->
            Body(stringResource(R.string.parent_numbers_text))
            Notice(stringResource(R.string.parent_numbers_open))
            val numbers = draft.policy.sosSms
            fun change(to: List<String>) {
                draft.policy = draft.policy.copy(sosSms = to)
            }
            if (numbers.isEmpty()) Notice(stringResource(R.string.parent_numbers_none), NoticeKind.PROBLEM)
            numbers.forEach { number ->
                Body(number)
                SecondaryButton(stringResource(R.string.parent_sites_remove, number), { change(numbers - number) }, danger = true)
            }
            if (numbers.size < Policy.MAX_SMS_NUMBERS) {
                AddNumber(numbers) { change(numbers + it) }
            } else {
                Body(stringResource(R.string.parent_numbers_full, Policy.MAX_SMS_NUMBERS))
            }
        }
    }
}

@Composable
private fun AddNumber(have: List<String>, onAdd: (String) -> Unit) {
    var typed by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<Int?>(null) }
    OutlinedTextField(
        typed,
        {
            typed = it
            problem = null
        },
        Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.parent_numbers_field)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
        isError = problem != null,
        singleLine = true,
    )
    problem?.let { Notice(stringResource(it), NoticeKind.PROBLEM) }
    SecondaryButton(
        stringResource(R.string.parent_numbers_add),
        {
            when (val number = BackupNumber.parse(typed)) {
                null -> problem = R.string.parent_number_bad
                in have -> problem = R.string.parent_number_already
                else -> {
                    onAdd(number)
                    typed = ""
                }
            }
        },
    )
}
