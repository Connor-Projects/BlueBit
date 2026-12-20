package bluebit.fitbit.protocol


/**
 * Payload-free metadata captured for a `/sync/dump` or `/sync/response` exchange.
 * Raw response bodies are intentionally never held here: `/sync/dump` returns an encrypted
 * archive whose contents and per-device key must not leak into diagnostics.
 */
data class BootstrapExchangeMetadata(
    val path: String,
    val method: CoapMethod,
    val response: CoapResponseClassification?,
    val requestTimestampMs: Long,
    val responseTimestampMs: Long?,
    val responseSizeBytes: Int?,
    val responseHeaders: Map<String, String>,
    val coapMetadata: Map<String, String>,
    /** Identified counter value (e.g. sync counter) when visible in metadata; null if not identifiable. */
    val identifiedCounter: String?,
    /** Evidence-typed signature flags; no content inspection or decryption is performed. */
    val archiveSignatures: List<String>,
    /** SHA-256 hex digest of the received body, when computed. Not reversible; never the body itself. */
    val contentDigestSha256: String? = null,
    /** Short lowercase hex prefix of the body, capped at [MAX_DIGEST_PREFIX_HEX]. */
    val contentDigestPrefix: String? = null,
    /** All `?query` values that the caller classified as counters (field name to value). */
    val counterFields: Map<String, String> = emptyMap(),
    /** CoAP type (CON/NON/ACK/RST) or similar transport-level label, when identifiable. */
    val coapType: String? = null,
    /** CoAP message id, when identifiable. */
    val coapMessageId: String? = null,
    val error: String? = null,
) {
    val appearsOpaque: Boolean
        get() = archiveSignatures.any {
            it.contains("opaque=true") || it.contains("declaredEncrypted=true") || it.contains("contentTypeEncrypted=true")
        }

    val durationMs: Long?
        get() = responseTimestampMs?.let { it - requestTimestampMs }

    /** True when the device returned a 2.xx code; this never implies archive contents or key access. */
    val isSuccessfulResponse: Boolean
        get() = response?.isSuccess == true

    companion object {
        const val MAX_DIGEST_PREFIX_HEX = 16
    }
}

/** Comparison between two consecutive exchanges for the same resource. */
data class BootstrapRepeatDifference(
    val sameResponseCode: Boolean,
    val sizeChanged: Boolean,
    val counterChanged: Boolean,
    val digestChanged: Boolean,
    val changedHeaderKeys: List<String>,
    val changedMetadataKeys: List<String>,
    val summary: String,
)

/**
 * Evidence, hypotheses and open questions for `/sync/response`. Descriptive only: no request
 * body is ever constructed here and nothing in this object performs I/O.
 */
data class SyncResponseInvestigation(
    val path: String,
    val evidenceStatus: EvidenceConfidence,
    val requiresFurtherInvestigation: Boolean,
    val observedCode: String,
    val hypotheses: List<SyncResponseHypothesis>,
    val openQuestions: List<String>,
    val sources: List<String>,
) {
    init {
        require(evidenceStatus != EvidenceConfidence.CONFIRMED) {
            "/sync/response payload expectations are not confirmed"
        }
        require(requiresFurtherInvestigation) { "/sync/response must stay marked as requiring investigation" }
    }
}

/** One plausible, unverified explanation of the 4.08 payload rejection. */
data class SyncResponseHypothesis(
    val summary: String,
    val confidence: EvidenceConfidence,
    val source: String,
) {
    init {
        require(confidence != EvidenceConfidence.CONFIRMED) { "Hypotheses cannot be confirmed" }
    }
}

/** Manual, opt-in request that a user-triggered diagnostic sends through the existing CoAP stack. */
data class BootstrapDiagnosticRequest(
    val path: String,
    val method: CoapMethod,
    val isRepeat: Boolean,
    val query: Map<String, String> = emptyMap(),
) {
    init {
        require(method == CoapMethod.GET && path == BootstrapDiagnosticRecorder.SYNC_DUMP_PATH) {
            "Bootstrap diagnostics only send user-triggered GET /sync/dump; never state-changing probes"
        }
    }
}

/** Result of a transport call. The raw body is used transiently to size/hash and never retained. */
class BootstrapRawResponse(
    val responseClass: Int,
    val detail: Int,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap(),
    val coapMetadata: Map<String, String> = emptyMap(),
    val responseTimestampMs: Long? = null,
)

/**
 * Narrow transport seam. Implementations must route through the existing
 * BLE -> Gattlink -> GoldenGate -> DTLS -> CoAP stack; tests supply mocked responses.
 */
fun interface BootstrapTransport {
    suspend fun get(
        path: String,
        query: Map<String, String>,
        onRequestSent: (Long) -> Unit,
    ): BootstrapRawResponse?
}

/** Builds payload-free bootstrap diagnostic metadata from a recorded observation. */
object BootstrapDiagnosticRecorder {

    const val SYNC_DUMP_PATH = "/sync/dump"
    const val SYNC_RESPONSE_PATH = "/sync/response"
    private const val MAX_COUNTER_VALUE_LENGTH = 64

    /**
     * Records metadata-level signatures only. No body content is read or decrypted. A body is
     * only called opaque/encrypted when the caller declared it so or the response carried an
     * encrypted content-type. `appearsEncrypted` is never inferred from size alone.
     */
    fun record(
        observation: CoapObservation,
        identifiedCounter: String? = null,
        declaredEncrypted: Boolean = false,
        contentDigestSha256: String? = null,
        contentDigestPrefix: String? = null,
        coapType: String? = null,
        coapMessageId: String? = null,
        counterFields: Map<String, String> = emptyMap(),
    ): BootstrapExchangeMetadata {
        val signatures = buildList {
            val size = observation.responseSizeBytes
            if (size != null) add("size=$size")
            val contentType = observation.responseHeaders["content-type"]?.lowercase()
            if (contentType != null) add("contentType=$contentType")
            if (declaredEncrypted) add("declaredEncrypted=true")
            if (contentType?.contains("encrypted") == true) add("contentTypeEncrypted=true")
            if (contentDigestSha256 != null) add("sha256=${contentDigestSha256.take(12)}")
        }
        return BootstrapExchangeMetadata(
            path = observation.path,
            method = observation.method,
            response = observation.response,
            requestTimestampMs = observation.requestTimestampMs,
            responseTimestampMs = observation.responseTimestampMs,
            responseSizeBytes = observation.responseSizeBytes,
            responseHeaders = observation.responseHeaders.toMap(),
            coapMetadata = observation.coapMetadata.toMap(),
            identifiedCounter = identifiedCounter,
            archiveSignatures = signatures,
            contentDigestSha256 = contentDigestSha256,
            contentDigestPrefix = contentDigestPrefix,
            counterFields = counterFields.toMap(),
            coapType = coapType,
            coapMessageId = coapMessageId,
            error = observation.error,
        )
    }

    /** Compares two exchanges of the same resource so repeated-request differences are visible. */
    fun compare(first: BootstrapExchangeMetadata, second: BootstrapExchangeMetadata): BootstrapRepeatDifference {
        val firstHeaders = first.responseHeaders.normalizedNames()
        val secondHeaders = second.responseHeaders.normalizedNames()
        val firstMetadata = first.coapMetadata.normalizedNames()
        val secondMetadata = second.coapMetadata.normalizedNames()
        val sameCode = first.response?.rawCode == second.response?.rawCode && first.response?.codeText == second.response?.codeText
        val sizeChanged = first.responseSizeBytes != second.responseSizeBytes
        val counterChanged = first.identifiedCounter != second.identifiedCounter &&
            (first.identifiedCounter != null || second.identifiedCounter != null)
        val digestChanged = (first.contentDigestSha256 != null || second.contentDigestSha256 != null) &&
            first.contentDigestSha256 != second.contentDigestSha256
        val headerKeys = (firstHeaders.keys + secondHeaders.keys).distinct()
            .filter { firstHeaders[it] != secondHeaders[it] }
        val metaKeys = (firstMetadata.keys + secondMetadata.keys).distinct()
            .filter { firstMetadata[it] != secondMetadata[it] }
        val summary = buildString {
            append("code=").append(if (sameCode) "same" else "changed")
            append(", size=").append(if (sizeChanged) "changed" else "same")
            if (counterChanged) append(", counter=changed")
            if (digestChanged) append(", digest=changed")
            if (headerKeys.isNotEmpty()) append(", headersChanged=").append(headerKeys.joinToString("|"))
            if (metaKeys.isNotEmpty()) append(", metadataChanged=").append(metaKeys.joinToString("|"))
        }
        return BootstrapRepeatDifference(sameCode, sizeChanged, counterChanged, digestChanged, headerKeys, metaKeys, summary)
    }

    private fun Map<String, String>.normalizedNames(): Map<String, String> =
        entries.associate { (name, value) -> name.lowercase() to value }

    /**
     * Attempts to identify a counter/sequence value from redacted metadata keys. Only fields whose
     * name contains one of [COUNTER_KEY_HINTS] and whose value is a bounded decimal/hex token are
     * treated as identifiable. Values containing secret-like material are ignored.
     */
    fun detectCounter(fields: Map<String, String>): String? {
        val lower = fields.entries.map { (name, value) -> name.lowercase() to value }
        val preferred = listOf("counter", "sequence", "seq", "nonce")
        val matched = lower.filter { (name, value) ->
            COUNTER_KEY_HINTS.any { name.contains(it) } && value.isNotBlank() && value.length <= MAX_COUNTER_VALUE_LENGTH
        }
        // Prefer explicit counter/sequence/nonce fields over CoAP messageid when both are present.
        val chosen = matched.filter { (name, _) -> preferred.any { name.contains(it) } }.ifEmpty { matched }
        if (chosen.isEmpty()) return null
        val sanitized = chosen.sortedBy { it.first }.map { (name, raw) -> sanitizeCounterValue(raw)?.let { "$name=$it" } ?: return null }
        return sanitized.joinToString(",").takeIf { it.isNotBlank() }
    }

    /**
     * Computes SHA-256 and a short prefix of [body] without retaining the body.
     * Returns null for empty or absent bodies so no digest is claimed.
     */
    fun digests(body: ByteArray?): Pair<String, String>? {
        if (body == null || body.isEmpty()) return null
        val sha = sha256Hex(body)
        val prefix = body.take(BootstrapExchangeMetadata.MAX_DIGEST_PREFIX_HEX / 2)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return sha to prefix
    }

    /**
     * Redacts per-request metadata before it is displayed or exported. Header/option names are
     * lower-cased; values of secret-bearing or opaque options are replaced by `***`.
     */
    fun redactHeaders(headers: Map<String, String>): Map<String, String> =
        headers.entries.associate { (name, value) ->
            val lower = name.lowercase()
            val safe = if (isSensitiveHeaderName(lower)) DiagnosticReportRedactor.REDACTED
            else DiagnosticReportRedactor.redact(value)
            lower to safe
        }

    internal fun isSensitiveHeaderName(lowerName: String): Boolean =
        SENSITIVE_HEADER_HINTS.any { lowerName.contains(it) }

    private fun sanitizeCounterValue(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.length > MAX_COUNTER_VALUE_LENGTH) return null
        if (!COUNTER_VALUE_REGEX.matches(trimmed)) return null
        if (DiagnosticReportRedactor.redact(trimmed) != trimmed) return null
        return trimmed
    }

    private val COUNTER_KEY_HINTS = listOf("counter", "sequence", "seq", "nonce", "mid", "messageid", "message-id", "msgid")
    private val SENSITIVE_HEADER_HINTS = listOf(
        "psk", "key", "secret", "token", "auth", "password", "credential", "session", "signature",
        "cookie", "identity", "nonce",
    )
    internal val COUNTER_VALUE_REGEX = Regex("^(?:0x[0-9a-fA-F]{1,16}|[0-9]{1,20}|[0-9a-fA-F]{1,16})$")
}

/**
 * Stateful coordinator for an explicitly user-triggered bootstrap inspection. Never schedules
 * requests on its own: [inspect] runs [times] sequential GET `/sync/dump` requests (1 by default,
 * 2+ only when the caller opts in). Each response is recorded into [store] and reduced to
 * payload-free metadata.
 */
class BootstrapDiagnosticSession(
    private val transport: BootstrapTransport,
    private val store: CoapObservationStore,
    private val clock: () -> Long,
    private val model: DeviceModel,
    private val deviceId: String,
    private val firmwareVersion: String? = null,
) {
    private val exchanges = mutableListOf<BootstrapExchangeMetadata>()

    /** Recorded metadata, oldest first. Raw bodies are never retained. */
    fun exchanges(): List<BootstrapExchangeMetadata> = exchanges.toList()

    /** Differences between consecutive exchanges in this session. Empty when fewer than two ran. */
    fun differences(): List<BootstrapRepeatDifference> =
        exchanges.zipWithNext { first, second -> BootstrapDiagnosticRecorder.compare(first, second) }

    suspend fun inspect(
        query: Map<String, String> = emptyMap(),
        times: Int = 1,
        declaredEncrypted: Boolean = false,
    ): List<BootstrapExchangeMetadata> {
        require(times >= 1) { "A user-triggered inspection sends at least one request" }
        val recorded = mutableListOf<BootstrapExchangeMetadata>()
        repeat(times) { index ->
            val request = BootstrapDiagnosticRequest(
                path = BootstrapDiagnosticRecorder.SYNC_DUMP_PATH,
                method = CoapMethod.GET,
                isRepeat = index > 0,
                query = query,
            )
            recorded += inspectOnce(request, query, declaredEncrypted)
        }
        return recorded
    }

    private suspend fun inspectOnce(
        request: BootstrapDiagnosticRequest,
        query: Map<String, String>,
        declaredEncrypted: Boolean,
    ): BootstrapExchangeMetadata {
        var requestSentAt: Long? = null
        val raw = transport.get(request.path, query) { requestSentAt = it }
        val sentAt = requestSentAt ?: clock()
        val receivedAt = raw?.responseTimestampMs ?: clock()
        val classification = raw?.let {
            CoapResponseClassifier.classify(it.responseClass, it.detail)
                .copy(diagnosticDetails = listOf("source=BootstrapDiagnosticSession"))
        }
        // Digest the received archive bytes for transport metadata; an error code's body is not digested.
        val digests = raw?.body?.takeIf { raw.responseClass == 2 }?.let { BootstrapDiagnosticRecorder.digests(it) }
        val headers = BootstrapDiagnosticRecorder.redactHeaders(raw?.headers ?: emptyMap())
        val options = BootstrapDiagnosticRecorder.redactHeaders(raw?.coapMetadata ?: emptyMap())
        val counters = query.filterKeys { key ->
            BootstrapDiagnosticRecorder.detectCounter(mapOf(key to "")) != null ||
                key.lowercase().let { k -> COUNTER_KEY_HINTS_FOR_QUERY.any { k.contains(it) } }
        }
        val counterFields = counters.filterValues {
            BootstrapDiagnosticRecorder.COUNTER_VALUE_REGEX.matches(it.trim()) &&
                DiagnosticReportRedactor.redact(it) == it
        }
        val observation = store.record(
            model = model,
            deviceId = deviceId,
            path = request.path,
            method = request.method,
            response = classification,
            firmwareVersion = firmwareVersion,
            responseSizeBytes = raw?.body?.size,
            responseHeaders = headers,
            coapMetadata = options,
            error = when {
                raw == null -> "CoAP request timed out or returned no response"
                classification?.isSuccess != true -> "CoAP request returned ${classification?.codeText}; body not interpreted"
                else -> null
            },
            requestTimestampMs = sentAt,
            responseTimestampMs = if (raw == null) null else receivedAt,
        )
        val metadata = BootstrapDiagnosticRecorder.record(
            observation = observation,
            identifiedCounter = BootstrapDiagnosticRecorder.detectCounter(options)
                ?: queryCounterText(counterFields)?.let { "query:$it" },
            declaredEncrypted = declaredEncrypted,
            contentDigestSha256 = digests?.first,
            contentDigestPrefix = digests?.second,
            coapType = options["type"] ?: options["coap.type"],
            coapMessageId = options["messageid"] ?: options["mid"],
            counterFields = counterFields,
        )
        exchanges += metadata
        return metadata
    }

    private fun queryCounterText(fields: Map<String, String>): String? =
        fields.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }.takeIf { it.isNotBlank() }

    private companion object {
        val COUNTER_KEY_HINTS_FOR_QUERY = listOf("counter", "sequence", "seq", "req", "nonce")
    }
}

/**
 * Investigation record for `/sync/response`. Evidence is drawn from repository reports; every
 * hypothesis remains HYPOTHESIS/UNKNOWN and no payload is produced.
 */
object SyncResponseInvestigationLog {
    val investigation: SyncResponseInvestigation = SyncResponseInvestigation(
        path = BootstrapDiagnosticRecorder.SYNC_RESPONSE_PATH,
        evidenceStatus = EvidenceConfidence.OBSERVED,
        requiresFurtherInvestigation = true,
        observedCode = "4.08",
        hypotheses = listOf(
            SyncResponseHypothesis(
                summary = "Body is expected to be the opaque container returned by Fitbit's backend after relaying /sync/dump (relay pattern); incomplete/absent container is rejected.",
                confidence = EvidenceConfidence.HYPOTHESIS,
                source = "Reports/Fitbit_Pairing_Deep_Research.md (MITM relay claims; community source)",
            ),
            SyncResponseHypothesis(
                summary = "Body requires session-specific data: the watch rejects replayed or incomplete bodies (airlink.nak reference); nonce reportedly increments per session.",
                confidence = EvidenceConfidence.HYPOTHESIS,
                source = "Reports/Fitbit_Whole_APK_Onboarding_Audit.md; Reports/Fitbit_Pairing_Deep_Research.md",
            ),
            SyncResponseHypothesis(
                summary = "Method/encoding mismatch: prototype trace records PUT /sync/response with query event=...&req=<uuid>; 4.08 may reflect missing query/options rather than only a missing body.",
                confidence = EvidenceConfidence.HYPOTHESIS,
                source = "prototype_analysis/PROTOCOL_PROTOTYPE_REPORT.md; FITBIT_AUTHENTICATION_SERVER_ARCHITECTURE.md (untracked root doc)",
            ),
            SyncResponseHypothesis(
                summary = "Companion decompiled references (airlink.nak) suggest a multi-step sync handshake before a final PUT is accepted; exact ordering unverified.",
                confidence = EvidenceConfidence.UNKNOWN,
                source = "Reports/Fitbit_Whole_APK_Onboarding_Audit.md",
            ),
        ),
        openQuestions = listOf(
            "Exact request method/query/options accepted by Inspire 3 firmware for /sync/response",
            "Whether any locally constructible, non-server-generated body can satisfy the device",
            "Relationship between sync nonce/counter increments and accepted responses",
            "Whether 4.08 is reached before or after authentication checks",
        ),
        sources = listOf(
            FitbitProtocolEvidenceSources.BRIEF,
            FitbitProtocolEvidenceSources.PAIRING_DEEP_RESEARCH,
            FitbitProtocolEvidenceSources.ONBOARDING_AUDIT,
            "prototype_analysis/PROTOCOL_PROTOTYPE_REPORT.md",
        ),
    )

    /** 4.08 is not authentication success; this wording must accompany any display of it. */
    fun diagnosticNote(code: String): String = when (code) {
        "4.08" -> "/sync/response returned 4.08 (incomplete request). Expected body structure is unresolved; 4.08 does not prove authentication succeeded. Further investigation required."
        "2.04", "2.31" -> "/sync/response returned $code in a prototype trace (unreproduced). Not reproduced by BlueBit on Inspire 3."
        else -> "/sync/response is unresolved: expected payload structure requires further investigation."
    }
}

/** Minimal pure-Kotlin SHA-256 (FIPS 180-4) so commonMain stays dependency-free. */
internal fun sha256Hex(data: ByteArray): String {
    val k = intArrayOf(
        0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(), 0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
        0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
        0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(), 0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
        0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(), 0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(), 0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt(),
    )
    val h = intArrayOf(
        0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(), 0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19.toInt(),
    )
    val bitLen = data.size.toLong() * 8L
    val paddedLen = ((data.size + 9 + 63) / 64) * 64
    val msg = ByteArray(paddedLen)
    data.copyInto(msg)
    msg[data.size] = 0x80.toByte()
    for (i in 0 until 8) msg[paddedLen - 1 - i] = (bitLen ushr (8 * i)).toByte()
    val w = IntArray(64)
    var offset = 0
    while (offset < paddedLen) {
        for (i in 0 until 16) {
            val j = offset + i * 4
            w[i] = ((msg[j].toInt() and 0xFF) shl 24) or ((msg[j + 1].toInt() and 0xFF) shl 16) or
                ((msg[j + 2].toInt() and 0xFF) shl 8) or (msg[j + 3].toInt() and 0xFF)
        }
        for (i in 16 until 64) {
            val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
            val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
            w[i] = w[i - 16] + s0 + w[i - 7] + s1
        }
        var a = h[0]; var b = h[1]; var c = h[2]; var d = h[3]
        var e = h[4]; var f = h[5]; var g = h[6]; var hh = h[7]
        for (i in 0 until 64) {
            val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
            val ch = (e and f) xor (e.inv() and g)
            val t1 = hh + s1 + ch + k[i] + w[i]
            val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val t2 = s0 + maj
            hh = g; g = f; f = e; e = d + t1
            d = c; c = b; b = a; a = t1 + t2
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d
        h[4] += e; h[5] += f; h[6] += g; h[7] += hh
        offset += 64
    }
    return h.joinToString("") { it.toUInt().toString(16).padStart(8, '0') }
}

private fun Int.rotateRight(n: Int): Int = (this ushr n) or (this shl (32 - n))
