package io.github.pbassill.homeward.pairing

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.SecondaryButton
import zxingcpp.BarcodeReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Looks for a QR code through the back camera and calls [onFound] once. Used only while setting up. */
@Composable
fun QrScanner(onFound: (String) -> Unit) {
    val context = LocalContext.current
    fun granted() = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var allowed by remember { mutableStateOf(granted()) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
    LaunchedEffect(Unit) { if (!allowed) ask.launch(Manifest.permission.CAMERA) }
    // It may have been allowed in Settings meanwhile.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { allowed = granted() }
    if (allowed) {
        CameraView(onFound)
    } else {
        Notice(stringResource(R.string.scan_needs_camera), NoticeKind.PROBLEM)
        SecondaryButton(stringResource(R.string.open_settings), {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
            )
        })
    }
}

@Composable
private fun CameraView(onFound: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val found by rememberUpdatedState(onFound)
    var failed by remember { mutableStateOf(false) }
    val controller = remember { LifecycleCameraController(context) }
    DisposableEffect(controller, owner) {
        val worker = Executors.newSingleThreadExecutor()
        controller.setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
        controller.setImageAnalysisAnalyzer(worker, QrAnalyser { text -> context.mainExecutor.execute { found(text) } })
        controller.initializationFuture.addListener({
            try {
                controller.initializationFuture.get()
                controller.bindToLifecycle(owner)
            } catch (e: Exception) {
                Logs.warn("the camera did not start", e)
                failed = true
            }
        }, context.mainExecutor)
        onDispose {
            controller.unbind()
            controller.clearImageAnalysisAnalyzer()
            worker.shutdown()
        }
    }
    if (failed) Notice(stringResource(R.string.scan_camera_failed), NoticeKind.PROBLEM)
    AndroidView(
        factory = { PreviewView(it).apply { this.controller = controller } },
        modifier = Modifier.fillMaxWidth().aspectRatio(1f).clipToBounds(),
    )
}

private class QrAnalyser(private val onFound: (String) -> Unit) : ImageAnalysis.Analyzer {
    private val reader = BarcodeReader(BarcodeReader.Options(formats = setOf(BarcodeReader.Format.QR_CODE)))
    private val done = AtomicBoolean(false)

    override fun analyze(image: ImageProxy) {
        val text = image.use {
            try {
                if (done.get()) null else reader.read(it).firstNotNullOfOrNull { result -> result.text }
            } catch (e: RuntimeException) {
                Logs.warn("could not read a camera image", e)
                null
            }
        }
        if (text != null && done.compareAndSet(false, true)) onFound(text)
    }
}
