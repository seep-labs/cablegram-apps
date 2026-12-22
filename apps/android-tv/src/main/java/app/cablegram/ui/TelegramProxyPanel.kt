package app.cablegram.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Text
import app.cablegram.R
import app.cablegram.TvProxyRequests
import app.cablegram.telegram.TelegramProxies
import app.cablegram.telegram.TelegramProxy
import kotlinx.coroutines.launch

/** The proxy fields a viewer types one at a time, so the TV keyboard never covers the rest. */
private enum class ProxyField { LINK, SERVER, PORT, SECRET, USERNAME, PASSWORD }

private sealed interface ProxyPage {
    data object Overview : ProxyPage
    data object FromPhone : ProxyPage
    data class Edit(val draft: TelegramProxy) : ProxyPage
}

/**
 * Settings → Telegram proxy on the TV (issue #242), full screen over whatever is open. Works before pairing and before Telegram
 * sign-in. [deviceId] is this TV's id when it is signed in to a Cablegram account; only then can a phone send it a proxy.
 */
@Composable
internal fun TelegramProxyPanel(deviceId: String?, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        var page by remember { mutableStateOf<ProxyPage>(ProxyPage.Overview) }
        Box(Modifier.fillMaxSize().background(Ink).padding(horizontal = 72.dp, vertical = 48.dp)) {
            when (val current = page) {
                ProxyPage.Overview -> ProxyOverview(
                    canGetFromPhone = deviceId != null,
                    onGetFromPhone = { page = ProxyPage.FromPhone },
                    onEdit = { start -> page = ProxyPage.Edit(start) },
                    onClose = onClose,
                )
                ProxyPage.FromPhone -> ProxyFromPhone(deviceId.orEmpty(), onDone = { page = ProxyPage.Overview })
                is ProxyPage.Edit -> ProxyEditor(current.draft, onDone = { page = ProxyPage.Overview })
            }
        }
    }
}

@Composable
private fun ProxyOverview(canGetFromPhone: Boolean, onGetFromPhone: () -> Unit, onEdit: (TelegramProxy) -> Unit, onClose: () -> Unit) {
    val ui = LocalContext.current.resources
    val scope = rememberCoroutineScope()
    val saved by TelegramProxies.saved.collectAsState()
    var problem by remember { mutableStateOf<String?>(null) }
    val firstFocus = remember { FocusRequester() }
    BackHandler(onBack = onClose)
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { firstFocus.requestFocus() } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(ui.getString(R.string.proxy_title), color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
        Text(ui.getString(R.string.proxy_intro), color = Muted, fontSize = 17.sp, lineHeight = 24.sp, modifier = Modifier.widthIn(max = 820.dp))
        val proxy = saved
        Text(
            when {
                proxy == null -> ui.getString(R.string.proxy_none)
                proxy.enabled -> ui.getString(R.string.proxy_in_use, proxy.address)
                else -> ui.getString(R.string.proxy_saved_off, proxy.address)
            },
            color = if (proxy?.enabled == true) Cyan else Paper, fontSize = 19.sp, fontWeight = FontWeight.SemiBold,
        )
        problem?.let { Text(it, color = Coral, fontSize = 15.sp) }
        if (proxy != null) ProxyTestRow(proxy)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (proxy != null) {
                Button(
                    onClick = { scope.launch { problem = TelegramProxies.save(proxy.copy(enabled = !proxy.enabled))?.let { ui.getString(R.string.proxy_save_failed) } } },
                    modifier = Modifier.focusRequester(firstFocus), colors = ButtonDefaults.colors(containerColor = PanelRaised),
                ) { Text(if (proxy.enabled) ui.getString(R.string.proxy_turn_off) else ui.getString(R.string.proxy_turn_on)) }
            }
            if (canGetFromPhone) {
                Button(
                    onClick = onGetFromPhone,
                    modifier = if (proxy == null) Modifier.focusRequester(firstFocus) else Modifier,
                    colors = ButtonDefaults.colors(containerColor = PanelRaised),
                ) { Text(ui.getString(R.string.proxy_get_from_phone)) }
            }
            Button(
                onClick = { onEdit(proxy ?: TelegramProxy(TelegramProxy.Type.MTPROTO, "", 443)) },
                modifier = if (proxy == null && !canGetFromPhone) Modifier.focusRequester(firstFocus) else Modifier,
                colors = ButtonDefaults.colors(containerColor = PanelRaised),
            ) { Text(if (proxy == null) ui.getString(R.string.proxy_enter_details) else ui.getString(R.string.proxy_edit)) }
            if (proxy != null) {
                Button(onClick = { scope.launch { TelegramProxies.save(null) } }, colors = ButtonDefaults.colors(containerColor = PanelRaised)) {
                    Text(ui.getString(R.string.proxy_remove), color = Coral)
                }
            }
            Button(onClick = onClose, colors = ButtonDefaults.colors(containerColor = PanelRaised)) { Text(ui.getString(R.string.ui_back_76900f)) }
        }
        if (!canGetFromPhone) Text(ui.getString(R.string.proxy_phone_needs_account), color = Slate, fontSize = 14.sp, lineHeight = 20.sp)
    }
}

/** "Test" and its result: how long Telegram takes to answer through [proxy]. Nothing is saved. */
@Composable
private fun ProxyTestRow(proxy: TelegramProxy) {
    val ui = LocalContext.current.resources
    val scope = rememberCoroutineScope()
    var testing by remember(proxy) { mutableStateOf(false) }
    var result by remember(proxy) { mutableStateOf<Result<Long>?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Button(
            onClick = {
                testing = true
                result = null
                scope.launch { result = TelegramProxies.ping(proxy); testing = false }
            },
            enabled = !testing,
            colors = ButtonDefaults.colors(containerColor = PanelRaised),
        ) { Text(if (testing) ui.getString(R.string.proxy_testing) else ui.getString(R.string.proxy_test)) }
        result?.let {
            val ms = it.getOrNull()
            Text(
                if (ms != null) ui.getString(R.string.proxy_test_ok, ms.toInt()) else ui.getString(R.string.proxy_test_failed),
                color = if (ms != null) Cyan else Coral, fontSize = 16.sp,
            )
        }
    }
}

/** The one-time key as a QR, for the phone's "Send to a TV". The proxy it sends is confirmed in [ReceivedProxyDialog]. */
@Composable
private fun ProxyFromPhone(deviceId: String, onDone: () -> Unit) {
    val ui = LocalContext.current.resources
    val link = remember(deviceId) { TvProxyRequests.start(deviceId) }
    DisposableEffect(link) { onDispose { TvProxyRequests.stop() } }
    // The phone's proxy arrived and the viewer answered: back to the overview, which shows it.
    val received = TvProxyRequests.received
    var seen by remember { mutableStateOf(false) }
    LaunchedEffect(received) { if (received != null) seen = true else if (seen) onDone() }
    BackHandler(onBack = onDone)
    val cancelFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { cancelFocus.requestFocus() } }
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(48.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(ui.getString(R.string.proxy_get_from_phone), color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
            Text(ui.getString(R.string.proxy_from_phone_steps), color = Muted, fontSize = 18.sp, lineHeight = 26.sp)
            Text(ui.getString(R.string.proxy_from_phone_private), color = Slate, fontSize = 15.sp, lineHeight = 22.sp)
            Button(onClick = onDone, modifier = Modifier.focusRequester(cancelFocus), colors = ButtonDefaults.colors(containerColor = PanelRaised)) {
                Text(ui.getString(R.string.ui_cancel_19766e))
            }
        }
        val qr = remember(link) { createQrBitmap(link, 520, margin = 1).asImageBitmap() }
        Image(bitmap = qr, contentDescription = ui.getString(R.string.proxy_qr_description), modifier = Modifier.size(340.dp).clip(RoundedCornerShape(12.dp)))
    }
}

/** Every field as a row; a text field opens on its own, at the top, so the TV keyboard never hides it. */
@Composable
private fun ProxyEditor(start: TelegramProxy, onDone: () -> Unit) {
    val ui = LocalContext.current.resources
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(start) }
    var editing by remember { mutableStateOf<ProxyField?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    // Back from a field, the remote is on that field's row again, not on the first one.
    var lastField by remember { mutableStateOf<ProxyField?>(null) }
    var lastRow by remember { mutableStateOf("link") }
    val field = editing
    if (field != null) {
        ProxyFieldInput(
            field = field,
            initial = when (field) {
                ProxyField.LINK -> ""
                ProxyField.SERVER -> draft.server
                ProxyField.PORT -> draft.port.takeIf { it > 0 }?.toString().orEmpty()
                ProxyField.SECRET -> draft.secret
                ProxyField.USERNAME -> draft.username
                ProxyField.PASSWORD -> draft.password
            },
            onDone = { text ->
                error = null
                when (field) {
                    ProxyField.LINK -> TelegramProxy.fromLink(text)?.let { draft = it } ?: run { error = ui.getString(R.string.proxy_not_a_link) }
                    ProxyField.SERVER -> draft = draft.copy(server = text.trim())
                    ProxyField.PORT -> draft = draft.copy(port = text.trim().toIntOrNull() ?: 0)
                    ProxyField.SECRET -> draft = draft.copy(secret = text.trim())
                    ProxyField.USERNAME -> draft = draft.copy(username = text)
                    ProxyField.PASSWORD -> draft = draft.copy(password = text)
                }
                lastField = field
                editing = null
            },
            onCancel = { lastField = field; editing = null },
        )
        return
    }
    BackHandler(onBack = onDone)
    val rows = remember { mapOf("link" to FocusRequester(), "type" to FocusRequester(), "server" to FocusRequester(), "port" to FocusRequester(), "secret" to FocusRequester(), "username" to FocusRequester(), "password" to FocusRequester()) }
    val firstFocus = rows.getValue("link")
    LaunchedEffect(Unit) {
        withFrameNanos { }
        val row = when (lastField) {
            ProxyField.SERVER -> "server"; ProxyField.PORT -> "port"; ProxyField.SECRET -> "secret"
            ProxyField.USERNAME -> "username"; ProxyField.PASSWORD -> "password"; else -> lastRow
        }
        runCatching { rows.getValue(row).requestFocus() }.onFailure { runCatching { firstFocus.requestFocus() } }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(ui.getString(R.string.proxy_title), color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Text(ui.getString(R.string.proxy_tv_link_hint), color = Muted, fontSize = 15.sp, lineHeight = 22.sp, modifier = Modifier.widthIn(max = 820.dp))
        error?.let { Text(it, color = Coral, fontSize = 15.sp) }
        FieldRow(ui.getString(R.string.proxy_type_link), "", Modifier.focusRequester(firstFocus)) { lastRow = "link"; editing = ProxyField.LINK }
        FieldRow(ui.getString(R.string.proxy_type), typeLabel(ui, draft.type), Modifier.focusRequester(rows.getValue("type"))) {
            lastRow = "type"
            val types = TelegramProxy.Type.entries
            draft = draft.copy(type = types[(types.indexOf(draft.type) + 1) % types.size])
        }
        FieldRow(ui.getString(R.string.proxy_server), draft.server, Modifier.focusRequester(rows.getValue("server"))) { editing = ProxyField.SERVER }
        FieldRow(ui.getString(R.string.proxy_port), draft.port.takeIf { it > 0 }?.toString().orEmpty(), Modifier.focusRequester(rows.getValue("port"))) { editing = ProxyField.PORT }
        if (draft.type == TelegramProxy.Type.MTPROTO) {
            FieldRow(ui.getString(R.string.proxy_secret), masked(draft.secret), Modifier.focusRequester(rows.getValue("secret"))) { editing = ProxyField.SECRET }
        } else {
            FieldRow(ui.getString(R.string.proxy_username), draft.username, Modifier.focusRequester(rows.getValue("username"))) { editing = ProxyField.USERNAME }
            FieldRow(ui.getString(R.string.proxy_password), masked(draft.password), Modifier.focusRequester(rows.getValue("password"))) { editing = ProxyField.PASSWORD }
        }
        draft.problem?.let { problem ->
            if (draft.server.isNotEmpty()) Text(problemText(ui, problem), color = Warning, fontSize = 14.sp)
        }
        if (draft.problem == null) ProxyTestRow(draft)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = {
                    if (draft.problem != null) { error = problemText(ui, draft.problem!!); return@Button }
                    saving = true
                    scope.launch {
                        val failed = TelegramProxies.save(draft.copy(enabled = true))
                        saving = false
                        if (failed == null) onDone() else error = ui.getString(R.string.proxy_save_failed)
                    }
                },
                enabled = !saving,
                colors = ButtonDefaults.colors(containerColor = PanelRaised),
            ) { Text(ui.getString(R.string.proxy_save)) }
            Button(onClick = onDone, colors = ButtonDefaults.colors(containerColor = PanelRaised)) { Text(ui.getString(R.string.ui_cancel_19766e)) }
        }
    }
}

@Composable
private fun FieldRow(label: String, value: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(onClick = onClick, modifier = modifier.widthIn(min = 560.dp), colors = ButtonDefaults.colors(containerColor = PanelRaised)) {
        Row(Modifier.width(560.dp), verticalAlignment = Alignment.CenterVertically) {
            // The button's own content colour, which turns dark on the white focused button.
            Text(label, fontSize = 17.sp, modifier = Modifier.width(220.dp))
            Text(value.ifEmpty { "—" }, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

/** One field with Done and Cancel on the same line, above the TV keyboard. */
@Composable
private fun ProxyFieldInput(field: ProxyField, initial: String, onDone: (String) -> Unit, onCancel: () -> Unit) {
    val ui = LocalContext.current.resources
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    val doneFocus = remember { FocusRequester() }
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(initial.length))) }
    var focused by remember { mutableStateOf(false) }
    BackHandler(onBack = onCancel)
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { focus.requestFocus() }; keyboard?.show() }
    val label = when (field) {
        ProxyField.LINK -> ui.getString(R.string.proxy_type_link)
        ProxyField.SERVER -> ui.getString(R.string.proxy_server)
        ProxyField.PORT -> ui.getString(R.string.proxy_port)
        ProxyField.SECRET -> ui.getString(R.string.proxy_secret)
        ProxyField.USERNAME -> ui.getString(R.string.proxy_username)
        ProxyField.PASSWORD -> ui.getString(R.string.proxy_password)
    }
    fun done() { keyboard?.hide(); onDone(value.text) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(label, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        if (field == ProxyField.LINK) Text(ui.getString(R.string.proxy_link_example), color = Muted, fontSize = 15.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(
                value = value,
                onValueChange = { value = if (field == ProxyField.PORT) it.copy(text = it.text.filter(Char::isDigit).take(5)) else it },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = when (field) {
                        ProxyField.PORT -> KeyboardType.Number
                        ProxyField.PASSWORD -> KeyboardType.Password
                        ProxyField.LINK, ProxyField.SERVER -> KeyboardType.Uri
                        else -> KeyboardType.Ascii
                    },
                    imeAction = ImeAction.Done, autoCorrectEnabled = false,
                ),
                keyboardActions = KeyboardActions(onDone = { done() }),
                visualTransformation = if (field == ProxyField.PASSWORD) PasswordVisualTransformation() else VisualTransformation.None,
                textStyle = TextStyle(color = Paper, fontSize = 20.sp),
                cursorBrush = SolidColor(Cyan),
                modifier = Modifier.weight(1f).focusRequester(focus).onFocusChanged { focused = it.isFocused }
                    .onPreviewKeyEvent { event ->
                        val leave = event.type == KeyEventType.KeyDown && (event.key == Key.DirectionDown ||
                            (event.key == Key.DirectionRight && value.selection.collapsed && value.selection.end == value.text.length))
                        if (leave) runCatching { doneFocus.requestFocus() }
                        leave
                    }
                    .background(PanelRaised, RoundedCornerShape(10.dp))
                    .border(2.dp, if (focused) Cyan else Outline, RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            )
            Button(onClick = ::done, modifier = Modifier.focusRequester(doneFocus), colors = ButtonDefaults.colors(containerColor = PanelRaised)) { Text(ui.getString(R.string.proxy_done)) }
            Button(onClick = onCancel, colors = ButtonDefaults.colors(containerColor = PanelRaised)) { Text(ui.getString(R.string.ui_cancel_19766e)) }
        }
    }
}

/** Asks before using a proxy a phone sent. Cancel has focus, so a stray OK press changes nothing. */
@Composable
internal fun ReceivedProxyDialog() {
    val proxy = TvProxyRequests.received ?: return
    val ui = LocalContext.current.resources
    val scope = rememberCoroutineScope()
    Dialog(onDismissRequest = { TvProxyRequests.received = null }) {
        Column(Modifier.width(600.dp).clip(RoundedCornerShape(22.dp)).background(Panel).padding(32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(ui.getString(R.string.proxy_received_title), color = Color.White, fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold)
            Text(ui.getString(R.string.proxy_received_body, proxy.address), color = Muted, fontSize = 17.sp, lineHeight = 25.sp)
            Spacer(Modifier.height(12.dp))
            val cancelFocus = remember { FocusRequester() }
            LaunchedEffect(Unit) { withFrameNanos { }; runCatching { cancelFocus.requestFocus() } }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { TvProxyRequests.received = null }, modifier = Modifier.focusRequester(cancelFocus)) { Text(ui.getString(R.string.ui_cancel_19766e)) }
                Button(onClick = {
                    TvProxyRequests.received = null
                    scope.launch { TelegramProxies.save(proxy) }
                }) { Text(ui.getString(R.string.proxy_use_it)) }
            }
        }
    }
}

private fun masked(text: String) = if (text.isEmpty()) "" else "•".repeat(minOf(text.length, 8)) + text.takeLast(4)

private fun typeLabel(ui: android.content.res.Resources, type: TelegramProxy.Type) = when (type) {
    TelegramProxy.Type.MTPROTO -> ui.getString(R.string.proxy_mtproto)
    TelegramProxy.Type.SOCKS5 -> ui.getString(R.string.proxy_socks5)
    TelegramProxy.Type.HTTP -> ui.getString(R.string.proxy_http)
}

private fun problemText(ui: android.content.res.Resources, problem: TelegramProxy.Problem) = when (problem) {
    TelegramProxy.Problem.SERVER -> ui.getString(R.string.proxy_bad_server)
    TelegramProxy.Problem.PORT -> ui.getString(R.string.proxy_bad_port)
    TelegramProxy.Problem.SECRET -> ui.getString(R.string.proxy_bad_secret)
}
