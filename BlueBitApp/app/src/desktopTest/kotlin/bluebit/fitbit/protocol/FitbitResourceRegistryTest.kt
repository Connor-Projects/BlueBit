package bluebit.fitbit.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FitbitResourceRegistryTest {

    private val registry = FitbitResourceRegistry.DEFAULT

    @Test
    fun `seed observations carry every required metadata field`() {
        val expected = mapOf(
            "/sync/response" to Pair(CoapMethod.PUT, "4.08"),
            "/app/inbox/status" to Pair(CoapMethod.GET, "4.01"),
            "/sb/delete-records" to Pair(CoapMethod.POST, "4.01"),
            "/pair/display" to Pair(CoapMethod.PUT, "2.04"),
            "/sync/dump" to Pair(CoapMethod.GET, "2.05"),
            "/bond/control" to Pair(CoapMethod.PUT, "4.01"),
        )
        for ((path, methodAndCode) in expected) {
            val result = registry.lookup(DeviceModel.INSPIRE_3, path)
            val found = assertIs<ResourceLookupResult.Found>(result)
            val resource = found.resource
            assertEquals(path, resource.path)
            assertEquals(DeviceModel.INSPIRE_3, resource.model)
            assertEquals(methodAndCode.first, resource.methods.single().method)
            assertTrue(resource.methods.single().supported)
            assertEquals(methodAndCode.second, resource.lastObservedResponseCode)
            assertNotNull(resource.firmwareTestedRange)
            assertNotNull(resource.expectedPayloadFormat.type)
            assertTrue(resource.expectedPayloadFormat.description.isNotBlank())
            assertTrue(resource.payloadCompleteness.requirement.isNotBlank())
            assertFalse(resource.evidence.source.isBlank())
            assertFalse(resource.evidence.testConditions.isBlank())
            assertTrue(resource.evidence.deviceModel.contains("Inspire 3"))
            assertEquals(resource.evidenceStatus, resource.evidence.confidence)
        }
    }

    @Test
    fun `single-report observations are Observed not Confirmed`() {
        for (resource in registry.resourcesFor(DeviceModel.INSPIRE_3)) {
            assertEquals(EvidenceConfidence.OBSERVED, resource.evidenceStatus, resource.path)
            assertFalse(resource.confirmed, resource.path)
            assertFalse(resource.evidence.confidence.isConfirmed)
        }
        assertTrue(registry.resourcesFor(DeviceModel.INSPIRE_3).all { it.evidence.confidence == EvidenceConfidence.OBSERVED })
    }

    @Test
    fun `registries are model-scoped and Inspire 3 does not inherit Air`() {
        assertIs<ResourceLookupResult.UnknownResource>(registry.lookup(DeviceModel.INSPIRE_3, "/md/606"))
        val deviceInfo = registry.lookup(DeviceModel.INSPIRE_3, "/device/info")
        assertIs<ResourceLookupResult.UnknownResource>(deviceInfo)
        assertTrue(deviceInfo.note.contains("not proof"))

        assertIs<ResourceLookupResult.Found>(registry.lookup(DeviceModel.AIR, "/md/606"))
        assertIs<ResourceLookupResult.Found>(registry.lookup(DeviceModel.AIR, "/device/info"))
        assertIs<ResourceLookupResult.UnknownResource>(registry.lookup(DeviceModel.AIR, "/sync/dump"))

        assertTrue(registry.resourcesFor(DeviceModel.AIR).all { it.model == DeviceModel.AIR })
        assertTrue(registry.resourcesFor(DeviceModel.INSPIRE_3).all { it.model == DeviceModel.INSPIRE_3 })
    }

    @Test
    fun `unknown resource is explicit and has no invented support`() {
        val result = registry.lookup(DeviceModel.INSPIRE_3, "no/such/resource", method = CoapMethod.GET)
        val unknown = assertIs<ResourceLookupResult.UnknownResource>(result)
        assertEquals("/no/such/resource", unknown.path)
        assertEquals(CoapMethod.GET, unknown.requestedMethod)
        assertEquals(DeviceModel.INSPIRE_3, unknown.model)
        assertNull(registry.methodFor(DeviceModel.INSPIRE_3, "/no/such/resource", CoapMethod.GET))
    }

    @Test
    fun `leading slash and missing slash both normalize`() {
        val withSlash = registry.lookup(DeviceModel.INSPIRE_3, "/sync/dump")
        val withoutSlash = registry.lookup(DeviceModel.INSPIRE_3, "sync/dump")
        assertIs<ResourceLookupResult.Found>(withSlash)
        assertIs<ResourceLookupResult.Found>(withoutSlash)
        assertEquals("/sync/dump", withoutSlash.resource.path)
    }

    @Test
    fun `authentication-required resources are flagged and attempted-but-unauthenticated kept distinct`() {
        val inbox = assertIs<ResourceLookupResult.Found>(registry.lookup(DeviceModel.INSPIRE_3, "/app/inbox/status")).resource
        assertTrue(inbox.authRequired)
        assertEquals(listOf(CoapMethod.GET), inbox.attemptedButUnauthenticatedMethods)
        assertTrue(inbox.confirmedMethods.isEmpty())

        val bond = assertIs<ResourceLookupResult.Found>(registry.lookup(DeviceModel.INSPIRE_3, "/bond/control")).resource
        assertTrue(bond.authRequired)
        assertEquals(listOf(CoapMethod.PUT), bond.attemptedButUnauthenticatedMethods)

        val deleteRecords = assertIs<ResourceLookupResult.Found>(registry.lookup(DeviceModel.INSPIRE_3, "/sb/delete-records")).resource
        assertEquals(listOf(CoapMethod.POST), deleteRecords.attemptedButUnauthenticatedMethods)
    }

    @Test
    fun `incomplete payload resource is marked and remains unresolved`() {
        val syncResponse = assertIs<ResourceLookupResult.Found>(registry.lookup(DeviceModel.INSPIRE_3, "/sync/response")).resource
        assertEquals(listOf(CoapMethod.PUT), syncResponse.incompletePayloadMethods)
        assertTrue(syncResponse.requiresFurtherInvestigation)
        assertFalse(syncResponse.payloadCompleteness.completeForCurrentEvidence)
        assertTrue(syncResponse.notes.contains("requires investigation"))
        assertTrue(syncResponse.confirmedMethods.isEmpty())
    }

    @Test
    fun `untested methods are distinct from attempted methods`() {
        val air = assertIs<ResourceLookupResult.Found>(registry.lookup(DeviceModel.AIR, "/md/606")).resource
        assertEquals(listOf(CoapMethod.GET), air.untestedMethods)
        assertTrue(air.attemptedButUnauthenticatedMethods.isEmpty())
        assertTrue(air.incompletePayloadMethods.isEmpty())
        assertTrue(air.confirmedMethods.isEmpty())
    }

    @Test
    fun `firmware-aware lookup prefers exact firmware entry`() {
        val record = EvidenceRecord(EvidenceConfidence.OBSERVED, "test", "Inspire 3", firmwareVersion = "1.2.3", testConditions = "test")
        fun entry(version: String?) = CoapResource(
            path = "/fw/test",
            model = DeviceModel.INSPIRE_3,
            firmwareVersion = version,
            firmwareTestedRange = null,
            methods = listOf(CoapMethodDefinition(CoapMethod.GET, true, MethodState.UNTESTED, null, record)),
            authRequired = false,
            expectedPayloadFormat = PayloadFormat("none", "none"),
            payloadCompleteness = PayloadCompleteness("none", true),
            evidenceStatus = EvidenceConfidence.OBSERVED,
            existence = ResourceExistence.KNOWN,
            evidence = record,
            notes = "",
        )
        val custom = FitbitResourceRegistry(listOf(entry(null), entry("1.2.3")))
        val exact = assertIs<ResourceLookupResult.Found>(custom.lookup(DeviceModel.INSPIRE_3, "/fw/test", firmwareVersion = "1.2.3"))
        assertEquals("1.2.3", exact.resource.firmwareVersion)
        val fallback = assertIs<ResourceLookupResult.Found>(custom.lookup(DeviceModel.INSPIRE_3, "/fw/test", firmwareVersion = "9.9.9"))
        assertNull(fallback.resource.firmwareVersion)
        val generic = assertIs<ResourceLookupResult.Found>(custom.lookup(DeviceModel.INSPIRE_3, "/fw/test"))
        assertNull(generic.resource.firmwareVersion)
    }
}
