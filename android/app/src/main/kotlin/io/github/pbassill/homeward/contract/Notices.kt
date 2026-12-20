package io.github.pbassill.homeward.contract

import android.app.Notification

/**
 * Who may use which notification ids. Channel ids begin with the same word. Each team makes its own
 * channels in `Feature.onProcessStart`.
 */
object Notices {
    const val LINK = 1
    const val WAITING_FOR_UNLOCK = 2
    const val FAMILY = 3
    val GUARD = 100..199
    val CHILD = 200..299
    val PARENT = 300..399
}

/**
 * For every notification that has to be heard, or to open a screen. From Android 16, when an app shows two that
 * belong to no group, Android bundles them and marks them silent, so the second one makes no sound and opens nothing.
 * One with a group of its own is left alone when it is posted, which is when Android decides both. Three seconds later
 * it is bundled after all, unless the group has a summary. By then it has been heard, but a banner may go away early.
 */
fun Notification.Builder.byItself(key: String): Notification.Builder =
    setGroup("own:$key").setGroupAlertBehavior(Notification.GROUP_ALERT_ALL)
