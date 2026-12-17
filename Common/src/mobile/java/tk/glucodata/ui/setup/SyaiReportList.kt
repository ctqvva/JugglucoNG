package tk.glucodata.ui.setup

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.icu.text.DateIntervalFormat
import android.icu.util.DateInterval
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.io.File
import java.text.DateFormat
import java.util.Date
import org.json.JSONObject
import tk.glucodata.R
import tk.glucodata.drivers.ottai.OttaiCloudClient
import tk.glucodata.drivers.ottai.SyaiReports
import tk.glucodata.ui.components.IconButtonTooltip
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.symbols.Symbols

private class Preview(val bytes: ByteArray, val page: Int, val count: Int, val bitmap: Bitmap)

private fun render(context: Context, bytes: ByteArray, index: Int): Preview {
    val temp = File.createTempFile("syai", ".pdf", context.cacheDir)
    try {
        temp.writeBytes(bytes)
        ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { renderer ->
                renderer.openPage(index).use { page ->
                    val scale = 2000f / maxOf(page.width, page.height)
                    val bitmap = Bitmap.createBitmap((page.width * scale).toInt(), (page.height * scale).toInt(),
                        Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(android.graphics.Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return Preview(bytes, index, renderer.pageCount, bitmap)
                }
            }
        }
    } finally {
        temp.delete()
    }
}

private fun sharePdf(context: Context, bytes: ByteArray): Intent {
    val folder = File(context.cacheDir, "exports/syai").apply { mkdirs() }
    folder.listFiles()?.sortedByDescending { it.lastModified() }?.forEachIndexed { index, file ->
        if (index >= 4 || file.lastModified() < System.currentTimeMillis() - 86_400_000L) file.delete()
    }
    val file = File.createTempFile("Syai-", ".pdf", folder)
    file.writeBytes(bytes)
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    return Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
        type = "application/pdf"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }, null)
}

@Composable
internal fun SyaiReportList(
    owner: String,
    requestCloud: SyaiRequest = OttaiCloudClient::syaiRequest,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val op = rememberCloudOperation()
    var reports by remember { mutableStateOf(emptyList<SyaiReports.Item>()) }
    var next by remember { mutableIntStateOf(0) }
    var preview by remember { mutableStateOf<Preview?>(null) }

    fun request(path: String, fields: JSONObject) =
        requestCloud(context, owner, "POST", path, fields) as JSONObject

    fun load(page: Int) {
        op.run(R.string.syai_reports_error, {
            SyaiReports.Page(request("glucose/token/report/queryReportList", SyaiReports.list(owner, page)))
        }) {
            reports = if (page == 1) it.items else reports + it.items
            next = if (page < it.total && it.items.isNotEmpty()) page + 1 else 0
        }
    }

    fun checkOwner() {
        if (OttaiCloudClient.syaiAccount(context) != owner) throw OttaiCloudClient.SyaiFailure("account")
    }

    LaunchedEffect(Unit) { load(1) }
    val pdf = preview
    key(pdf?.page) {
        SyaiDialog(R.string.syai_reports, op, { if (pdf == null || op.busy) close() else preview = null },
            refresh = if (pdf == null) ({ load(1) }) else null) {
            if (pdf == null) {
                val date = DateFormat.getDateInstance(DateFormat.MEDIUM)
                val interval = DateIntervalFormat.getInstance("yMMMd")
                if (!op.busy && op.error == 0 && reports.isEmpty()) SyaiEmptyState(R.string.syai_reports_empty, Symbols.BarChartFilled)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    reports.forEachIndexed { index, item ->
                        val title = if (item.start != null && item.end != null && item.end >= item.start)
                            interval.format(DateInterval(item.start, item.end))
                        else item.report?.let { date.format(Date(it)) } ?: "PDF"
                        SettingsItem(title = title, subtitle = item.serial.ifBlank { null },
                            icon = Symbols.BarChartFilled, position = ottaiRowPosition(index, reports.size),
                            onClick = {
                                op.run(R.string.syai_unavailable, {
                                    checkOwner()
                                    val data = SyaiReports.download(item, token = { id ->
                                        request("glucose/report/getUrlTokenObj", JSONObject().put("deviceId", id)).getString("url")
                                    })
                                    render(context, requireNotNull(data), 0).also { checkOwner() }
                                }) { preview = it }
                            },
                        )
                    }
                }
                if (next > 0) TextButton(shapes = ButtonDefaults.shapes(), enabled = !op.busy, onClick = { load(next) }) {
                    Text(stringResource(R.string.syai_more))
                }
            } else {
                OutlinedButton(modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes(), enabled = !op.busy, onClick = {
                    op.run(R.string.syai_unavailable, {
                        checkOwner()
                        sharePdf(context, pdf.bytes)
                    }) { intent -> checkOwner(); context.startActivity(intent) }
                }) {
                    Icon(Symbols.ShareFilled, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.report_action_share_pdf))
                }
                val label = stringResource(R.string.report_page_of, pdf.page + 1, pdf.count)
                if (pdf.count > 1) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        for (index in listOf(pdf.page - 1, pdf.page + 1)) {
                            val previous = index < pdf.page
                            if (!previous) Text(label, style = MaterialTheme.typography.labelLarge)
                            val valid = index in 0 until pdf.count
                            val target = if (valid) stringResource(R.string.report_page_of, index + 1, pdf.count) else label
                            IconButtonTooltip(target) {
                                IconButton(shapes = IconButtonDefaults.shapes(), enabled = !op.busy && valid, onClick = {
                                    op.run(R.string.syai_unavailable, {
                                        checkOwner()
                                        render(context, pdf.bytes, index)
                                    }) { preview = it }
                                }) {
                                    Icon(if (previous) Symbols.ArrowBackFilled else Symbols.ArrowForwardFilled, target)
                                }
                            }
                        }
                    }
                }
                var zoom by remember { mutableStateOf(false) }
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val width = maxWidth * (if (zoom) 2f else 1f)
                    Box(Modifier.horizontalScroll(rememberScrollState())) {
                        Image(pdf.bitmap.asImageBitmap(), label,
                            Modifier.width(width).aspectRatio(pdf.bitmap.width.toFloat() / pdf.bitmap.height)
                                .clickable { zoom = !zoom })
                    }
                }
            }
        }
    }
}
