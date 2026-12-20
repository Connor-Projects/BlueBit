package bluebit.fitbit.protocol

/** A model-scoped endpoint. Paths are always stored with a leading slash. */
data class EndpointDefinition(
    val path: String,
    val method: CoapMethod,
    val purpose: String,
    val evidence: EvidenceRecord,
    val firmwareApplicability: String,
)

/** Firmware version triple used for comparison; unknown versions fall back to the older path. */
data class FirmwareVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<FirmwareVersion> {
    override fun compareTo(other: FirmwareVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        fun parse(text: String?): FirmwareVersion? {
            val trimmed = text?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val tokens = trimmed.split('.', '-', '_')
            // Every dot/dash/underscore-separated token must be numeric; reject garbage like "garbage-2".
            val numbers = tokens.map { it.toIntOrNull() ?: return null }
            if (numbers.isEmpty()) return null
            return FirmwareVersion(numbers.getOrElse(0) { 0 }, numbers.getOrElse(1) { 0 }, numbers.getOrElse(2) { 0 })
        }
    }
}

/**
 * Firmware boundary for the Fitbit Air battery-information endpoint.
 * Older firmware uses `/md/606`; newer firmware uses `/device/info`. The boundary is a
 * policy gate, not a reproduced firmware version; unknown firmware selects the older path.
 */
enum class FitbitAirBatteryEndpoint(private val minVersionInclusive: Int?) {
    /** Newer firmware: `/device/info`. */
    DEVICE_INFO(minVersionInclusive = 2),

    /** Older firmware (and unknown firmware) fallback: `/md/606`. */
    MD_606(minVersionInclusive = null),
    ;

    val path: String
        get() = if (this == DEVICE_INFO) "/device/info" else "/md/606"
}

/**
 * Model-specific endpoint sets. Inspire 3 and Air never share definitions; Inspire 3 does
 * not inherit Air's battery endpoints.
 */
object ModelEndpointSets {

    private fun firmwareGate(model: DeviceModel, purpose: String, testConditions: String) = EvidenceRecord(
        EvidenceConfidence.OBSERVED,
        FitbitProtocolEvidenceSources.BRIEF,
        model.wireName,
        firmwareVersion = null,
        firmwareTestedRange = "Firmware boundary not recorded",
        testConditions = testConditions,
    )

    /** Fitbit Air endpoints (older `/md/606`, newer `/device/info`). */
    val air: List<EndpointDefinition> = listOf(
        EndpointDefinition(
            path = "/md/606",
            method = CoapMethod.GET,
            purpose = "Battery/device information (older firmware)",
            evidence = firmwareGate(DeviceModel.AIR, "battery", FitbitProtocolEvidenceSources.TEST_CONDITIONS_REPORTED),
            firmwareApplicability = "Older Air firmware",
        ),
        EndpointDefinition(
            path = "/device/info",
            method = CoapMethod.GET,
            purpose = "Battery/device information (newer firmware)",
            evidence = firmwareGate(DeviceModel.AIR, "battery", FitbitProtocolEvidenceSources.TEST_CONDITIONS_REPORTED),
            firmwareApplicability = "Newer Air firmware",
        ),
    )

    /** Inspire 3 endpoints. `/device/info` was reported nonexistent on tested firmware, not proven universal. */
    val inspire3: List<EndpointDefinition> = listOf(
        EndpointDefinition(
            path = "/sync/dump",
            method = CoapMethod.GET,
            purpose = "Encrypted sync archive",
            evidence = EvidenceRecord(
                EvidenceConfidence.OBSERVED,
                FitbitProtocolEvidenceSources.BRIEF,
                DeviceModel.INSPIRE_3.wireName,
                firmwareVersion = null,
                firmwareTestedRange = "Tested firmware not recorded in supplied brief",
                testConditions = FitbitProtocolEvidenceSources.TEST_CONDITIONS_OBSERVED_ONCE,
            ),
            firmwareApplicability = "Observed on tested Inspire 3 firmware",
        ),
        EndpointDefinition(
            path = "/sync/response",
            method = CoapMethod.PUT,
            purpose = "Phone sync response (unresolved request structure)",
            evidence = EvidenceRecord(
                EvidenceConfidence.OBSERVED,
                FitbitProtocolEvidenceSources.BRIEF,
                DeviceModel.INSPIRE_3.wireName,
                firmwareVersion = null,
                firmwareTestedRange = "Tested firmware not recorded in supplied brief",
                testConditions = FitbitProtocolEvidenceSources.TEST_CONDITIONS_OBSERVED_ONCE,
            ),
            firmwareApplicability = "Observed 4.08 on tested Inspire 3 firmware; requires further investigation",
        ),
        EndpointDefinition(
            path = "/pair/display",
            method = CoapMethod.PUT,
            purpose = "Pairing code display",
            evidence = EvidenceRecord(
                EvidenceConfidence.OBSERVED,
                FitbitProtocolEvidenceSources.BRIEF,
                DeviceModel.INSPIRE_3.wireName,
                firmwareVersion = null,
                firmwareTestedRange = "Tested firmware not recorded in supplied brief",
                testConditions = FitbitProtocolEvidenceSources.TEST_CONDITIONS_OBSERVED_ONCE,
            ),
            firmwareApplicability = "Observed 2.04 on tested Inspire 3 firmware",
        ),
        EndpointDefinition(
            path = "/bond/control",
            method = CoapMethod.PUT,
            purpose = "Bond control operation",
            evidence = EvidenceRecord(
                EvidenceConfidence.OBSERVED,
                FitbitProtocolEvidenceSources.BRIEF,
                DeviceModel.INSPIRE_3.wireName,
                firmwareVersion = null,
                firmwareTestedRange = "Tested firmware not recorded in supplied brief",
                testConditions = FitbitProtocolEvidenceSources.TEST_CONDITIONS_OBSERVED_ONCE,
            ),
            firmwareApplicability = "Observed 4.01 on tested Inspire 3 firmware",
        ),
    )

    fun forModel(model: DeviceModel): List<EndpointDefinition> = when (model) {
        DeviceModel.AIR -> air
        DeviceModel.INSPIRE_3 -> inspire3
    }

    /**
     * Selects the Air battery-information endpoint from the reported firmware version.
     * Unknown/unparseable firmware falls back to the older `/md/606` path.
     */
    fun selectAirBatteryEndpoint(firmwareVersion: String?): FitbitAirBatteryEndpoint {
        val parsed = FirmwareVersion.parse(firmwareVersion) ?: return FitbitAirBatteryEndpoint.MD_606
        return if (parsed.major >= 2) FitbitAirBatteryEndpoint.DEVICE_INFO else FitbitAirBatteryEndpoint.MD_606
    }

    /**
     * Whether [path] is defined for [model]. `/device/info` is not an Inspire 3 endpoint even
     * though it was reported nonexistent there; that observation lives in the registry notes.
     */
    fun isEndpointFor(model: DeviceModel, path: String): Boolean {
        val normalized = FitbitResourceRegistry.normalizePath(path)
        return forModel(model).any { it.path == normalized }
    }
}
