package bluebit.fitbit.protocol

/** HTTP-like CoAP request methods used by the registry. */
enum class CoapMethod {
    GET,
    POST,
    PUT,
    DELETE,
    ;

    companion object {
        fun fromWireName(name: String): CoapMethod? =
            entries.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
    }
}

/**
 * Classification of a CoAP response code (RFC 7252 class.detail).
 *
 * Classification never implies resource existence or successful authentication:
 * a 4.01 or 4.08 only shows the request reached the resource; a 4.04 on one
 * firmware/method is not proof the resource is absent everywhere.
 */
enum class CoapResponseClass(val codePrefix: String, val label: String, val diagnosticLayer: ProtocolLayer) {
    SUCCESS("2.xx", "successful response", ProtocolLayer.COAP),
    UNAUTHORIZED("4.01", "unauthorised", ProtocolLayer.COAP_AUTHENTICATION),
    NOT_FOUND("4.04", "resource not found", ProtocolLayer.COAP_RESOURCE),
    METHOD_NOT_ALLOWED("4.05", "method not allowed", ProtocolLayer.COAP_METHOD),
    INCOMPLETE_REQUEST("4.08", "incomplete request", ProtocolLayer.COAP_PAYLOAD),
    OTHER_SUCCESS("2.xx", "other success", ProtocolLayer.COAP),
    OTHER_ERROR("4.xx", "error", ProtocolLayer.COAP),
    OTHER("x.xx", "other response", ProtocolLayer.COAP),
}

/**
 * Classified CoAP response. The raw numeric code is always preserved.
 */
data class CoapResponseClassification(
    val rawCode: Int,
    val codeClass: Int,
    val codeDetail: Int,
    val classification: CoapResponseClass,
    val diagnostic: String,
    val diagnosticDetails: List<String>,
) {
    /** Canonical `c.dd` form, e.g. `4.01`, `2.04`. */
    val codeText: String
        get() = "$codeClass.${codeDetail.toString().padStart(2, '0')}"

    val isSuccess: Boolean
        get() = codeClass == 2

    /** True when a 4.01, 4.05 or 4.08 response shows the request reached a resource; never proof of universal existence or auth. */
    val impliesResourceExistence: Boolean
        get() = codeClass == 2 || classification in AUTH_OR_PAYLOAD_HINTS

    /** True when the response indicates a protected resource was reached and rejected the request. */
    val impliesAuthenticationRequired: Boolean
        get() = classification == CoapResponseClass.UNAUTHORIZED

    /** True when the device reached the resource but rejected the request body as incomplete. */
    val impliesIncompletePayload: Boolean
        get() = classification == CoapResponseClass.INCOMPLETE_REQUEST

    companion object {
        private val AUTH_OR_PAYLOAD_HINTS = setOf(
            CoapResponseClass.UNAUTHORIZED,
            CoapResponseClass.METHOD_NOT_ALLOWED,
            CoapResponseClass.INCOMPLETE_REQUEST,
        )
    }
}

object CoapResponseClassifier {

    /**
     * Classifies a raw response code. Accepts either decimal `class * 100 + detail`
     * (e.g. 404 = 4.04) or CoAP wire encoding `class * 32 + detail` (e.g. 0x84 = 4.04).
     * Callers that already hold the two parts use [classify] with codeClass/codeDetail.
     */
    fun classify(rawCode: Int, details: List<String> = emptyList()): CoapResponseClassification {
        val numeric = rawCode
        val codeClass: Int
        val codeDetail: Int
        val decimalClass = numeric / 100
        val decimalDetail = numeric % 100
        // Decimal `c.dd` form (e.g. 404 = 4.04) is used for valid response classes 2..5 with a
        // 5-bit detail (0..31); otherwise interpret as CoAP wire form: class * 32 + detail
        // (0x45 = 2.05, 0x84 = 4.04). Do not mask decimal codes > 0xFF.
        val useDecimal = numeric >= 100 && decimalClass in 2..5 && decimalDetail <= 31
        if (useDecimal) {
            codeClass = decimalClass
            codeDetail = decimalDetail
        } else {
            codeClass = numeric shr 5
            codeDetail = numeric and 0x1F
        }
        return classifyParts(codeClass, codeDetail, rawCode, details)
    }

    fun classify(codeClass: Int, codeDetail: Int, details: List<String> = emptyList()): CoapResponseClassification =
        classifyParts(codeClass, codeDetail, encodeWireCode(codeClass, codeDetail), details)

    private fun classifyParts(
        codeClass: Int,
        codeDetail: Int,
        rawCode: Int,
        details: List<String>,
    ): CoapResponseClassification {
        val text = "$codeClass.${codeDetail.toString().padStart(2, '0')}"
        val classification = when {
            codeClass == 2 -> CoapResponseClass.SUCCESS
            codeClass == 4 && codeDetail == 1 -> CoapResponseClass.UNAUTHORIZED
            codeClass == 4 && codeDetail == 4 -> CoapResponseClass.NOT_FOUND
            codeClass == 4 && codeDetail == 5 -> CoapResponseClass.METHOD_NOT_ALLOWED
            codeClass == 4 && codeDetail == 8 -> CoapResponseClass.INCOMPLETE_REQUEST
            codeClass == 4 || codeClass == 5 -> CoapResponseClass.OTHER_ERROR
            else -> CoapResponseClass.OTHER
        }
        val diagnostic = when (classification) {
            CoapResponseClass.SUCCESS -> "CoAP response $text (success)"
            CoapResponseClass.UNAUTHORIZED ->
                "CoAP 4.01: resource reached but request is unauthorised; this does not demonstrate authentication"
            CoapResponseClass.NOT_FOUND ->
                "CoAP 4.04: resource not found for this request; unsuccessful requests do not prove a resource is absent"
            CoapResponseClass.METHOD_NOT_ALLOWED ->
                "CoAP 4.05: method not allowed for this resource"
            CoapResponseClass.INCOMPLETE_REQUEST ->
                "CoAP 4.08: request reached the resource but the payload was rejected as incomplete"
            CoapResponseClass.OTHER_SUCCESS -> "CoAP response $text (success)"
            CoapResponseClass.OTHER_ERROR -> "CoAP error response $text"
            CoapResponseClass.OTHER -> "Unrecognised CoAP response $text"
        }
        val allDetails = buildList {
            add("rawCode=$rawCode")
            add("code=$text")
            addAll(details.filter { it.isNotBlank() })
        }
        return CoapResponseClassification(
            rawCode = rawCode,
            codeClass = codeClass,
            codeDetail = codeDetail,
            classification = classification,
            diagnostic = diagnostic,
            diagnosticDetails = allDetails,
        )
    }

    /** CoAP wire encoding used by GoldenGate: class bits 7..5, detail bits 4..0. */
    fun encodeWireCode(codeClass: Int, codeDetail: Int): Int =
        ((codeClass and 0x07) shl 5) or (codeDetail and 0x1F)

    /** Convenience for code strings produced by bootstrapping diagnostics (e.g. "4.08"). */
    fun classify(codeText: String, details: List<String> = emptyList()): CoapResponseClassification? {
        val parts = codeText.trim().split('.')
        if (parts.size != 2) return null
        val cls = parts[0].toIntOrNull() ?: return null
        val det = parts[1].toIntOrNull() ?: return null
        return classify(cls, det, details)
    }
}
