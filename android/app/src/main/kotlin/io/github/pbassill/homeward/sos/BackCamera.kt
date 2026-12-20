package io.github.pbassill.homeward.sos

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import io.github.pbassill.homeward.Logs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * [VideoCamera] on CameraX, with no preview. CameraX makes no recording sound, unlike `android.hardware.Camera`
 * and `VideoSource.CAMERA`, which must never be used here.
 */
class BackCamera private constructor(
    private val context: Context,
    private val provider: ProcessCameraProvider,
    private val capture: VideoCapture<Recorder>,
    private val owner: CameraOwner,
) : VideoCamera {
    override suspend fun record(target: File): VideoTake = withContext(Dispatchers.Main) {
        // With sound of its own, so that each file can be understood by itself.
        val take = CameraTake()
        take.recording = pending(target).start(context.mainExecutor, take::onEvent)
        take
    }

    private fun pending(target: File) =
        capture.output.prepareRecording(context, FileOutputOptions.Builder(target).build()).let {
            if (mayListen()) withSound(it) else it
        }

    @SuppressLint("MissingPermission") // Checked by the caller.
    private fun withSound(recording: androidx.camera.video.PendingRecording) = recording.withAudioEnabled()

    private fun mayListen() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override suspend fun close() = withContext(Dispatchers.Main) {
        provider.unbind(capture)
        owner.end()
    }

    companion object {
        private const val BITS_PER_SECOND = 2_000_000

        /** Throws if there is no camera, or it may not be used. */
        suspend fun open(context: Context): BackCamera {
            check(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) { "no camera permission" }
            val provider = ProcessCameraProvider.awaitInstance(context)
            return withContext(Dispatchers.Main) {
                val quality = QualitySelector.from(Quality.HD, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD))
                val recorder = Recorder.Builder().setQualitySelector(quality).setTargetVideoEncodingBitRate(BITS_PER_SECOND).build()
                val capture = VideoCapture.withOutput(recorder)
                val back = CameraSelector.DEFAULT_BACK_CAMERA
                val owner = CameraOwner()
                provider.bindToLifecycle(owner, if (provider.hasCamera(back)) back else CameraSelector.DEFAULT_FRONT_CAMERA, capture)
                BackCamera(context, provider, capture, owner)
            }
        }
    }
}

/** Keeps the camera open whatever happens to any screen or service. Used on the main thread. */
private class CameraOwner : LifecycleOwner {
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry

    init {
        registry.currentState = Lifecycle.State.RESUMED
    }

    fun end() {
        registry.currentState = Lifecycle.State.DESTROYED
    }
}

private class CameraTake : VideoTake {
    lateinit var recording: Recording
    private val begun = CompletableDeferred<Boolean>()
    private val finished = CompletableDeferred<Boolean>()

    fun onEvent(event: VideoRecordEvent) {
        when (event) {
            is VideoRecordEvent.Start -> begun.complete(true)
            is VideoRecordEvent.Finalize -> {
                if (event.hasError()) Logs.warn("a video ended with error ${event.error}")
                finished.complete(!event.hasError() || event.error in stillPlayable)
                begun.complete(false)
            }
        }
    }

    override suspend fun begun() = begun.await()

    override fun stop() = recording.stop()

    override suspend fun finished() = finished.await()

    private companion object {
        /** CameraX completes the file in these cases. */
        val stillPlayable = setOf(
            VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE,
            VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE,
            VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
            VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED,
        )
    }
}
