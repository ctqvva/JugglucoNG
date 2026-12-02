package tk.glucodata.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.navigation.NavController
import tk.glucodata.MainActivity
import tk.glucodata.R
import tk.glucodata.drivers.dreisam.DreisamCalibration
import tk.glucodata.drivers.dreisam.DreisamCode
import tk.glucodata.drivers.dreisam.DreisamRegistry
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.cardShape
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.setup.rememberUnifiedQrScanLauncher

@Composable
fun DreisamSettingsScreen(navController: NavController) {
    val context = LocalContext.current
    val initial = DreisamRegistry.load(context)
    var code by rememberSaveable { mutableStateOf(initial.code) }
    var invalid by rememberSaveable { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            DreisamRegistry.connectAfterSetup(context)
        } else {
            Toast.makeText(context, R.string.turn_on_nearby_devices_permission, Toast.LENGTH_LONG).show()
        }
    }

    val launchQrScan = rememberUnifiedQrScanLauncher(
        requestCode = MainActivity.REQUEST_BARCODE,
        title = stringResource(R.string.scan_sensor_qr),
        onScanResult = { raw ->
            val parsed = DreisamCode.fromQr(raw)
            if (parsed == null) invalid = true else {
                code = parsed
                invalid = false
            }
        },
    )

    fun requestConnection() {
        val missing = requiredDreisamPermissions().filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) DreisamRegistry.connectAfterSetup(context)
        else permissionLauncher.launch(missing.toTypedArray())
    }

    AppScaffold(
        topBar = {
            AppTopBar(
                title = stringResource(R.string.dreisam_settings_title),
                onNavigateBack = { navController.popBackStack() },
            )
        }
    ) { padding ->
        LazyColumn(
            state = rememberLazyListState().scrollsUnderTopBar(),
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item("dreisam_code") {
                SectionLabel(stringResource(R.string.dreisam_title), topPadding = 0.dp)
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = cardShape(CardPosition.SINGLE),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedTextField(
                            value = code,
                            onValueChange = { code = it.uppercase(); invalid = false },
                            label = { Text(stringResource(R.string.dreisam_code_label)) },
                            singleLine = true,
                            isError = invalid,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (invalid) Text(stringResource(R.string.dreisam_code_invalid), color = MaterialTheme.colorScheme.error)
                        TextButton(
                            shapes = ButtonDefaults.shapes(),
                            onClick = launchQrScan,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.scan_qr_button)) }
                        Button(
                            shapes = ButtonDefaults.shapes(),
                            onClick = {
                                if (DreisamCalibration.fromCode(code) == null) {
                                    invalid = true
                                } else {
                                    DreisamRegistry.saveCode(context, code)
                                    DreisamRegistry.setEnabled(context, true)
                                    requestConnection()
                                    navController.popBackStack()
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.dreisam_save)) }
                        TextButton(
                            shapes = ButtonDefaults.shapes(),
                            onClick = {
                                DreisamRegistry.removeActiveSensor(context)
                                code = ""
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.dreisam_forget)) }
                    }
                }
            }
        }
    }
}

private fun requiredDreisamPermissions(): List<String> = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    else -> emptyList()
}
