package io.github.pbassill.homeward

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.UserManager
import io.github.pbassill.homeward.child.ChildFeature
import io.github.pbassill.homeward.contract.FamilyInfo
import io.github.pbassill.homeward.contract.Feature
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.PayloadHandler
import io.github.pbassill.homeward.contract.Screen
import io.github.pbassill.homeward.contract.Shared
import io.github.pbassill.homeward.contract.StartReason
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.core.protocol.PayloadType
import io.github.pbassill.homeward.core.protocol.Retain
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.guard.GuardFeature
import io.github.pbassill.homeward.guard.SystemOwnership
import io.github.pbassill.homeward.link.Awake
import io.github.pbassill.homeward.link.Dispatcher
import io.github.pbassill.homeward.link.HeldEnvelopes
import io.github.pbassill.homeward.link.LinkEngine
import io.github.pbassill.homeward.link.LinkService
import io.github.pbassill.homeward.link.MediaReader
import io.github.pbassill.homeward.link.MediaUploader
import io.github.pbassill.homeward.link.NetworkWatcher
import io.github.pbassill.homeward.link.Outbox
import io.github.pbassill.homeward.link.RelayApi
import io.github.pbassill.homeward.link.RelayLink
import io.github.pbassill.homeward.link.SegmentFiles
import io.github.pbassill.homeward.link.WaitingNotice
import io.github.pbassill.homeward.link.Watchdog
import io.github.pbassill.homeward.link.keepRunning
import io.github.pbassill.homeward.pairing.PairingManager
import io.github.pbassill.homeward.parent.ParentFeature
import io.github.pbassill.homeward.store.AlertLog
import io.github.pbassill.homeward.store.FamilyStore
import io.github.pbassill.homeward.store.FileStores
import io.github.pbassill.homeward.store.KeyVault
import io.github.pbassill.homeward.store.MessageLog
import io.github.pbassill.homeward.store.PeerStateLog
import io.github.pbassill.homeward.store.ProblemBoard
import io.github.pbassill.homeward.store.ProcessedIds
import io.github.pbassill.homeward.store.SosStateFile
import io.github.pbassill.homeward.ui.FoundationFeature
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlin.math.abs

/**
 * Makes and joins up everything the app shares. It must work in full before the first unlock after a
 * reboot, so anything kept in credential-protected storage stays shut until [onUnlocked].
 */
class AppGraph(private val app: Context, private val vault: KeyVault) : Graph {
    private val features: List<Feature> = listOf(GuardFeature, ChildFeature, ParentFeature, FoundationFeature)

    override val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Logs.warn("a background task failed", e) },
    )
    override val clock = SystemClock
    override val problems = ProblemBoard()
    override val shared = Shared()
    override val ownership = SystemOwnership(app)

    private val deviceDir = app.createDeviceProtectedStorageContext().filesDir
    override val stores = FileStores(File(deviceDir, "stores"), File(app.filesDir, "stores"), vault, problems)
    override val sosState = SosStateFile(File(deviceDir, "sos"), problems)

    private val familyStore = FamilyStore(stores, problems, scope)
    private val outbox = Outbox(File(deviceDir, "outbox"), clock, problems)
    private val held = HeldEnvelopes(File(deviceDir, "held"), problems)
    private val processed = ProcessedIds(File(deviceDir, "processed-ids"), clock)
    private val segments = SegmentFiles(File(deviceDir, "media"))

    override val messages = MessageLog(stores, familyStore, clock) { link }
    override val alerts = AlertLog(stores, familyStore, clock) { link }
    override val peerStates = PeerStateLog(stores)

    private val dispatcher = Dispatcher(familyStore, processed, held, lazy(::allHandlers))
    private val engine = LinkEngine(
        familyStore,
        dispatcher,
        outbox,
        stores.open("link-cursor", StoreArea.DEVICE, Long.serializer(), 0L),
        vault.signer,
        clock,
        ::RelayApi,
        onClockSkew = { problems.set(StatusProblem.CLOCK_WRONG, abs(it) > MAX_SKEW_MILLIS) },
        onRosterStuck = { problems.set(StatusProblem.ROSTER_OUT_OF_DATE, it) },
    )
    override val link = RelayLink(familyStore, outbox, engine, vault.signer, clock, problems)
    private val uploader = MediaUploader(familyStore, segments, vault.signer, vault, problems, clock, engine::connection)
    override val mediaUpload get() = uploader
    override val mediaDownload = MediaReader(familyStore, engine::connection)

    private val pairingManager = PairingManager(
        familyStore, vault, ownership, clock, BuildConfig.DEBUG, ::RelayApi, engine::connection, engine::refreshRoster, ::wipe,
    )
    override val pairing get() = pairingManager
    override val family get() = pairingManager

    override val guard by lazy { GuardFeature.create(app, this) }
    override val location by lazy { ChildFeature.createLocation(app, this) }

    val screens: List<Screen> by lazy { features.flatMap { it.screens } }

    private val watchdog = Watchdog(app, clock, problems)
    private val awake = Awake(app)
    private var unlocked = false

    /** False from a restart until the messages that came before the first unlock have been read. */
    private val canRead = MutableStateFlow(userUnlocked())

    fun notificationActions(): List<Notification.Action> =
        features.flatMap { feature -> safely { feature.notificationActions(app, this) }.orEmpty() }

    fun onProcessStart() {
        engine.onHeard = {
            awake.hold(HANDLING_MILLIS)
            watchdog.arm()
        }
        features.forEach { safely { it.onProcessStart(app, this) } }
        scope.launch { keepRunning("the link") { engine.run() } }
        scope.launch { keepRunning("uploading") { uploader.run() } }
        NetworkWatcher(app.getSystemService(ConnectivityManager::class.java), engine).start()
        follow()
        waitForUnlock()
    }

    fun onStart(reason: StartReason) {
        onUnlocked()
        if (familyStore.identity.value != null) LinkService.start(app)
        features.forEach { safely { it.onStart(app, this, reason) } }
    }

    fun onWatchdog() {
        awake.hold(HANDLING_MILLIS)
        onUnlocked()
        if (familyStore.identity.value == null) return
        watchdog.arm()
        LinkService.start(app)
        engine.checkAlive()
        uploader.nudge()
        retryHeld()
    }

    private fun follow() {
        scope.launch {
            familyStore.identity.map { it != null }.distinctUntilChanged().collect { paired ->
                if (paired) {
                    watchdog.arm()
                    LinkService.start(app)
                } else {
                    watchdog.cancel()
                }
            }
        }
        scope.launch {
            combine(sosState.active, alerts.alerts) { sos, all -> sos != null || all.any { it.isActive } }
                .collect { engine.urgent = it }
        }
        scope.launch { engine.state.collect { uploader.nudge() } }
        scope.launch { outbox.pending.collect { if (it.isNotEmpty()) awake.hold(HANDLING_MILLIS) } }
        scope.launch {
            val notice = WaitingNotice(app)
            combine(held.count, familyStore.info, canRead, sosState.active) { _, info, canRead, sos ->
                val waiting = if (canRead) emptyList() else held.all()
                val maybeSos = info?.self?.role == Role.PARENT && waiting.any { it.mayBeSos(info) }
                alerts.maybeWaiting.value = maybeSos
                // The siren has a notice of its own. On a child's phone in an SOS, nothing may draw attention to it.
                waiting.isNotEmpty() && !maybeSos && sos == null
            }.distinctUntilChanged().collect(notice::show)
        }
    }

    /** It cannot be opened yet, but everything a child sends in an SOS is kept in the queue, and little else is. */
    private fun HeldEnvelopes.Entry.mayBeSos(info: FamilyInfo) =
        envelope.retain == Retain.QUEUE && info.children.any { it.id == envelope.from }

    private fun waitForUnlock() {
        if (userUnlocked()) return onUnlocked()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onUnlocked()
        }
        app.registerReceiver(receiver, IntentFilter(Intent.ACTION_USER_UNLOCKED), Context.RECEIVER_NOT_EXPORTED)
    }

    /** Does its work once, as soon as it can. If the keys are not available yet, the watchdog tries again. */
    private fun onUnlocked() {
        synchronized(this) {
            if (unlocked || !userUnlocked() || !stores.unlock()) return
            unlocked = true
        }
        problems.set(StatusProblem.KEYS_UNAVAILABLE, false)
        features.forEach { safely { it.onUnlocked(app, this) } }
        scope.launch {
            try {
                dispatcher.retryHeld()
            } finally {
                // Only now, so that the siren does not stop between "perhaps" and "yes".
                canRead.value = true
            }
        }
    }

    private fun retryHeld() {
        if (held.count.value > 0) scope.launch { dispatcher.retryHeld() }
    }

    /** A fault in one feature must not stop the others, or the link that an SOS needs. */
    private fun <T> safely(call: () -> T): T? = try {
        call()
    } catch (e: Exception) {
        Logs.warn("a feature failed to start", e)
        null
    }

    private fun userUnlocked() = app.getSystemService(UserManager::class.java).isUserUnlocked

    /** Our own records come first, so that a feature finds them already up to date. */
    private fun allHandlers(): Map<PayloadType, List<PayloadHandler>> {
        val all = listOf(peerStates.handlers, messages.handlers, alerts.handlers) + features.map { it.handlers(this) }
        return PayloadType.entries.associateWith { type -> all.mapNotNull { it[type] } }
    }

    /** Forgets the family. Losing the identity stops the link before anything else goes. */
    private suspend fun wipe() {
        familyStore.forget()
        sosState.active.value?.let { sosState.end(it.sosId) }
        outbox.clear()
        held.clear()
        processed.clear()
        segments.clear()
        if (!stores.eraseAll()) Logs.warn("some saved files could not be deleted")
        try {
            vault.deleteAll()
        } catch (e: GeneralSecurityException) {
            Logs.warn("could not delete the keys", e)
        } catch (e: ProviderException) {
            Logs.warn("could not delete the keys", e)
        }
        stores.unlock()
    }

    private companion object {
        const val HANDLING_MILLIS = 60_000L

        /** As in PROTOCOL 4.3: from here on, times are shown with the relay's beside them. */
        const val MAX_SKEW_MILLIS = 2 * 60_000L
    }
}
