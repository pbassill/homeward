package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class ProblemBoard : Problems {
    private val state = MutableStateFlow(emptySet<StatusProblem>())
    override val current = state.asStateFlow()

    override fun set(problem: StatusProblem, present: Boolean) {
        state.update { if (present) it + problem else it - problem }
    }
}
