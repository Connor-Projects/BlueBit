package bluebit.fitbit.protocol

/**
 * Hardware-independent GATT discovery model for the Inspire 3 diagnostic.
 *
 * Android's [android.bluetooth.BluetoothGattCharacteristic] property/permission and
 * [android.bluetooth.BluetoothGattService] type constants (stable public SDK values)
 * are mirrored here so this logic stays in commonMain and is desktop-testable.
 * Values are decoded from runtime discovery only; nothing in this file writes to a
 * characteristic or issues a GATT operation.
 */
object GattPropertyBits {
    // android.bluetooth.BluetoothGattCharacteristic property values (SDK public API).
    const val PROPERTY_BROADCAST = 0x01
    const val PROPERTY_READ = 0x02
    const val PROPERTY_WRITE_NO_RESPONSE = 0x04
    const val PROPERTY_WRITE = 0x08
    const val PROPERTY_NOTIFY = 0x10
    const val PROPERTY_INDICATE = 0x20
    const val PROPERTY_SIGNED_WRITE = 0x40
    const val PROPERTY_EXTENDED_PROPS = 0x80

    // android.bluetooth.BluetoothGattCharacteristic / BluetoothGattDescriptor permission values.
    const val PERMISSION_READ = 0x01
    const val PERMISSION_READ_ENCRYPTED = 0x02
    const val PERMISSION_READ_ENCRYPTED_MITM = 0x04
    const val PERMISSION_WRITE = 0x10
    const val PERMISSION_WRITE_ENCRYPTED = 0x20
    const val PERMISSION_WRITE_ENCRYPTED_MITM = 0x40
    const val PERMISSION_WRITE_SIGNED = 0x80
    const val PERMISSION_WRITE_SIGNED_MITM = 0x100

    // android.bluetooth.BluetoothGattService type values.
    const val SERVICE_TYPE_PRIMARY = 0
    const val SERVICE_TYPE_SECONDARY = 1
}

enum class GattServiceType { PRIMARY, SECONDARY, UNKNOWN }

/** Runtime-advertised characteristic properties, ordered for stable display. */
enum class GattCharacteristicProperty(val displayName: String, val bit: Int) {
    BROADCAST("BROADCAST", GattPropertyBits.PROPERTY_BROADCAST),
    READ("READ", GattPropertyBits.PROPERTY_READ),
    WRITE_NO_RESPONSE("WRITE_NO_RESPONSE", GattPropertyBits.PROPERTY_WRITE_NO_RESPONSE),
    WRITE("WRITE", GattPropertyBits.PROPERTY_WRITE),
    NOTIFY("NOTIFY", GattPropertyBits.PROPERTY_NOTIFY),
    INDICATE("INDICATE", GattPropertyBits.PROPERTY_INDICATE),
    SIGNED_WRITE("SIGNED_WRITE", GattPropertyBits.PROPERTY_SIGNED_WRITE),
    EXTENDED_PROPS("EXTENDED_PROPS", GattPropertyBits.PROPERTY_EXTENDED_PROPS),
    ;

    companion object {
        /** Android bit order (lowest bit first), not enum declaration order. */
        fun decode(bitmask: Int): List<GattCharacteristicProperty> =
            entries.filter { property -> bitmask and property.bit != 0 }.sortedBy { it.bit }

        private const val KNOWN_BITS = GattPropertyBits.PROPERTY_BROADCAST or GattPropertyBits.PROPERTY_READ or
            GattPropertyBits.PROPERTY_WRITE_NO_RESPONSE or GattPropertyBits.PROPERTY_WRITE or
            GattPropertyBits.PROPERTY_NOTIFY or GattPropertyBits.PROPERTY_INDICATE or
            GattPropertyBits.PROPERTY_SIGNED_WRITE or GattPropertyBits.PROPERTY_EXTENDED_PROPS

        /** Unknown bits in [bitmask] that none of the named properties accounts for. */
        fun unknownBits(bitmask: Int): Int = bitmask and KNOWN_BITS.inv()

        /** Decoded names in Android convention (READ, WRITE, ...); NONE(0x..) when empty. */
        fun describe(bitmask: Int): String {
            val names = decode(bitmask).map { it.displayName }
            return if (names.isEmpty()) "NONE(0x${bitmask.toString(16)})" else names.joinToString(", ")
        }
    }
}

/** Runtime-advertised permission bitmask (informational; not used for access decisions). */
object GattPermissionBits {
    private val NAMED: List<Pair<Int, String>> = listOf(
        GattPropertyBits.PERMISSION_READ to "READ",
        GattPropertyBits.PERMISSION_READ_ENCRYPTED to "READ_ENCRYPTED",
        GattPropertyBits.PERMISSION_READ_ENCRYPTED_MITM to "READ_ENCRYPTED_MITM",
        GattPropertyBits.PERMISSION_WRITE to "WRITE",
        GattPropertyBits.PERMISSION_WRITE_ENCRYPTED to "WRITE_ENCRYPTED",
        GattPropertyBits.PERMISSION_WRITE_ENCRYPTED_MITM to "WRITE_ENCRYPTED_MITM",
        GattPropertyBits.PERMISSION_WRITE_SIGNED to "WRITE_SIGNED",
        GattPropertyBits.PERMISSION_WRITE_SIGNED_MITM to "WRITE_SIGNED_MITM",
    )

    fun decode(bitmask: Int): List<String> = NAMED.filter { (bit, _) -> bitmask and bit != 0 }.map { it.second }

    fun describe(bitmask: Int): String {
        val names = decode(bitmask)
        return if (names.isEmpty()) "NONE(0x${bitmask.toString(16)})" else names.joinToString(", ")
    }
}

/**
 * What the repository evidence says about an Inspire 3 UUID.
 *
 * - [EVIDENCED]: full 128-bit UUID + evidence-backed function/properties recorded in repo reports/captures.
 * - [EVIDENCE_LIMITED]: full 128-bit UUID from an evidenced base, but function/properties remain
 *   unconfirmed or ambiguous. Recognised by discovery as investigational; no label is assigned.
 */
enum class GattUuidEvidence(val confidence: EvidenceConfidence) {
    /** 128-bit UUID and evidence-backed function/properties are documented in repo evidence. */
    EVIDENCED(EvidenceConfidence.OBSERVED),

    /** 128-bit UUID base is evidenced, but function/properties remain unconfirmed (investigational). */
    EVIDENCE_LIMITED(EvidenceConfidence.UNKNOWN),
}

/** A diagnostic descriptor (e.g. CCCD 00002902) recorded from runtime discovery. */
data class GattDescriptorInfo(
    val uuid: String,
    val permissions: Int,
) {
    val permissionNames: List<String> get() = GattPermissionBits.decode(permissions)
    val permissionDescription: String get() = GattPermissionBits.describe(permissions)
    val isCccd: Boolean get() = uuid.equals(Inspire3GattSpec.CCCD_UUID, ignoreCase = true)
}

/**
 * One characteristic as returned by the platform GATT database. Properties and descriptors
 * are filled from runtime discovery; nothing here is inferred from a UUID.
 */
data class GattCharacteristicInfo(
    val uuid: String,
    val properties: Int,
    val permissions: Int = 0,
    val descriptors: List<GattDescriptorInfo> = emptyList(),
) {
    /** Runtime-decoded properties. Empty when the platform reported none. */
    val propertyNames: List<String> get() = GattCharacteristicProperty.decode(properties).map { it.displayName }
    val propertyDescription: String get() = GattCharacteristicProperty.describe(properties)
    val unknownPropertyBits: Int get() = GattCharacteristicProperty.unknownBits(properties)
    val hasRead: Boolean get() = properties and GattPropertyBits.PROPERTY_READ != 0
    val hasWrite: Boolean get() = properties and GattPropertyBits.PROPERTY_WRITE != 0
    val hasWriteNoResponse: Boolean get() = properties and GattPropertyBits.PROPERTY_WRITE_NO_RESPONSE != 0
    val hasNotify: Boolean get() = properties and GattPropertyBits.PROPERTY_NOTIFY != 0
    val hasIndicate: Boolean get() = properties and GattPropertyBits.PROPERTY_INDICATE != 0

    /** True for any write flavour (with or without response). Describes the advertised property, not an action. */
    val writable: Boolean get() = hasWrite || hasWriteNoResponse
    val subscribable: Boolean get() = hasNotify || hasIndicate
    val hasCccd: Boolean get() = descriptors.any { it.isCccd }
}

/** One platform GATT service with its characteristics. */
data class GattServiceInfo(
    val uuid: String,
    val type: Int = GattPropertyBits.SERVICE_TYPE_PRIMARY,
    val characteristics: List<GattCharacteristicInfo> = emptyList(),
) {
    val serviceType: GattServiceType
        get() = when (type) {
            GattPropertyBits.SERVICE_TYPE_PRIMARY -> GattServiceType.PRIMARY
            GattPropertyBits.SERVICE_TYPE_SECONDARY -> GattServiceType.SECONDARY
            else -> GattServiceType.UNKNOWN
        }
}

/** Snapshot of the platform GATT database plus the device name used for evidence context. */
data class GattDatabaseSnapshot(
    val deviceName: String? = null,
    val services: List<GattServiceInfo>,
)

/**
 * Evidence-backed recognition entry for an Inspire 3 service/characteristic.
 *
 * [label] is only non-null when the repository evidence supports it; null means unknown.
 * [evidenceConfidence] attaches the T2 evidence status; [evidenceSource] names the report
 * the observation came from. No runtime property is derived from this entry.
 */
data class Inspire3GattUuidEntry(
    val shortName: String,
    val fullUuid: String?,
    val serviceShortName: String,
    val serviceFullUuid: String?,
    val kind: GattUuidKind,
    val evidence: GattUuidEvidence,
    val label: String?,
    val evidenceSource: String,
) {
    val isKnown: Boolean get() = evidence == GattUuidEvidence.EVIDENCED
    val evidenceConfidence: EvidenceConfidence get() = evidence.confidence
}

enum class GattUuidKind { SERVICE, CHARACTERISTIC }

/**
 * Repository-evidence catalog for the UUIDs named in the Phase C brief.
 *
 * Sources:
 * - Reports/inspire3-gatt-map.md and Reports/inspire3-pairing-protocol-report.md
 *   (ABBAFD01-03, AC2F0145, 4EEE1C01-07 service/characteristic properties and bases).
 * - AC2F2745 uses the evidenced AC2F0045 base from FitbitGattUuids.kt/the protocol brief,
 *   but no repository capture/report documents its function or runtime properties. It stays
 *   EVIDENCE_LIMITED, unlabelled and investigational.
 */
object Inspire3GattUuidCatalog {
    const val SOURCE_GATT_MAP = "Reports/inspire3-gatt-map.md"
    const val SOURCE_PAIRING_REPORT = "Reports/inspire3-pairing-protocol-report.md"

    /** Services referenced by the brief. AC2F2745 has no evidenced base so it is not listed as a service. */
    val SERVICES: List<Inspire3GattUuidEntry> = listOf(
        service("ABBAFD00", Inspire3GattSpec.ABBAFD_BASE, "Device parameters/control service (reported)", SOURCE_GATT_MAP),
        service("AC2F0045", Inspire3GattSpec.AC2F_BASE, "GATT cache / GattDatabase confirmation service", SOURCE_GATT_MAP),
        service("4EEE1C00", Inspire3GattSpec.FOUR_EEE_BASE, "Unidentified proprietary service (possibly pairing, unconfirmed)", SOURCE_PAIRING_REPORT),
    )

    /**
     * Runtime property summary observed in repo reports, for display only as evidence summary.
     * Never used as a substitute for runtime properties decoded from discovery.
     */
    private val OBSERVED_PROPERTIES: Map<String, String> = mapOf(
        "ABBAFD01" to "READ+NOTIFY (18)",
        "ABBAFD02" to "READ+NOTIFY (18); read timed out",
        "ABBAFD03" to "READ (2); read timed out",
        "AC2F0145" to "READ (2); returns ephemeral pointer (observed AC2F2645...)",
        "4EEE1C01" to "WRITE+NOTIFY (48 reported; interpretation uncertain)",
        "4EEE1C02" to "READ+WRITE (12)",
        "4EEE1C03" to "READ (2); read timed out",
        "4EEE1C04" to "INDICATE (32)",
        "4EEE1C05" to "NOTIFY (16)",
        "4EEE1C06" to "READ+WRITE+NOTIFY (26); read timed out",
        "4EEE1C07" to "READ+WRITE+INDICATE (42); read timed out",
    )

    val CHARACTERISTICS: List<Inspire3GattUuidEntry> = listOf(
        char("ABBAFD01", Inspire3GattSpec.ABBAFD01, "ABBAFD00", Inspire3GattSpec.ABBAFD_BASE, "CurrentConnectionConfiguration (reported; read returned 27000000F401F70000)", SOURCE_PAIRING_REPORT),
        char("ABBAFD02", Inspire3GattSpec.ABBAFD02, "ABBAFD00", Inspire3GattSpec.ABBAFD_BASE, "CurrentConnectionStatus (reported)", SOURCE_PAIRING_REPORT),
        char("ABBAFD03", Inspire3GattSpec.ABBAFD03, "ABBAFD00", Inspire3GattSpec.ABBAFD_BASE, null, SOURCE_PAIRING_REPORT),
        char("AC2F0145", Inspire3GattSpec.AC2F0145, "AC2F0045", Inspire3GattSpec.AC2F_BASE, "Ephemeral GATT cache pointer (READ returns 16-byte UUID; observed AC2F2645...)", SOURCE_GATT_MAP),
        char(
            "AC2F2745", Inspire3GattSpec.AC2F2745, "AC2F0045", Inspire3GattSpec.AC2F_BASE, null,
            "Protocol brief (Phase C); AC2F0045 base from FitbitGattUuids.kt; function/properties unconfirmed",
            GattUuidEvidence.EVIDENCE_LIMITED,
        ),
        char("4EEE1C01", Inspire3GattSpec.FOUR_EEE_1C01, "4EEE1C00", Inspire3GattSpec.FOUR_EEE_BASE, null, SOURCE_PAIRING_REPORT, GattUuidEvidence.EVIDENCE_LIMITED),
        char("4EEE1C02", Inspire3GattSpec.FOUR_EEE_1C02, "4EEE1C00", Inspire3GattSpec.FOUR_EEE_BASE, null, SOURCE_PAIRING_REPORT, GattUuidEvidence.EVIDENCE_LIMITED),
        char("4EEE1C03", Inspire3GattSpec.FOUR_EEE_1C03, "4EEE1C00", Inspire3GattSpec.FOUR_EEE_BASE, null, SOURCE_PAIRING_REPORT, GattUuidEvidence.EVIDENCE_LIMITED),
        char("4EEE1C04", Inspire3GattSpec.FOUR_EEE_1C04, "4EEE1C00", Inspire3GattSpec.FOUR_EEE_BASE, null, SOURCE_PAIRING_REPORT, GattUuidEvidence.EVIDENCE_LIMITED),
        char("4EEE1C05", Inspire3GattSpec.FOUR_EEE_1C05, "4EEE1C00", Inspire3GattSpec.FOUR_EEE_BASE, null, SOURCE_PAIRING_REPORT, GattUuidEvidence.EVIDENCE_LIMITED),
        char("4EEE1C06", Inspire3GattSpec.FOUR_EEE_1C06, "4EEE1C00", Inspire3GattSpec.FOUR_EEE_BASE, null, SOURCE_PAIRING_REPORT, GattUuidEvidence.EVIDENCE_LIMITED),
        char("4EEE1C07", Inspire3GattSpec.FOUR_EEE_1C07, "4EEE1C00", Inspire3GattSpec.FOUR_EEE_BASE, null, SOURCE_PAIRING_REPORT, GattUuidEvidence.EVIDENCE_LIMITED),
    )

    private val byShort: Map<String, Inspire3GattUuidEntry> =
        (SERVICES + CHARACTERISTICS).associateBy { it.shortName.uppercase() }
    private val entriesByFullUuid: Map<String, Inspire3GattUuidEntry> =
        (SERVICES + CHARACTERISTICS).mapNotNull { entry -> entry.fullUuid?.let { it.uppercase() to entry } }.toMap()

    /**
     * Recognise a UUID by its 128-bit form (case-insensitive) or by a short 8-hex prefix.
     * Returns null for any UUID not in the catalog; callers must keep those unknown.
     */
    fun find(uuid: String): Inspire3GattUuidEntry? {
        val normalized = uuid.trim().uppercase()
        entriesByFullUuid[normalized]?.let { return it }
        // Short form is only a convenience for catalog lookups.
        if (normalized.length == 8) return byShort[normalized]
        return null
    }

    fun findByShortName(shortName: String): Inspire3GattUuidEntry? = byShort[shortName.trim().uppercase()]

    internal fun byFullUuidEntry(uuid: String): Inspire3GattUuidEntry? = entriesByFullUuid[uuid.trim().uppercase()]

    /** Evidence summary for a recognised characteristic, or null if not documented. */
    fun observedPropertiesSummary(entry: Inspire3GattUuidEntry): String? = OBSERVED_PROPERTIES[entry.shortName]

    private fun service(short: String, full: String, label: String?, source: String) = Inspire3GattUuidEntry(
        shortName = short,
        fullUuid = full.uppercase(),
        serviceShortName = short,
        serviceFullUuid = full.uppercase(),
        kind = GattUuidKind.SERVICE,
        evidence = GattUuidEvidence.EVIDENCED,
        label = label,
        evidenceSource = source,
    )

    private fun char(
        short: String,
        full: String?,
        serviceShort: String,
        serviceFull: String?,
        label: String?,
        source: String,
        evidence: GattUuidEvidence = GattUuidEvidence.EVIDENCED,
    ) = Inspire3GattUuidEntry(
        shortName = short,
        fullUuid = full?.uppercase(),
        serviceShortName = serviceShort,
        serviceFullUuid = serviceFull?.uppercase(),
        kind = GattUuidKind.CHARACTERISTIC,
        evidence = if (full == null) GattUuidEvidence.EVIDENCE_LIMITED else evidence,
        label = if (full != null && evidence == GattUuidEvidence.EVIDENCED) label else null,
        evidenceSource = source,
    )
}

/**
 * Classification of one characteristic in a discovery snapshot.
 *
 * [known] is true only for catalogued UUIDs with an evidenced 128-bit form and evidence-backed
 * function/properties; [evidenceLimited] is true for catalogued UUIDs whose full UUID base is
 * evidenced but whose function/properties remain investigational (label null). [runtimeProperties]
 * always come from the snapshot. [evidenceStatus] is UNKNOWN for evidence-limited entries and
 * null for truly unknown UUIDs (no finding exists).
 */
data class GattCharacteristicDiagnostic(
    val serviceUuid: String,
    val uuid: String,
    val runtimeProperties: Int,
    val propertyNames: List<String>,
    val propertyDescription: String,
    val unknownPropertyBits: Int,
    val permissions: Int,
    val descriptors: List<GattDescriptorInfo>,
    val known: Boolean,
    /** True when label/evidence fields are present. Kept separate from [known] so a known/label inconsistency is observable. */
    val evidenced: Boolean,
    val evidenceLimited: Boolean,
    val shortName: String?,
    val label: String?,
    val evidenceStatus: EvidenceConfidence?,
    val evidenceSource: String?,
    val observedPropertiesSummary: String?,
) {
    val cccdPresent: Boolean get() = descriptors.any { it.isCccd }
}

/** Structured result of classifying a full discovery snapshot. */
data class GattDiscoveryReport(
    val deviceName: String?,
    val characteristics: List<GattCharacteristicDiagnostic>,
    val unknownServices: List<String>,
    val services: List<GattServiceInfo>,
) {
    val recognisedCharacteristics: List<GattCharacteristicDiagnostic> get() = characteristics.filter { it.known || it.evidenceLimited }
    val unknownCharacteristics: List<GattCharacteristicDiagnostic> get() = characteristics.filter { !it.known && !it.evidenceLimited }
    val evidenceLimitedCharacteristics: List<GattCharacteristicDiagnostic> get() = characteristics.filter { it.evidenceLimited }

    fun findCharacteristic(fullUuid: String): GattCharacteristicDiagnostic? =
        characteristics.firstOrNull { it.uuid.equals(fullUuid, ignoreCase = true) }

    fun findCharacteristicByShortName(shortName: String): GattCharacteristicDiagnostic? {
        val entry = Inspire3GattUuidCatalog.findByShortName(shortName) ?: return null
        val full = entry.fullUuid ?: return null
        return findCharacteristic(full)
    }
}

/**
 * Hardware-independent analyzer. Pure function of the snapshot: it never performs I/O,
 * never writes, and never infers properties the platform did not report.
 */
object GattDiscoveryAnalyzer {

    fun analyze(snapshot: GattDatabaseSnapshot): GattDiscoveryReport {
        val characteristics = mutableListOf<GattCharacteristicDiagnostic>()
        val unknownServices = mutableListOf<String>()
        for (service in snapshot.services) {
            val serviceEntry = Inspire3GattUuidCatalog.find(service.uuid)
            if (serviceEntry == null || serviceEntry.kind != GattUuidKind.SERVICE) {
                unknownServices.add(service.uuid.uppercase())
            }
            for (ch in service.characteristics) {
                characteristics.add(classify(service.uuid, ch))
            }
        }
        return GattDiscoveryReport(
            deviceName = snapshot.deviceName,
            characteristics = characteristics,
            unknownServices = unknownServices,
            services = snapshot.services,
        )
    }

    fun classify(serviceUuid: String, characteristic: GattCharacteristicInfo): GattCharacteristicDiagnostic {
        val entry = Inspire3GattUuidCatalog.find(characteristic.uuid)
            ?.takeIf { it.kind == GattUuidKind.CHARACTERISTIC }
        val props = GattCharacteristicProperty.decode(characteristic.properties)
        // A characteristic is a known label holder only when its full UUID has evidenced function evidence.
        val evidenced: Inspire3GattUuidEntry? = entry?.takeIf { it.evidence == GattUuidEvidence.EVIDENCED }
        val known = evidenced != null
        val evidenceLimited = entry?.evidence == GattUuidEvidence.EVIDENCE_LIMITED
        return GattCharacteristicDiagnostic(
            serviceUuid = serviceUuid.uppercase(),
            uuid = characteristic.uuid.uppercase(),
            runtimeProperties = characteristic.properties,
            propertyNames = props.map { it.displayName },
            propertyDescription = GattCharacteristicProperty.describe(characteristic.properties),
            unknownPropertyBits = GattCharacteristicProperty.unknownBits(characteristic.properties),
            permissions = characteristic.permissions,
            descriptors = characteristic.descriptors,
            known = known,
            evidenced = evidenced != null,
            evidenceLimited = evidenceLimited,
            shortName = entry?.shortName,
            label = evidenced?.label,
            evidenceStatus = entry?.evidenceConfidence,
            evidenceSource = entry?.evidenceSource,
            observedPropertiesSummary = entry?.let { Inspire3GattUuidCatalog.observedPropertiesSummary(it) },
        )
    }
}
