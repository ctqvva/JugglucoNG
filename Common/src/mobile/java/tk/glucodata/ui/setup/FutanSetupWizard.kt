package tk.glucodata.ui.setup

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tk.glucodata.Log
import tk.glucodata.R
import tk.glucodata.drivers.futan.FutanPersistence
import tk.glucodata.drivers.futan.FutanQrCode
import tk.glucodata.drivers.futan.FutanRegistry
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.SensorType
import tk.glucodata.ui.components.SensorWizardHero
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.components.rememberSensorHeroCompact

private const val TAG = "FutanSetupWizard"

private enum class FutanSetupStep { ENTRY, CONNECTING, SAVED }

private data class FutanInput(val sn: String, val key: String, val mac: String)

private val macPattern = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun FutanSetupWizard(
    onDismiss: () -> Unit,
    onNavigateToReadiness: () -> Unit = {},
    onComplete: () -> Unit,
) {
    val ui = rememberWizardUiMetrics()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf(FutanSetupStep.ENTRY) }
    var snInput by remember { mutableStateOf("") }
    var keyInput by remember { mutableStateOf("") }
    var macInput by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var scanRejection by remember { mutableStateOf(false) }
    var scannerTouched by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<FutanInput?>(null) }
    var credentialsEdited by remember { mutableStateOf(false) }
    val derived = remember(snInput) { FutanQrCode.fromSerial(snInput) }

    fun applyScanned(raw: String): Boolean {
        val payload = FutanQrCode.parse(raw) ?: run {
            scanRejection = true
            return false
        }
        snInput = payload.serialNumber
        keyInput = payload.authKeyHex
        macInput = payload.mac
        credentialsEdited = true
        scanRejection = false
        failed = false
        return true
    }

    val launchFullscreenScan = rememberUnifiedQrScanLauncher(
        requestCode = tk.glucodata.MainActivity.REQUEST_BARCODE,
        title = stringResource(R.string.futan_sensor),
        onScanResult = { raw -> applyScanned(raw) },
    )

    val sn = snInput.trim()
    val key = keyInput.trim().uppercase()
    val mac = macInput.trim().uppercase()
    val valid = FutanPersistence.isValidSn(sn) &&
        FutanPersistence.isValidAuthKeyHex(key) &&
        mac.matches(macPattern)

    fun attach(input: FutanInput) {
        failed = false
        step = FutanSetupStep.CONNECTING
        scope.launch {
            val sensorId = try {
                withContext(Dispatchers.IO) {
                    FutanRegistry.addSensor(context, input.sn, input.key, input.mac)
                }
            } catch (t: Throwable) {
                Log.stack(TAG, "addSensor", t)
                null
            }
            if (sensorId == null) {
                failed = true
                step = FutanSetupStep.ENTRY
            } else {
                step = FutanSetupStep.SAVED
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        val input = pending
        pending = null
        if (input != null && granted.values.all { it }) attach(input)
    }

    fun requestPermissionsAndAttach(input: FutanInput) {
        if (!hasBleScanPermissions(context)) {
            val required = requiredBleScanPermissions()
            if (required.isNotEmpty()) {
                pending = input
                permissionLauncher.launch(required)
                return
            }
        }
        attach(input)
    }

    BackHandler {
        if (step == FutanSetupStep.ENTRY) onDismiss()
    }

    AppScaffold(
        topBar = {
            AppTopBar(
                title = stringResource(R.string.futan_sensor),
                onNavigateBack = onDismiss,
                navigationContentDescription = stringResource(R.string.cancel),
            )
        }
    ) { padding ->
        AnimatedContent(
            targetState = step,
            modifier = Modifier.padding(padding),
            label = "FutanWizard",
        ) { current ->
            when (current) {
                FutanSetupStep.ENTRY -> Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState().scrollsUnderTopBar(), enabled = !scannerTouched)
                        .padding(horizontal = ui.horizontalPadding)
                        .imePadding(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Spacer(modifier = Modifier.height(ui.spacerMedium))

                    tk.glucodata.ui.CgmReadinessSetupBanner(onOpenReadiness = onNavigateToReadiness)

                    Spacer(modifier = Modifier.height(ui.spacerMedium))

                    SensorWizardHero(
                        SensorType.FUTAN,
                        title = stringResource(R.string.scan_sensor_qr_desc),
                        compact = rememberSensorHeroCompact(sharesScreen = false),
                    )

                    Spacer(modifier = Modifier.height(ui.spacerMedium))

                    InlineQrScannerCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(if (ui.compact) 240.dp else 280.dp),
                        scannerEnabled = !failed,
                        onScanResult = { raw -> applyScanned(raw) },
                        onManualFallback = launchFullscreenScan,
                        manualFallbackLabel = stringResource(R.string.scan_qr_button),
                        onTouchInteractionChanged = { scannerTouched = it },
                    )

                    if (scanRejection) {
                        Spacer(modifier = Modifier.height(ui.spacerSmall))
                        Text(
                            text = stringResource(R.string.futan_scan_rejected),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }

                    Spacer(modifier = Modifier.height(ui.spacerMedium))

                    OutlinedTextField(
                        value = snInput,
                        onValueChange = { input ->
                            failed = false
                            snInput = input
                            if (!credentialsEdited) {
                                val credentials = FutanQrCode.fromSerial(input)
                                keyInput = credentials?.authKeyHex.orEmpty()
                                macInput = credentials?.mac.orEmpty()
                            }
                        },
                        label = { Text(stringResource(R.string.serial_number_label)) },
                        placeholder = { Text(stringResource(R.string.futan_serial_hint)) },
                        singleLine = true,
                        isError = failed || (snInput.isNotEmpty() && !FutanPersistence.isValidSn(sn)),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Spacer(modifier = Modifier.height(ui.spacerSmall))

                    OutlinedTextField(
                        value = keyInput,
                        onValueChange = { input ->
                            failed = false
                            credentialsEdited = true
                            keyInput = input.filter { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }.take(16).uppercase()
                        },
                        readOnly = derived != null && !credentialsEdited,
                        label = { Text(stringResource(R.string.futan_key_label)) },
                        placeholder = { Text(stringResource(R.string.futan_key_hint)) },
                        singleLine = true,
                        isError = failed || (keyInput.isNotEmpty() && !FutanPersistence.isValidAuthKeyHex(key)),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Spacer(modifier = Modifier.height(ui.spacerSmall))

                    OutlinedTextField(
                        value = macInput,
                        onValueChange = { input ->
                            failed = false
                            credentialsEdited = true
                            macInput = input.filter { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' }.take(17).uppercase()
                        },
                        readOnly = derived != null && !credentialsEdited,
                        label = { Text(stringResource(R.string.futan_mac_label)) },
                        placeholder = { Text(stringResource(R.string.futan_mac_hint)) },
                        singleLine = true,
                        isError = failed || (macInput.isNotEmpty() && !mac.matches(macPattern)),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    if (derived != null && !credentialsEdited) {
                        TextButton(
                            onClick = { credentialsEdited = true },
                            shapes = ButtonDefaults.shapes(),
                            contentPadding = ButtonDefaults.TextButtonContentPadding,
                        ) {
                            Text(stringResource(R.string.advanced))
                        }
                    }

                    if (failed) {
                        Spacer(modifier = Modifier.height(ui.spacerSmall))
                        Text(
                            text = stringResource(R.string.futan_setup_failed),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }

                    Spacer(modifier = Modifier.height(ui.spacerMedium))

                    Button(
                        onClick = {
                            if (valid) requestPermissionsAndAttach(FutanInput(derived?.serialNumber ?: sn, key, mac))
                        },
                        enabled = valid,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = ui.buttonHeight),
                    ) {
                        Text(stringResource(R.string.confirm))
                    }
                }

                FutanSetupStep.CONNECTING -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    SensorSetupConnectingScreen(ui = ui, sensor = SensorType.FUTAN)
                }

                FutanSetupStep.SAVED -> Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = ui.horizontalPadding),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        SensorSetupConnectingScreen(
                            ui = ui,
                            sensor = SensorType.FUTAN,
                            title = stringResource(R.string.futan_setup_saved_title),
                            supportingText = stringResource(R.string.futan_setup_searching),
                        )
                    }
                    Button(
                        onClick = onComplete,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = ui.buttonHeight),
                    ) {
                        Text(stringResource(R.string.ok))
                    }
                    Spacer(modifier = Modifier.height(ui.spacerLarge))
                }
            }
        }
    }
}
