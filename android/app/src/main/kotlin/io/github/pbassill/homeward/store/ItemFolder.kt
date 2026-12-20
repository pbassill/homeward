package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.core.encoding.HomewardJson
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.serialization.KSerializer
import java.io.File
import java.io.IOException

/** A queue on disk, one numbered file for each item, so that damage to one cannot take the others with it. */
class ItemFolder<T>(private val dir: File, private val serializer: KSerializer<T>, private val problems: Problems) {
    /** Every readable item, oldest first. Unreadable ones are reported and removed. */
    fun load(): List<Pair<Long, T>> =
        dir.listFiles { file -> file.name.endsWith(SUFFIX) }.orEmpty()
            .mapNotNull { file -> file.name.removeSuffix(SUFFIX).toLongOrNull() }
            .sorted()
            .mapNotNull { number -> read(number)?.let { number to it } }

    /** Returns false if it could not be saved. */
    fun put(number: Long, item: T): Boolean = try {
        file(number).write(HomewardJson.encodeToString(serializer, item).toByteArray())
        true
    } catch (e: IOException) {
        Logs.warn("could not save to ${dir.name}", e)
        problems.set(StatusProblem.STORAGE_LOW, true)
        false
    }

    fun remove(number: Long) {
        if (!file(number).delete()) Logs.warn("could not delete from ${dir.name}")
    }

    fun clear() {
        dir.listFiles().orEmpty().forEach { it.delete() }
    }

    private fun read(number: Long): T? {
        val found = file(number).read() as? DurableFile.Read.Found
        val item = try {
            found?.let { HomewardJson.decodeFromString(serializer, it.content.decodeToString()) }
        } catch (e: IllegalArgumentException) {
            Logs.warn("could not read from ${dir.name}", e)
            null
        }
        if (item == null) {
            problems.set(StatusProblem.STORAGE_DAMAGED, true)
            file(number).delete()
        }
        return item
    }

    private fun file(number: Long) = DurableFile(File(dir, "$number$SUFFIX"))

    private companion object {
        const val SUFFIX = ".item"
    }
}
