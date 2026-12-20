package io.github.pbassill.homeward.parent

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.BuildConfig
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.parent.place.What3Words
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.Fact
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.PrimaryButton
import io.github.pbassill.homeward.ui.SecondaryButton
import io.github.pbassill.homeward.ui.SectionTitle
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(navigator: Navigator) {
    Page(stringResource(R.string.parent_settings_title)) {
        SecondaryButton(stringResource(R.string.parent_health_title), { navigator.open(Routes.HEALTH) })
        SecondaryButton(stringResource(R.string.parent_settings_phones), { navigator.open(Routes.FAMILY) })
        WordsKey()
        Phrases()
        SectionTitle(stringResource(R.string.parent_settings_about))
        Fact(stringResource(R.string.parent_settings_version), BuildConfig.VERSION_NAME)
        Body(stringResource(R.string.parent_settings_map_credit))
    }
}

/** The key is never shown again once saved. */
@Composable
private fun WordsKey() {
    val parts = parentParts()
    val scope = rememberCoroutineScope()
    val settings by parts.settings.value.collectAsStateWithLifecycle()
    val ready by parts.settings.ready.collectAsStateWithLifecycle()
    var typed by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<Pair<Int, NoticeKind>?>(null) }
    fun store(key: String?) {
        scope.launch {
            val saved = parts.settings.update { it.copy(what3wordsKey = key) }
            parts.words.forget()
            typed = ""
            message = when {
                !saved -> R.string.parent_not_saved to NoticeKind.PROBLEM
                key == null -> R.string.parent_key_removed to NoticeKind.INFORMATION
                else -> R.string.parent_key_saved to NoticeKind.INFORMATION
            }
        }
    }

    SectionTitle(stringResource(R.string.parent_key_title))
    Body(stringResource(R.string.parent_key_text))
    if (settings.what3wordsKey != null) {
        Body(stringResource(R.string.parent_key_have))
        SecondaryButton(stringResource(R.string.parent_key_remove), { store(null) }, danger = true)
    }
    OutlinedTextField(
        typed,
        { typed = it.trim() },
        Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.parent_key_label)) },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        singleLine = true,
    )
    PrimaryButton(
        stringResource(R.string.parent_key_save),
        { if (What3Words.isKey(typed)) store(typed) else message = R.string.parent_key_bad to NoticeKind.PROBLEM },
        enabled = typed.isNotEmpty() && ready,
    )
    message?.let { (text, kind) -> Notice(stringResource(text), kind) }
}

@Composable
private fun Phrases() {
    val parts = parentParts()
    val scope = rememberCoroutineScope()
    val settings by parts.settings.value.collectAsStateWithLifecycle()
    val ready by parts.settings.ready.collectAsStateWithLifecycle()
    var typed by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    fun change(change: (List<String>) -> List<String>) {
        scope.launch { failed = !parts.settings.update { it.copy(phrases = change(it.phrases)) } }
    }

    SectionTitle(stringResource(R.string.parent_phrases_title))
    Body(stringResource(R.string.parent_phrases_text))
    settings.phrases.forEach { phrase ->
        Body(phrase)
        SecondaryButton(stringResource(R.string.remove), { change { it - phrase } }, danger = true)
    }
    OutlinedTextField(
        typed,
        { typed = it.take(MAX_PHRASE) },
        Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.parent_phrases_label)) },
        singleLine = true,
    )
    SecondaryButton(
        stringResource(R.string.parent_phrases_add),
        {
            val phrase = typed.trim()
            if (phrase.isNotEmpty() && ready) {
                change { (it - phrase) + phrase }
                typed = ""
            }
        },
    )
    if (failed) Notice(stringResource(R.string.parent_not_saved), NoticeKind.PROBLEM)
}

private const val MAX_PHRASE = 100
