package io.github.pbassill.homeward.sos

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.telephony.SmsManager
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Family
import io.github.pbassill.homeward.core.protocol.Loc
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * [TextSender] on the phone's own SIM. Android puts a copy in the messages app, and an app cannot prevent
 * that.
 */
class SmsTexts(private val context: Context) : TextSender {
    private val counter = AtomicInteger()

    override suspend fun send(number: String, text: String): Boolean {
        val manager = context.getSystemService(SmsManager::class.java) ?: return false
        val action = "$ACTION.${counter.incrementAndGet()}"
        val results = Channel<Int>(Channel.UNLIMITED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                results.trySend(resultCode)
            }
        }
        context.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        try {
            val parts = manager.divideMessage(text)
            val sent = parts.indices.mapTo(ArrayList()) { part ->
                val intent = Intent(action).setPackage(context.packageName)
                PendingIntent.getBroadcast(context, part, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
            }
            manager.sendMultipartTextMessage(number, null, parts, sent, null)
            val codes = withTimeoutOrNull(WAIT_MILLIS) { List(parts.size) { results.receive() } }
            if (codes == null) Logs.warn("the phone did not say whether a text was sent")
            codes?.firstOrNull { it != Activity.RESULT_OK }?.let { Logs.warn("a text was not sent: error $it") }
            return codes != null && codes.all { it == Activity.RESULT_OK }
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    private companion object {
        const val ACTION = "io.github.pbassill.homeward.SOS_TEXT_SENT"
        const val WAIT_MILLIS = 60_000L
    }
}

/** What the text message says. It is not encrypted, so it says no more than it must. */
class TextWording(private val context: Context, private val family: Family) {
    fun textFor(sos: SosRef, loc: Loc?): String {
        val name = family.info.value?.self?.name ?: context.getString(R.string.sos_text_a_child)
        val start = context.getString(if (sos.drill) R.string.sos_text_drill else R.string.sos_text_real, name)
        if (loc == null) return start + " " + context.getString(R.string.sos_text_no_place)
        val time = DateFormat.getTimeInstance(DateFormat.SHORT, Locale.UK).format(Date(loc.at))
        // Not in the phone's own language: a decimal comma would spoil the coordinates.
        val place = String.format(Locale.ROOT, "%.5f, %.5f", loc.lat, loc.lon)
        return start + " " + context.getString(R.string.sos_text_place, time, place, loc.acc.toInt(), loc.battery)
    }
}
