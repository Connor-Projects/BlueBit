package bluebit.fitbit.protocol

/**
 * Model-specific, firmware-aware CoAP resource registry.
 *
 * Seed data: the Inspire 3 entries come from the supplied 6-row observation table. Each is a
 * single observation, so it is stored as [EvidenceConfidence.OBSERVED], never CONFIRMED.
 * A 4.01/4.08 result is recorded as an attempt state and never removes a resource or implies
 * successful authentication. Fitbit Air has its own set; Inspire 3 never inherits it.
 */
class FitbitResourceRegistry(
    private val resources: List<CoapResource>,
) {
    /** All resources for [model], optionally narrowed by firmware version equality. */
    fun resourcesFor(model: DeviceModel, firmwareVersion: String? = null): List<CoapResource> =
        resources.filter { it.model == model && firmwareMatches(it, firmwareVersion) }

    fun all(): List<CoapResource> = resources

    /**
     * Looks up [path] for [model]. [path] may include or omit the leading slash.
     * An optional [firmwareVersion] keeps entries whose firmware range matches; when null,
     * the most specific entry (exact firmware first, then generic) is returned.
     */
    fun lookup(
        model: DeviceModel,
        path: String,
        firmwareVersion: String? = null,
        method: CoapMethod? = null,
    ): ResourceLookupResult {
        val normalized = normalizePath(path)
        val candidates = resources.filter {
            it.model == model && it.path == normalized && firmwareMatches(it, firmwareVersion)
        }
        val match = candidates.firstOrNull { it.firmwareVersion != null && it.firmwareVersion == firmwareVersion }
            ?: candidates.firstOrNull { it.firmwareVersion == null }
            ?: candidates.firstOrNull()
        return if (match != null) {
            ResourceLookupResult.Found(match, model)
        } else {
            ResourceLookupResult.UnknownResource(
                model = model,
                path = normalized,
                requestedMethod = method,
                note = "No registry entry for $normalized on ${model.wireName}; absence from registry is not proof the device lacks the resource",
            )
        }
    }

    /**
     * Whether [method] is allowed for a found resource. An unsupported method is returned as
     * null-free [MethodSupport] instead of throwing, so diagnostics can report 4.05 candidates.
     */
    fun methodFor(model: DeviceModel, path: String, method: CoapMethod, firmwareVersion: String? = null): CoapMethodDefinition? =
        (lookup(model, path, firmwareVersion, method) as? ResourceLookupResult.Found)?.resource?.method(method)

    private fun firmwareMatches(resource: CoapResource, firmwareVersion: String?): Boolean {
        if (firmwareVersion == null) return true
        val resourceVersion = resource.firmwareVersion ?: return true
        return resourceVersion == firmwareVersion
    }

    companion object {
        fun normalizePath(path: String): String {
            val trimmed = path.trim()
            return if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        }

        private val INSPIRE3_TESTED_FIRMWARE: String? = null

        /**
         * Default registry: the supplied Inspire 3 observations plus Air entries kept separate.
         * No inspired payload bytes are stored; payload formats describe structure only.
         */
        val DEFAULT: FitbitResourceRegistry by lazy { FitbitResourceRegistry(seedResources()) }

        internal fun seedResources(): List<CoapResource> = inspire3SeededResources() + airSeededResources()

        private fun inspire3SeededResources(): List<CoapResource> {
            val model = DeviceModel.INSPIRE_3
            val firmwareRange = "Tested firmware not recorded in supplied brief"
            fun observed(
                evidence: EvidenceRecord,
                path: String,
                method: CoapMethod,
                code: String,
                state: MethodState,
                auth: Boolean,
                format: PayloadFormat,
                completeness: PayloadCompleteness,
                notes: String,
                unresolved: Boolean,
            ) = CoapResource(
                path = path,
                model = model,
                firmwareVersion = INSPIRE3_TESTED_FIRMWARE,
                firmwareTestedRange = firmwareRange,
                methods = listOf(CoapMethodDefinition(method, true, state, code, evidence)),
                authRequired = auth,
                expectedPayloadFormat = format,
                payloadCompleteness = completeness,
                evidenceStatus = evidence.confidence,
                existence = ResourceExistence.KNOWN,
                evidence = evidence,
                notes = notes,
                requiresFurtherInvestigation = unresolved,
            )

            val syncResponse = observed(
                EvidenceRecord(
                    EvidenceConfidence.OBSERVED,
                    FitbitProtocolEvidenceSources.BRIEF,
                    model.wireName,
                    firmwareVersion = null,
                    firmwareTestedRange = firmwareRange,
                    testConditions = FitbitProtocolEvidenceSources.TEST_CONDITIONS_OBSERVED_ONCE,
                ),
                path = "/sync/response",
                method = CoapMethod.PUT,
                code = "4.08",
                state = MethodState.ATTEMPTED_INCOMPLETE_PAYLOAD,
                auth = true,
                format = PayloadFormat("protobuf", "Phone -> device sync response body; structure unresolved"),
                completeness = PayloadCompleteness(
                    "Rejected as incomplete (4.08) with the tested body; required fields/ordering unknown",
                    completeForCurrentEvidence = false,
                ),
                notes = "4.08 shows the request reached the resource but is not proof of authentication success; expected request structure requires investigation.",
                unresolved = true,
            )

            val inbox = observed(
                EvidenceRecord(
                    EvidenceConfidence.OBSERVED,
                    FitbitProtocolEvidenceSources.BRIEF,
                    model.wireName,
                    firmwareVersion = null,
                    firmwareTestedRange = firmwareRange,
                    testConditions = FitbitProtocolEvidenceSources.TEST_CONDITIONS_OBSERVED_ONCE,
                ),
                path = "/app/inbox/status",
                method = CoapMethod.GET,
                code = "4.01",
                state = MethodState.ATTEMPTED_UNAUTHENTICATED,
                auth = true,
                format = PayloadFormat("none", "No request body expected for GET"),
                completeness = PayloadCompleteness("Not applicable for GET", completeForCurrentEvidence = true),
                notes = "4.01 shows the request reached a protected resource; it does not demonstrate authentication or resource absence.",
                unresolved = false,
            )

            val deleteRecords = observed(
                EvidenceRecord(
                    EvidenceConfidence.OBSERVED,
                    FitbitProtocolEvidenceSources.BRIEF,
                    model.wireName,
                    firmwareVersion = null,
                    firmwareTestedRange = firmwareRange,
                    testConditions = FitbitProtocolEvidenceSources.TEST_CONDITIONS_OBSERVED_ONCE,
                ),
                path = "/sb/delete-records",
                method = CoapMethod.POST,
                code = "4.01",
                state = MethodState.ATTEMPTED_UNAUTHENTICATED,
                auth = true,
                format = PayloadFormat("protobuf", "deleteRecords command body (decompiled companion resource name only)"),
                completeness = PayloadCompleteness("Body structure not verified; request rejected before payload validation", completeForCurrentEvidence = false),
                notes = "4.01 shows the request reached a protected resource; it does not demonstrate authentication or resource absence.",
                unresolved = false,
            )

            val pairDisplay = observed(
                EvidenceRecord(
                    EvidenceConfidence.OBSERVED,
                    FitbitProtocolEvidenceSources.BRIEF,
                    model.wireName,
                    firmwareVersion = null,
                    firmwareTestedRange = firmwareRange,
                    testConditions = FitbitProtocolEvidenceSources.TEST_CONDITIONS_OBSERVED_ONCE,
                ),
                path = "/pair/display",
                method = CoapMethod.PUT,
                code = "2.04",
                state = MethodState.OBSERVED,
                auth = false,
                format = PayloadFormat("protobuf", "SHOW_CODE/CLEAR_CODE display request (e.g. 0x08 0x01)"),
                completeness = PayloadCompleteness("Single-field request accepted (2.04); other operations untested", completeForCurrentEvidence = true),
                notes = "Accepted (2.04) in one observation; not reproduced by BlueBit as a universal capability.",
                unresolved = false,
            )

            val syncDump = observed(
                EvidenceRecord(
                    EvidenceConfidence.OBSERVED,
                    FitbitProtocolEvidenceSources.BRIEF,
                    model.wireName,
                    firmwareVersion = null,
                    firmwareTestedRange = firmwareRange,
                    testConditions = FitbitProtocolEvidenceSources.TEST_CONDITIONS_OBSERVED_ONCE,
                ),
                path = "/sync/dump",
                method = CoapMethod.GET,
                code = "2.05",
                state = MethodState.OBSERVED,
                auth = false,
                format = PayloadFormat("opaque", "Encrypted archive; response changes between requests; not decrypted"),
                completeness = PayloadCompleteness("No request payload; blockwise transfer observed", completeForCurrentEvidence = true),
                notes = "Successful access does not expose protected contents or the per-device key; archive format unverified.",
                unresolved = false,
            )

            val bondControl = observed(
                EvidenceRecord(
                    EvidenceConfidence.OBSERVED,
                    FitbitProtocolEvidenceSources.BRIEF,
                    model.wireName,
                    firmwareVersion = null,
                    firmwareTestedRange = firmwareRange,
                    testConditions = FitbitProtocolEvidenceSources.TEST_CONDITIONS_OBSERVED_ONCE,
                ),
                path = "/bond/control",
                method = CoapMethod.PUT,
                code = "4.01",
                state = MethodState.ATTEMPTED_UNAUTHENTICATED,
                auth = true,
                format = PayloadFormat("protobuf", "operationTimeout request (e.g. 0x08 0x78)"),
                completeness = PayloadCompleteness("Body structure reported; request rejected as unauthorised (4.01)", completeForCurrentEvidence = false),
                notes = "4.01 shows the request reached a protected resource; it does not demonstrate authentication or resource absence.",
                unresolved = false,
            )

            return listOf(syncResponse, inbox, deleteRecords, pairDisplay, syncDump, bondControl)
        }

        /**
         * Fitbit Air entries are model-scoped and evidence-limited. The brief reports the battery
         * endpoint changed on newer firmware; no Inspire 3 entry is derived from these.
         */
        private fun airSeededResources(): List<CoapResource> {
            val model = DeviceModel.AIR
            val evidence = EvidenceRecord(
                EvidenceConfidence.OBSERVED,
                FitbitProtocolEvidenceSources.BRIEF,
                model.wireName,
                firmwareVersion = null,
                firmwareTestedRange = "Firmware boundary not recorded",
                testConditions = FitbitProtocolEvidenceSources.TEST_CONDITIONS_REPORTED,
            )
            return listOf(
                CoapResource(
                    path = "/md/606",
                    model = model,
                    firmwareVersion = null,
                    firmwareTestedRange = evidence.firmwareTestedRange,
                    methods = listOf(
                        CoapMethodDefinition(CoapMethod.GET, true, MethodState.UNTESTED, null, evidence),
                    ),
                    authRequired = true,
                    expectedPayloadFormat = PayloadFormat("protobuf", "DeviceInfo response payload"),
                    payloadCompleteness = PayloadCompleteness("No request payload", completeForCurrentEvidence = true),
                    evidenceStatus = EvidenceConfidence.OBSERVED,
                    existence = ResourceExistence.KNOWN,
                    evidence = evidence,
                    notes = "Older-firmware battery-information endpoint; behavior beyond reported evidence is untested.",
                ),
                CoapResource(
                    path = "/device/info",
                    model = model,
                    firmwareVersion = null,
                    firmwareTestedRange = evidence.firmwareTestedRange,
                    methods = listOf(
                        CoapMethodDefinition(CoapMethod.GET, true, MethodState.UNTESTED, null, evidence),
                    ),
                    authRequired = true,
                    expectedPayloadFormat = PayloadFormat("protobuf", "DeviceInfo response payload"),
                    payloadCompleteness = PayloadCompleteness("No request payload", completeForCurrentEvidence = true),
                    evidenceStatus = EvidenceConfidence.OBSERVED,
                    existence = ResourceExistence.KNOWN,
                    evidence = evidence,
                    notes = "Reported newer-firmware battery-information endpoint; replaced /md/606 on newer firmware.",
                ),
            )
        }
    }
}
