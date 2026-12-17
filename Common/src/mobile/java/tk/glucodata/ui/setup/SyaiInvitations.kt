package tk.glucodata.ui.setup

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import java.util.Locale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import tk.glucodata.R
import tk.glucodata.drivers.ottai.OttaiCloudClient
import tk.glucodata.drivers.ottai.SyaiSharing
import tk.glucodata.drivers.ottai.SyaiSharing.Scope
import tk.glucodata.drivers.ottai.SyaiSharing.Service
import tk.glucodata.ui.components.AccountPhoneField
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.DeviceCardDefaults
import tk.glucodata.ui.components.DeviceCardGap
import tk.glucodata.ui.components.ExpandableSettingsCard
import tk.glucodata.ui.components.SectionLabel
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.components.SettingsSwitchItem
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.util.ConnectedButtonGroup

private class Pending(val title: Int, val recipient: String, val call: SyaiSharing.Call?)
private class Editor(val recipient: String, val id: Long? = null, val original: Set<Scope> = setOf(Scope.glucoseData)) {
    var scopes by mutableStateOf(original)
    var phone by mutableStateOf(false)
    var address by mutableStateOf("")
    var note by mutableStateOf("")
    val dirty get() = scopes != original || address.isNotEmpty() || note.isNotEmpty()
}

private val Scope.label get() = when (this) {
    Scope.glucoseData -> R.string.readings
    Scope.tir -> R.string.time_in_range
    Scope.graph -> R.string.chart_short_title
    Scope.summary -> R.string.syai_summary
    Scope.logbook -> R.string.journal_title
    Scope.glucoseReport -> R.string.webserver_endpoint_report
}

@Composable
internal fun SyaiInvitations(
    owner: String,
    requestCloud: SyaiRequest = OttaiCloudClient::syaiRequest,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val op = rememberCloudOperation()
    var service by remember { mutableStateOf(Service.LINK) }
    var entries by remember { mutableStateOf<List<SyaiSharing.Entry>?>(null) }
    var editor by remember { mutableStateOf<Editor?>(null) }
    var pending by remember { mutableStateOf<Pending?>(null) }
    var success by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }

    fun request(call: SyaiSharing.Call) =
        requestCloud(context, owner, call.method, call.path, call.fields)

    fun load() {
        entries = null
        val call = SyaiSharing.list(service)
        op.run(R.string.lumiflex_status_load_failed, { SyaiSharing.entries(request(call) as JSONArray) }) {
            entries = it
        }
    }

    fun back() {
        val form = editor
        if (op.busy && (sending || form != null)) return
        if (form == null) close()
        else if (form.dirty) pending = Pending(R.string.lumiflex_discard_changes_title, form.recipient, null)
        else editor = null
    }

    LaunchedEffect(Unit) { load() }
    val inviteTitle = if (service == Service.LINK) R.string.lumiflex_invite_title else R.string.lumiflex_send_invite
    val title = when {
        editor == null -> R.string.syai_invitations
        editor?.id == null -> inviteTitle
        else -> R.string.edit
    }
    SyaiDialog(title, op, ::back, refresh = if (editor == null) ({ success = false; load() }) else null) {
        val form = editor
        if (form == null) {
            ConnectedButtonGroup(options = Service.entries, selectedOption = service, enabled = !op.busy,
                onOptionSelected = {
                    if (!op.busy && service != it) {
                        service = it
                        success = false
                        load()
                    }
                }, label = { Text(it.title) }, labelText = { it.title }, modifier = Modifier.fillMaxWidth())
            FilledTonalButton(
                modifier = Modifier.fillMaxWidth(),
                shapes = ButtonDefaults.shapes(), enabled = !op.busy,
                onClick = { success = false; editor = Editor(service.title) },
            ) {
                Icon(Symbols.PersonAddFilled, null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(inviteTitle))
            }
            if (success) Text(stringResource(R.string.success), color = MaterialTheme.colorScheme.primary)
            if (entries?.isEmpty() == true) SyaiEmptyState(
                if (service == Service.LINK) R.string.lumiflex_no_followers else R.string.no_data_available,
                Symbols.GroupFilled,
            )
            val rows = entries.orEmpty()
            Column(verticalArrangement = Arrangement.spacedBy(DeviceCardGap)) {
                rows.forEach { entry ->
                    val state = when (entry.state) {
                        "CONFIRM" -> stringResource(R.string.syai_confirmed)
                        "NOT_CONFIRM" -> stringResource(R.string.syai_pending)
                        "REJECT" -> stringResource(R.string.syai_declined)
                        "EXPIRED" -> stringResource(R.string.syai_invite_expired)
                        else -> entry.state
                    }
                    val recipient = entry.labels.joinToString("\n")
                    val id = entry.manageableId
                    val position = CardPosition.SINGLE
                    if (id == null) {
                        SettingsItem(title = recipient, subtitle = state, icon = Symbols.PersonFilled, position = position)
                    } else {
                        var expanded by remember(entry) { mutableStateOf(false) }
                        ExpandableSettingsCard(
                            title = recipient, summary = state, icon = Symbols.PersonFilled,
                            expanded = expanded, onExpandedChange = { expanded = it }, position = position,
                        ) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (service == Service.LINK) OutlinedButton(
                                    shapes = ButtonDefaults.shapes(), enabled = !op.busy,
                                    onClick = {
                                        success = false
                                        op.run(R.string.wentwrong, {
                                            SyaiSharing.permissions(request(SyaiSharing.detail(id)) as JSONObject)
                                        }) { editor = Editor(recipient, id, it) }
                                    },
                                ) { Text(stringResource(R.string.edit)) }
                                val action = if (entry.state == "NOT_CONFIRM") R.string.syai_cancel_invite else R.string.syai_stop
                                TextButton(
                                    shapes = ButtonDefaults.shapes(), enabled = !op.busy,
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                    onClick = { pending = Pending(action, recipient, SyaiSharing.disconnect(id)) },
                                ) { Text(stringResource(action)) }
                            }
                        }
                    }
                }
            }
        } else {
            if (form.id == null) {
                InvitationContact(form, enabled = !op.busy)
            } else {
                Text(form.recipient, style = MaterialTheme.typography.titleMedium)
            }
            if (service == Service.LINK) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SectionLabel(stringResource(R.string.settings_section_sharing), topPadding = 0.dp)
                    Scope.entries.forEachIndexed { index, scope ->
                        SettingsSwitchItem(
                            title = stringResource(scope.label),
                            position = ottaiRowPosition(index, Scope.entries.size),
                            checked = scope in form.scopes,
                            enabled = !op.busy, onCheckedChange = {
                                form.scopes = if (it) form.scopes + scope else form.scopes - scope
                            },
                        )
                    }
                }
            }
            val contact = SyaiSharing.contact(form.phone, form.address)
            val action = if (form.id == null) R.string.lumiflex_send_invite else R.string.save
            val labels = Scope.entries.filter { it in form.scopes }.map { stringResource(it.label) }.joinToString(", ")
            Button(modifier = Modifier.fillMaxWidth(), enabled = !op.busy && (if (form.id == null) contact != null else form.dirty) &&
                (service == Service.DOCTOR || form.scopes.isNotEmpty()), onClick = {
                if (form.id != null) {
                    pending = Pending(action, form.recipient + "\n" + labels, SyaiSharing.update(form.id, form.scopes))
                } else if (contact != null) {
                    val recipient = service.title + "\n" + contact.label
                    if (service == Service.DOCTOR) {
                        op.run(R.string.wentwrong, {
                            SyaiSharing.doctor(request(SyaiSharing.verify(contact)) as JSONObject)
                        }) { doctor ->
                            pending = Pending(action, recipient + "\n" + doctor.identity,
                                SyaiSharing.invite(contact, form.note, emptySet(), doctor))
                        }
                    } else pending = Pending(action, recipient + "\n" + labels,
                        SyaiSharing.invite(contact, form.note, form.scopes, null))
                }
            }, shapes = ButtonDefaults.shapes()) { Text(stringResource(action)) }
        }
        pending?.let { item ->
            AlertDialog(onDismissRequest = { pending = null }, title = { Text(stringResource(item.title)) },
                text = { Text(item.recipient) },
                dismissButton = { TextButton(shapes = ButtonDefaults.shapes(), onClick = { pending = null }) { Text(stringResource(R.string.cancel)) } },
                confirmButton = {
                    TextButton(shapes = ButtonDefaults.shapes(), onClick = {
                        pending = null
                        if (item.call == null) editor = null
                        else {
                            sending = true
                            success = false
                            op.run(R.string.wentwrong, { request(item.call) }) {
                                sending = false
                                editor = null
                                success = true
                                load()
                            }
                        }
                    }) { Text(stringResource(R.string.confirm)) }
                })
        }
    }
}

@Composable
private fun InvitationContact(form: Editor, enabled: Boolean) {
    val email = stringResource(R.string.ottai_email_hint)
    val phone = stringResource(R.string.lumiflex_phone_mode)
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = DeviceCardDefaults.Shape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(form.recipient, style = MaterialTheme.typography.titleMedium)
            ConnectedButtonGroup(
                options = listOf(false, true), selectedOption = form.phone, enabled = enabled,
                onOptionSelected = {
                    if (form.phone != it) {
                        form.phone = it
                        form.address = ""
                    }
                },
                label = { Text(if (it) phone else email) },
                labelText = { if (it) phone else email },
                unselectedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            )
            if (form.phone) {
                val locale = LocalConfiguration.current.locales[0]
                val region = SyaiSharing.region(form.address)
                val country = remember(region, locale) {
                    region?.let { Locale.Builder().setRegion(it).build().getDisplayCountry(locale) }
                }
                AccountPhoneField(
                    value = form.address, onValueChange = { form.address = it },
                    prefix = "+", inlinePrefix = true,
                    label = stringResource(R.string.ottai_phone_hint),
                    suffix = country?.let { name ->
                        {
                            Text(name, modifier = Modifier.widthIn(max = 76.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    enabled = enabled,
                    normalizeInput = { raw ->
                        val digits = raw.filterNot { it.isWhitespace() || it in "()-" }.removePrefix("+")
                        if (SyaiSharing.tooLong(digits)) form.address else digits
                    },
                    outputTransformation = OutputTransformation {
                        val code = SyaiSharing.callingCode(asCharSequence().toString())
                        if (code != null && length > code.length) replace(code.length, code.length, " ")
                    },
                    isError = form.address.any { it !in '0'..'9' } ||
                        (form.address.length >= 3 && SyaiSharing.callingCode(form.address) == null),
                )
            } else {
                OutlinedTextField(
                    value = form.address, onValueChange = { form.address = it.trim() },
                    label = { Text(email) }, singleLine = true, enabled = enabled,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email,
                        autoCorrectEnabled = false, imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            OutlinedTextField(
                value = form.note, onValueChange = { form.note = it },
                label = { Text(stringResource(R.string.sms_contact_label)) },
                singleLine = true, enabled = enabled,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
