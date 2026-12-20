package io.github.pbassill.homeward.guard.dns

/**
 * Tells a broken resolver from a weak signal. Parents hear of it only after several questions in a row have
 * had no answer while the phone does have a working connection.
 */
internal class ResolverHealth(private val hasInternet: () -> Boolean, private val onChange: (reachable: Boolean) -> Unit) {
    private var misses = 0
    private var reported = false

    fun record(answered: Boolean) {
        val change = synchronized(this) {
            misses = if (answered) 0 else misses + 1
            val down = !answered && (reported || (misses >= ENOUGH && hasInternet()))
            (down != reported).also { reported = down }
        }
        if (change) onChange(answered)
    }

    private companion object {
        const val ENOUGH = 3
    }
}
