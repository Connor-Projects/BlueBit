package bluebit.fitbit.protocol

/**
 * Evidence-backed Inspire 3 GATT service, characteristic and descriptor UUIDs.
 * Bases come only from evidenced captures/reports; UUIDs without an evidenced base remain
 * evidence-limited and are recognised as unresolved rather than guessed.
 */
object Inspire3GattSpec {

    /** Evidenced 128-bit bases (Reports/inspire3-gatt-map.md, Reports/inspire3-pairing-protocol-report.md). */
    const val ABBAFD_BASE = "ABBAFD00-E56A-484C-B832-8B17CF6CBFE8"
    const val AC2F_BASE = "AC2F0045-8182-4BE5-91E0-2992E6B40EBB"
    const val FOUR_EEE_BASE = "4EEE1C00-4133-479B-8663-02C84BDC14BE"

    const val ABBAFD_SERVICE = ABBAFD_BASE
    const val AC2F_SERVICE = AC2F_BASE
    const val FOUR_EEE_SERVICE = FOUR_EEE_BASE

    const val ABBAFD01 = "ABBAFD01-E56A-484C-B832-8B17CF6CBFE8"
    const val ABBAFD02 = "ABBAFD02-E56A-484C-B832-8B17CF6CBFE8"
    const val ABBAFD03 = "ABBAFD03-E56A-484C-B832-8B17CF6CBFE8"

    const val AC2F0145 = "AC2F0145-8182-4BE5-91E0-2992E6B40EBB"
    /** Same evidenced AC2F0045 base as AC2F0145; function/properties remain unconfirmed. */
    const val AC2F2745 = "AC2F2745-8182-4BE5-91E0-2992E6B40EBB"

    const val FOUR_EEE_1C01 = "4EEE1C01-4133-479B-8663-02C84BDC14BE"
    const val FOUR_EEE_1C02 = "4EEE1C02-4133-479B-8663-02C84BDC14BE"
    const val FOUR_EEE_1C03 = "4EEE1C03-4133-479B-8663-02C84BDC14BE"
    const val FOUR_EEE_1C04 = "4EEE1C04-4133-479B-8663-02C84BDC14BE"
    const val FOUR_EEE_1C05 = "4EEE1C05-4133-479B-8663-02C84BDC14BE"
    const val FOUR_EEE_1C06 = "4EEE1C06-4133-479B-8663-02C84BDC14BE"
    const val FOUR_EEE_1C07 = "4EEE1C07-4133-479B-8663-02C84BDC14BE"

    const val CCCD_UUID = "00002902-0000-1000-8000-00805F9B34FB"

    /** Short (16-bit) UUID prefixes carried in diagnostics such as "ABBAFD01", "4EEE1C05". */
    val SHORT_PREFIXES: List<String> = listOf(
        "ABBAFD01", "ABBAFD02", "ABBAFD03",
        "AC2F0145", "AC2F2745",
        "4EEE1C01", "4EEE1C02", "4EEE1C03", "4EEE1C04", "4EEE1C05", "4EEE1C06", "4EEE1C07",
    )

    /** Characteristics with evidenced full UUIDs. 4EEE1C01..07 carry the evidenced 4EEE1C00 base. */
    val FULL_UUIDS: List<String> = listOf(
        ABBAFD01, ABBAFD02, ABBAFD03, AC2F0145, AC2F2745,
        FOUR_EEE_1C01, FOUR_EEE_1C02, FOUR_EEE_1C03, FOUR_EEE_1C04,
        FOUR_EEE_1C05, FOUR_EEE_1C06, FOUR_EEE_1C07,
    )
}
