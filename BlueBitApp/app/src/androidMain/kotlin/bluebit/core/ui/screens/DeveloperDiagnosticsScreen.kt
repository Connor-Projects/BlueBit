package bluebit.core.ui.screens

import android.content.ClipData
import android.content.Context
import android.content.Context.CLIPBOARD_SERVICE
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import bluebit.core.diagnostics.DiagnosticEntry
import bluebit.core.diagnostics.DiagnosticLevel
import bluebit.core.diagnostics.DiagnosticLog
import bluebit.core.diagnostics.DiagnosticStatus
import bluebit.core.ui.components.PrimaryButton
import bluebit.core.ui.components.SecondaryButton
import bluebit.core.ui.components.SectionHeader
import bluebit.fitbit.protocol.BootstrapDiagnosticSession
import bluebit.fitbit.protocol.BootstrapExchangeMetadata
import bluebit.fitbit.protocol.CoapObservationStore
import bluebit.fitbit.protocol.CoapProbeOutcome
import bluebit.fitbit.protocol.FitbitResourceRegistry
import bluebit.fitbit.protocol.GattDiscoveryReport
import bluebit.fitbit.protocol.ProtocolDiagnosticReportBuilder
import bluebit.fitbit.protocol.ProtocolDiagnosticsContext
import bluebit.fitbit.protocol.ProtocolDiagnosticsPresenter
import bluebit.fitbit.protocol.ProtocolLayerDiagnostic
import kotlinx.coroutines.launch

/**
 * Optional inputs for the additive "Protocol Intelligence" section of Developer Diagnostics.
 * All fields default to empty; the screen stays usable without them. The observation store is
 * payload-free by construction, and GATT/bootstrap data are diagnostics metadata only.
 */
data class ProtocolIntelligenceData(
    val context: ProtocolDiagnosticsContext = ProtocolDiagnosticsContext(),
    val observationStore: CoapObservationStore = CoapObservationStore { 0L },
    val gattReport: GattDiscoveryReport? = null,
    val bootstrapSession: BootstrapDiagnosticSession? = null,
    val bootstrapExchanges: List<BootstrapExchangeMetadata> = emptyList(),
    val layerDiagnostics: List<ProtocolLayerDiagnostic> = emptyList(),
    val lastCoapProbe: CoapProbeOutcome? = null,
    val presentStore: Boolean = false,
)

@Composable
fun DeveloperDiagnosticsScreen(
    diagnosticModeEnabled: Boolean,
    onDiagnosticModeToggle: (Boolean) -> Unit,
    actions: List<DiagnosticAction> = emptyList(),
    onBack: () -> Unit,
    protocolIntelligence: ProtocolIntelligenceData = ProtocolIntelligenceData(),
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val entries by DiagnosticLog.entries.collectAsState(initial = emptyList())
    val categories = actions.groupBy { it.category }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Diagnostic Mode master switch
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = "Diagnostic Mode",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = "Enables advanced diagnostic tools for development and troubleshooting.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = diagnosticModeEnabled,
                    onCheckedChange = onDiagnosticModeToggle,
                )
            }
        }

        if (!diagnosticModeEnabled) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Diagnostic Mode is OFF. Turn it on to expose developer diagnostic tools.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            return@DeveloperDiagnosticsScreen
        }

        // Category sections
        categories.entries.forEach { (category, categoryActions) ->
            SectionHeader(title = category)
            categoryActions.forEach { action ->
                SecondaryButton(
                    text = if (action.isAvailable) action.label else "${action.label}  (unavailable)",
                    onClick = {
                        if (action.isAvailable) {
                            scope.launch { action.onClick() }
                        } else {
                            DiagnosticLog.warning(
                                operation = action.id,
                                message = "Action not implemented",
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = action.isAvailable,
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Diagnostic output (existing developer log; display now redacted)
        SectionHeader(title = "Diagnostic Output")
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (entries.isEmpty()) {
                    Text(
                        text = "No diagnostic events yet. Run a diagnostic operation above.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    entries.reversed().take(200).forEach { entry ->
                        val color = when (entry.level) {
                            DiagnosticLevel.ERROR -> MaterialTheme.colorScheme.error
                            DiagnosticLevel.WARNING -> MaterialTheme.colorScheme.onSurfaceVariant
                            else -> MaterialTheme.colorScheme.onSurface
                        }
                        Text(
                            text = ProtocolDiagnosticReportBuilder.redactLogExport(entry.toString()),
                            style = MaterialTheme.typography.bodySmall,
                            color = color,
                        )
                    }
                }
            }
        }

        ProtocolIntelligenceSection(protocolIntelligence)

        // Output controls
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PrimaryButton(
                text = "Clear Log",
                onClick = { DiagnosticLog.clear() },
                modifier = Modifier.fillMaxWidth(),
            )
            SecondaryButton(
                text = "Copy Log (redacted)",
                onClick = {
                    val text = ProtocolDiagnosticReportBuilder.redactLogExport(DiagnosticLog.exportText())
                    copyToClipboard(context, "BlueBit Diagnostic Log", text)
                    DiagnosticLog.info("Copy Log", "Copied ${text.length} redacted chars to clipboard")
                },
                modifier = Modifier.fillMaxWidth(),
            )
            SecondaryButton(
                text = "Export Log",
                onClick = {
                    DiagnosticLog.info("Export Log", "GATT reports are saved to the app files dir; use adb pull")
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        FloatingActionButton(
            onClick = { onBack() },
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Back",
            )
        }
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val clipboard = context.getSystemService(CLIPBOARD_SERVICE) as? android.content.ClipboardManager
    clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
}

@Composable
private fun ProtocolIntelligenceSection(data: ProtocolIntelligenceData) {
    val presenter = remember { ProtocolDiagnosticsPresenter(FitbitResourceRegistry.DEFAULT) }
    val store = data.observationStore
    // Re-read the store each recomposition; it is an in-memory reference object the probes push into.
    val registryRows = remember(data.context, data.presentStore) { presenter.registryRows(data.context, store) }
    val logLines = remember(data.presentStore) { presenter.coapLogLines(store) }
    val bootstrapExchanges = data.bootstrapExchanges.ifEmpty { data.bootstrapSession?.exchanges().orEmpty() }
    val bootstrapDifferences = data.bootstrapSession?.differences().orEmpty()
    val layerStatuses = presenter.layerStatuses(
        context = data.context,
        gattReport = data.gattReport,
        bootstrap = bootstrapExchanges,
        store = store,
        lastCoapProbe = data.lastCoapProbe,
        reported = data.layerDiagnostics,
    )

    var showReport by remember { mutableStateOf(false) }
    var reportText by remember { mutableStateOf("") }
    val clipboardContext = LocalContext.current

    fun buildReport(): String = ProtocolDiagnosticReportBuilder.build(
        context = data.context,
        presenter = presenter,
        store = store,
        gattReport = data.gattReport,
        bootstrapSession = data.bootstrapSession,
        bootstrapExchanges = bootstrapExchanges,
        bootstrapDifferences = bootstrapDifferences,
        lastCoapProbe = data.lastCoapProbe,
        reported = data.layerDiagnostics,
    )

    SectionHeader(title = "Protocol Intelligence (Fitbit)")
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "Device: ${data.context.deviceName ?: ProtocolDiagnosticsContext.UNAVAILABLE} | " +
                    "Model: ${data.context.modelDisplay} | Firmware: ${data.context.firmwareDisplay}",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = "Redacted export; payloads, keys, credentials, tokens and PHI are never shown.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    SubSection("Protocol Layers")
    ProtocolTextCard(layerStatuses.map { it.display() }, emptyText = "No layer statuses recorded.")

    SubSection("GATT Services & Characteristics")
    val gatt = data.gattReport
    if (gatt == null) {
        ProtocolTextCard(emptyList(), emptyText = "No GATT discovery report captured yet.")
    } else {
        val lines = buildList {
            add("Device: ${gatt.deviceName ?: ProtocolDiagnosticsContext.UNAVAILABLE} | services=${gatt.services.size} " +
                "characteristics=${gatt.characteristics.size} recognised=${gatt.recognisedCharacteristics.size} " +
                "unknown=${gatt.unknownCharacteristics.size}")
            gatt.services.forEach { service ->
                add("Service ${service.uuid} (${service.serviceType})")
                service.characteristics.forEach { characteristic ->
                    val diag = gatt.findCharacteristic(characteristic.uuid)
                    val label = diag?.shortName ?: "unknown"
                    val props = diag?.propertyDescription ?: characteristic.propertyDescription
                    val cccd = if (diag?.cccdPresent == true) " CCCD" else ""
                    add("  $label ${characteristic.uuid} properties=$props$cccd")
                }
            }
        }
        ProtocolTextCard(lines, emptyText = "No services discovered.")
    }

    SubSection("CoAP Resource Registry")
    val registryText = when {
        data.context.model == null -> listOf("Model unavailable; registry not selected.")
        registryRows.isEmpty() -> listOf("No registry entries for this model.")
        else -> registryRows.map { it.display() }
    }
    ProtocolTextCard(registryText, emptyText = "No registry entries.")

    SubSection("CoAP Request/Response Log (payload-free)")
    ProtocolTextCard(
        logLines.map { it.text },
        emptyText = "No CoAP observations recorded. Run a CoAP diagnostic to populate.",
    )

    SubSection("Bootstrap /sync/dump Metadata")
    val bootstrapLines = buildList {
        if (bootstrapExchanges.isEmpty()) {
            add("No /sync/dump exchanges recorded yet.")
        } else {
            bootstrapExchanges.forEachIndexed { index, exchange ->
                add("#${index + 1} ${exchange.method.name} ${exchange.path} " +
                    "code=${exchange.response?.codeText ?: "none"} " +
                    "size=${exchange.responseSizeBytes ?: "n/a"} " +
                    "opaque=${exchange.appearsOpaque} " +
                    "counter=${exchange.identifiedCounter ?: "not identifiable"} " +
                    "signatures=${exchange.archiveSignatures.joinToString("|").ifBlank { "none" }}")
                if (exchange.responseHeaders.isNotEmpty()) {
                    add("  headers=" + exchange.responseHeaders.entries.joinToString("; ") { "${it.key}=${it.value}" })
                }
                if (exchange.coapMetadata.isNotEmpty()) {
                    add("  coap=" + exchange.coapMetadata.entries.joinToString("; ") { "${it.key}=${it.value}" })
                }
            }
            bootstrapDifferences.forEachIndexed { index, diff ->
                add("diff #${index + 1}: ${diff.summary}")
            }
        }
    }
    ProtocolTextCard(bootstrapLines, emptyText = "No bootstrap metadata.")

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SecondaryButton(
            text = if (showReport) "Hide Protocol Report" else "Show Protocol Report (redacted)",
            onClick = {
                showReport = !showReport
                if (showReport) reportText = buildReport()
            },
            modifier = Modifier.fillMaxWidth(),
        )
        SecondaryButton(
            text = "Copy Protocol Report (redacted)",
            onClick = {
                val text = buildReport()
                copyToClipboard(clipboardContext, "BlueBit Protocol Diagnostic Report", text)
                DiagnosticLog.info("Copy Protocol Report", "Copied ${text.length} redacted chars to clipboard")
            },
            modifier = Modifier.fillMaxWidth(),
        )
        if (showReport) {
            ProtocolTextCard(reportText.lines(), emptyText = "Report empty.")
        }
    }
}

@Composable
private fun SubSection(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
    )
}

@Composable
private fun ProtocolTextCard(lines: List<String>, emptyText: String) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (lines.isEmpty()) {
                Text(
                    text = emptyText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                lines.forEach { line ->
                    Text(
                        text = ProtocolDiagnosticReportBuilder.redactLogExport(line),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
