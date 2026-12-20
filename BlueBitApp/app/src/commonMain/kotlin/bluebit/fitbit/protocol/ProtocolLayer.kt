package bluebit.fitbit.protocol

/**
 * Layers of the Inspire 3 stack: BLE -> Gattlink -> GoldenGate -> DTLS -> CoAP.
 * Used to attribute a diagnostic failure to the layer that owns it.
 */
enum class ProtocolLayer(val displayName: String, val failureExample: String) {
    BLE("BLE", "Connection failed"),
    GATT("GATT", "Characteristic missing"),
    GATTLINK("Gattlink", "Initialisation failed"),
    GOLDENGATE("GoldenGate", "Transport failure"),
    DTLS("DTLS", "Session establishment failed"),
    COAP("CoAP", "Request failed"),
    COAP_AUTHENTICATION("CoAP authentication", "4.01"),
    COAP_PAYLOAD("CoAP payload", "4.08"),
    COAP_RESOURCE("CoAP resource", "4.04"),
    COAP_METHOD("CoAP method", "4.05"),
    ;

    /** Transport layers preceding CoAP; failures here mean no CoAP exchange happened. */
    val transportLayer: Boolean
        get() = this.ordinal <= DTLS.ordinal
}

/** A protocol-layer diagnostic. Message must be safe for display/export (no secrets). */
data class ProtocolLayerDiagnostic(
    val layer: ProtocolLayer,
    val message: String,
    val detail: String? = null,
)
