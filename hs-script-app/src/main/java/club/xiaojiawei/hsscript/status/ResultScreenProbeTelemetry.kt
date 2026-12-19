package club.xiaojiawei.hsscript.status

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal data class ResultProbeCaptureTimings(
    val authorizedCaptureMs: Long = 0L,
    val screenshotSaveMs: Long = 0L,
    val visualAnalysisMs: Long = 0L,
    val phases: ResultCapturePhaseTrace.Snapshot? = null,
)

internal data class ResultProbeOcrTimings(
    val targetedMs: Long = 0L,
    val secondaryMs: Long = 0L,
    val provider: String = "LEGACY_TESSERACT",
    val path: String = "NOT_RUN",
    val providerQueueMs: Long? = null,
    val totalMs: Long = 0L,
)

/** Timing fields for the result-screen observer; telemetry does not authorize or alter any action. */
internal object ResultScreenProbeTelemetry {
    private val sequence = AtomicLong(0L)

    fun nextProbeId(): Long = sequence.incrementAndGet()

    fun elapsedMs(startedAtNanos: Long): Long =
        TimeUnit.NANOSECONDS.toMillis((System.nanoTime() - startedAtNanos).coerceAtLeast(0L))

    fun format(
        probeId: Long,
        windowResolveMs: Long,
        capture: ResultProbeCaptureTimings,
        ocr: ResultProbeOcrTimings,
        decisionMs: Long,
        totalMs: Long,
        resultVisible: Boolean?,
        rankProgressVisible: Boolean,
        destinationScreen: String?,
        captureAuthorized: Boolean,
        continueControlVisible: Boolean,
        continueBandVisible: Boolean = continueControlVisible,
        continueDispatchAuthorized: Boolean = continueControlVisible,
        visualMetrics: String = "NA",
        continueOcrText: String? = null,
    ): String = "probeId=$probeId windowResolveMs=$windowResolveMs " +
        "authorizedCaptureMs=${capture.authorizedCaptureMs} screenshotSaveMs=${capture.screenshotSaveMs} " +
        "visualAnalysisMs=${capture.visualAnalysisMs} " +
        "capturePhases=[${capture.phases?.format() ?: "NA"}] " +
        "ocrProvider=${ocr.provider} providerQueueMs=${ocr.providerQueueMs?.toString() ?: "NA"} " +
        "ocrPath=${ocr.path} ocrTotalMs=${ocr.totalMs} " +
        "ocrTargetedMs=${ocr.targetedMs} ocrSecondaryMs=${ocr.secondaryMs} " +
        "decisionMs=$decisionMs totalMs=$totalMs result=${resultVisible ?: "UNKNOWN"} " +
        "rankProgress=$rankProgressVisible destination=${destinationScreen ?: "UNKNOWN"} " +
        "captureAuthorized=$captureAuthorized continueBand=$continueBandVisible " +
        "continueDispatchAuthorized=$continueDispatchAuthorized " +
        "metrics=[$visualMetrics] continueOcr=${formatContinueOcrForLog(continueOcrText)}"

    /** Bounded, single-token OCR evidence for probe logs; never used for decisions. */
    fun formatContinueOcrForLog(ocrText: String?): String {
        val normalized = ocrText?.replace(Regex("\\s+"), "")?.take(32).orEmpty()
        return if (normalized.isEmpty()) "NA" else normalized.replace(Regex("[^\\p{L}\\p{N}]"), "_")
    }

    /** Four-region result metrics in the order used by ResultPageEvidencePolicy signatures. */
    fun formatVisualMetrics(
        continueGrayLightRatio: Double,
        bannerLowSaturationRatio: Double,
        centerDarkRatio: Double,
        bannerWarmRatio: Double,
    ): String = "continueGray=%.5f lowSat=%.5f centerDark=%.5f warm=%.5f".format(
        java.util.Locale.ROOT,
        continueGrayLightRatio,
        bannerLowSaturationRatio,
        centerDarkRatio,
        bannerWarmRatio,
    )

    fun formatScreenRecovery(
        probeId: Long,
        capture: ResultProbeCaptureTimings,
        ocr: ResultProbeOcrTimings,
        decisionMs: Long,
        totalMs: Long,
        screenKind: String?,
        confidence: Int,
        evidence: String?,
        captureAuthorized: Boolean,
    ): String = "probeId=$probeId authorizedCaptureMs=${capture.authorizedCaptureMs} " +
        "screenshotSaveMs=${capture.screenshotSaveMs} visualAnalysisMs=${capture.visualAnalysisMs} " +
        "ocrProvider=${ocr.provider} ocrPath=${ocr.path} ocrTotalMs=${ocr.totalMs} " +
        "ocrTargetedMs=${ocr.targetedMs} ocrSecondaryMs=${ocr.secondaryMs} " +
        "decisionMs=$decisionMs totalMs=$totalMs screen=${screenKind ?: "UNKNOWN"} " +
        "confidence=$confidence evidence=${evidence ?: "none"} captureAuthorized=$captureAuthorized"
}
