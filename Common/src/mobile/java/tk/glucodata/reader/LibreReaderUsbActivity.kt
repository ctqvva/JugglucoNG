package tk.glucodata.reader

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import tk.glucodata.R
import tk.glucodata.data.journal.JournalInsulinPreset
import tk.glucodata.ui.JugglucoTheme
import tk.glucodata.ui.MobileThemePreferences
import tk.glucodata.ui.journal.presentation
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.util.GlucoseFormatter
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean

internal class UsbHidIo(
    private val conn: UsbDeviceConnection,
    private val iface: UsbInterface,
    private val stopped: () -> Boolean,
) : HidIo {
    private val epIn: UsbEndpoint
    private val epOut: UsbEndpoint?

    init {
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.type != UsbConstants.USB_ENDPOINT_XFER_INT) continue
            if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
        }
        epIn = inEp ?: throw FreeStyleProtocolException("Reader has no interrupt IN endpoint")
        epOut = outEp
    }

    override fun write(report: ByteArray) {
        if (stopped()) throw FreeStyleProtocolException("Stopped")
        val n = if (epOut != null) conn.bulkTransfer(epOut, report, report.size, 2_000)
        else conn.controlTransfer(0x21, 0x09, 0x0200, iface.id, report, report.size, 2_000)
        if (n < 0) throw FreeStyleProtocolException("USB write failed")
    }

    override fun read(timeoutMs: Int): ByteArray? {
        if (stopped()) return null
        val buf = ByteArray(maxOf(64, epIn.maxPacketSize))
        val n = conn.bulkTransfer(epIn, buf, buf.size, timeoutMs)
        return if (n <= 0) null else buf.copyOf(64)
    }
}

internal sealed interface ReaderUi {
    data object Idle : ReaderUi
    data class Reading(val connected: Boolean) : ReaderUi
    data class Review(val preview: ReaderPreview) : ReaderUi
    data object Importing : ReaderUi
    data class Done(val result: ReaderImportResult) : ReaderUi
    data object NothingNew : ReaderUi
    data class Failed(val message: String) : ReaderUi
}

/** Outlives the activity, so a recreated one shows the same import instead of starting another. */
internal class LibreReaderViewModel(app: Application) : AndroidViewModel(app) {
    private val state = MutableStateFlow<ReaderUi>(ReaderUi.Idle)
    val ui: StateFlow<ReaderUi> = state

    @Volatile var unplugged = false
    @Volatile private var stopped = false

    private val importer = LibreReaderImport(app)

    fun start(device: UsbDevice) {
        val now = state.value
        if (now is ReaderUi.Reading || now is ReaderUi.Review || now == ReaderUi.Importing) return
        exclusive(ReaderUi.Reading(false)) {
            val (serial, records) = readReader(device)
            val preview = importer.preview(serial, records)
            if (preview.glucose.isEmpty() && preview.items.isEmpty()) ReaderUi.NothingNew else ReaderUi.Review(preview)
        }
    }

    fun import(preview: ReaderPreview, choices: ReaderChoices) {
        exclusive(ReaderUi.Importing) { ReaderUi.Done(importer.import(preview, choices)) }
    }

    fun fail(message: String) {
        state.value = ReaderUi.Failed(message)
    }

    /** One reader import at a time in the whole app. */
    private fun exclusive(first: ReaderUi, work: suspend () -> ReaderUi) {
        if (!RUNNING.compareAndSet(false, true)) return
        state.value = first
        viewModelScope.launch(Dispatchers.IO) {
            try {
                state.value = work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(LOG_ID, "reader import failed", e)
                val app = getApplication<Application>()
                state.value = ReaderUi.Failed(
                    if (unplugged) app.getString(R.string.libre_reader_unplugged)
                    else app.getString(R.string.libre_reader_failed, e.message ?: e.javaClass.simpleName)
                )
            } finally {
                RUNNING.set(false)
            }
        }
    }

    /** The reader answers with garbage for 20-40 s after it is plugged in, so the handshake is retried. */
    private fun readReader(dev: UsbDevice): Pair<String, List<ReaderRecord>> {
        val usb = getApplication<Application>().getSystemService(Context.USB_SERVICE) as UsbManager
        val conn = usb.openDevice(dev) ?: throw FreeStyleProtocolException("Cannot open the reader")
        val iface = (0 until dev.interfaceCount).map(dev::getInterface)
            .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_HID } ?: dev.getInterface(0)
        try {
            if (!conn.claimInterface(iface, true)) throw FreeStyleProtocolException("Cannot claim the reader")
            val io = UsbHidIo(conn, iface) { stopped || unplugged }
            var last: Throwable? = null
            repeat(CONNECT_ATTEMPTS) { attempt ->
                val session = FreeStyleHidSession(io)
                try {
                    session.drain()
                    session.connect()
                } catch (e: FreeStyleProtocolException) {
                    last = e
                    Log.w(LOG_ID, "attempt ${attempt + 1}: ${e.message}")
                    var waited = 0L
                    while (attempt < CONNECT_ATTEMPTS - 1 && waited < RETRY_DELAY_MS && !stopped && !unplugged) {
                        Thread.sleep(500)
                        waited += 500
                    }
                    if (stopped || unplugged) throw e
                    return@repeat
                }
                Log.i(LOG_ID, "connected after ${attempt + 1} attempt(s)")
                state.value = ReaderUi.Reading(true)
                // Only the handshake is retried: a reader that fails once connected fails the same way again.
                return importer.read(session)
            }
            throw last ?: FreeStyleProtocolException("Reader did not answer")
        } finally {
            runCatching { conn.releaseInterface(iface) }
            conn.close()
        }
    }

    override fun onCleared() {
        stopped = true
    }

    companion object {
        private const val LOG_ID = "LibreReaderUsb"
        private const val CONNECT_ATTEMPTS = 9
        private const val RETRY_DELAY_MS = 10_000L
        private val RUNNING = AtomicBoolean(false)
    }
}

class LibreReaderUsbActivity : ComponentActivity() {
    private val model: LibreReaderViewModel by viewModels()
    private var device: UsbDevice? = null
    private var permissionReceiver: BroadcastReceiver? = null
    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val gone = intentDevice(i) ?: return
            if (gone.deviceName == device?.deviceName) model.unplugged = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        device = intentDevice(intent) ?: findReader()
        val dev = device
        if (dev == null && model.ui.value == ReaderUi.Idle) {
            finish()
            return
        }
        val themeMode = MobileThemePreferences.read(this)
        ContextCompat.registerReceiver(this, detachReceiver, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        setContent {
            JugglucoTheme(themeMode = themeMode) {
                val ui by model.ui.collectAsStateWithLifecycle()
                val busy = ui is ReaderUi.Reading || ui is ReaderUi.Importing
                LaunchedEffect(busy) {
                    if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                ReaderDialog(ui = ui, onImport = model::import, onClose = ::finish)
            }
        }
        // A recreated activity shows what the model already holds rather than reading again.
        if (dev != null && (savedInstanceState == null || model.ui.value == ReaderUi.Idle)) withPermission(dev) { model.start(dev) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val dev = intentDevice(intent) ?: return
        device = dev
        model.unplugged = false
        withPermission(dev) { model.start(dev) }
    }

    override fun onDestroy() {
        permissionReceiver?.let { runCatching { unregisterReceiver(it) } }
        runCatching { unregisterReceiver(detachReceiver) }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun intentDevice(intent: Intent?): UsbDevice? {
        val d: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else intent?.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        return d?.takeIf(::isReader)
    }

    private fun findReader(): UsbDevice? =
        (getSystemService(Context.USB_SERVICE) as UsbManager).deviceList.values.firstOrNull(::isReader)

    private fun isReader(d: UsbDevice) = d.vendorId == VENDOR_ABBOTT && d.productId == PRODUCT_LIBRE2_READER

    private fun withPermission(dev: UsbDevice, then: () -> Unit) {
        val usb = getSystemService(Context.USB_SERVICE) as UsbManager
        if (usb.hasPermission(dev)) return then()
        if (permissionReceiver != null) return
        val action = "$packageName.LIBRE_READER_USB_PERMISSION"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                runCatching { unregisterReceiver(this) }
                permissionReceiver = null
                if (usb.hasPermission(dev)) then() else model.fail(getString(R.string.libre_reader_permission_denied))
            }
        }
        permissionReceiver = receiver
        ContextCompat.registerReceiver(this, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        usb.requestPermission(dev, PendingIntent.getBroadcast(this, 0, Intent(action).setPackage(packageName), flags))
    }

    companion object {
        const val VENDOR_ABBOTT = 0x1A61
        const val PRODUCT_LIBRE2_READER = 0x3950
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ReaderDialog(
    ui: ReaderUi,
    onImport: (ReaderPreview, ReaderChoices) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val review = ui as? ReaderUi.Review
    var choices by remember(review) { mutableStateOf(review?.let { initialChoices(context, it.preview) }) }
    val busy = ui is ReaderUi.Reading || ui is ReaderUi.Importing || ui == ReaderUi.Idle
    val failed = ui is ReaderUi.Failed || (ui as? ReaderUi.Done)?.result?.failed?.let { it > 0 } == true
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        properties = DialogProperties(dismissOnBackPress = !busy, dismissOnClickOutside = false),
        icon = {
            Icon(
                when {
                    failed -> Symbols.ErrorFilled
                    busy -> Symbols.SyncFilled
                    ui is ReaderUi.Done -> Symbols.CheckCircleFilled
                    ui == ReaderUi.NothingNew -> Symbols.DoneAllFilled
                    else -> Symbols.CloudDownloadFilled
                },
                contentDescription = null,
                tint = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
        },
        title = { Text(stringResource(R.string.libre_reader_title)) },
        text = {
            when (ui) {
                ReaderUi.Idle, is ReaderUi.Reading, ReaderUi.Importing -> Column {
                    if (ui is ReaderUi.Reading) {
                        Text(
                            stringResource(if (ui.connected) R.string.libre_reader_reading else R.string.libre_reader_connecting),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Spacer(Modifier.height(20.dp))
                    }
                    LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                is ReaderUi.Review -> choices?.let { c -> ReviewContent(ui.preview, c) { choices = it } }
                is ReaderUi.Done -> DoneContent(ui.result)
                ReaderUi.NothingNew -> Text(stringResource(R.string.libre_reader_nothing_body), style = MaterialTheme.typography.bodyMedium)
                is ReaderUi.Failed -> Text(ui.message, style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = {
            if (review != null) {
                val c = choices
                Button(
                    onClick = { if (c != null) onImport(review.preview, c) },
                    enabled = c != null && canImport(review.preview, c),
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.food_import)) }
            } else if (!busy) {
                Button(onClick = onClose, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.close)) }
            }
        },
        dismissButton = if (review != null) {
            {
                TextButton(onClick = onClose, shapes = ButtonDefaults.shapes(), contentPadding = ButtonDefaults.TextButtonContentPadding) {
                    Text(stringResource(R.string.cancel))
                }
            }
        } else null,
    )
}

private fun defaultPreset(context: Context, presets: List<JournalInsulinPreset>, kind: ReaderItemKind): Long? {
    val stored = LibreReaderPrefs.preset(context, kind)
    if (presets.any { it.id == stored }) return stored
    return presets.filter { it.countsTowardIob == (kind == ReaderItemKind.RAPID) }.minByOrNull { it.sortOrder }?.id
}

private fun initialChoices(context: Context, p: ReaderPreview): ReaderChoices {
    val rapid = defaultPreset(context, p.presets, ReaderItemKind.RAPID)
    val long = defaultPreset(context, p.presets, ReaderItemKind.LONG)
    val merges = ReaderImportPlan.matches(p.items, p.handWritten, p.pendingAdoptions)
    return ReaderChoices(
        glucose = LibreReaderPrefs.glucose(context),
        // What a device already logged starts unticked, so the same dose is not counted twice.
        items = ReaderImportPlan.bulkSelectable(p.items, p.pendingAdoptions).filterTo(HashSet()) { merges[it]?.adoptable != false },
        rapidPresetId = rapid,
        longPresetId = long,
        merges = merges,
    )
}

private fun canImport(p: ReaderPreview, c: ReaderChoices): Boolean {
    val chosen = p.items.filter { it.recordId in c.items }
    if (chosen.any { it.kind == ReaderItemKind.RAPID } && c.rapidPresetId == null) return false
    // Nothing ticked is a choice too: confirming it skips these entries for good.
    return !(chosen.any { it.kind == ReaderItemKind.LONG } && c.longPresetId == null)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReviewContent(p: ReaderPreview, c: ReaderChoices, onChange: (ReaderChoices) -> Unit) {
    fun withPresets(rapid: Long?, long: Long?) = c.copy(rapidPresetId = rapid, longPresetId = long)
    val presets = p.presets.associateBy { it.id }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (p.glucose.isNotEmpty()) item {
            CheckRow(stringResource(R.string.libre_reader_glucose, p.glucose.size), null, c.glucose) { onChange(c.copy(glucose = it)) }
        }
        for (kind in listOf(ReaderItemKind.RAPID, ReaderItemKind.LONG)) {
            if (p.items.none { it.kind == kind }) continue
            item(key = kind.key) {
                Column(Modifier.padding(top = 10.dp)) {
                    Text(
                        stringResource(if (kind == ReaderItemKind.RAPID) R.string.libre_reader_rapid else R.string.libre_reader_long),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    val selected = if (kind == ReaderItemKind.RAPID) c.rapidPresetId else c.longPresetId
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        p.presets.forEach { preset ->
                            FilterChip(
                                selected = preset.id == selected,
                                onClick = {
                                    onChange(if (kind == ReaderItemKind.RAPID) withPresets(preset.id, c.longPresetId) else withPresets(c.rapidPresetId, preset.id))
                                },
                                label = { Text(preset.displayName) },
                                shapes = FilterChipDefaults.shapes(),
                            )
                        }
                    }
                }
            }
        }
        if (p.items.isNotEmpty()) item {
            Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.clone_history_journal), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                val selectable = ReaderImportPlan.bulkSelectable(p.items, p.pendingAdoptions)
                val all = c.items.containsAll(selectable) && c.items.isNotEmpty()
                TextButton(
                    onClick = { onChange(c.copy(items = if (all) emptySet() else c.items + selectable)) },
                    enabled = all || selectable.isNotEmpty(),
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                ) { Text(stringResource(if (all) R.string.insulin_pen_select_none else R.string.insulin_pen_select_all)) }
            }
        }
        items(p.items, key = { it.recordId }) { item ->
            val presetId = when (item.kind) {
                ReaderItemKind.RAPID -> c.rapidPresetId
                ReaderItemKind.LONG -> c.longPresetId
                else -> null
            }
            CheckRow(
                itemText(item, presetId?.let(presets::get)),
                c.merges[item.recordId],
                item.recordId in c.items,
                time = item.timeMs,
                retryWarning = item.recordId in p.pendingAdoptions,
            ) { on -> onChange(c.copy(items = if (on) c.items + item.recordId else c.items - item.recordId)) }
        }
    }
}

@Composable
private fun itemText(item: ReaderItem, preset: JournalInsulinPreset?): String {
    val context = LocalContext.current
    val amount = item.amount?.let { if (it % 1.0 == 0.0) it.toLong().toString() else it.toString() }.orEmpty()
    return when (item.kind) {
        ReaderItemKind.RAPID, ReaderItemKind.LONG ->
            listOfNotNull(stringResource(R.string.insulin_pen_units, amount), preset?.displayName).joinToString(" · ")
        ReaderItemKind.CARBS -> stringResource(R.string.unit_carbs_value, amount)
        ReaderItemKind.STRIP -> {
            val mmol = GlucoseFormatter.isMmolApp()
            val value = GlucoseFormatter.formatFromMgDl(item.amount?.toFloat() ?: 0f, mmol)
            "$value ${stringResource(if (mmol) R.string.unit_mmol else R.string.unit_mg)} · ${stringResource(R.string.journal_type_fingerstick)}"
        }
        ReaderItemKind.NOTE -> LibreReaderImport.noteText(context, item)
    }
}

@Composable
private fun CheckRow(text: String, match: HandWrittenEntry?, checked: Boolean, time: Long? = null, retryWarning: Boolean = false, onCheckedChange: (Boolean) -> Unit) {
    val dateTime = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    val hour = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier
                .toggleable(value = checked, role = Role.Checkbox, onValueChange = onCheckedChange)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = checked, onCheckedChange = null)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(text, style = MaterialTheme.typography.bodyLarge)
                if (retryWarning) {
                    Text(
                        stringResource(R.string.libre_reader_adoption_retry),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (time != null) {
                    Text(dateTime.format(Date(time)), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            val existing = match?.takeUnless { it.adoptable }?.source?.presentation()
            if (match != null && existing != null) {
                val at = hour.format(Date(match.timeMs))
                val label = stringResource(existing.labelRes) + " " + at
                Row(
                    Modifier.semantics(mergeDescendants = true) { contentDescription = label },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(existing.icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    Text(at, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            } else if (match != null) {
                val at = hour.format(Date(match.timeMs))
                val label = stringResource(R.string.insulin_pen_replaces, at)
                Row(
                    Modifier.semantics(mergeDescendants = true) { contentDescription = label },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Icon(Symbols.EditNoteFilled, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    Icon(Symbols.ArrowRightAltFilled, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                    Icon(Symbols.DevicesFilled, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(at, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun DoneContent(r: ReaderImportResult) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.libre_reader_done, r.readings, r.added + r.merged), style = MaterialTheme.typography.bodyMedium)
        if (r.merged > 0) Text(stringResource(R.string.libre_reader_merged, r.merged), style = MaterialTheme.typography.bodyMedium)
        if (r.failed > 0) {
            Text(stringResource(R.string.libre_reader_some_failed, r.failed), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
    }
}
