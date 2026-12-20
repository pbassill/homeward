package io.github.pbassill.homeward.pairing

import android.app.Activity
import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.res.stringResource
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind

/**
 * Asks for the phone's own PIN. A parent's phone that lies unlocked on the table must not be enough to let a phone
 * into the family or to take one out.
 */
fun interface OwnerCheck {
    enum class Answer { CONFIRMED, REFUSED, NO_SCREEN_LOCK }

    fun ask(activity: Activity?, title: String, onAnswer: (Answer) -> Unit)
}

/** The PIN, pattern or password only: a fingerprint can be taken from a parent who is asleep. */
object SystemOwnerCheck : OwnerCheck {
    override fun ask(activity: Activity?, title: String, onAnswer: (OwnerCheck.Answer) -> Unit) {
        if (activity == null) return onAnswer(OwnerCheck.Answer.REFUSED)
        if (!activity.getSystemService(KeyguardManager::class.java).isDeviceSecure) return onAnswer(OwnerCheck.Answer.NO_SCREEN_LOCK)
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onAnswer(OwnerCheck.Answer.CONFIRMED)

            override fun onAuthenticationError(code: Int, text: CharSequence) = onAnswer(OwnerCheck.Answer.REFUSED)
        }
        try {
            BiometricPrompt.Builder(activity).setTitle(title).setAllowedAuthenticators(Authenticators.DEVICE_CREDENTIAL).build()
                .authenticate(CancellationSignal(), activity.mainExecutor, callback)
        } catch (e: RuntimeException) {
            Logs.warn("the PIN could not be asked for", e)
            onAnswer(OwnerCheck.Answer.REFUSED)
        }
    }
}

val LocalOwnerCheck = staticCompositionLocalOf<OwnerCheck> { SystemOwnerCheck }

/** Does something only after the PIN. [Outcome] says why nothing happened. */
class OwnerGate(private val check: OwnerCheck, private val activity: Activity?) {
    private var answer by mutableStateOf<OwnerCheck.Answer?>(null)

    fun ask(title: String, action: () -> Unit) {
        answer = null
        check.ask(activity, title) {
            answer = it
            if (it == OwnerCheck.Answer.CONFIRMED) action()
        }
    }

    @Composable
    fun Outcome() = when (answer) {
        OwnerCheck.Answer.NO_SCREEN_LOCK -> Notice(stringResource(R.string.owner_no_lock), NoticeKind.PROBLEM)
        OwnerCheck.Answer.REFUSED -> Notice(stringResource(R.string.owner_refused), NoticeKind.PROBLEM)
        OwnerCheck.Answer.CONFIRMED, null -> Unit
    }
}

@Composable
fun rememberOwnerGate(): OwnerGate {
    val check = LocalOwnerCheck.current
    val activity = LocalActivity.current
    return remember(check, activity) { OwnerGate(check, activity) }
}
