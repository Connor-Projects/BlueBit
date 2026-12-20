package bluebit.fitbit.protocol


/**
 * Provider-neutral presentation model for the Developer Diagnostics "Protocol Intelligence"
 * section. Everything here is derived synchronously from the frozen T2 protocol types plus
 * optional probe results; raw payloads, keys, credentials and session secrets are never stored
 * in this model, and the payload-free observation store is the only CoAP log source.
 */

/** Device context for the diagnostics section. Unknown model/firmware stay null; never guessed. */
data class ProtocolDiagnosticsContext(
    val deviceName: String? = null,
    val deviceId: String? = null,
    val model: DeviceModel? = null,
    val firmwareVersion: String? = null,
) {
    val firmwareDisplay: String get() = firmwareVersion?.takeIf { it.isNotBlank() } ?: UNAVAILABLE
    val modelDisplay: String get() = model?.wireName ?: UNAVAILABLE

    companion object {
        const val UNAVAILABLE = "Unavailable"

        /** Infers the model from the advertised name; firmware is never inferred. */
        fun fromDeviceName(name: String?, deviceId: String? = null): ProtocolDiagnosticsContext =
            ProtocolDiagnosticsContext(deviceName = name, deviceId = deviceId, model = DeviceModel.fromDeviceName(name))
    }
}

/** One attributed protocol-layer event for the "Protocol Layers" section. */
data class ProtocolLayerStatus(
    val layer: ProtocolLayer,
    val status: String,
    val detail: String? = null,
) {
    fun display(): String = buildString {
        append(layer.displayName).append(" [").append(status).append(']')
        if (!detail.isNullOrBlank()) append(": ").append(detail)
    }
}

/** UI row for one CoAP resource: registry metadata merged with the last observation, if any. */
data class CoapResourceDiagnosticRow(
    val path: String,
    val model: DeviceModel,
    val existence: ResourceExistence,
    val evidenceStatus: EvidenceConfidence,
    /** Null when the resource has no known response and no observation yet. */
    val lastResponseText: String?,
    val authRequired: Boolean,
    val methods: List<String>,
    val payloadFormat: String,
    val payloadCompleteness: String,
    val requiresFurtherInvestigation: Boolean,
) {
    fun display(): String = buildString {
        append(path).append(" [").append(model.wireName).append("] ")
        append("existence=").append(existence).append(", evidence=").append(evidenceStatus)
        append(", auth=").append(if (authRequired) "required" else "not indicated")
        append(", methods=").append(methods.joinToString("; "))
        append(", last=").append(lastResponseText ?: "no response recorded")
        append(", payload=").append(payloadFormat).append(" (").append(payloadCompleteness).append(")")
        if (requiresFurtherInvestigation) append(", FURTHER INVESTIGATION REQUIRED")
    }
}

/** Flattened CoAP log line. Contains only metadata captured by [CoapObservationStore]. */
data class CoapDiagnosticLogLine(
    val path: String,
    val method: CoapMethod,
    val originalResponseCode: String?,
    val layer: ProtocolLayer,
    val diagnostic: String?,
    val responseSizeBytes: Int?,
    val error: String?,
    val text: String,
)

class ProtocolDiagnosticsPresenter(
    private val registry: FitbitResourceRegistry = FitbitResourceRegistry.DEFAULT,
) {
    fun registryRows(
        context: ProtocolDiagnosticsContext,
        store: CoapObservationStore,
    ): List<CoapResourceDiagnosticRow> {
        val model = context.model ?: return emptyList()
        val deviceId = context.deviceId.orEmpty()
        return registry.resourcesFor(model, context.firmwareVersion).map { resource ->
            val observed = store.lastObservation(model, deviceId, resource.path)
            CoapResourceDiagnosticRow(
                path = resource.path,
                model = resource.model,
                existence = resource.existence,
                evidenceStatus = resource.evidenceStatus,
                lastResponseText = observed?.let { describeObservation(it) } ?: resource.lastObservedResponseCode,
                authRequired = resource.authRequired,
                methods = resource.methods.map { definition ->
                    buildString {
                        append(definition.method.name).append("=").append(definition.state)
                        val code = definition.lastObservedResponseCode
                        if (code != null) append("(").append(code).append(")")
                    }
                },
                payloadFormat = "${resource.expectedPayloadFormat.type}: ${resource.expectedPayloadFormat.description}",
                payloadCompleteness = if (resource.payloadCompleteness.completeForCurrentEvidence) {
                    "complete"
                } else {
                    "incomplete: ${resource.payloadCompleteness.requirement}"
                },
                requiresFurtherInvestigation = resource.requiresFurtherInvestigation,
            )
        }
    }

    fun coapLogLines(store: CoapObservationStore): List<CoapDiagnosticLogLine> =
        store.history().map { observation ->
            val layer = observation.response?.classification?.diagnosticLayer ?: ProtocolLayer.COAP
            val originalCode = observation.response?.codeText
            val diagnostic = observation.response?.diagnostic
            CoapDiagnosticLogLine(
                path = observation.path,
                method = observation.method,
                originalResponseCode = originalCode,
                layer = layer,
                diagnostic = diagnostic,
                responseSizeBytes = observation.responseSizeBytes,
                error = observation.error,
                text = buildString {
                    append(observation.method.name).append(' ').append(observation.path)
                    append(" layer=").append(layer.displayName)
                    append(" code=").append(originalCode ?: "none")
                    if (diagnostic != null) append(" (").append(diagnostic).append(')')
                    observation.responseSizeBytes?.let { append(" size=").append(it).append("B") }
                    observation.durationMs?.let { append(" duration=").append(it).append("ms") }
                    observation.error?.let { append(" error=").append(it) }
                },
            )
        }

    /** Maps a CoAP probe response code directly to its owning layer. */
    fun layerForResponseCode(responseCode: String?): ProtocolLayer {
        val classified = responseCode?.let { CoapResponseClassifier.classify(it) } ?: return ProtocolLayer.COAP
        return classified.classification.diagnosticLayer
    }

    fun layerStatuses(
        context: ProtocolDiagnosticsContext,
        gattReport: GattDiscoveryReport?,
        bootstrap: List<BootstrapExchangeMetadata>,
        store: CoapObservationStore,
        lastCoapProbe: CoapProbeOutcome?,
        reported: List<ProtocolLayerDiagnostic> = emptyList(),
    ): List<ProtocolLayerStatus> {
        val out = mutableListOf<ProtocolLayerStatus>()
        out += layerStatusesFromDiagnostics(reported)
        // Per-layer outcome derived from observed data; layers with no evidence are reported as such.
        out += layerStatusesFromBootstrap(bootstrap)
        out += layerStatusesFromCoapObservation(store)
        if (lastCoapProbe != null) out += coapProbeStatus(lastCoapProbe)
        if (gattReport != null) out += gattStatuses(gattReport)
        // Always list every layer; whatever has no recorded evidence stays explicitly "not recorded".
        val grouped = out.groupBy { it.layer }
        return ProtocolLayer.entries.flatMap { layer ->
            grouped[layer]?.distinctBy { it.status to it.detail }
                ?: listOf(ProtocolLayerStatus(layer, STATUS_NOT_RECORDED))
        }
    }

    private fun layerStatusesFromDiagnostics(diagnostics: List<ProtocolLayerDiagnostic>) =
        diagnostics.map { ProtocolLayerStatus(it.layer, "reported", it.detail ?: it.message) }

    companion object {
        const val STATUS_NOT_RECORDED = "not recorded"
    }

    private fun layerStatusesFromBootstrap(exchanges: List<BootstrapExchangeMetadata>): List<ProtocolLayerStatus> {
        if (exchanges.isEmpty()) return emptyList()
        val last = exchanges.last()
        val response = last.response
        val code = response?.codeText ?: "no response"
        return listOfNotNull(
            response?.let { ProtocolLayerStatus(it.classification.diagnosticLayer, code, it.diagnostic) },
            last.error?.let { ProtocolLayerStatus(ProtocolLayer.COAP, "error", it) },
        )
    }

    private fun layerStatusesFromCoapObservation(store: CoapObservationStore): List<ProtocolLayerStatus> =
        store.history().mapNotNull { observation ->
            val response = observation.response
            when {
                response != null -> ProtocolLayerStatus(
                    response.classification.diagnosticLayer,
                    response.codeText,
                    "${observation.method.name} ${observation.path}: ${response.diagnostic}",
                )
                observation.error != null -> ProtocolLayerStatus(
                    ProtocolLayer.COAP,
                    "request failed",
                    "${observation.method.name} ${observation.path}: ${observation.error}",
                )
                else -> null
            }
        }

    private fun coapProbeStatus(result: CoapProbeOutcome): List<ProtocolLayerStatus> {
        if (!result.dtlsEstablished) {
            return listOf(ProtocolLayerStatus(ProtocolLayer.DTLS, "failed", result.error ?: "DTLS session not established"))
        }
        val dtls = ProtocolLayerStatus(ProtocolLayer.DTLS, "established")
        if (!result.coapSuccess) {
            val layer = layerForResponseCode(result.responseCode)
            val detail = listOfNotNull(
                result.responseCode?.let { "response code $it" },
                result.error,
            ).joinToString("; ").ifBlank { "CoAP request failed" }
            return listOf(dtls, ProtocolLayerStatus(layer, "failed", detail))
        }
        return listOf(
            dtls,
            ProtocolLayerStatus(
                ProtocolLayer.COAP,
                "ok",
                listOfNotNull(result.responseCode?.let { "code $it" })
                    .joinToString("; ").ifBlank { null },
            ),
        )
    }

    private fun gattStatuses(report: GattDiscoveryReport): List<ProtocolLayerStatus> = listOf(
        ProtocolLayerStatus(
            ProtocolLayer.GATT,
            if (report.unknownCharacteristics.isEmpty()) "ok" else "unknown characteristics",
            "services=${report.services.size}, recognised=${report.recognisedCharacteristics.size}, unknown=${report.unknownCharacteristics.size}",
        ),
    )
}

/**
 * Minimal probe outcome needed to attribute a DTLS/CoAP read-only probe failure.
 * Kept inside the protocol package; the Android screen maps its probe result to this type.
 */
data class CoapProbeOutcome(
    val success: Boolean,
    val dtlsEstablished: Boolean,
    val coapSuccess: Boolean,
    val responseCode: String?,
    val responseLength: Int,
    val error: String?,
)

/** Safe, redacted, human-readable diagnostic report. Never contains raw payloads or secrets. */
object ProtocolDiagnosticReportBuilder {

    const val HEADER = "BlueBit Protocol Diagnostics Report (redacted)"

    fun build(
        context: ProtocolDiagnosticsContext,
        presenter: ProtocolDiagnosticsPresenter,
        store: CoapObservationStore,
        gattReport: GattDiscoveryReport?,
        bootstrapSession: BootstrapDiagnosticSession? = null,
        bootstrapExchanges: List<BootstrapExchangeMetadata> = bootstrapSession?.exchanges().orEmpty(),
        bootstrapDifferences: List<BootstrapRepeatDifference> = bootstrapSession?.differences().orEmpty(),
        lastCoapProbe: CoapProbeOutcome? = null,
        reported: List<ProtocolLayerDiagnostic> = emptyList(),
    ): String {
        val lines = mutableListOf<String>()
        lines += HEADER
        lines += "Note: redacted export; no payloads, keys, credentials, session secrets, tokens or PHI."
        lines += ""
        lines += "[Device]"
        lines += "name=${context.deviceName ?: ProtocolDiagnosticsContext.UNAVAILABLE}"
        lines += "id=${context.deviceId ?: ProtocolDiagnosticsContext.UNAVAILABLE}"
        lines += "model=${context.modelDisplay}"
        lines += "firmware=${context.firmwareDisplay}"

        lines += ""
        lines += "[Protocol Layers]"
        val layers = presenter.layerStatuses(context, gattReport, bootstrapExchanges, store, lastCoapProbe, reported)
        layers.forEach { lines += it.display() }

        lines += ""
        lines += "[GATT]"
        if (gattReport == null) {
            lines += "not run"
        } else {
            lines += "device=${gattReport.deviceName ?: ProtocolDiagnosticsContext.UNAVAILABLE}"
            lines += "services=${gattReport.services.size} characteristics=${gattReport.characteristics.size} " +
                "recognised=${gattReport.recognisedCharacteristics.size} unknown=${gattReport.unknownCharacteristics.size}"
            gattReport.services.forEach { service ->
                lines += "service ${service.uuid} type=${service.serviceType}"
                service.characteristics.forEach { characteristic ->
                    val diagnostic = gattReport.findCharacteristic(characteristic.uuid)
                    val label = diagnostic?.shortName ?: "unknown"
                    val props = diagnostic?.propertyDescription ?: characteristic.propertyDescription
                    lines += "  characteristic ${characteristic.uuid} ($label) properties=$props"
                }
            }
        }

        lines += ""
        lines += "[CoAP Resource Registry] (${context.modelDisplay})"
        if (context.model == null) {
            lines += "model unavailable; registry not selected"
        } else {
            val rows = presenter.registryRows(context, store)
            if (rows.isEmpty()) lines += "no registry entries"
            rows.forEach { lines += it.display() }
            if (context.model == DeviceModel.AIR) {
                lines += "air battery endpoint (firmware-aware)=${ModelEndpointSets.selectAirBatteryEndpoint(context.firmwareVersion).path}"
            }
            if (context.model == DeviceModel.INSPIRE_3) {
                lines += "inspire3 /device/info supported=${ModelEndpointSets.isEndpointFor(DeviceModel.INSPIRE_3, "/device/info")}"
            }
        }

        lines += ""
        lines += "[CoAP Request/Response Log]"
        val logLines = presenter.coapLogLines(store)
        if (logLines.isEmpty()) {
            lines += "no observations recorded"
        } else {
            logLines.forEach { lines += it.text }
        }
        if (lastCoapProbe != null) {
            lines += "last probe: success=${lastCoapProbe.success} dtls=${lastCoapProbe.dtlsEstablished} " +
                "coap=${lastCoapProbe.coapSuccess} code=${lastCoapProbe.responseCode ?: "none"} " +
                "length=${lastCoapProbe.responseLength} error=${lastCoapProbe.error ?: "none"}"
        }

        lines += ""
        if (context.model == null) {
            lines += "[Bootstrap /sync/dump] device model unavailable; bootstrap metadata not evaluated"
        } else {
            lines += "[Bootstrap /sync/dump]"
            if (bootstrapExchanges.isEmpty()) {
                lines += "no bootstrap exchanges recorded"
            } else {
                bootstrapExchanges.forEachIndexed { index, exchange ->
                    lines += "#${index + 1} ${exchange.method.name} ${exchange.path} code=${exchange.response?.codeText ?: "none"} " +
                        "class=${exchange.response?.classification?.label ?: "n/a"} " +
                        "requestAt=${exchange.requestTimestampMs} responseAt=${exchange.responseTimestampMs ?: "none"} " +
                        "durationMs=${exchange.durationMs ?: "n/a"} size=${exchange.responseSizeBytes ?: "n/a"} " +
                        "opaque=${exchange.appearsOpaque} counter=${exchange.identifiedCounter ?: "not identifiable"} " +
                        "signatures=${exchange.archiveSignatures.joinToString("|").ifBlank { "none" }} " +
                        "sha256=${exchange.contentDigestSha256 ?: "n/a"} " +
                        "error=${exchange.error ?: "none"}"
                    if (exchange.responseHeaders.isNotEmpty()) {
                        lines += "  headers=" + exchange.responseHeaders.entries.joinToString("; ") { "${it.key}=${it.value}" }
                    }
                    if (exchange.coapMetadata.isNotEmpty()) {
                        lines += "  coap=" + exchange.coapMetadata.entries.joinToString("; ") { "${it.key}=${it.value}" }
                    }
                }
                bootstrapDifferences.forEachIndexed { index, difference ->
                    lines += "diff #${index + 1}: ${difference.summary}"
                }
            }
            lines += "sync/response: ${SyncResponseInvestigationLog.diagnosticNote(SyncResponseInvestigationLog.investigation.observedCode)}"
        }

        return DiagnosticReportRedactor.redact(lines.joinToString("\n"))
    }

    /**
     * Redacts the existing developer DiagnosticLog export. Beyond [DiagnosticReportRedactor] it also
     * strips opaque base64-ish blobs (raw payload dumps) so log lines cannot leak payload bytes.
     */
    fun redactLogExport(text: String): String {
        var out = DiagnosticReportRedactor.redact(text)
        out = BASE64ISH_PATTERN.replace(out, DiagnosticReportRedactor.REDACTED)
        return out
    }

    private val BASE64ISH_PATTERN = Regex("\\b[A-Za-z0-9+/]{40,}={0,2}\\b")
}

fun describeObservation(observation: CoapObservation): String {
    val code = observation.response?.let { "${it.codeText} (${it.classification.label})" } ?: "none"
    return buildString {
        append(observation.method.name).append(' ').append(code)
        observation.responseSizeBytes?.let { append(", ").append(it).append("B") }
        observation.response?.diagnostic?.let { append(", ").append(it) }
        observation.error?.let { append(", error: ").append(it) }
    }
}
