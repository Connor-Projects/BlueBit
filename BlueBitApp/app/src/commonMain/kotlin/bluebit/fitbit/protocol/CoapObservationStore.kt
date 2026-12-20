package bluebit.fitbit.protocol

/** Recorded exchange between a CoAP request and response for one resource/device. */
data class CoapObservation(
    val model: DeviceModel,
    val firmwareVersion: String?,
    val deviceId: String,
    val path: String,
    val method: CoapMethod,
    val response: CoapResponseClassification?,
    val requestTimestampMs: Long,
    val responseTimestampMs: Long?,
    /** Identifiable payload size only; raw payload bytes are never stored. */
    val responseSizeBytes: Int?,
    val responseHeaders: Map<String, String>,
    val coapMetadata: Map<String, String>,
    val error: String? = null,
) {
    val durationMs: Long?
        get() = responseTimestampMs?.let { it - requestTimestampMs }
}

/**
 * Deterministic in-memory store of the last CoAP response per resource/device.
 * Clock is injectable so tests and diagnostics use the same timeline. Updates never remove
 * registry entries: a 4.04 only changes what was last observed for that exchange.
 */
class CoapObservationStore(
    private val clock: () -> Long,
) {
    private val observations = mutableListOf<CoapObservation>()
    private val lastByResource = mutableMapOf<ObservationKey, CoapObservation>()

    private data class ObservationKey(val model: DeviceModel, val deviceId: String, val path: String)

    fun record(
        model: DeviceModel,
        deviceId: String,
        path: String,
        method: CoapMethod,
        response: CoapResponseClassification?,
        firmwareVersion: String? = null,
        responseSizeBytes: Int? = null,
        responseHeaders: Map<String, String> = emptyMap(),
        coapMetadata: Map<String, String> = emptyMap(),
        error: String? = null,
        requestTimestampMs: Long? = null,
        responseTimestampMs: Long? = null,
    ): CoapObservation {
        val requestAt = requestTimestampMs ?: clock()
        val observation = CoapObservation(
            model = model,
            firmwareVersion = firmwareVersion,
            deviceId = deviceId,
            path = FitbitResourceRegistry.normalizePath(path),
            method = method,
            response = response,
            requestTimestampMs = requestAt,
            responseTimestampMs = responseTimestampMs ?: if (response != null) clock() else null,
            responseSizeBytes = responseSizeBytes,
            responseHeaders = responseHeaders.toMap(),
            coapMetadata = coapMetadata.toMap(),
            error = error,
        )
        observations += observation
        lastByResource[ObservationKey(model, deviceId, observation.path)] = observation
        return observation
    }

    /** Last observation for the resource on the given device, regardless of method. */
    fun lastObservation(model: DeviceModel, deviceId: String, path: String): CoapObservation? =
        lastByResource[ObservationKey(model, deviceId, FitbitResourceRegistry.normalizePath(path))]

    fun history(): List<CoapObservation> = observations.toList()

    fun historyFor(model: DeviceModel, deviceId: String, path: String): List<CoapObservation> {
        val normalized = FitbitResourceRegistry.normalizePath(path)
        return observations.filter { it.model == model && it.deviceId == deviceId && it.path == normalized }
    }

    fun clear() {
        observations.clear()
        lastByResource.clear()
    }
}
