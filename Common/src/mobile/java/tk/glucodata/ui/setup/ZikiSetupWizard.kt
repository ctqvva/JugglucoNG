// JugglucoNG — BioeCare/Ziki CGM setup wizard.
//
// The vendor app offers three ways to add a patch: scan the box QR code, type the
// six-character code from the back of the patch, or pick a nearby BECGMCARE_
// advertiser. All three end in the same ZikiRegistry.addSensor call; the driver
// keeps trying in the background when the patch is not in range yet.

package tk.glucodata.ui.setup

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.Log
import tk.glucodata.R
import tk.glucodata.drivers.ziki.ZikiConstants
import tk.glucodata.drivers.ziki.ZikiFormula
import tk.glucodata.drivers.ziki.ZikiRegistry
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.SensorType
import tk.glucodata.ui.components.SensorWizardHero
import tk.glucodata.ui.components.rememberSensorHeroCompact
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.util.BleDeviceScanner
import tk.glucodata.ui.util.rememberBleScanner

private const val TAG = "ZikiSetupWizard"
private const val CONNECT_CONFIRM_TIMEOUT_MS = 90_000L
private const val CONNECT_POLL_MS = 500L

private enum class ZikiSetupStep { ENTRY, CONNECTING, SUCCESS, SAVED }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ZikiSetupWizard(
    onDismiss: () -> Unit,
    onNavigateToReadiness: () -> Unit = {},
    onComplete: () -> Unit,
) {
    val ui = rememberWizardUiMetrics()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scanner = rememberBleScanner()

    var step by remember { mutableStateOf(ZikiSetupStep.ENTRY) }
    var codeInput by remember { mutableStateOf("") }
    var selectedCode by remember { mutableStateOf("") }
    var pendingCode by remember { mutableStateOf<String?>(null) }
    var pendingCalibrationK by remember { mutableStateOf<Float?>(null) }
    var pendingCalibrationB by remember { mutableStateOf<Float?>(null) }
    var attachJob by remember { mutableStateOf<Job?>(null) }
    var attachAttempt by remember { mutableStateOf(0) }
    var statusMessage by remember { mutableStateOf("") }
    var showCalibration by remember { mutableStateOf(false) }
    var calibrationError by remember { mutableStateOf(false) }
    // Drafts live only inside the dialog; the accepted pair below is what
    // Confirm actually sends. Cancel/dismiss discards the drafts.
    var calibrationKDraft by remember { mutableStateOf("") }
    var calibrationBDraft by remember { mutableStateOf("") }
    var acceptedCalibrationK by remember { mutableStateOf<Float?>(null) }
    var acceptedCalibrationB by remember { mutableStateOf<Float?>(null) }

    var scanning by remember { mutableStateOf(false) }
    var pendingScan by remember { mutableStateOf(false) }
    var devices by remember { mutableStateOf<List<String>>(emptyList()) }
    var scanError by remember { mutableStateOf<BleDeviceScanner.ScanStartError?>(null) }
    var scanPermissionGranted by remember { mutableStateOf(scanner.hasScanPermission()) }
    var bluetoothEnabled by remember { mutableStateOf(scanner.isBluetoothEnabled()) }

    val normalized = ZikiConstants.normalizeSensorCode(codeInput)
    val isValid = normalized != null
    val acceptedCalibrationBlank =
        acceptedCalibrationK == null && acceptedCalibrationB == null
    val calibrationValid = acceptedCalibrationBlank || run {
        val k = acceptedCalibrationK
        val b = acceptedCalibrationB
        k != null && b != null && ZikiFormula.isPlausibleCalibration(k, b)
    }

    fun startAttach(code: String, k: Float? = null, b: Float? = null) {
        scanning = false
        pendingScan = false
        selectedCode = code
        statusMessage = ""
        step = ZikiSetupStep.CONNECTING
        val attempt = ++attachAttempt
        attachJob?.cancel()
        attachJob = scope.launch {
            try {
                ZikiRegistry.addSensor(context, code, k, b)
                val connected = withTimeoutOrNull(CONNECT_CONFIRM_TIMEOUT_MS) {
                    while (ZikiRegistry.findDriver(code)?.isConnected() != true) {
                        delay(CONNECT_POLL_MS)
                    }
                    true
                } ?: false
                if (attempt != attachAttempt) return@launch
                step = if (connected) ZikiSetupStep.SUCCESS else ZikiSetupStep.SAVED
                Log.i(TAG, "Ziki setup $code: connected=$connected")
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to add Ziki sensor: ${t.message}")
                if (attempt == attachAttempt) step = ZikiSetupStep.ENTRY
            }
        }
    }

    val enableBluetoothLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        bluetoothEnabled = scanner.isBluetoothEnabled()
        val pending = pendingCode
        val pendingK = pendingCalibrationK
        val pendingB = pendingCalibrationB
        pendingCode = null
        pendingCalibrationK = null
        pendingCalibrationB = null
        if (pending != null) {
            if (bluetoothEnabled) startAttach(pending, pendingK, pendingB)
        } else if (pendingScan && bluetoothEnabled && scanPermissionGranted) {
            pendingScan = false
            scanning = true
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        scanPermissionGranted = hasBleScanPermissions(context)
        val pending = pendingCode
        val pendingK = pendingCalibrationK
        val pendingB = pendingCalibrationB
        pendingCode = null
        pendingCalibrationK = null
        pendingCalibrationB = null
        if (pending != null && scanPermissionGranted) {
            if (!scanner.isBluetoothEnabled()) {
                pendingCode = pending
                pendingCalibrationK = pendingK
                pendingCalibrationB = pendingB
                enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } else {
                startAttach(pending, pendingK, pendingB)
            }
        } else if (pending == null && pendingScan && scanPermissionGranted) {
            if (!scanner.isBluetoothEnabled()) {
                enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } else {
                pendingScan = false
                scanning = true
            }
        }
    }

    fun requestPermissionsAndAttach(code: String, k: Float? = null, b: Float? = null) {
        pendingCalibrationK = k
        pendingCalibrationB = b
        if (!hasBleScanPermissions(context)) {
            val required = requiredBleScanPermissions()
            if (required.isNotEmpty()) {
                pendingCode = code
                permissionLauncher.launch(required)
                return
            }
        }
        if (!scanner.isBluetoothEnabled()) {
            pendingCode = code
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        startAttach(code, k, b)
    }

    val launchQrScan = rememberUnifiedQrScanLauncher(
        requestCode = tk.glucodata.MainActivity.REQUEST_BARCODE,
        title = context.getString(R.string.ziki_sensor),
        onScanResult = { raw ->
            scanning = false
            pendingScan = false
            val code = ZikiConstants.normalizeSensorCode(raw)
            if (code == null) {
                statusMessage = context.getString(R.string.ziki_code_invalid)
            } else {
                codeInput = code
                requestPermissionsAndAttach(
                    code,
                    acceptedCalibrationK,
                    acceptedCalibrationB,
                )
            }
        },
    )

    DisposableEffect(scanning, scanPermissionGranted, bluetoothEnabled) {
        if (!scanning || !scanPermissionGranted || !bluetoothEnabled) {
            scanner.stopScan()
            return@DisposableEffect onDispose { scanner.stopScan() }
        }
        devices = emptyList()
        scanError = null
        scanner.startScan(
            onResult = { result ->
                val names = buildList {
                    runCatching { result.device?.name }.getOrNull()?.let(::add)
                    result.scanRecord?.deviceName?.let(::add)
                }
                val code = names.firstNotNullOfOrNull { ZikiConstants.normalizeBroadcastName(it) }
                if (code != null) {
                    scope.launch {
                        if (devices.none { it == code }) devices = devices + code
                    }
                }
            },
            onError = { error ->
                scope.launch {
                    scanError = error
                    scanning = false
                    when (error) {
                        BleDeviceScanner.ScanStartError.NoPermission -> scanPermissionGranted = false
                        BleDeviceScanner.ScanStartError.BluetoothDisabled -> bluetoothEnabled = false
                        else -> Unit
                    }
                }
            },
        )
        onDispose { scanner.stopScan() }
    }

    BackHandler {
        if (step == ZikiSetupStep.ENTRY) {
            onDismiss()
        } else {
            attachJob?.cancel()
            attachJob = null
            attachAttempt++
            step = ZikiSetupStep.ENTRY
        }
    }

    LaunchedEffect(step) {
        if (step == ZikiSetupStep.SUCCESS) {
            delay(SENSOR_SETUP_SUCCESS_AUTO_ADVANCE_MS)
            onComplete()
        }
    }

    if (showCalibration) {
        AlertDialog(
            onDismissRequest = {
                calibrationKDraft = ""
                calibrationBDraft = ""
                calibrationError = false
                showCalibration = false
            },
            title = { Text(stringResource(R.string.ziki_calibration_title)) },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.ziki_calibration_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(ui.spacerMedium))
                    OutlinedTextField(
                        value = calibrationKDraft,
                        onValueChange = { calibrationKDraft = it; calibrationError = false },
                        label = { Text(stringResource(R.string.ziki_k_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(ui.spacerSmall))
                    OutlinedTextField(
                        value = calibrationBDraft,
                        onValueChange = { calibrationBDraft = it; calibrationError = false },
                        label = { Text(stringResource(R.string.ziki_b_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (calibrationError) {
                        Spacer(Modifier.height(ui.spacerSmall))
                        Text(
                            text = stringResource(R.string.ziki_calibration_invalid),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val blank = calibrationKDraft.isBlank() && calibrationBDraft.isBlank()
                        val k = calibrationKDraft.trim().replace(',', '.').toFloatOrNull()
                        val b = calibrationBDraft.trim().replace(',', '.').toFloatOrNull()
                        when {
                            blank -> {
                                acceptedCalibrationK = null
                                acceptedCalibrationB = null
                                calibrationError = false
                                showCalibration = false
                            }
                            k != null && b != null &&
                                ZikiFormula.isPlausibleCalibration(k, b) -> {
                                acceptedCalibrationK = k
                                acceptedCalibrationB = b
                                calibrationError = false
                                showCalibration = false
                            }
                            else -> calibrationError = true
                        }
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        calibrationKDraft = ""
                        calibrationBDraft = ""
                        calibrationError = false
                        showCalibration = false
                    },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    AppScaffold(
        topBar = {
            AppTopBar(
                title = stringResource(R.string.ziki_sensor),
                onNavigateBack = onDismiss,
                navigationContentDescription = stringResource(R.string.cancel),
            )
        }
    ) { padding ->
        AnimatedContent(
            targetState = step,
            modifier = Modifier.padding(padding),
            label = "ZikiWizard",
        ) { current ->
            when (current) {
                ZikiSetupStep.ENTRY -> Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState().scrollsUnderTopBar())
                        .padding(horizontal = ui.horizontalPadding),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Spacer(Modifier.height(ui.spacerMedium))
                    tk.glucodata.ui.CgmReadinessSetupBanner(onOpenReadiness = onNavigateToReadiness)
                    Spacer(Modifier.height(ui.spacerMedium))
                    SensorWizardHero(
                        SensorType.ZIKI,
                        title = stringResource(R.string.ziki_sensor_desc),
                        compact = rememberSensorHeroCompact(sharesScreen = false),
                    )
                    Spacer(Modifier.height(ui.spacerMedium))

                    OutlinedTextField(
                        value = codeInput,
                        onValueChange = { input ->
                            codeInput = input.filter {
                                it.isDigit() || it in 'a'..'f' || it in 'A'..'F'
                            }.take(ZikiConstants.SHORT_CODE_LENGTH).uppercase()
                            statusMessage = ""
                        },
                        label = { Text(stringResource(R.string.ziki_code_label)) },
                        placeholder = { Text(stringResource(R.string.ziki_code_hint)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        isError = codeInput.isNotEmpty() && !isValid,
                        supportingText = {
                            val text = statusMessage.ifEmpty {
                                if (codeInput.isNotEmpty() && !isValid) {
                                    stringResource(R.string.ziki_code_invalid)
                                } else {
                                    ""
                                }
                            }
                            if (text.isNotEmpty()) Text(text)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Spacer(Modifier.height(ui.spacerMedium))
                    Button(
                        onClick = {
                            val code = normalized ?: return@Button
                            if (!calibrationValid) {
                                calibrationError = true
                                showCalibration = true
                            } else {
                                requestPermissionsAndAttach(
                                    code,
                                    acceptedCalibrationK,
                                    acceptedCalibrationB,
                                )
                            }
                        },
                        enabled = isValid,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = ui.buttonHeight),
                    ) {
                        Text(stringResource(R.string.confirm))
                    }

                    Spacer(Modifier.height(ui.spacerSmall))
                    OutlinedButton(
                        onClick = {
                            calibrationError = false
                            showCalibration = true
                        },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = ui.buttonHeight),
                    ) {
                        Text(stringResource(R.string.ziki_calibration_action))
                    }

                    Spacer(Modifier.height(ui.spacerSmall))
                    OutlinedButton(
                        onClick = {
                            scanning = false
                            pendingScan = false
                            launchQrScan()
                        },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = ui.buttonHeight),
                    ) {
                        Text(stringResource(R.string.ziki_scan_qr))
                    }

                    Spacer(Modifier.height(ui.spacerSmall))
                    OutlinedButton(
                        onClick = {
                            if (scanning) {
                                scanning = false
                            } else {
                                if (!hasBleScanPermissions(context)) {
                                    val required = requiredBleScanPermissions()
                                    if (required.isEmpty()) {
                                        scanPermissionGranted = true
                                        scanning = true
                                    } else {
                                        pendingScan = true
                                        permissionLauncher.launch(required)
                                    }
                                } else if (!scanner.isBluetoothEnabled()) {
                                    pendingScan = true
                                    enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                                } else {
                                    scanPermissionGranted = true
                                    bluetoothEnabled = true
                                    scanning = true
                                }
                            }
                        },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = ui.buttonHeight),
                    ) {
                        Text(
                            stringResource(
                                if (scanning) R.string.ziki_scan_stop else R.string.ziki_scan_action
                            )
                        )
                    }

                    if (scanning || devices.isNotEmpty() || scanError != null) {
                        Spacer(Modifier.height(ui.spacerMedium))
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                            )
                        ) {
                            Column(Modifier.padding(vertical = 8.dp)) {
                                Text(
                                    text = when {
                                        scanError != null -> stringResource(R.string.ziki_scan_failed)
                                        scanning && devices.isEmpty() -> stringResource(R.string.ziki_scan_searching)
                                        devices.isEmpty() -> stringResource(R.string.ziki_scan_none)
                                        else -> stringResource(R.string.ziki_scan_found, devices.size)
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                )
                                devices.forEachIndexed { index, code ->
                                    if (index == 0) HorizontalDivider(Modifier.padding(top = 8.dp))
                                    ListItem(
                                        headlineContent = { Text(code) },
                                        supportingContent = {
                                            Text(ZikiConstants.broadcastName(code))
                                        },
                                        modifier = Modifier.clickable {
                                            codeInput = code
                                            scanning = false
                                            requestPermissionsAndAttach(
                                                code,
                                                acceptedCalibrationK,
                                                acceptedCalibrationB,
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(ui.spacerLarge))
                }

                ZikiSetupStep.CONNECTING -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    SensorSetupConnectingScreen(
                        ui = ui,
                        sensor = SensorType.ZIKI,
                        sensorLabel = selectedCode,
                    )
                }

                ZikiSetupStep.SUCCESS -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    SensorSetupSuccessScreen(
                        ui = ui,
                        sensor = SensorType.ZIKI,
                        sensorLabel = selectedCode,
                    )
                }

                ZikiSetupStep.SAVED -> Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = ui.horizontalPadding),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        SensorSetupConnectingScreen(
                            ui = ui,
                            sensor = SensorType.ZIKI,
                            sensorLabel = selectedCode,
                            title = stringResource(R.string.ziki_setup_saved_title),
                            supportingText = stringResource(R.string.ziki_setup_searching),
                        )
                    }
                    OutlinedButton(
                        onClick = onComplete,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = ui.buttonHeight),
                    ) {
                        Text(stringResource(R.string.ok))
                    }
                    Spacer(Modifier.height(ui.spacerLarge))
                }
            }
        }
    }
}
