package io.github.pbassill.homeward.guard

import android.content.Context
import io.github.pbassill.homeward.contract.ApplyResult
import io.github.pbassill.homeward.contract.DeviceOwnership
import io.github.pbassill.homeward.contract.Feature
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.Guard
import io.github.pbassill.homeward.contract.GuardHealth
import io.github.pbassill.homeward.contract.ReleaseResult
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Registration for `guard/`. The guard team owns this file. */
object GuardFeature : Feature {
    /** Called once, when something first asks for `graph.guard`. */
    fun create(context: Context, graph: Graph): Guard = NoGuard(graph.ownership)
}

/** What is true until the guard is built: nothing is enforced, and it says so. */
private class NoGuard(ownership: DeviceOwnership) : Guard {
    private val missing = setOf(StatusProblem.RESTRICTION_NOT_APPLIED, StatusProblem.VPN_NOT_RUNNING, StatusProblem.WEB_FILTER_NOT_APPLIED)
    private val state = MutableStateFlow(GuardHealth(ownership.isDeviceOwner(), filter = null, policyVersion = 0, problems = missing))
    override val health = state.asStateFlow()

    override suspend fun apply(policy: Policy) = ApplyResult.FAILED

    override suspend fun recheck() = Unit

    override suspend fun release(recoveryCode: String) = ReleaseResult.Incomplete(missing)
}
