package io.github.pbassill.homeward.contract

/**
 * Things a feature makes once for each [Graph], and shares between its screens, services and handlers. They
 * live exactly as long as the graph does, so two phones in one test cannot mix theirs up.
 */
class Shared {
    private val made = HashMap<Class<*>, Any>()

    /** The [T] of this graph, made by [make] the first time anything asks. */
    fun <T : Any> once(type: Class<T>, make: () -> T): T = synchronized(this) {
        type.cast(made[type]) ?: make().also { made[type] = it }
    }

    /** Null if nothing has made one yet. */
    fun <T : Any> find(type: Class<T>): T? = synchronized(this) { type.cast(made[type]) }
}
