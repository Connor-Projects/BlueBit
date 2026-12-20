package bluebit.fitbit.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelEndpointsTest {

    @Test
    fun `air endpoint selection is firmware-aware with older fallback`() {
        assertEquals("/md/606", ModelEndpointSets.selectAirBatteryEndpoint("1.0.0").path)
        assertEquals("/md/606", ModelEndpointSets.selectAirBatteryEndpoint(null).path)
        assertEquals("/md/606", ModelEndpointSets.selectAirBatteryEndpoint("").path)
        assertEquals("/md/606", ModelEndpointSets.selectAirBatteryEndpoint("unknown").path)
        assertEquals("/md/606", ModelEndpointSets.selectAirBatteryEndpoint("0.9.7").path)
        assertEquals("/device/info", ModelEndpointSets.selectAirBatteryEndpoint("2.0.0").path)
        assertEquals("/device/info", ModelEndpointSets.selectAirBatteryEndpoint("2.10.1").path)
        assertEquals("/md/606", ModelEndpointSets.selectAirBatteryEndpoint("1.99.99").path)
        assertEquals("/md/606", ModelEndpointSets.selectAirBatteryEndpoint("garbage-2").path)
    }

    @Test
    fun `air and inspire 3 endpoint sets are separate`() {
        val airPaths = ModelEndpointSets.forModel(DeviceModel.AIR).map { it.path }.toSet()
        assertEquals(setOf("/md/606", "/device/info"), airPaths)
        assertTrue(ModelEndpointSets.isEndpointFor(DeviceModel.AIR, "/md/606"))
        assertTrue(ModelEndpointSets.isEndpointFor(DeviceModel.AIR, "/device/info"))

        val inspirePaths = ModelEndpointSets.forModel(DeviceModel.INSPIRE_3).map { it.path }.toSet()
        assertFalse(inspirePaths.contains("/md/606"))
        assertFalse(ModelEndpointSets.isEndpointFor(DeviceModel.INSPIRE_3, "/device/info"))
        assertFalse(ModelEndpointSets.isEndpointFor(DeviceModel.INSPIRE_3, "/md/606"))
        assertTrue(ModelEndpointSets.isEndpointFor(DeviceModel.INSPIRE_3, "/sync/dump"))
        assertTrue(ModelEndpointSets.isEndpointFor(DeviceModel.INSPIRE_3, "/sync/response"))
    }

    @Test
    fun `inspire 3 endpoints are Observed and evidence-attached`() {
        val endpoints = ModelEndpointSets.forModel(DeviceModel.INSPIRE_3)
        assertTrue(endpoints.isNotEmpty())
        for (endpoint in endpoints) {
            assertEquals(EvidenceConfidence.OBSERVED, endpoint.evidence.confidence, endpoint.path)
            assertEquals(DeviceModel.INSPIRE_3.wireName, endpoint.evidence.deviceModel)
            assertTrue(endpoint.evidence.source.contains("Inspire 3"))
        }
    }

    @Test
    fun `device model parses advertised names and rejects unknown`() {
        assertEquals(DeviceModel.INSPIRE_3, DeviceModel.fromDeviceName("Fitbit Inspire 3"))
        assertEquals(DeviceModel.INSPIRE_3, DeviceModel.fromDeviceName("Fitbit Inspire 3"))
        assertEquals(DeviceModel.AIR, DeviceModel.fromDeviceName("Fitbit Air"))
        assertEquals(null, DeviceModel.fromDeviceName("FitCloud P6"))
        assertEquals(null, DeviceModel.fromDeviceName(null))
    }
}
