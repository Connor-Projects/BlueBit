package bluebit.fitbit.protocol

/** Whether a resource path is believed to exist on the device model. */
enum class ResourceExistence {
    /** Path documented in evidence for this model. */
    KNOWN,

    /** Path reported but evidence is not sufficient to treat it as a capability. */
    SUSPECTED,

    /** No entry in the registry for this model. */
    UNKNOWN,
}

/** Lifecycle of a method on a specific resource. */
enum class MethodState {
    /** Reproduced successfully (2.xx) with a documented request. */
    CONFIRMED,

    /** Observed in a report or seen once; not reproduced. */
    OBSERVED,

    /** Sent and reached the device, but not authenticated (4.01) or not accepted. */
    ATTEMPTED_UNAUTHENTICATED,

    /** Sent and the device rejected the payload as incomplete (4.08). */
    ATTEMPTED_INCOMPLETE_PAYLOAD,

    /** Not sent by BlueBit; only known from code/research evidence. */
    UNTESTED,
}

/** Expected request payload shape. Descriptive only; never an encoded speculative payload. */
data class PayloadFormat(
    val type: String,
    val description: String,
)

/** What the request body must contain to be accepted (as far as evidence shows). */
data class PayloadCompleteness(
    val requirement: String,
    val completeForCurrentEvidence: Boolean,
)

/** Per-method definition of a resource, including the method's own support and observed state. */
data class CoapMethodDefinition(
    val method: CoapMethod,
    val supported: Boolean,
    val state: MethodState,
    val lastObservedResponseCode: String?,
    val evidence: EvidenceRecord,
)

/**
 * Structured CoAP resource entry. Every field is mandatory metadata so UI/tests can tell
 * confirmed resources apart from observations, attempts and untested paths.
 */
data class CoapResource(
    val path: String,
    val model: DeviceModel,
    val firmwareVersion: String?,
    val firmwareTestedRange: String?,
    val methods: List<CoapMethodDefinition>,
    val authRequired: Boolean,
    val expectedPayloadFormat: PayloadFormat,
    val payloadCompleteness: PayloadCompleteness,
    val evidenceStatus: EvidenceConfidence,
    val existence: ResourceExistence,
    val evidence: EvidenceRecord,
    val notes: String,
    /** True when the resource is observed but further investigation is explicitly required. */
    val requiresFurtherInvestigation: Boolean = false,
) {
    init {
        require(path.startsWith("/")) { "Resource path must start with '/': $path" }
        require(methods.isNotEmpty()) { "Resource $path needs at least one method definition" }
    }

    val lastObservedResponseCode: String?
        get() = methods.mapNotNull { it.lastObservedResponseCode }.firstOrNull()

    val confirmed: Boolean
        get() = evidenceStatus == EvidenceConfidence.CONFIRMED && existence == ResourceExistence.KNOWN

    val isSuspected: Boolean
        get() = existence == ResourceExistence.SUSPECTED || evidenceStatus == EvidenceConfidence.HYPOTHESIS

    val supportedMethods: List<CoapMethod>
        get() = methods.filter { it.supported }.map { it.method }

    /** Methods confirmed by successful reproduction. */
    val confirmedMethods: List<CoapMethod>
        get() = methods.filter { it.state == MethodState.CONFIRMED }.map { it.method }

    /** Methods attempted and rejected without authentication (4.01). */
    val attemptedButUnauthenticatedMethods: List<CoapMethod>
        get() = methods.filter { it.state == MethodState.ATTEMPTED_UNAUTHENTICATED }.map { it.method }

    /** Methods attempted and rejected with 4.08 incomplete request. */
    val incompletePayloadMethods: List<CoapMethod>
        get() = methods.filter { it.state == MethodState.ATTEMPTED_INCOMPLETE_PAYLOAD }.map { it.method }

    /** Methods never attempted. */
    val untestedMethods: List<CoapMethod>
        get() = methods.filter { it.state == MethodState.UNTESTED }.map { it.method }

    fun method(method: CoapMethod): CoapMethodDefinition? =
        methods.firstOrNull { it.method == method }
}

/** Result of a registry lookup. Unknown paths are explicit; a 4.04 never deletes a registry entry. */
sealed interface ResourceLookupResult {
    val model: DeviceModel

    data class Found(val resource: CoapResource, override val model: DeviceModel) : ResourceLookupResult

    data class UnknownResource(
        override val model: DeviceModel,
        val path: String,
        val requestedMethod: CoapMethod?,
        val note: String,
    ) : ResourceLookupResult
}

/** Evidence constants shared by the seed registry; strings cite repo reports or the supplied brief. */
object FitbitProtocolEvidenceSources {
    const val BRIEF = "Inspire 3 Protocol Intelligence v1 brief (supplied 6-row observation table)"
    const val GATT_MAP = "Reports/inspire3-gatt-map.md"
    const val PAIRING_REPORT = "Reports/inspire3-pairing-protocol-report.md"
    const val PAIRING_DEEP_RESEARCH = "Reports/Fitbit_Pairing_Deep_Research.md"
    const val ONBOARDING_AUDIT = "Reports/Fitbit_Whole_APK_Onboarding_Audit.md"
    const val BOND_CONTROL_REPORT = "Reports/bond-control-semantics-report.md"

    const val TEST_CONDITIONS_REPORTED = "Single reported observation; not reproduced by BlueBit; not a universal capability"
    const val TEST_CONDITIONS_OBSERVED_ONCE = "Reported from a single Inspire 3 session; not reproduced"
}
