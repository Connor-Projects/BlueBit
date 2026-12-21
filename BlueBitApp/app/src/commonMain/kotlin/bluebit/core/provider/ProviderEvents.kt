package bluebit.core.provider

/**
 * Provider-neutral classification of a provider's most recent disconnect,
 * used by [bluebit.core.pairing.PairedDeviceCoordinator] to decide whether
 * an unexpected drop may enter the bounded retry loop.
 *
 * Providers that cannot classify a disconnect simply do not override
 * [WearableProvider.disconnectClassification]; `null` means "unknown" and
 * preserves the historical retryable behaviour.
 */
enum class DisconnectClassification {
    /** Transport-level drop; automatic retry is appropriate. */
    RETRYABLE,

    /** Login or bind rejected by the device. Never auto-retry or re-bind. */
    AUTHENTICATION_REJECTED,

    /** Bluetooth adapter unavailable. Suppress retries while BT is off. */
    BLUETOOTH_DISABLED,

    /** Non-retryable terminal condition (OTA in progress, user close,
     *  auto-reconnect disabled, or other terminal SDK state). */
    TERMINAL,
}

/**
 * Typed, provider-neutral error events surfaced for UI and diagnostics.
 * Emitted in order relative to [WearableProvider.connectionState] updates.
 */
sealed interface ProviderError {

    /** The underlying connector reported a connection error.
     *  [willRetry] reflects the connector's own retry decision; a
     *  `willRetry=false` error is NOT by itself an auth failure — the
     *  authoritative classification arrives via
     *  [WearableProvider.disconnectClassification]. */
    data class ConnectorRetry(
        val retryNumber: Int,
        val willRetry: Boolean,
        val detail: String? = null,
    ) : ProviderError

    /** A disconnect was classified as non-retryable. */
    data class DisconnectRejected(val classification: DisconnectClassification) : ProviderError
}
