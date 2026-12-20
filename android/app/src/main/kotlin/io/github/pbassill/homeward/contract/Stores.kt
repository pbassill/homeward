package io.github.pbassill.homeward.contract

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.KSerializer

enum class StoreArea {
    /** Readable after a reboot before anyone unlocks the phone. Never put messages or locations here. */
    DEVICE,

    /** Readable after the first unlock, and sealed with a key that cannot leave the phone. */
    PRIVATE,
}

/** One saved value. */
interface ValueStore<T> {
    /** The default until [ready]. */
    val value: StateFlow<T>

    /** False for a [StoreArea.PRIVATE] store that has not been unlocked since the reboot. */
    val ready: StateFlow<Boolean>

    /**
     * Changes the value and saves it before returning. Returns false if it could not be saved; [value]
     * has changed all the same. Throws [IllegalStateException] when not [ready].
     */
    suspend fun update(change: (T) -> T): Boolean
}

/** Gives each feature its own saved state, so that features need no shared settings file. */
interface Stores {
    /**
     * Opens the store called [name], which must match `[a-z0-9-]+` and begin with the feature's name.
     * The same name always gives the same store. Give every member of [T] a default, so that older
     * files still read. A damaged file falls back to its last good copy, then to [default].
     */
    fun <T> open(name: String, area: StoreArea, serializer: KSerializer<T>, default: T): ValueStore<T>
}
