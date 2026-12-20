package io.github.pbassill.homeward.guard

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.ApplyResult
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Family
import io.github.pbassill.homeward.contract.Guard
import io.github.pbassill.homeward.contract.GuardHealth
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.contract.ReleaseResult
import io.github.pbassill.homeward.contract.ValueStore
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.core.web.WebAllowList
import io.github.pbassill.homeward.guard.device.DeviceControls
import io.github.pbassill.homeward.guard.device.Protections
import io.github.pbassill.homeward.guard.device.Provisioning
import io.github.pbassill.homeward.guard.device.Releasing
import io.github.pbassill.homeward.guard.dns.DnsRules
import io.github.pbassill.homeward.guard.policy.BrowserPolicy
import io.github.pbassill.homeward.guard.policy.decide
import io.github.pbassill.homeward.guard.policy.decideWeb
import io.github.pbassill.homeward.guard.recovery.CodeHash
import io.github.pbassill.homeward.guard.recovery.GuessDelay
import io.github.pbassill.homeward.guard.recovery.RecoveryCode
import io.github.pbassill.homeward.guard.vpn.ModeSwitcher
import io.github.pbassill.homeward.guard.vpn.TunnelMode
import io.github.pbassill.homeward.guard.vpn.VpnControls
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Wakes the phone to look at the rules again. Returns false if Android would not set an exact alarm. */
interface PolicyAlarm {
    fun set(at: Long): Boolean
    fun cancel()
}

/**
 * The controls on a child phone. It works out what the rules ask for and makes the phone do it, one thing
 * at a time, and keeps a list of what did not work. It never decides anything from what it did before:
 * every look starts again from the saved policy and the clock.
 */
class GuardController(
    private val family: Family,
    private val clock: Clock,
    private val problems: Problems,
    private val store: ValueStore<GuardState>,
    private val device: DeviceControls,
    private val vpn: VpnControls,
    private val alarm: PolicyAlarm,
    private val work: CoroutineDispatcher = Dispatchers.IO,
    private val hashCode: (String) -> CodeHash = RecoveryCode::hash,
) : Guard, GuardSetup {
    private val lock = Mutex()
    private val provisioning = Provisioning(device)
    private val releasing = Releasing(device, vpn)
    private val modes = ModeSwitcher(vpn)

    private var provisionProblems = emptySet<StatusProblem>()
    private var webProblems = emptySet<StatusProblem>()
    private var sitesApplied: WebAllowList? = null
    private var installsOpen: Boolean? = null
    private var vpnProblemsNow = emptySet<StatusProblem>()
    private var changesAt: Long? = null
    private var refusedPolicy = false

    @Volatile
    private var resolverDown = false
    private var failedLooks = 0

    private val healthState = MutableStateFlow(
        GuardHealth(device.isDeviceOwner(), filter = null, policyVersion = 0, problems = emptySet(), released = isReleased),
    )
    override val health = healthState.asStateFlow()
    private val setupState = MutableStateFlow(SetupState(released = isReleased))
    override val setup = setupState.asStateFlow()

    /** Read for each DNS question. Until the rules are known the internet is off, for that moment only. */
    @Volatile
    var dnsRules = DnsRules(internetOn = false)
        private set

    private val saved get() = store.value.value
    private val isReleased get() = saved.release == ReleaseProgress.DONE

    /**
     * A child's phone, or one that was set up as one and has lost its family, perhaps because a file was damaged.
     * Losing the family must not lift the rules, nor take away the way to lift them.
     */
    private val isChilds: Boolean
        get() = when (val info = family.info.value) {
            null -> (saved.policy != null || saved.recovery != null) && device.isDeviceOwner()
            else -> info.self.role == Role.CHILD
        }

    /** Only a child phone that its parents have not released is controlled. */
    private val active: Boolean get() = isChilds && saved.release == ReleaseProgress.NONE

    override suspend fun apply(policy: Policy): ApplyResult = locked {
        if (!active) return@locked ApplyResult.FAILED
        if (policy.version <= (saved.policy?.version ?: 0)) return@locked ApplyResult.NOT_NEWER
        if (policy.problems().isNotEmpty()) {
            Logs.warn("refused a policy that is not valid")
            refusedPolicy = true
            report()
            return@locked ApplyResult.INVALID
        }
        refusedPolicy = false
        val kept = store.update { it.copy(policy = policy) }
        look(full = true)
        if (kept && device.isDeviceOwner()) ApplyResult.APPLIED else ApplyResult.FAILED
    }

    override suspend fun recheck() = locked { look(full = true) }

    /** A cheaper [recheck], for when only the time may have moved. */
    suspend fun onTime() = locked { look(full = false) }

    /** Whether the family resolver can be reached, though the phone has a connection. */
    fun onResolver(reachable: Boolean) {
        resolverDown = !reachable
        if (!setupState.value.active) return
        problems.set(StatusProblem.DNS_RESOLVER_UNREACHABLE, !reachable)
        healthState.update {
            val others = it.problems - StatusProblem.DNS_RESOLVER_UNREACHABLE
            it.copy(problems = if (reachable) others else others + StatusProblem.DNS_RESOLVER_UNREACHABLE)
        }
    }

    override suspend fun release(recoveryCode: String): ReleaseResult = locked {
        val wait = checkCode(recoveryCode)
        if (wait != null) ReleaseResult.WrongCode(wait) else release()
    }

    override suspend fun newRecoveryCode(): String? = locked {
        if (saved.recoverySaved) return@locked null
        val code = RecoveryCode.generate()
        val hash = hashCode(code)
        code.takeIf { store.update { it.copy(recovery = hash, guesses = GuessDelay()) } }
    }

    override suspend fun confirmRecoveryCode(typed: String): Boolean = locked {
        val right = saved.recovery?.let { RecoveryCode.matches(typed, it) } == true
        val done = right && store.update { it.copy(recoverySaved = true) }
        report()
        done
    }

    override suspend fun confirmBrowser(browserVersion: String?) = locked {
        store.update { it.copy(browserCheck = BrowserCheck(clock.now(), browserVersion)) }
        report()
    }

    override suspend fun setManual(setting: ManualSetting, done: Boolean) = locked {
        store.update { it.copy(manualDone = if (done) it.manualDone + setting else it.manualDone - setting) }
        report()
    }

    override suspend fun lockDown(): Boolean = locked {
        if (!active || !saved.recoverySaved) return@locked false
        store.update { it.copy(lockedDown = true, updatesUntil = null) }
        look(full = true)
        StatusProblem.NOT_LOCKED_DOWN !in provisionProblems
    }

    override suspend fun undoLockDown(code: String): CodeResult = locked {
        checkCode(code)?.let { return@locked CodeResult.Wrong(it) }
        // Without the installs, a computer could connect but not install the new version.
        val kept = store.update { it.copy(lockedDown = false, updatesUntil = clock.now() + UPDATES_MILLIS) }
        look(full = true)
        val open = !device.hasRestriction(Protections.DEBUGGING) && !device.hasRestriction(Protections.INSTALLS)
        if (kept && open) CodeResult.Right else CodeResult.Failed
    }

    /** Null once it is over. A clock that was put back does not make it longer. */
    private fun updatesUntil(now: Long): Long? = saved.updatesUntil?.takeIf { it - now in 1..UPDATES_MILLIS }

    /**
     * One at a time, and off the main thread, because most of this waits for the system. Once begun it finishes,
     * even if the screen or message that asked for it has gone: half a change is worse than either end.
     */
    private suspend fun <T> locked(block: suspend () -> T): T = withContext(NonCancellable + work) { lock.withLock { block() } }

    private suspend fun look(full: Boolean) {
        if (saved.release == ReleaseProgress.STARTED) {
            release()
            return
        }
        if (!active || !device.isDeviceOwner()) return report()
        val policy = usablePolicy()
        val now = clock.now()
        val updatesUntil = updatesUntil(now)
        val decision = decide(policy, now).let { rules ->
            if (updatesUntil == null) {
                rules
            } else {
                rules.copy(installsAllowed = true, nextLook = listOfNotNull(rules.nextLook, updatesUntil).min())
            }
        }
        val web = decideWeb(policy, saved.lastGoodSites?.toList())
        val strict = web.list.takeIf { policy?.strictDns == true }
        dnsRules = DnsRules(internetOn = decision.mode == TunnelMode.FILTER, onlyThese = strict)

        // The internet rules come first: the rest takes longer, and bedtime is the part that has a time.
        val vpnProblems = modes.enter(decision.mode)
        if (full) {
            provisionProblems = provisioning.apply(decision.installsAllowed, saved.lockedDown)
        } else if (installsOpen != decision.installsAllowed) {
            provisionProblems = provisionProblems - StatusProblem.INSTALL_BLOCK_NOT_APPLIED + provisioning.setInstalls(decision.installsAllowed)
        }
        installsOpen = decision.installsAllowed
        if (full || sitesApplied != web.list) applySites(web.list)
        if (web.tooLong) webProblems = webProblems + StatusProblem.WEB_LIST_TOO_LONG
        if (!web.tooLong && saved.lastGoodSites?.toList() != web.list) store.update { it.copy(lastGoodSites = SavedSites.of(web.list)) }

        val alarmSet = setAlarm(now, decision.nextLook, vpnProblems.isNotEmpty())
        report(vpnProblems + if (alarmSet) emptySet() else setOf(StatusProblem.POLICY_ALARM_NOT_SET), decision.until)
    }

    /** A saved policy was valid when it came, but an update of the app may have become stricter. */
    private fun usablePolicy(): Policy? = saved.policy?.takeIf { it.problems().isEmpty() }

    private fun applySites(sites: WebAllowList) {
        val inBrowser = device.isInstalled(BrowserPolicy.VANADIUM) &&
            device.setAppSettings(BrowserPolicy.VANADIUM, BrowserPolicy.forBrowser(sites))
        val others = device.browsers()
        val inApps = (device.installedApps() + others).minus(BrowserPolicy.VANADIUM).map { app ->
            val forApp = BrowserPolicy.forApps(sites)
            device.setAppSettings(app, if (app in others) forApp + BrowserPolicy.forBrowser(sites) else forApp)
        }.all { it }
        // Nobody has checked that any other browser obeys the list, so it may not be opened at all.
        others.forEach { device.setSuspended(it, true) }
        val done = inBrowser && inApps
        sitesApplied = sites.takeIf { done }
        webProblems = buildSet {
            if (!done) add(StatusProblem.WEB_FILTER_NOT_APPLIED)
            if (others.isNotEmpty()) add(StatusProblem.OTHER_BROWSER_INSTALLED)
        }
    }

    /** While something is wrong, looks again soon, then less and less often. Otherwise at the next change. */
    private fun setAlarm(now: Long, nextChange: Long?, trouble: Boolean): Boolean {
        failedLooks = if (trouble) failedLooks + 1 else 0
        val retry = if (trouble) now + minOf(FIRST_RETRY_MILLIS shl (failedLooks - 1).coerceAtMost(8), LONGEST_RETRY_MILLIS) else null
        val at = listOfNotNull(nextChange, retry).minOrNull()
        if (at != null) return alarm.set(at)
        alarm.cancel()
        return true
    }

    /** Null if the code is right, or else how long to wait before another guess. The guess is counted first. */
    private suspend fun checkCode(typed: String): Long? {
        val wait = saved.guesses.remaining(clock.elapsed())
        if (wait > 0) return wait
        val hash = saved.recovery
        store.update { it.copy(guesses = it.guesses.afterFailure(clock.elapsed())) }
        if (hash == null || !RecoveryCode.matches(typed, hash)) return saved.guesses.remaining(clock.elapsed())
        store.update { it.copy(guesses = GuessDelay()) }
        return null
    }

    private suspend fun release(): ReleaseResult {
        val lastChance = saved.release == ReleaseProgress.INCOMPLETE
        // Saved first, so that nothing below is put back, and a crash halfway does not leave the phone half released.
        store.update { it.copy(release = ReleaseProgress.STARTED) }
        alarm.cancel()
        val left = releasing.run(evenIfIncomplete = lastChance)
        val gone = !device.isDeviceOwner()
        store.update { it.copy(release = if (gone) ReleaseProgress.DONE else ReleaseProgress.INCOMPLETE) }
        provisionProblems = left
        webProblems = emptySet()
        sitesApplied = null
        report()
        return if (left.isEmpty() && gone) ReleaseResult.Released else ReleaseResult.Incomplete(left)
    }

    private fun report(vpnProblems: Set<StatusProblem> = vpnProblemsNow, until: Long? = changesAt) {
        vpnProblemsNow = vpnProblems
        changesAt = until
        val owner = device.isDeviceOwner()
        val child = isChilds
        val found = when {
            !child -> emptySet()
            !owner -> setOf(StatusProblem.NOT_DEVICE_OWNER)
            saved.release != ReleaseProgress.NONE -> provisionProblems + StatusProblem.RESTRICTION_NOT_APPLIED
            else -> buildSet {
                addAll(provisionProblems)
                addAll(webProblems)
                addAll(vpnProblems)
                if (refusedPolicy || saved.policy != usablePolicy()) add(StatusProblem.POLICY_INVALID)
                if (resolverDown) add(StatusProblem.DNS_RESOLVER_UNREACHABLE)
                if (!saved.recoverySaved) add(StatusProblem.RECOVERY_CODE_NOT_SAVED)
                // What was seen of one version says nothing about the next.
                val checked = saved.browserCheck
                if (checked == null || checked.browserVersion != device.versionOf(BrowserPolicy.VANADIUM)) {
                    add(StatusProblem.WEB_FILTER_UNCONFIRMED)
                }
            }
        }
        if (child) ownedProblems.forEach { problems.set(it, it in found) }
        val filter = if (child && owner) modes.state() else null
        healthState.value = GuardHealth(owner, filter, saved.policy?.version ?: 0, found, isReleased)
        setupState.value = SetupState(
            active = active && owner,
            recoverySaved = saved.recoverySaved,
            browserCheck = saved.browserCheck,
            manualDone = saved.manualDone,
            lockedDown = saved.lockedDown && StatusProblem.NOT_LOCKED_DOWN !in provisionProblems,
            released = isReleased,
            canRelease = child && owner && saved.recovery != null,
            internetChangesAt = until,
            installsOpenUntil = listOfNotNull(
                saved.policy?.installsUntil?.takeIf { it > clock.now() }, updatesUntil(clock.now()),
            ).maxOrNull(),
        )
    }

    private companion object {
        const val FIRST_RETRY_MILLIS = 30_000L
        const val LONGEST_RETRY_MILLIS = 15 * 60_000L
        const val UPDATES_MILLIS = 30 * 60_000L

        /**
         * The guard alone raises and clears these. Others belong to the link, the SOS or location. The guard also
         * checks LOCATION_OFF and LOCATION_PERMISSION_MISSING, but says so only in [health]: `location/` raises
         * them too, and each would clear what the other had found.
         */
        val ownedProblems = setOf(
            StatusProblem.NOT_DEVICE_OWNER,
            StatusProblem.SENSOR_GRANTS_NOT_ALLOWED,
            StatusProblem.BACKGROUND_LOCATION_PERMISSION_MISSING,
            StatusProblem.CAMERA_PERMISSION_MISSING,
            StatusProblem.MICROPHONE_PERMISSION_MISSING,
            StatusProblem.NOTIFICATION_PERMISSION_MISSING,
            StatusProblem.SMS_PERMISSION_MISSING,
            StatusProblem.RESTRICTION_NOT_APPLIED,
            StatusProblem.UNINSTALL_NOT_BLOCKED,
            StatusProblem.FORCE_STOP_NOT_BLOCKED,
            StatusProblem.NOT_LOCKED_DOWN,
            StatusProblem.RECOVERY_CODE_NOT_SAVED,
            StatusProblem.POLICY_INVALID,
            StatusProblem.POLICY_ALARM_NOT_SET,
            StatusProblem.VPN_NOT_RUNNING,
            StatusProblem.VPN_NOT_ALWAYS_ON,
            StatusProblem.VPN_LOCKDOWN_FAILED,
            StatusProblem.PRIVATE_DNS_NOT_OFF,
            StatusProblem.DNS_RESOLVER_UNREACHABLE,
            StatusProblem.WEB_FILTER_UNCONFIRMED,
            StatusProblem.WEB_FILTER_NOT_APPLIED,
            StatusProblem.WEB_LIST_TOO_LONG,
            StatusProblem.INSTALL_BLOCK_NOT_APPLIED,
            StatusProblem.BATTERY_OPTIMISED,
            StatusProblem.MANAGED_NOTICE_HIDDEN,
            StatusProblem.OTHER_BROWSER_INSTALLED,
        )
    }
}
