package io.github.pbassill.homeward.link

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.pbassill.homeward.appGraph
import io.github.pbassill.homeward.contract.StartReason

/** After a reboot, before and after the first unlock, and after an update. */
class StartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val reason = when (intent.action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> StartReason.BOOT_LOCKED
            Intent.ACTION_BOOT_COMPLETED -> StartReason.BOOT
            Intent.ACTION_MY_PACKAGE_REPLACED -> StartReason.UPDATED
            else -> return
        }
        context.appGraph.onStart(reason)
    }
}

class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = context.appGraph.onWatchdog()
}
