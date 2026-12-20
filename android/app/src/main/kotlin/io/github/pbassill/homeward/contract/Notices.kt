package io.github.pbassill.homeward.contract

/**
 * Who may use which notification ids. Channel ids begin with the same word. Each team makes its own
 * channels in `Feature.onProcessStart`.
 */
object Notices {
    const val LINK = 1
    const val WAITING_FOR_UNLOCK = 2
    const val FAMILY = 3
    val GUARD = 100..199
    val CHILD = 200..299
    val PARENT = 300..399
}
