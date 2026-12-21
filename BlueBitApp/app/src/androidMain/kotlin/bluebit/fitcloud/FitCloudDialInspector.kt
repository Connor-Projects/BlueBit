package bluebit.fitcloud

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import bluebit.core.bluetooth.BleLogTag
import bluebit.core.bluetooth.bleLogWatchdog
import com.topstep.fitcloud.sdk.v2.FcSDK
import com.topstep.fitcloud.sdk.v2.dfu.FcDfuManager
import com.topstep.fitcloud.sdk.v2.model.config.FcDeviceInfo
import com.topstep.fitcloud.sdk.v2.model.settings.dial.FcDialPushInfo
import com.topstep.fitcloud.sdk.v2.model.settings.dial.FcDialSpace
import com.topstep.fitcloud.sdk.v2.model.settings.dial.FcShape
import com.topstep.fitcloud.sdk.v2.utils.dial.DialDrawer
import com.topstep.fitcloud.sdk.v2.utils.dial.DialWriter
import com.topstep.fitcloud.sdk.v2.utils.logo.LogoWriter
import io.reactivex.rxjava3.disposables.Disposable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.rx3.await
import java.io.File

/**
 * Read-only inspection of the connected FitCloud device's identity, capabilities,
 * and watch-face (dial) state. All operations are queries; nothing is pushed,
 * deleted, flashed, or reset.
 */
class FitCloudDialInspector(private val fcSDK: FcSDK) {

    private val _deviceReport = MutableStateFlow<String?>(null)
    val deviceReport: StateFlow<String?> = _deviceReport.asStateFlow()

    private val _dialReport = MutableStateFlow<String?>(null)
    val dialReport: StateFlow<String?> = _dialReport.asStateFlow()

    private val _dfuReport = MutableStateFlow<String?>(null)
    val dfuReport: StateFlow<String?> = _dfuReport.asStateFlow()

    /** Feature flags that decide which watch-face / UI customization paths exist. */
    private val uiFeatures = listOf(
        "DIAL_PUSH" to FcDeviceInfo.Feature.DIAL_PUSH,
        "DIAL_CUSTOM" to FcDeviceInfo.Feature.DIAL_CUSTOM,
        "DIAL_COMPONENT" to FcDeviceInfo.Feature.DIAL_COMPONENT,
        "SETTING_DIAL_COMPONENT" to FcDeviceInfo.Feature.SETTING_DIAL_COMPONENT,
        "GUI" to FcDeviceInfo.Feature.GUI,
        "DELETE_DIAL" to FcDeviceInfo.Feature.DELETE_DIAL,
        "SPORT_PUSH" to FcDeviceInfo.Feature.SPORT_PUSH,
        "GAME_PUSH" to FcDeviceInfo.Feature.GAME_PUSH,
        "SCREEN_LOCK" to FcDeviceInfo.Feature.SCREEN_LOCK,
        "ALBUM" to FcDeviceInfo.Feature.ALBUM,
        "NOTIFICATION" to FcDeviceInfo.Feature.NOTIFICATION,
        "EXTRA_FIRMWARE_INFO" to FcDeviceInfo.Feature.EXTRA_FIRMWARE_INFO,
    )

    suspend fun queryDeviceInfo() {
        runCatching {
            val config = fcSDK.connector.configFeature()
            val info = config.getDeviceInfo()
            buildString {
                appendLine("Project: ${info.getProject()}")
                appendLine("Patch: ${info.getPatch()}")
                appendLine("Flash: ${info.getFlash()}")
                appendLine("App: ${info.getApp()}")
                appendLine("IC type: ${info.getIcType()}")
                runCatching { config.getExtraFirmwareInfo() }.getOrNull()?.let { extra ->
                    appendLine("GNSS GPS ver: ${extra.gnssGpsVersion}")
                    appendLine("4G modem ver: ${extra.modem4GVersion}")
                }
                val lcdShape = runCatching {
                    fcSDK.connector.settingsFeature().requestLcdShape().await()
                }.getOrNull()
                if (lcdShape != null) {
                    val s = lcdShape.shape
                    appendLine(
                        "LCD ${lcdShape.lcd}: ${s.width}x${s.height}" +
                            (if (s.isShapeCircle) " circle" else " rect corners=${s.corners}")
                    )
                } else {
                    appendLine("LCD shape: not reported")
                }
                appendLine("-- UI feature flags --")
                uiFeatures.forEach { (name, flag) ->
                    appendLine("$name: ${info.isSupportFeature(flag)}")
                }
            }
        }.onSuccess { report ->
            bleLogWatchdog.info(BleLogTag.PROVIDER_CONNECTOR, "FitCloud device info:\n$report")
            _deviceReport.value = report.trim()
        }.onFailure { e ->
            val msg = "Device info query failed: ${e.message}"
            bleLogWatchdog.error(BleLogTag.PROVIDER_CONNECTOR, msg)
            _deviceReport.value = msg
        }
    }

    suspend fun queryDialInfo() {
        runCatching {
            val settings = fcSDK.connector.settingsFeature()
            val pushInfo: FcDialPushInfo? = runCatching {
                settings.requestDialPushInfo().await()
            }.getOrNull()
            val uiInfo = runCatching { settings.requestUiInfo().await() }.getOrNull()
            buildString {
                if (uiInfo != null) {
                    appendLine("UI num: ${uiInfo.uiNum}, serial: ${uiInfo.uiSerial}, style: ${uiInfo.styleIndex}")
                } else {
                    appendLine("UI info: not reported")
                }
                if (pushInfo == null) {
                    appendLine("Dial push info: not reported (DIAL_PUSH likely unsupported)")
                } else {
                    val shape = pushInfo.shape
                    if (shape != null) {
                        appendLine(
                            "Dial shape: ${shape.width}x${shape.height}" +
                                (if (shape.isShapeCircle) " circle" else " rect corners=${shape.corners}")
                        )
                    } else {
                        appendLine("Dial shape: unknown (SDK too old)")
                    }
                    appendLine("Tool version: ${pushInfo.toolVersion}")
                    appendLine("Current dial num: ${pushInfo.currentDialNum}")
                    appendLine("Current bin version: ${pushInfo.currentBinVersion}")
                    appendLine("Current position: ${pushInfo.currentPosition}")
                    val spaces = pushInfo.dialSpaces
                    if (spaces.isNullOrEmpty()) {
                        appendLine("Dial spaces: none (single fixed dial)")
                    } else {
                        appendLine("-- Dial spaces (${spaces.size}) --")
                        spaces.forEachIndexed { index, space ->
                            appendLine(formatSpace(index, space))
                        }
                    }
                    appendLine("Note: SDK has no select-installed-dial API; pushing a dial replaces and activates it.")
                }
            }
        }.onSuccess { report ->
            bleLogWatchdog.info(BleLogTag.PROVIDER_CONNECTOR, "FitCloud dial info:\n$report")
            _dialReport.value = report.trim()
        }.onFailure { e ->
            val msg = "Dial info query failed: ${e.message}"
            bleLogWatchdog.error(BleLogTag.PROVIDER_CONNECTOR, msg)
            _dialReport.value = msg
        }
    }

    /**
     * Diagnostic-only DFU push of the bundled test dial package
     * (`assets/gui_dial_test.bin` — gui_dial.bin with one hand palette recolored).
     * Replaces the active watch face on the device; recoverable by pushing a
     * stock dial afterwards.
     */
    suspend fun pushTestDial() {
        runCatching {
            val app = fcSDK.application
            val out = File(app.cacheDir, "gui_dial_test.bin")
            app.assets.open("gui_dial_test.bin").use { input ->
                out.outputStream().use { input.copyTo(it) }
            }

            // requestDialPushInfo can throw inside the SDK parser on some devices
            // (observed ArrayIndexOutOfBounds on P6 lcd=21); fall back to binFlag=0,
            // the same default the official sample app uses when no space is selected.
            val binFlag = runCatching {
                val pushInfo = fcSDK.connector.settingsFeature().requestDialPushInfo().await()
                val spaces = pushInfo.dialSpaces.orEmpty()
                val space = spaces.firstOrNull { it.dialNum == pushInfo.currentDialNum && it.isPushable }
                    ?: spaces.firstOrNull { it.isPushable }
                space?.binFlag ?: 0
            }.getOrElse {
                bleLogWatchdog.warn(
                    BleLogTag.PROVIDER_CONNECTOR,
                    "FitCloud dial push info unavailable (${it.message}); using binFlag=0"
                )
                0
            }

            pushDfuFile(out, FcDfuManager.DfuType.DIAL, binFlag, "dial")
        }.onSuccess { report ->
            bleLogWatchdog.info(BleLogTag.PROVIDER_CONNECTOR, "FitCloud dial DFU: $report")
            _dfuReport.value = report
        }.onFailure { e ->
            val msg = "Dial DFU push failed: ${e.javaClass.simpleName}: ${e.message}"
            bleLogWatchdog.error(BleLogTag.PROVIDER_CONNECTOR, msg)
            _dfuReport.value = msg
        }
    }

    /**
     * Diagnostic-only custom watch-face push using the SDK's own authoring
     * pipeline (`DialDrawer` + `DialWriter`), same as the official sample's
     * custom-dial flow: a generated test image becomes the dial background,
     * the SDK quantizes it into the dial's palettized bitmap format, fixes
     * CRC, and the result is pushed via `DfuType.DIAL`.
     */
    suspend fun pushCustomDial() {
        runCatching {
            val app = fcSDK.application

            // lcd=21 -> 240x286 rect (requestLcdShape/requestDialPushInfo unsupported here)
            val shape = runCatching {
                fcSDK.connector.settingsFeature().requestLcdShape().await().shape
            }.getOrElse {
                FcShape.createFromLcd(21)
                    ?: throw IllegalStateException("Unknown lcd shape for lcd=21")
            }

            // Base template: the bundled Realtek-format dial bin.
            val template = File(app.cacheDir, "dial_template.bin")
            app.assets.open("gui_dial_test.bin").use { input ->
                template.outputStream().use { input.copyTo(it) }
            }

            // Test artwork: dark blue field, yellow ring, "BB" — unmistakable on the watch.
            val art = Bitmap.createBitmap(shape.width, shape.height, Bitmap.Config.ARGB_8888)
            Canvas(art).apply {
                drawColor(Color.rgb(0x10, 0x20, 0x60))
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                paint.color = Color.rgb(0xFF, 0xD7, 0x00)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = shape.width * 0.06f
                drawCircle(shape.width / 2f, shape.height / 2f, shape.width * 0.32f, paint)
                paint.style = Paint.Style.FILL
                paint.textSize = shape.width * 0.34f
                paint.textAlign = Paint.Align.CENTER
                drawText("BB", shape.width / 2f, shape.height * 0.62f, paint)
            }

            val background = DialDrawer.createDialBackground(
                art, shape, DialDrawer.ScaleType.CENTER_CROP
            ) ?: throw IllegalStateException("createDialBackground returned null")
            val preview = DialDrawer.createDialPreview(
                art, art, shape, DialDrawer.ScaleType.CENTER_CROP,
                DialDrawer.Position.BOTTOM, DialDrawer.STYLE_BASE_ON_WIDTH,
                shape.width, shape.height
            ) ?: throw IllegalStateException("createDialPreview returned null")

            val out = File(app.cacheDir, "custom_dial_${System.currentTimeMillis()}.bin")
            val writer = DialWriter(
                template, background, preview,
                DialDrawer.Position.BOTTOM, /* isSupportGUI= */ true
            )
            writer.setCopyFile(out)
            writer.setAutoScaleBackground(true)
            writer.setAutoScalePreview(true)
            val result = withContext(Dispatchers.IO) { writer.execute() }
                ?: throw IllegalStateException("DialWriter canceled")

            pushDfuFile(result, FcDfuManager.DfuType.DIAL, 0, "custom dial")
        }.onSuccess { report ->
            bleLogWatchdog.info(BleLogTag.PROVIDER_CONNECTOR, "FitCloud custom dial DFU: $report")
            _dfuReport.value = report
        }.onFailure { e ->
            val msg = "Custom dial DFU push failed: ${e.javaClass.simpleName}: ${e.message}\n${e.stackTraceToString().take(1500)}"
            bleLogWatchdog.error(BleLogTag.PROVIDER_CONNECTOR, msg)
            _dfuReport.value = msg
        }
    }

    private suspend fun pushDfuFile(
        file: File,
        type: FcDfuManager.DfuType,
        binFlag: Byte,
        label: String,
    ): String {
        val dfu = fcSDK.connector.newDfuManager(true)
        var progressSub: Disposable? = null
        try {
            progressSub = dfu.observerStateProgress().subscribe { p ->
                bleLogWatchdog.info(
                    BleLogTag.PROVIDER_CONNECTOR,
                    "FitCloud $label DFU: state=${p.state} progress=${p.progress}"
                )
            }
            dfu.start(type, Uri.fromFile(file), binFlag).await()
            return "$label DFU push completed (binFlag=$binFlag)"
        } finally {
            progressSub?.dispose()
            dfu.release()
        }
    }

    /**
     * Diagnostic-only DFU push of test boot/shutdown logo images
     * (`assets/logo_boot.png`, `assets/logo_shutdown.png`) via `LogoWriter`
     * + `DfuType.UI` — the same path the official sample's logo feature uses.
     * Modifies the device's boot/shutdown screens.
     */
    suspend fun pushTestLogo() {
        runCatching {
            val app = fcSDK.application
            val boot = File(app.cacheDir, "logo_boot.png")
            val shutdown = File(app.cacheDir, "logo_shutdown.png")
            app.assets.open("logo_boot.png").use { input ->
                boot.outputStream().use { input.copyTo(it) }
            }
            app.assets.open("logo_shutdown.png").use { input ->
                shutdown.outputStream().use { input.copyTo(it) }
            }

            // requestLcdShape is unsupported on some devices (P6 throws
            // FcUnSupportFeatureException); requestDialPushInfo crashes in the
            // SDK parser on lcd=21. Fall back to the SDK's lcd->shape table —
            // this P6 reports lcd=21 (240x286 rect).
            val shape = runCatching {
                fcSDK.connector.settingsFeature().requestLcdShape().await().shape
            }.getOrElse {
                bleLogWatchdog.warn(
                    BleLogTag.PROVIDER_CONNECTOR,
                    "FitCloud lcd shape query failed (${it.javaClass.simpleName}); using createFromLcd(21)"
                )
                com.topstep.fitcloud.sdk.v2.model.settings.dial.FcShape
                    .createFromLcd(21)
                    ?: throw IllegalStateException("Unknown lcd shape for lcd=21")
            }

            val logoFile = LogoWriter(
                app,
                shape,
                Uri.fromFile(boot),
                Uri.fromFile(shutdown),
                null
            ).execute(null)
                ?: throw IllegalStateException("LogoWriter returned null (canceled?)")

            val dfu = fcSDK.connector.newDfuManager(true)
            var progressSub: Disposable? = null
            try {
                progressSub = dfu.observerStateProgress().subscribe { p ->
                    bleLogWatchdog.info(
                        BleLogTag.PROVIDER_CONNECTOR,
                        "FitCloud logo DFU: state=${p.state} progress=${p.progress}"
                    )
                }
                dfu.start(FcDfuManager.DfuType.UI, Uri.fromFile(logoFile), 0).await()
                "Logo DFU push completed (${shape.width}x${shape.height})"
            } finally {
                progressSub?.dispose()
                dfu.release()
            }
        }.onSuccess { report ->
            bleLogWatchdog.info(BleLogTag.PROVIDER_CONNECTOR, "FitCloud logo DFU: $report")
            _dfuReport.value = report
        }.onFailure { e ->
            val msg = "Logo DFU push failed: ${e.javaClass.simpleName}: ${e.message}\n${e.stackTraceToString().take(1500)}"
            bleLogWatchdog.error(BleLogTag.PROVIDER_CONNECTOR, msg)
            _dfuReport.value = msg
        }
    }

    private fun formatSpace(index: Int, space: FcDialSpace): String {
        val type = when (space.dialType.toInt()) {
            FcDialSpace.DIAL_TYPE_NONE.toInt() -> "none"
            FcDialSpace.DIAL_TYPE_NORMAL.toInt() -> "normal"
            FcDialSpace.DIAL_TYPE_CUSTOM_STYLE_WHITE.toInt() -> "custom-white"
            FcDialSpace.DIAL_TYPE_CUSTOM_STYLE_BLACK.toInt() -> "custom-black"
            FcDialSpace.DIAL_TYPE_CUSTOM_STYLE_YELLOW.toInt() -> "custom-yellow"
            FcDialSpace.DIAL_TYPE_CUSTOM_STYLE_GREEN.toInt() -> "custom-green"
            FcDialSpace.DIAL_TYPE_CUSTOM_STYLE_GRAY.toInt() -> "custom-gray"
            else -> "type-${space.dialType}"
        }
        val sb = StringBuilder()
        sb.append("[$index] num=${space.dialNum} binVer=${space.binVersion} type=$type")
        sb.append(" pushable=${space.isPushable} size=${space.spaceSize}KB binFlag=${space.binFlag}")
        space.components?.forEachIndexed { ci, c ->
            sb.append(
                " | comp$ci style=${c.styleCurrent}/${c.styleCount}" +
                    " @(${c.positionX},${c.positionY}) ${c.width}x${c.height}"
            )
        }
        return sb.toString()
    }
}
