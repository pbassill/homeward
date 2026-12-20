package io.github.pbassill.homeward.sos

import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import io.github.pbassill.homeward.Logs

/** [SosPhone] on the real phone. */
class ChildPhone(private val context: Context) : SosPhone {
    private val power = context.getSystemService(PowerManager::class.java)
    private val wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "homeward:sos").apply { setReferenceCounted(false) }
    private var watch: StrainWatch? = null

    /** Needs Device Owner. Without it this throws, and the SOS goes on with the display as it is. */
    override fun displayOff() = context.getSystemService(DevicePolicyManager::class.java).lockNow()

    @SuppressLint("WakelockTimeout") // An SOS lasts until a parent ends it, and the lock goes with the process.
    override fun stayAwake() = wakeLock.acquire()

    override fun watchStrain(onChange: (Strain) -> Unit): Unit = synchronized(this) {
        watch?.stop()
        watch = StrainWatch(onChange).also { it.start() }
    }

    override fun release(): Unit = synchronized(this) {
        if (wakeLock.isHeld) wakeLock.release()
        watch?.stop()
        watch = null
    }

    private inner class StrainWatch(private val onChange: (Strain) -> Unit) {
        private var strain: Strain? = null
        private val heat = PowerManager.OnThermalStatusChangedListener { status -> change { it.copy(heat = status) } }
        private val battery = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onBattery(intent)
        }

        fun start() {
            // The last battery report comes back at once.
            context.registerReceiver(battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED), Context.RECEIVER_NOT_EXPORTED)?.let(::onBattery)
            power.addThermalStatusListener(heat)
        }

        fun stop() {
            power.removeThermalStatusListener(heat)
            try {
                context.unregisterReceiver(battery)
            } catch (e: IllegalArgumentException) {
                Logs.warn("the battery was not being watched", e)
            }
        }

        private fun onBattery(intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level < 0 || scale <= 0) return
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            change { it.copy(battery = level * 100 / scale, charging = plugged) }
        }

        private fun change(how: (Strain) -> Strain): Unit = synchronized(this) {
            val next = how(strain ?: Strain())
            if (next == strain) return
            strain = next
            onChange(next)
        }
    }
}
