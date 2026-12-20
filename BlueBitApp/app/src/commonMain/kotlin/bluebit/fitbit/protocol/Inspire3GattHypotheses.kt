package bluebit.fitbit.protocol

/**
 * Explicit evidence limitations and unresolved hypotheses for Inspire 3 GATT discovery.
 * Shown in diagnostics so a reader does not mistake observed bytes or a community report
 * for a confirmed initialisation protocol. None of these are executed automatically.
 */
data class GattEvidenceNote(
    val topic: String,
    val confidence: EvidenceConfidence,
    val statement: String,
    val source: String,
)

object Inspire3GattNotes {
    val NOTES: List<GattEvidenceNote> = listOf(
        GattEvidenceNote(
            topic = "AC2F0145 read",
            confidence = EvidenceConfidence.OBSERVED,
            statement = "READ returns a 16-byte ephemeral pointer (observed AC2F2645...); existing pairing handler " +
                "parses it big-endian and writes 0x00 (WRITE_NO_RESPONSE) to the parsed UUID. Unchanged by diagnostics.",
            source = Inspire3GattUuidCatalog.SOURCE_GATT_MAP,
        ),
        GattEvidenceNote(
            topic = "AC2F 0x00 write effect",
            confidence = EvidenceConfidence.HYPOTHESIS,
            statement = "A reproducible effect of writing 0x00 to AC2F0145 / the parsed pointer is not established " +
                "in repository evidence. Diagnostics record runtime properties only and issue no write.",
            source = Inspire3GattUuidCatalog.SOURCE_GATT_MAP,
        ),
        GattEvidenceNote(
            topic = "4EEE1C00 service",
            confidence = EvidenceConfidence.UNKNOWN,
            statement = "Service does not appear in the decompiled Fitbit companion code; its function (possibly pairing " +
                "or device configuration) is unconfirmed. Characteristics stay labelled unknown pending runtime evidence.",
            source = Inspire3GattUuidCatalog.SOURCE_PAIRING_REPORT,
        ),
        GattEvidenceNote(
            topic = "4EEE1C01 property 48",
            confidence = EvidenceConfidence.UNKNOWN,
            statement = "Reported property mask 48 is not a standard Android property combination (16+32 = NOTIFY+INDICATE); " +
                "its meaning is unresolved. Use runtime-decoded properties from discovery instead.",
            source = Inspire3GattUuidCatalog.SOURCE_GATT_MAP,
        ),
        GattEvidenceNote(
            topic = "AC2F2745",
            confidence = EvidenceConfidence.UNKNOWN,
            statement = "Recognised under the evidenced AC2F0045 base from FitbitGattUuids.kt and the protocol brief, " +
                "but no repository capture/report documents its runtime properties or function. Label stays null; " +
                "properties are recorded from runtime discovery only.",
            source = "Protocol brief (Phase C); FitbitGattUuids.kt",
        ),
        GattEvidenceNote(
            topic = "Initialisation sequence",
            confidence = EvidenceConfidence.HYPOTHESIS,
            statement = "Reports suggest some READ characteristics time out without a prior sequence. No initialisation " +
                "sequence is confirmed or executed automatically by GATT discovery diagnostics.",
            source = Inspire3GattUuidCatalog.SOURCE_GATT_MAP,
        ),
    )
}
