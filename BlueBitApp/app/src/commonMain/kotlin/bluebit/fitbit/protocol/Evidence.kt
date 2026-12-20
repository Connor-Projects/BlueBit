package bluebit.fitbit.protocol

/**
 * Confidence attached to a single protocol finding.
 *
 * - [Confirmed]: reproduced successfully by BlueBit on the referenced device/firmware.
 * - [Observed]: reported by a source or seen once; not a universal device capability.
 * - [Hypothesis]: plausible from indirect evidence but not verified on hardware.
 * - [Unknown]: insufficient evidence.
 */
enum class EvidenceConfidence {
    CONFIRMED,
    OBSERVED,
    HYPOTHESIS,
    UNKNOWN;

    /** Only reproduced findings may be presented as confirmed capabilities. */
    val isConfirmed: Boolean get() = this == CONFIRMED
}

/**
 * Provenance for a protocol finding: where it came from, on which device/firmware,
 * and under which conditions it was observed or reproduced.
 */
data class EvidenceRecord(
    val confidence: EvidenceConfidence,
    val source: String,
    val deviceModel: String,
    val firmwareVersion: String? = null,
    val firmwareTestedRange: String? = null,
    val testConditions: String,
) {
    init {
        require(source.isNotBlank()) { "Evidence source must not be blank" }
        require(deviceModel.isNotBlank()) { "Evidence device model must not be blank" }
        require(testConditions.isNotBlank()) { "Evidence test conditions must not be blank" }
    }
}

/** Devices whose CoAP endpoint sets are tracked separately. Never share one registry between models. */
enum class DeviceModel(val wireName: String) {
    INSPIRE_3("Inspire 3"),
    AIR("Air"),
    ;

    companion object {
        /** Matches advertised Bluetooth names like "Fitbit Inspire 3", "Inspire 3" or "Fitbit Air". Unknown names return null. */
        fun fromDeviceName(name: String?): DeviceModel? {
            val trimmed = name?.trim() ?: return null
            return entries.firstOrNull { model ->
                trimmed.equals(model.wireName, ignoreCase = true) ||
                    trimmed.equals("Fitbit ${model.wireName}", ignoreCase = true)
            }
        }
    }
}
