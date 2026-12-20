package io.github.pbassill.homeward.family

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import io.github.pbassill.homeward.AppGraph
import io.github.pbassill.homeward.SoftwareVault
import io.github.pbassill.homeward.alert.Siren
import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.GraphOwner
import io.github.pbassill.homeward.contract.PeerState
import io.github.pbassill.homeward.parent.ParentParts
import io.github.pbassill.homeward.sos.AacFrame
import io.github.pbassill.homeward.sos.Sos
import io.github.pbassill.homeward.sos.SosHardware
import io.github.pbassill.homeward.sos.SosPhone
import io.github.pbassill.homeward.sos.SoundFile
import io.github.pbassill.homeward.sos.SoundSource
import io.github.pbassill.homeward.sos.Strain
import io.github.pbassill.homeward.sos.VideoCamera
import io.github.pbassill.homeward.sos.VideoTake
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** The same Android for every phone, but with files, and an application, of its own. */
private class PhoneContext(android: Context, private val dir: File, private val owner: () -> Graph) : ContextWrapper(android), GraphOwner {
    override val graph get() = owner()

    override fun getApplicationContext(): Context = this

    override fun createDeviceProtectedStorageContext(): Context = PhoneContext(baseContext, File(dir, "device"), owner)

    override fun getFilesDir() = folder("files")

    override fun getNoBackupFilesDir() = folder("no-backup")

    override fun getCacheDir() = folder("cache")

    private fun folder(name: String) = File(dir, name).apply { mkdirs() }
}

/**
 * One phone with the whole real app on it: [AppGraph] and every feature. Only the keys, the noise of the siren,
 * and the camera, microphone, display and texts of an SOS are stand-ins.
 */
class Phone(app: Application, private val dir: File) {
    val context: Context = PhoneContext(app, dir) { graph }
    val siren = QuietSiren()
    val hardware = SosStandIn()
    private val vault = SoftwareVault()

    @Volatile
    lateinit var graph: AppGraph
        private set

    val id: String get() = checkNotNull(graph.family.info.value).self.id
    val parts: ParentParts get() = ParentParts.of(context, graph)
    val alert: Alert? get() = parts.alerts.alerts.value.firstOrNull()

    fun heardFrom(phone: Phone): PeerState? = graph.peerStates.states.value[phone.id]

    /** What Android does when it starts the process. */
    fun start() {
        val fresh = AppGraph(context, vault)
        graph = fresh
        // Made first, so that the features find these and not the real hardware.
        Sos.of(context, fresh) { Sos(context, fresh, hardware.parts) }
        ParentParts.of(context, fresh) { siren }
        fresh.onProcessStart()
    }

    /** Returns when nothing runs any more. The guard finishes what it has begun, and all tests share one Android. */
    suspend fun die() = withTimeout(30_000) { graph.scope.coroutineContext.job.cancelAndJoin() }

    /** Files with messages that wait for the unlock. */
    fun sealed(): List<File> = dir.walkTopDown().filter { it.isFile && it.parentFile?.name == "held" }.toList()

    /** Recordings that anyone could play who has the phone. */
    fun plainRecordings(): List<File> =
        dir.walkTopDown().filter { it.isFile && SosStandIn.MARK in it.readText(Charsets.ISO_8859_1) }.toList()
}

class QuietSiren : Siren {
    @Volatile
    var sounding = false
        private set

    override fun start(): Boolean {
        sounding = true
        return true
    }

    override fun stop() {
        sounding = false
    }
}

/** A microphone whose ten seconds pass in half of one, and a camera that keeps real time. */
class SosStandIn {
    @Volatile
    var awake = false
        private set
    private val open = AtomicInteger()

    /** How many of camera and microphone are in use. */
    val inUse: Int get() = open.get()

    val parts = SosHardware(
        phone = object : SosPhone {
            override fun displayOff() = Unit

            override fun stayAwake() {
                awake = true
            }

            override fun watchStrain(onChange: (Strain) -> Unit) = Unit

            override fun release() {
                awake = false
            }
        },
        texts = { _, _ -> true },
        openMicrophone = { Sound() },
        openCamera = { Camera() },
    )

    private inner class Sound : SoundSource {
        private var seconds = 0L
        override val silenced = false

        init {
            open.incrementAndGet()
        }

        override suspend fun read(): AacFrame {
            delay(50)
            return AacFrame("$MARK sound ".toByteArray(), seconds++ * 1_000_000)
        }

        override fun file(target: File) = object : SoundFile {
            override fun write(frame: AacFrame) = target.appendBytes(frame.bytes)

            override fun finish() = Unit

            override fun abandon() = Unit
        }

        override fun close() {
            open.decrementAndGet()
        }
    }

    private inner class Camera : VideoCamera {
        init {
            open.incrementAndGet()
        }

        override suspend fun record(target: File): VideoTake {
            target.writeText("$MARK picture")
            val done = CompletableDeferred<Boolean>()
            return object : VideoTake {
                override suspend fun begun() = true

                override fun stop() {
                    done.complete(true)
                }

                override suspend fun finished() = done.await()
            }
        }

        override suspend fun close() {
            open.decrementAndGet()
        }
    }

    companion object {
        const val MARK = "only-the-parents-may-have-this"
    }
}
