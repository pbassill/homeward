package io.github.pbassill.homeward.alert

import android.content.Context
import android.content.Intent
import android.net.Uri
import io.github.pbassill.homeward.parent.tryToOpen

/**
 * Opens the phone's dialler with 999 filled in. The parent presses call. This app never places a call and
 * has no permission to: Android does not let an ordinary app call the emergency services.
 */
object Dialler {
    fun intent(): Intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:999"))

    fun open(context: Context): Boolean = context.tryToOpen(intent())
}
