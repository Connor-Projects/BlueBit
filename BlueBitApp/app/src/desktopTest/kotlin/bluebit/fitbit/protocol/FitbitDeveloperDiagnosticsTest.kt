package bluebit.fitbit.protocol

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FitbitDeveloperDiagnosticsTest {

    private val presenter = ProtocolDiagnosticsPresenter()
    private val inspire3 = ProtocolDiagnosticsContext(
        deviceName = "Inspire 3",
        deviceId = "AA:BB",
        model = DeviceModel.INSPIRE_3,
        firmwareVersion = null,
    )

    private fun storeWith204(): CoapObservationStore {
        var now = 1_000L
        val store = CoapObservationStore { now }
        now = 1_200L
        store.record(
            model = DeviceModel.INSPIRE_3,
            deviceId = "AA:BB",
            path = "/pair/display",
            method = CoapMethod.PUT,
            response = CoapResponseClassifier.classify(2, 4),
        )
        return store
    }

    @Test
    fun `layer mapping distinguishes CoAP auth payload resource and method`() {
        assertEquals(ProtocolLayer.COAP_AUTHENTICATION, presenter.layerForResponseCode("4.01"))
        assertEquals(ProtocolLayer.COAP_PAYLOAD, presenter.layerForResponseCode("4.08"))
        assertEquals(ProtocolLayer.COAP_RESOURCE, presenter.layerForResponseCode("4.04"))
        assertEquals(ProtocolLayer.COAP_METHOD, presenter.layerForResponseCode("4.05"))
        assertEquals(ProtocolLayer.COAP, presenter.layerForResponseCode("2.05"))
        assertEquals(ProtocolLayer.COAP, presenter.layerForResponseCode(null))
        assertEquals(ProtocolLayer.COAP, presenter.layerForResponseCode("garbage"))
    }

    @Test
    fun `transport failures map to their owning layer`() {
        val emptyStore = CoapObservationStore { 0L }

        val ble = ProtocolLayerDiagnostic(ProtocolLayer.BLE, "Connection failed")
        val gattlink = ProtocolLayerDiagnostic(ProtocolLayer.GATTLINK, "Initialisation failed")
        val goldenGate = ProtocolLayerDiagnostic(ProtocolLayer.GOLDENGATE, "Transport failure")
        val statuses = presenter.layerStatuses(
            context = inspire3,
            gattReport = null,
            bootstrap = emptyList(),
            store = emptyStore,
            lastCoapProbe = null,
            reported = listOf(ble, gattlink, goldenGate),
        )
        assertEquals("Connection failed", statuses.single { it.layer == ProtocolLayer.BLE }.detail)
        assertEquals("Initialisation failed", statuses.single { it.layer == ProtocolLayer.GATTLINK }.detail)
        assertEquals("Transport failure", statuses.single { it.layer == ProtocolLayer.GOLDENGATE }.detail)
        assertEquals(ProtocolDiagnosticsPresenter.STATUS_NOT_RECORDED, statuses.single { it.layer == ProtocolLayer.DTLS }.status)
        // Every layer is always listed.
        assertEquals(ProtocolLayer.entries.toSet(), statuses.map { it.layer }.toSet())
    }

    @Test
    fun `dtls probe failure attributes DTLS and coap failure attributes mapped layer`() {
        val store = CoapObservationStore { 0L }
        val dtlsFail = CoapProbeOutcome(false, false, false, null, 0, "timeout")
        val dtlsStatuses = presenter.layerStatuses(inspire3, null, emptyList(), store, dtlsFail)
        assertEquals("failed", dtlsStatuses.single { it.layer == ProtocolLayer.DTLS }.status)
        assertTrue(dtlsStatuses.single { it.layer == ProtocolLayer.DTLS }.detail!!.contains("timeout"))

        val coapFail = CoapProbeOutcome(true, true, false, "4.01", 0, "unauthorised")
        val coapStatuses = presenter.layerStatuses(inspire3, null, emptyList(), store, coapFail)
        assertEquals("failed", coapStatuses.single { it.layer == ProtocolLayer.COAP_AUTHENTICATION }.status)
        assertEquals("established", coapStatuses.single { it.layer == ProtocolLayer.DTLS }.status)
    }

    @Test
    fun `registry rows expose evidence state and last response per resource`() {
        val store = storeWith204()
        val rows = presenter.registryRows(inspire3, store)
        val paths = rows.map { it.path }
        assertTrue("/sync/response" in paths)
        assertTrue("/pair/display" in paths)
        // Inspire 3 never inherits Fitbit Air endpoints.
        assertFalse("/device/info" in paths)
        assertFalse("/md/606" in paths)

        val pair = rows.single { it.path == "/pair/display" }
        assertEquals(EvidenceConfidence.OBSERVED, pair.evidenceStatus)
        assertTrue(pair.lastResponseText!!.contains("2.04"))
        assertFalse(pair.requiresFurtherInvestigation)

        val sync = rows.single { it.path == "/sync/response" }
        assertTrue(sync.requiresFurtherInvestigation)
        assertTrue(sync.authRequired)
        assertTrue(sync.lastResponseText!!.contains("4.08"))

        val inbox = rows.single { it.path == "/app/inbox/status" }
        assertEquals("GET=ATTEMPTED_UNAUTHENTICATED(4.01)", inbox.methods.single())
        // No recorded observation and registry has a code -> registry's observed code shown.
        assertTrue(inbox.lastResponseText!!.contains("4.01"))
    }

    @Test
    fun `unknown model yields no registry rows and does not guess firmware`() {
        val ctx = ProtocolDiagnosticsContext.fromDeviceName("Mystery Band")
        assertNull(ctx.model)
        assertEquals("Unavailable", ctx.modelDisplay)
        assertEquals("Unavailable", ctx.firmwareDisplay)
        assertTrue(presenter.registryRows(ctx, CoapObservationStore { 0L }).isEmpty())
    }

    @Test
    fun `coap log lines keep original response code and layer`() {
        val store = CoapObservationStore { 5L }
        store.record(
            model = DeviceModel.INSPIRE_3,
            deviceId = "AA:BB",
            path = "sync/dump",
            method = CoapMethod.GET,
            response = CoapResponseClassifier.classify(2, 5),
            responseSizeBytes = 4096,
        )
        store.record(
            model = DeviceModel.INSPIRE_3,
            deviceId = "AA:BB",
            path = "/sync/response",
            method = CoapMethod.PUT,
            response = CoapResponseClassifier.classify(4, 8),
            error = "incomplete",
        )
        val lines = presenter.coapLogLines(store)
        assertEquals(2, lines.size)
        assertEquals("2.05", lines[0].originalResponseCode)
        assertEquals(ProtocolLayer.COAP, lines[0].layer)
        assertTrue(lines[0].text.contains("size=4096B"))
        assertEquals("4.08", lines[1].originalResponseCode)
        assertEquals(ProtocolLayer.COAP_PAYLOAD, lines[1].layer)
        assertTrue(lines[1].text.contains("PUT /sync/response"))
    }

    @Test
    fun `report shows unavailable firmware and never invents it`() {
        val text = ProtocolDiagnosticReportBuilder.build(
            context = inspire3,
            presenter = presenter,
            store = storeWith204(),
            gattReport = null,
        )
        assertTrue(text.startsWith(ProtocolDiagnosticReportBuilder.HEADER))
        assertTrue(text.contains("firmware=Unavailable"))
        assertTrue(text.contains("model=Inspire 3"))
        assertFalse(text.contains("firmware=1."))
        assertTrue(text.contains("[Protocol Layers]"))
        assertTrue(text.contains("CoAP authentication"))
        assertTrue(text.contains("[CoAP Resource Registry]"))
        assertTrue(text.contains("/sync/response"))
        assertTrue(text.contains("FURTHER INVESTIGATION REQUIRED"))
        assertTrue(text.contains("sync/response returned 4.08"))
        assertTrue(text.contains("does not prove authentication succeeded"))
        assertTrue(text.contains("[Bootstrap /sync/dump]"))
        assertTrue(text.contains("no bootstrap exchanges recorded"))
    }

    @Test
    fun `report with Air context selects firmware-aware battery endpoint`() {
        val air = ProtocolDiagnosticsContext(deviceName = "Fitbit Air", deviceId = "CC:DD", model = DeviceModel.AIR, firmwareVersion = "2.1")
        val text = ProtocolDiagnosticReportBuilder.build(air, presenter, CoapObservationStore { 0L }, null)
        assertTrue(text.contains("firmware=2.1"))
        assertTrue(text.contains("/device/info"))
        assertFalse(text.contains("air battery endpoint (firmware-aware)=/md/606"))
    }

    @Test
    fun `report includes gatt services with properties`() {
        val snapshot = GattDatabaseSnapshot(
            deviceName = "Inspire 3",
            services = listOf(
                GattServiceInfo(
                    uuid = "AC2F0045-8182-4BE5-91E0-2992E6B40EBB",
                    characteristics = listOf(
                        GattCharacteristicInfo(
                            uuid = "AC2F0145-8182-4BE5-91E0-2992E6B40EBB",
                            properties = GattPropertyBits.PROPERTY_READ or GattPropertyBits.PROPERTY_WRITE,
                        ),
                        GattCharacteristicInfo(
                            uuid = "12345678-0000-0000-0000-000000000000",
                            properties = GattPropertyBits.PROPERTY_NOTIFY,
                        ),
                    ),
                ),
            ),
        )
        val report = GattDiscoveryAnalyzer.analyze(snapshot)
        val text = ProtocolDiagnosticReportBuilder.build(inspire3, presenter, CoapObservationStore { 0L }, report)
        assertTrue(text.contains("service AC2F0045-8182-4BE5-91E0-2992E6B40EBB type=PRIMARY"))
        assertTrue(text.contains("characteristic AC2F0145-8182-4BE5-91E0-2992E6B40EBB (AC2F0145) properties=READ, WRITE"))
        assertTrue(text.contains("12345678-0000-0000-0000-000000000000 (unknown) properties=NOTIFY"))
    }

    @Test
    fun `bootstrap report contains size counter signatures repeat diff and no raw bytes`() = runBlocking {
        val body = ByteArray(64) { 0x41 }
        var clock = 100L
        val transport = BootstrapTransport { _, _, onRequestSent ->
            onRequestSent(clock)
            clock += 50
            BootstrapRawResponse(
                responseClass = 2,
                detail = 5,
                body = body.copyOf(),
                headers = mapOf("Content-Type" to "application/octet-stream", "X-Secret" to "hunter2secret"),
                coapMetadata = mapOf("counter" to "7", "messageid" to "123"),
                responseTimestampMs = clock,
            )
        }
        val store = CoapObservationStore { clock }
        val session = BootstrapDiagnosticSession(transport, store, { clock }, DeviceModel.INSPIRE_3, "AA:BB", firmwareVersion = null)
        session.inspect(times = 2)

        val text = ProtocolDiagnosticReportBuilder.build(
            context = inspire3,
            presenter = presenter,
            store = store,
            gattReport = null,
            bootstrapSession = session,
        )
        assertTrue(text.contains("#1 GET /sync/dump code=2.05"))
        assertTrue(text.contains("size=64"))
        assertTrue(text.contains("counter=7"))
        assertTrue(text.contains("sha256="))
        assertTrue(text.contains("diff #1:"))
        assertFalse(text.contains("hunter2secret"))
        assertFalse(text.contains("A".repeat(40)))
    }

    @Test
    fun `report and log export redact secrets tokens credentials and long opaque payloads`() {
        val ctx = ProtocolDiagnosticsContext(
            deviceName = "Inspire 3 token=abc123secret",
            deviceId = "AA:BB",
            model = DeviceModel.INSPIRE_3,
            firmwareVersion = null,
        )
        val store = CoapObservationStore { 0L }
        store.record(
            model = DeviceModel.INSPIRE_3,
            deviceId = "AA:BB",
            path = "/pair/display",
            method = CoapMethod.PUT,
            response = CoapResponseClassifier.classify(2, 4),
            coapMetadata = mapOf("Authorization" to "Bearer supersecrettoken", "privateKey" to "MIIEvQIBADANBgkqhkiG9w0BAQEFAASC"),
            error = "session_secret=topsecret",
        )
        val text = ProtocolDiagnosticReportBuilder.build(ctx, presenter, store, null)
        assertFalse(text.contains("abc123secret"))
        assertFalse(text.contains("supersecrettoken"))
        assertFalse(text.contains("MIIEvQIBADANBgkqhkiG9w0BAQEFAASC"))
        assertFalse(text.contains("topsecret"))

        val raw = listOf(
            "PUT /sync/response?psk=abcdef&token=qqqq -> FAILED",
            "bearer AAAAAAAAAAAAAAAAAAAAAA",
            "payload DSNG+" + "QUJD".repeat(12),
            "Authorization: Bearer zzzzzzzzzzzzzzz",
            "password=hunter2",
        ).joinToString("\n")
        val redacted = ProtocolDiagnosticReportBuilder.redactLogExport(raw)
        assertFalse(redacted.contains("abcdef"))
        assertFalse(redacted.contains("qqqq"))
        assertFalse(redacted.contains("AAAAAAAAAAAAAAAAAAAAAA"))
        assertFalse(redacted.contains("QUJDQUJDQUJD"))
        assertFalse(redacted.contains("zzzzzzzzzzzzzzz"))
        assertFalse(redacted.contains("hunter2"))
        assertTrue(redacted.contains("PUT /sync/response"))
    }
}
