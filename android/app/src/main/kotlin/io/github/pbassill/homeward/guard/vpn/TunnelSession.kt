package io.github.pbassill.homeward.guard.vpn

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import io.github.pbassill.homeward.Logs
import java.io.FileDescriptor
import java.io.IOException
import java.io.InterruptedIOException
import kotlin.concurrent.thread

/**
 * One tunnel that is up: reads its packets on a thread of its own until [close].
 *
 * @property onFailure called if the tunnel stops working without being closed by us.
 */
class TunnelSession(
    val mode: TunnelMode,
    private val tunnel: ParcelFileDescriptor,
    answers: DnsAnswers,
    mtu: Int,
    elapsed: () -> Long,
    private val onFailure: (TunnelSession) -> Unit,
) {
    private val router = PacketRouter(answers, mtu, elapsed, ::write)
    private val wake: Array<FileDescriptor> = Os.pipe()
    private val lock = Any()
    private var closed = false

    fun start() {
        thread(name = "homeward-tunnel", isDaemon = true) {
            try {
                readAll()
            } catch (e: ErrnoException) {
                Logs.warn("the tunnel stopped", e)
            } catch (e: RuntimeException) {
                Logs.warn("the tunnel failed", e)
            }
            val byUs = synchronized(lock) { closed.also { closed = true } }
            router.close()
            quietly { tunnel.close() }
            quietly { Os.close(wake[0]) }
            if (!byUs) {
                quietly { Os.close(wake[1]) }
                onFailure(this)
            }
        }
    }

    /** The thread closes the tunnel itself, so that it can never read from a number that has been used again. */
    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        quietly { Os.close(wake[1]) }
    }

    private fun readAll() {
        val packets = pollFor(tunnel.fileDescriptor)
        val stop = pollFor(wake[0])
        val buffer = ByteArray(MAX_PACKET)
        while (true) {
            // Sleeps for as long as nothing happens, unless a connection needs its timer.
            val ready = try {
                Os.poll(arrayOf(packets, stop), if (router.needsTimer) TICK_MILLIS else -1)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue else throw e
            }
            if (stop.revents.toInt() != 0) return
            router.tick()
            if (ready == 0) continue
            val length = readOne(buffer) ?: continue
            if (length == 0) throw ErrnoException("read", OsConstants.EIO)
            router.receive(buffer, length)
        }
    }

    private fun readOne(buffer: ByteArray): Int? = try {
        Os.read(tunnel.fileDescriptor, buffer, 0, buffer.size)
    } catch (e: ErrnoException) {
        if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) null else throw e
    } catch (_: InterruptedIOException) {
        null
    }

    /** Called from any thread. A packet that does not fit in the queue is dropped, and the app asks again. */
    private fun write(packet: ByteArray): Unit = synchronized(lock) {
        if (closed) return
        try {
            Os.write(tunnel.fileDescriptor, packet, 0, packet.size)
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.EAGAIN) Logs.warn("a DNS reply was lost", e)
        } catch (e: InterruptedIOException) {
            Logs.warn("a DNS reply was lost", e)
        }
    }

    private fun pollFor(file: FileDescriptor) = StructPollfd().apply {
        fd = file
        events = OsConstants.POLLIN.toShort()
    }

    private fun quietly(close: () -> Unit) = try {
        close()
    } catch (e: ErrnoException) {
        Logs.warn("could not close a file", e)
    } catch (e: IOException) {
        Logs.warn("could not close a file", e)
    }

    private companion object {
        const val MAX_PACKET = 65_535
        const val TICK_MILLIS = 1_000
    }
}
