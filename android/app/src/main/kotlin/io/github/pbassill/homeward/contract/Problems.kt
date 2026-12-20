package io.github.pbassill.homeward.contract

import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.flow.StateFlow

/** What is wrong on this phone right now. Any part of the app may raise a problem; it stays until cleared. */
interface Problems {
    val current: StateFlow<Set<StatusProblem>>

    fun set(problem: StatusProblem, present: Boolean)
}
