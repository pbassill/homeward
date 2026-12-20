package io.github.pbassill.homeward.sos

import android.content.Context
import android.content.pm.ServiceInfo
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.graph
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.Role
import java.io.File

/** What an SOS uses that only a real phone has. */
class SosHardware(
    val phone: SosPhone,
    val texts: TextSender,
    val openMicrophone: () -> SoundSource,
    val openCamera: suspend () -> VideoCamera,
) {
    constructor(context: Context) : this(ChildPhone(context), SmsTexts(context), Microphone::open, { BackCamera.open(context) })
}

/** Joins up everything for an SOS. */
class Sos(private val context: Context, private val graph: Graph, private val hardware: SosHardware = SosHardware(context)) {
    private val numbers = SosNumbers(graph.stores)
    private val keeper = SegmentKeeper(
        File(context.createDeviceProtectedStorageContext().noBackupFilesDir, "sos-recording"),
        graph.sosState,
        graph.mediaUpload,
        graph.scope,
    )

    val engine: SosEngine = SosEngine(
        graph.scope, graph.sosState, graph.clock, { graph.location }, hardware.phone, graph.problems, parts(),
    )

    private fun parts(): Map<Part, SosPart> = mapOf(
        Part.SERVICE to ServicePart({ engine.foregroundTypes }, SosService.ALL_TYPES) { SosResume.start(context, graph.sosState) },
        Part.ALERT to AlertPart(graph.link, graph.sosState, { graph.location }, graph.problems),
        Part.LOCATION to TrackPart(graph.link, { graph.location }, graph.clock),
        Part.TEXT to TextPart(
            { numbers.current }, hardware.texts, TextWording(context, graph.family)::textFor,
            { graph.location }, graph.clock, graph.problems, graph.stores,
        ),
        Part.AUDIO to afterService(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            AudioPart(hardware.openMicrophone, keeper, graph.clock, graph.problems),
        ),
        Part.VIDEO to afterService(ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA, VideoPart(hardware.openCamera, keeper, graph.clock)),
    )

    private fun afterService(type: Int, part: SosPart) = AfterService({ engine.foregroundTypes }, type, part)

    /** At every process start, before anything records. */
    fun onProcessStart() {
        // Practice does not outlive a restart. It goes before anything can start the service for it.
        graph.sosState.active.value?.takeIf { it.drill }?.let { graph.sosState.end(it.sosId) }
        keeper.purge()
        engine.resume()
    }

    suspend fun onPolicy(incoming: Incoming) = numbers.onPolicy(incoming)

    /**
     * Only a parent ends an SOS. The link has checked the signature and the role already; this checks the
     * role again, because it matters so much.
     */
    suspend fun onEnd(incoming: Incoming) {
        val sosId = (incoming.payload as? Payload.SosEnd)?.sosId ?: return
        engine.askToEnd(sosId, byParent = incoming.from.role == Role.PARENT)
    }

    companion object {
        /** One for each graph, and so one for each process. */
        fun of(context: Context, graph: Graph = context.graph, make: () -> Sos = { Sos(context.applicationContext, graph) }): Sos =
            graph.shared.once(Sos::class.java, make)
    }
}
