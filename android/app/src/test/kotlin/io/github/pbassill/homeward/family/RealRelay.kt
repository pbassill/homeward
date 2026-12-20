package io.github.pbassill.homeward.family

import io.github.pbassill.homeward.core.encoding.HomewardJson
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The relay as families run it, with a folder of its own, on a port that it picks for itself. */
class RealRelay(private val program: String, private val data: File) : AutoCloseable {
    val setupToken = "a-setup-token-for-tests-only"
    lateinit var url: String
        private set
    private var process: Process? = null

    /** After [stop] it comes back on the same port, where the phones look for it. */
    fun start(): RealRelay = apply {
        val address = if (::url.isInitialized) url.removePrefix("http://") else "127.0.0.1:0"
        val started = ProcessBuilder(program, "-listen", address, "-data", data.path)
            .apply { environment()["HOMEWARD_SETUP_TOKEN"] = setupToken }
            .redirectErrorStream(true).start()
        process = started
        val output = started.inputStream.bufferedReader()
        val said = StringBuilder()
        url = "http://" + generateSequence(output::readLine).onEach { said.appendLine(it) }.firstNotNullOfOrNull(::addressIn)
            .let { checkNotNull(it) { "the relay did not start: $said" } }
        // Otherwise it would stop once nobody takes what it writes.
        thread(isDaemon = true) { output.forEachLine { } }
    }

    private fun addressIn(line: String): String? {
        if ("relay listening" !in line) return null
        return HomewardJson.parseToJsonElement(line).jsonObject["addr"]?.jsonPrimitive?.content
    }

    fun stop() {
        val running = process ?: return
        running.destroy()
        check(running.waitFor(20, TimeUnit.SECONDS)) { "the relay does not stop" }
        process = null
    }

    /** The file with the family's signed roster, as a backup would hold it. Stop the relay before it is changed. */
    fun rosterFile(): File = data.walkTopDown().single { it.name == "roster.json" }

    override fun close() = stop()

    companion object {
        val program: String? = System.getenv("HOMEWARD_RELAY_BIN")?.takeIf { it.isNotBlank() }
    }
}
