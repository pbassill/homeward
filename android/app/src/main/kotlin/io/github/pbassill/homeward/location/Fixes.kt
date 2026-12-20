package io.github.pbassill.homeward.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.BatteryManager
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.LocationMode
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Where places come from. */
interface FixSource {
    /** Goes up whenever location is switched on or off. */
    val changes: StateFlow<Int>

    fun lastKnown(): Loc?

    /** Asks for places as [mode] needs, instead of whatever was asked before. Returns what stands in the way, if anything. */
    fun request(mode: LocationMode, onFix: (Loc) -> Unit): StatusProblem?

    fun stop()
}

/** [FixSource] on Android's own `LocationManager`. No Google Play services. */
class SystemFixes(private val context: Context) : FixSource {
    private val manager = context.getSystemService(LocationManager::class.java)
    private val battery = context.getSystemService(BatteryManager::class.java)
    private val switches = MutableStateFlow(0)
    override val changes: StateFlow<Int> = switches
    private var listener: LocationListener? = null

    init {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                switches.value++
            }
        }
        context.registerReceiver(receiver, IntentFilter(LocationManager.MODE_CHANGED_ACTION), Context.RECEIVER_NOT_EXPORTED)
    }

    @SuppressLint("MissingPermission") // Checked by allowed().
    override fun lastKnown(): Loc? {
        if (!allowed()) return null
        return try {
            manager.allProviders.mapNotNull { manager.getLastKnownLocation(it) }.maxByOrNull { it.elapsedRealtimeNanos }?.toLoc()
        } catch (e: RuntimeException) {
            Logs.warn("could not read the last place", e)
            null
        }
    }

    @SuppressLint("MissingPermission") // Checked by allowed().
    override fun request(mode: LocationMode, onFix: (Loc) -> Unit): StatusProblem? {
        if (!allowed()) {
            stop()
            return StatusProblem.LOCATION_PERMISSION_MISSING
        }
        val before = listener
        val ours = LocationListener { location -> location.toLoc().takeIf { it.isValid() }?.let(onFix) }
        listener = ours
        val asked = providersFor(mode).count { provider ->
            try {
                // The listener only hands the place on, so it may run on Android's own thread.
                manager.requestLocationUpdates(provider, requestFor(mode), Runnable::run, ours)
                true
            } catch (e: RuntimeException) {
                Logs.warn("could not ask for places", e)
                false
            }
        }
        // Only now: if nobody asked for a moment, the satellites would be switched off and have to begin again.
        before?.let(manager::removeUpdates)
        return if (!manager.isLocationEnabled || asked == 0) StatusProblem.LOCATION_OFF else null
    }

    override fun stop() {
        listener?.let(manager::removeUpdates)
        listener = null
    }

    /** In an SOS the satellites are asked directly as well, in case the fused provider fails. */
    private fun providersFor(mode: LocationMode): List<String> {
        val all = manager.allProviders
        val fused = listOf(LocationManager.FUSED_PROVIDER).filter { it in all }
        val gps = listOf(LocationManager.GPS_PROVIDER).filter { it in all }
        return when {
            mode == LocationMode.SOS -> fused + gps
            fused.isNotEmpty() -> fused
            else -> all.filter { it == LocationManager.GPS_PROVIDER || it == LocationManager.NETWORK_PROVIDER }
        }
    }

    private fun requestFor(mode: LocationMode): LocationRequest = when (mode) {
        LocationMode.IDLE -> LocationRequest.Builder(IDLE_MILLIS).setQuality(LocationRequest.QUALITY_BALANCED_POWER_ACCURACY)
            // Places that some other app asked for cost nothing, and show sooner that the child has moved.
            .setMinUpdateIntervalMillis(60_000)
        LocationMode.WATCHED -> LocationRequest.Builder(5_000).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
        LocationMode.SOS -> LocationRequest.Builder(1_000).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
    }.build()

    private fun allowed() =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun Location.toLoc() = Loc(
        lat = latitude,
        lon = longitude,
        acc = if (hasAccuracy()) accuracy.toDouble() else UNKNOWN_ACCURACY_METRES,
        alt = if (hasAltitude()) altitude else null,
        speed = if (hasSpeed()) speed.toDouble() else null,
        bearing = if (hasBearing()) bearing.toDouble() else null,
        at = time,
        src = provider ?: "unknown",
        battery = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100),
    )

    private companion object {
        const val IDLE_MILLIS = 12 * 60_000L

        /** Shown as a very wide circle. Saying nothing would make a guess look exact. */
        const val UNKNOWN_ACCURACY_METRES = 10_000.0
    }
}
