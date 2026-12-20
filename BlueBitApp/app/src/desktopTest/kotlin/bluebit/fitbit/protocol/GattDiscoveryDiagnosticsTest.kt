package bluebit.fitbit.protocol

import bluebit.fitbit.FitbitGattUuids
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GattDiscoveryDiagnosticsTest {

    private val expected: Map<String, Pair<String, String>> = mapOf(
        "ABBAFD01" to ("ABBAFD01-E56A-484C-B832-8B17CF6CBFE8" to "ABBAFD00-E56A-484C-B832-8B17CF6CBFE8"),
        "ABBAFD02" to ("ABBAFD02-E56A-484C-B832-8B17CF6CBFE8" to "ABBAFD00-E56A-484C-B832-8B17CF6CBFE8"),
        "ABBAFD03" to ("ABBAFD03-E56A-484C-B832-8B17CF6CBFE8" to "ABBAFD00-E56A-484C-B832-8B17CF6CBFE8"),
        "AC2F0145" to ("AC2F0145-8182-4BE5-91E0-2992E6B40EBB" to "AC2F0045-8182-4BE5-91E0-2992E6B40EBB"),
        "AC2F2745" to ("AC2F2745-8182-4BE5-91E0-2992E6B40EBB" to "AC2F0045-8182-4BE5-91E0-2992E6B40EBB"),
        "4EEE1C01" to ("4EEE1C01-4133-479B-8663-02C84BDC14BE" to "4EEE1C00-4133-479B-8663-02C84BDC14BE"),
        "4EEE1C02" to ("4EEE1C02-4133-479B-8663-02C84BDC14BE" to "4EEE1C00-4133-479B-8663-02C84BDC14BE"),
        "4EEE1C03" to ("4EEE1C03-4133-479B-8663-02C84BDC14BE" to "4EEE1C00-4133-479B-8663-02C84BDC14BE"),
        "4EEE1C04" to ("4EEE1C04-4133-479B-8663-02C84BDC14BE" to "4EEE1C00-4133-479B-8663-02C84BDC14BE"),
        "4EEE1C05" to ("4EEE1C05-4133-479B-8663-02C84BDC14BE" to "4EEE1C00-4133-479B-8663-02C84BDC14BE"),
        "4EEE1C06" to ("4EEE1C06-4133-479B-8663-02C84BDC14BE" to "4EEE1C00-4133-479B-8663-02C84BDC14BE"),
        "4EEE1C07" to ("4EEE1C07-4133-479B-8663-02C84BDC14BE" to "4EEE1C00-4133-479B-8663-02C84BDC14BE"),
    )

    @Test
    fun `all requested UUIDs have the correct full form, service and evidence`() {
        assertEquals(12, expected.size)
        for ((short, pair) in expected) {
            val (full, service) = pair
            val entry = Inspire3GattUuidCatalog.find(full)
            assertNotNull(entry, short)
            assertEquals(short, entry.shortName)
            assertEquals(GattUuidKind.CHARACTERISTIC, entry.kind)
            assertEquals(service, entry.serviceFullUuid)
            assertEquals(full, entry.fullUuid)
            assertEquals(entry, Inspire3GattUuidCatalog.find(short))
            assertEquals(entry, Inspire3GattUuidCatalog.find(full.lowercase()))
            if (short == "AC2F2745" || short.startsWith("4EEE")) {
                assertEquals(GattUuidEvidence.EVIDENCE_LIMITED, entry.evidence)
                assertEquals(EvidenceConfidence.UNKNOWN, entry.evidenceConfidence)
                assertFalse(entry.isKnown)
                assertNull(entry.label)
            } else {
                assertEquals(GattUuidEvidence.EVIDENCED, entry.evidence)
                assertEquals(EvidenceConfidence.OBSERVED, entry.evidenceConfidence)
                assertTrue(entry.isKnown)
            }
        }
    }

    @Test
    fun `AC2F2745 uses the AC2F0045 base and stays investigational`() {
        val entry = Inspire3GattUuidCatalog.findByShortName("AC2F2745")
        assertNotNull(entry)
        assertEquals("AC2F2745-8182-4BE5-91E0-2992E6B40EBB", entry.fullUuid)
        assertEquals("AC2F0045-8182-4BE5-91E0-2992E6B40EBB", entry.serviceFullUuid)
        assertEquals(GattUuidEvidence.EVIDENCE_LIMITED, entry.evidence)
        assertEquals(EvidenceConfidence.UNKNOWN, entry.evidenceConfidence)
        assertFalse(entry.isKnown)
        assertNull(entry.label)
        assertNull(Inspire3GattUuidCatalog.observedPropertiesSummary(entry))
        assertEquals(entry, Inspire3GattUuidCatalog.find("AC2F2745"))
        assertNull(Inspire3GattUuidCatalog.find("AC2F2745-0000-0000-0000-000000000000"))
        assertNull(Inspire3GattUuidCatalog.find("AC2F2745-8182-4BE5-91E0-2992E6B40EBB-extra"))
        assertFalse(Inspire3GattUuidCatalog.SERVICES.any { it.shortName == "AC2F2745" })
    }

    private fun discover(vararg services: GattServiceInfo) =
        GattDiscoveryAnalyzer.analyze(GattDatabaseSnapshot("Fitbit Inspire 3", services.toList()))

    @Test
    fun `runtime properties decode read and notify for ABBAFD01`() {
        val report = discover(
            GattServiceInfo(
                Inspire3GattSpec.ABBAFD_BASE,
                characteristics = listOf(
                    GattCharacteristicInfo(
                        Inspire3GattSpec.ABBAFD01,
                        properties = 0x12, // READ | NOTIFY
                        permissions = 0x01,
                        descriptors = listOf(GattDescriptorInfo(Inspire3GattSpec.CCCD_UUID, 0x11)),
                    ),
                ),
            ),
        )
        val ch = report.findCharacteristicByShortName("ABBAFD01")
        assertNotNull(ch)
        assertEquals(listOf("READ", "NOTIFY"), ch.propertyNames)
        assertEquals("READ, NOTIFY", ch.propertyDescription)
        assertEquals(0, ch.unknownPropertyBits)
        assertTrue(ch.known)
        assertFalse(ch.evidenceLimited)
        assertEquals(EvidenceConfidence.OBSERVED, ch.evidenceStatus)
        assertEquals(Inspire3GattUuidCatalog.SOURCE_PAIRING_REPORT, ch.evidenceSource)
        assertEquals("CurrentConnectionConfiguration (reported; read returned 27000000F401F70000)", ch.label)
        assertTrue(ch.cccdPresent)
        assertEquals(listOf("READ", "WRITE"), ch.descriptors.single().permissionNames)
    }

    @Test
    fun `property decoding covers every Android property bit and reports unknown bits`() {
        val all = 0xFF
        assertEquals(
            listOf("BROADCAST", "READ", "WRITE_NO_RESPONSE", "WRITE", "NOTIFY", "INDICATE", "SIGNED_WRITE", "EXTENDED_PROPS"),
            GattCharacteristicProperty.decode(all).map { it.displayName },
        )
        assertEquals(
            "BROADCAST, READ, WRITE_NO_RESPONSE, WRITE, NOTIFY, INDICATE, SIGNED_WRITE, EXTENDED_PROPS",
            GattCharacteristicProperty.describe(all),
        )
        assertEquals("NONE(0x0)", GattCharacteristicProperty.describe(0))
        assertEquals("READ, INDICATE", GattCharacteristicProperty.describe(0x22))
        assertEquals(0x100, GattCharacteristicProperty.unknownBits(0x100 or 0x02))
        // Reported 4EEE1C01 mask 48 = NOTIFY|INDICATE; 0x08 is WRITE, not READ.
        assertEquals(listOf("NOTIFY", "INDICATE"), GattCharacteristicProperty.decode(48).map { it.displayName })
        assertFalse(48 and GattPropertyBits.PROPERTY_READ != 0)
        assertEquals(
            "READ, READ_ENCRYPTED, READ_ENCRYPTED_MITM, WRITE, WRITE_ENCRYPTED, WRITE_ENCRYPTED_MITM, WRITE_SIGNED, WRITE_SIGNED_MITM",
            GattPermissionBits.describe(0x1FF),
        )
        assertEquals(GattServiceType.PRIMARY, GattServiceInfo("x", 0).serviceType)
        assertEquals(GattServiceType.SECONDARY, GattServiceInfo("x", 1).serviceType)
        assertEquals(GattServiceType.UNKNOWN, GattServiceInfo("x", 7).serviceType)
    }

    @Test
    fun `4EEE characteristics keep unknown labels and echo only runtime properties`() {
        val props = listOf(0x30, 0x0A, 0x02, 0x20, 0x10, 0x1A, 0x2A)
        val report = discover(
            GattServiceInfo(
                Inspire3GattSpec.FOUR_EEE_BASE,
                characteristics = Inspire3GattSpec.FULL_UUIDS.filter { it.startsWith("4EEE") }.mapIndexed { i, uuid ->
                    GattCharacteristicInfo(uuid, properties = props[i], descriptors = listOf(GattDescriptorInfo(Inspire3GattSpec.CCCD_UUID, 0x11)))
                },
            ),
        )
        assertEquals(7, report.recognisedCharacteristics.size)
        assertEquals(7, report.evidenceLimitedCharacteristics.size)
        assertTrue(report.unknownCharacteristics.isEmpty())
        val byShort = report.characteristics.associateBy { it.shortName }
        assertEquals(listOf("NOTIFY", "INDICATE"), byShort.getValue("4EEE1C01").propertyNames)
        assertFalse(byShort.getValue("4EEE1C01").known)
        assertTrue(byShort.getValue("4EEE1C01").evidenceLimited)
        assertEquals(listOf("READ", "WRITE"), byShort.getValue("4EEE1C02").propertyNames)
        assertEquals(listOf("INDICATE"), byShort.getValue("4EEE1C04").propertyNames)
        assertEquals(listOf("NOTIFY"), byShort.getValue("4EEE1C05").propertyNames)
        assertEquals(listOf("READ", "WRITE", "NOTIFY"), byShort.getValue("4EEE1C06").propertyNames)
        assertEquals(listOf("READ", "WRITE", "INDICATE"), byShort.getValue("4EEE1C07").propertyNames)
        for (ch in report.evidenceLimitedCharacteristics) {
            assertNull(ch.label, ch.shortName)
            assertEquals(EvidenceConfidence.UNKNOWN, ch.evidenceStatus, ch.shortName)
            assertEquals(Inspire3GattUuidCatalog.SOURCE_PAIRING_REPORT, ch.evidenceSource, ch.shortName)
            assertNotNull(ch.observedPropertiesSummary, ch.shortName)
            assertTrue(ch.cccdPresent)
            assertTrue(!ch.evidenced)
        }
        assertTrue(byShort.getValue("4EEE1C01").observedPropertiesSummary!!.contains("48 reported"))
        assertTrue(report.unknownServices.isEmpty())
        val service = Inspire3GattUuidCatalog.find(Inspire3GattSpec.FOUR_EEE_BASE)
        assertNotNull(service)
        assertEquals(GattUuidKind.SERVICE, service.kind)
        assertTrue(service.label!!.contains("unconfirmed"))
    }

    @Test
    fun `AC2F characteristics use runtime properties and 2745 stays limited`() {
        val report = discover(
            GattServiceInfo(
                Inspire3GattSpec.AC2F_BASE,
                characteristics = listOf(
                    GattCharacteristicInfo(Inspire3GattSpec.AC2F0145, properties = 0x02),
                    GattCharacteristicInfo("AC2F2745-8182-4BE5-91E0-2992E6B40EBB", properties = 0x0A),
                ),
            ),
        )
        val pointer = report.findCharacteristicByShortName("AC2F0145")
        assertNotNull(pointer)
        assertTrue(pointer.known)
        assertEquals(listOf("READ"), pointer.propertyNames)
        assertEquals("Ephemeral GATT cache pointer (READ returns 16-byte UUID; observed AC2F2645...)", pointer.label)

        val limited = report.findCharacteristicByShortName("AC2F2745")
        assertNotNull(limited)
        assertFalse(limited.known)
        assertTrue(limited.evidenceLimited)
        assertEquals("AC2F2745", limited.shortName)
        assertFalse(limited.evidenced)
        assertNull(limited.label)
        assertEquals(EvidenceConfidence.UNKNOWN, limited.evidenceStatus)
        assertNull(limited.observedPropertiesSummary)
        assertEquals(listOf("READ", "WRITE"), limited.propertyNames)
        assertEquals(limited, report.findCharacteristic("AC2F2745-8182-4BE5-91E0-2992E6B40EBB"))
    }

    @Test
    fun `every requested full UUID is recognised in discovery with runtime properties`() {
        val byService = expected.entries.groupBy({ it.value.second }, { it.value.first })
        val services = byService.map { (service, uuids) ->
            GattServiceInfo(service, characteristics = uuids.map { GattCharacteristicInfo(it, properties = 0x02) })
        }
        val report = discover(*services.toTypedArray())
        assertEquals(12, report.recognisedCharacteristics.size)
        assertTrue(report.unknownCharacteristics.isEmpty())
        for ((full, _) in expected.values) {
            val ch = report.findCharacteristic(full)
            assertNotNull(ch, full)
            assertEquals(listOf("READ"), ch.propertyNames)
        }
    }

    @Test
    fun `unknown characteristics and services are preserved as unknown`() {
        val other = "12345678-0000-1000-8000-00805F9B34FB"
        val report = discover(
            GattServiceInfo(other, characteristics = listOf(GattCharacteristicInfo(other, properties = 0x06))),
            GattServiceInfo(Inspire3GattSpec.ABBAFD_BASE, characteristics = listOf(GattCharacteristicInfo(other, properties = 0x100))),
        )
        // ABBAFD00 is catalogued; the unrelated service UUID is the only unknown service.
        assertEquals(listOf(other), report.unknownServices)
        assertEquals(2, report.unknownCharacteristics.size)
        val ch = report.unknownCharacteristics.first()
        assertFalse(ch.known)
        assertFalse(ch.evidenceLimited)
        assertNull(ch.shortName)
        assertNull(ch.label)
        assertNull(ch.evidenceStatus)
        assertNull(ch.evidenceSource)
        assertNull(ch.observedPropertiesSummary)
        assertEquals("READ, WRITE_NO_RESPONSE", GattCharacteristicProperty.describe(0x06))
        assertEquals(0x100, report.unknownCharacteristics.last().unknownPropertyBits)
        assertTrue(report.recognisedCharacteristics.isEmpty())
    }

    @Test
    fun `FitbitGattUuids exposes every requested full UUID`() {
        assertEquals(Inspire3GattSpec.ABBAFD_BASE, FitbitGattUuids.DEVICE_PARAMETERS_SERVICE_UUID)
        assertEquals("ABBAFD01-E56A-484C-B832-8B17CF6CBFE8", FitbitGattUuids.DEVICE_PARAMETERS_CHARACTERISTIC_01_UUID)
        assertEquals("ABBAFD02-E56A-484C-B832-8B17CF6CBFE8", FitbitGattUuids.DEVICE_PARAMETERS_CHARACTERISTIC_02_UUID)
        assertEquals("ABBAFD03-E56A-484C-B832-8B17CF6CBFE8", FitbitGattUuids.DEVICE_PARAMETERS_CHARACTERISTIC_03_UUID)
        assertEquals("AC2F0145-8182-4BE5-91E0-2992E6B40EBB", FitbitGattUuids.EPHEMERAL_CHARACTERISTIC_POINTER_UUID)
        assertEquals("AC2F0045-8182-4BE5-91E0-2992E6B40EBB", FitbitGattUuids.GATT_CACHE_SERVICE_UUID)
        assertEquals("AC2F2745-8182-4BE5-91E0-2992E6B40EBB", FitbitGattUuids.AC2F2745_UUID)
        assertEquals("4EEE1C00-4133-479B-8663-02C84BDC14BE", FitbitGattUuids.UNIDENTIFIED_PROPRIETARY_SERVICE_UUID)
        assertEquals(listOf("4EEE1C01-4133-479B-8663-02C84BDC14BE", "4EEE1C02-4133-479B-8663-02C84BDC14BE", "4EEE1C03-4133-479B-8663-02C84BDC14BE", "4EEE1C04-4133-479B-8663-02C84BDC14BE", "4EEE1C05-4133-479B-8663-02C84BDC14BE", "4EEE1C06-4133-479B-8663-02C84BDC14BE", "4EEE1C07-4133-479B-8663-02C84BDC14BE"), listOf(FitbitGattUuids.UNIDENTIFIED_PROPRIETARY_CHARACTERISTIC_01_UUID, FitbitGattUuids.UNIDENTIFIED_PROPRIETARY_CHARACTERISTIC_02_UUID, FitbitGattUuids.UNIDENTIFIED_PROPRIETARY_CHARACTERISTIC_03_UUID, FitbitGattUuids.UNIDENTIFIED_PROPRIETARY_CHARACTERISTIC_04_UUID, FitbitGattUuids.UNIDENTIFIED_PROPRIETARY_CHARACTERISTIC_05_UUID, FitbitGattUuids.UNIDENTIFIED_PROPRIETARY_CHARACTERISTIC_06_UUID, FitbitGattUuids.UNIDENTIFIED_PROPRIETARY_CHARACTERISTIC_07_UUID))
        assertEquals(Inspire3GattSpec.SHORT_PREFIXES.toSet(), Inspire3GattUuidCatalog.CHARACTERISTICS.map { it.shortName }.toSet())
    }

    @Test
    fun `evidence notes state the AC2F write and 4EEE limitations without confirming them`() {
        val notes = Inspire3GattNotes.NOTES.associateBy { it.topic }
        assertEquals(EvidenceConfidence.HYPOTHESIS, notes.getValue("AC2F 0x00 write effect").confidence)
        assertEquals(EvidenceConfidence.UNKNOWN, notes.getValue("AC2F2745").confidence)
        assertEquals(EvidenceConfidence.UNKNOWN, notes.getValue("4EEE1C00 service").confidence)
        assertEquals(EvidenceConfidence.UNKNOWN, notes.getValue("4EEE1C01 property 48").confidence)
        assertTrue(Inspire3GattNotes.NOTES.none { it.confidence.isConfirmed })
    }
}
