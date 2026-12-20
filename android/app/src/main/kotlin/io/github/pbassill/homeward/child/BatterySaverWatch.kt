package io.github.pbassill.homeward.child

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.core.protocol.StatusProblem

/** Battery Saver makes Android deliver places late, or not at all with the display off, so parents should know. */
class BatterySaverWatch(private val context: Context, private val problems: Problems) {
    private val power = context.getSystemService(PowerManager::class.java)

    fun start() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = look()
        }
        try {
            context.registerReceiver(receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), Context.RECEIVER_NOT_EXPORTED)
        } catch (e: RuntimeException) {
            Logs.warn("could not watch Battery Saver", e)
        }
        look()
    }

    private fun look() = problems.set(StatusProblem.BATTERY_SAVER_ON, power.isPowerSaveMode)
}
