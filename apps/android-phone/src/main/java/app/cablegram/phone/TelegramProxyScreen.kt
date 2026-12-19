package app.cablegram.phone

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.cablegram.telegram.ProxyTransfer
import app.cablegram.telegram.TelegramProxies
import app.cablegram.telegram.TelegramProxy
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Settings → Telegram proxy (issue #242): for networks where Telegram is blocked. The proxy stays on this phone; "Send to a TV"
 * seals it to the key a TV shows as a QR, so the control plane that relays it can't read it.
 * [prefill] is a proxy from a link the phone was opened with.
 */
@Composable
internal fun TelegramProxyScreen(viewModel: PhoneViewModel, prefill: TelegramProxy? = null, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val saved by TelegramProxies.saved.collectAsState()
    var editing by remember(saved, prefill) { mutableStateOf(prefill != null || saved == null) }
    var sending by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().background(VlcBlack).systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(20.dp).maestro("telegram_proxy_screen"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        TextButton(onClick = onBack) { Text(stringResource(R.string.ui_close_7d9eb7), color = VlcOrange) }
        Text(stringResource(R.string.proxy_title), color = Color.White, style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.proxy_intro), color = VlcMuted, style = MaterialTheme.typography.bodyMedium)
        val current = saved
        when {
            sending && current != null -> SendProxyToTv(viewModel, current, onDone = { sending = false })
            editing || current == null -> ProxyEditor(start = prefill ?: current, onSaved = { editing = false }, onCancel = if (current != null) ({ editing = false }) else null)
            else -> SavedProxy(current, onEdit = { editing = true }, onSend = { sending = true })
        }
    }
}

@Composable
private fun SavedProxy(proxy: TelegramProxy, onEdit: () -> Unit, onSend: () -> Unit) {
    val scope = rememberCoroutineScope()
    var problem by remember { mutableStateOf<String?>(null) }
    val failed = stringResource(R.string.proxy_save_failed)
    SectionCard(typeName(proxy.type)) {
        Text(proxy.address, color = Color.White, style = MaterialTheme.typography.titleMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.proxy_use), color = Color.White, modifier = Modifier.weight(1f))
            Switch(
                checked = proxy.enabled,
                onCheckedChange = { on -> scope.launch { problem = TelegramProxies.save(proxy.copy(enabled = on))?.let { failed } } },
                colors = SwitchDefaults.colors(uncheckedThumbColor = VlcMuted, uncheckedTrackColor = Color(0xFF15171C), uncheckedBorderColor = VlcMuted),
                modifier = Modifier.maestro("telegram_proxy_enabled"),
            )
        }
        Text(
            if (proxy.enabled) stringResource(R.string.proxy_in_use, proxy.address) else stringResource(R.string.proxy_off),
            color = VlcMuted, style = MaterialTheme.typography.bodySmall,
        )
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        ProxyTest(proxy)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onEdit) { Text(stringResource(R.string.proxy_edit)) }
            OutlinedButton(onClick = onSend, modifier = Modifier.maestro("telegram_proxy_send")) { Text(stringResource(R.string.proxy_send_to_tv)) }
        }
        TextButton(onClick = { scope.launch { TelegramProxies.save(null) } }) {
            Text(stringResource(R.string.proxy_remove), color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun ProxyEditor(start: TelegramProxy?, onSaved: () -> Unit, onCancel: (() -> Unit)?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var type by remember(start) { mutableStateOf(start?.type ?: TelegramProxy.Type.MTPROTO) }
    var server by remember(start) { mutableStateOf(start?.server.orEmpty()) }
    var port by remember(start) { mutableStateOf(start?.port?.toString().orEmpty()) }
    var secret by remember(start) { mutableStateOf(start?.secret.orEmpty()) }
    var username by remember(start) { mutableStateOf(start?.username.orEmpty()) }
    var password by remember(start) { mutableStateOf(start?.password.orEmpty()) }
    var note by remember { mutableStateOf<String?>(null) }
    var showProblems by remember { mutableStateOf(false) }
    val draft = TelegramProxy(type, server.trim(), port.trim().toIntOrNull() ?: 0, secret.trim(), username, password)
    val noLink = stringResource(R.string.proxy_no_link)
    val failed = stringResource(R.string.proxy_save_failed)
    fun fill(proxy: TelegramProxy) {
        type = proxy.type; server = proxy.server; port = proxy.port.toString(); secret = proxy.secret; username = proxy.username; password = proxy.password
        note = null
    }
    // No card title: the screen's own heading already says "Telegram proxy".
    Column(
        Modifier.fillMaxWidth().background(VlcPanel, RoundedCornerShape(20.dp)).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedButton(
            onClick = {
                val text = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
                    ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                TelegramProxy.fromLink(text)?.let(::fill) ?: run { note = noLink }
            },
            modifier = Modifier.fillMaxWidth().maestro("telegram_proxy_paste"),
        ) { Text(stringResource(R.string.proxy_paste_link)) }
        Text(stringResource(R.string.proxy_link_hint), color = VlcMuted, style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TelegramProxy.Type.entries.forEach { option ->
                FilterChip(selected = type == option, onClick = { type = option }, label = { Text(typeName(option)) })
            }
        }
        val problem = draft.problem.takeIf { showProblems }
        OutlinedTextField(
            value = server, onValueChange = { server = it.trim() }, singleLine = true, modifier = Modifier.fillMaxWidth().maestro("telegram_proxy_server"),
            label = { Text(stringResource(R.string.proxy_server)) },
            isError = problem == TelegramProxy.Problem.SERVER,
            supportingText = if (problem == TelegramProxy.Problem.SERVER) ({ Text(stringResource(R.string.proxy_bad_server)) }) else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        OutlinedTextField(
            value = port, onValueChange = { port = it.filter(Char::isDigit).take(5) }, singleLine = true, modifier = Modifier.fillMaxWidth().maestro("telegram_proxy_port"),
            label = { Text(stringResource(R.string.proxy_port)) },
            isError = problem == TelegramProxy.Problem.PORT,
            supportingText = if (problem == TelegramProxy.Problem.PORT) ({ Text(stringResource(R.string.proxy_bad_port)) }) else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        if (type == TelegramProxy.Type.MTPROTO) {
            OutlinedTextField(
                value = secret, onValueChange = { secret = it.trim() }, modifier = Modifier.fillMaxWidth().maestro("telegram_proxy_secret"),
                label = { Text(stringResource(R.string.proxy_secret)) },
                isError = problem == TelegramProxy.Problem.SECRET,
                supportingText = if (problem == TelegramProxy.Problem.SECRET) ({ Text(stringResource(R.string.proxy_bad_secret)) }) else null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
            )
        } else {
            OutlinedTextField(value = username, onValueChange = { username = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.proxy_username)) })
            OutlinedTextField(
                value = password, onValueChange = { password = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.proxy_password)) }, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
        }
        note?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (draft.problem == null) ProxyTest(draft)
        Button(
            onClick = {
                showProblems = true
                if (draft.problem == null) scope.launch {
                    val error = TelegramProxies.save(draft)
                    if (error == null) onSaved() else note = failed
                }
            },
            modifier = Modifier.fillMaxWidth().maestro("telegram_proxy_save"),
        ) { Text(stringResource(R.string.proxy_save)) }
        onCancel?.let { TextButton(onClick = it) { Text(stringResource(R.string.proxy_cancel)) } }
    }
}

/** "Test": how long Telegram takes to answer through [proxy]. Nothing is saved. */
@Composable
private fun ProxyTest(proxy: TelegramProxy) {
    val scope = rememberCoroutineScope()
    var result by remember(proxy) { mutableStateOf<Result<Long>?>(null) }
    var testing by remember(proxy) { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(
            onClick = {
                testing = true
                result = null
                scope.launch {
                    result = TelegramProxies.ping(proxy)
                    testing = false
                }
            },
            enabled = !testing,
            modifier = Modifier.maestro("telegram_proxy_test"),
        ) { Text(if (testing) stringResource(R.string.proxy_testing) else stringResource(R.string.proxy_test)) }
        result?.let {
            val ms = it.getOrNull()
            Text(
                if (ms != null) stringResource(R.string.proxy_test_ok, ms.toInt()) else stringResource(R.string.proxy_test_failed),
                color = if (ms != null) PhoneSuccess else MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** Scan the TV's "Get from phone" QR, seal the proxy to its key, send it to that TV. */
@Composable
private fun SendProxyToTv(viewModel: PhoneViewModel, proxy: TelegramProxy, onDone: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var scan by remember { mutableIntStateOf(0) }
    var sentOk by remember { mutableStateOf(false) }
    val notCode = stringResource(R.string.proxy_not_a_tv_code)
    val unknownTv = stringResource(R.string.proxy_unknown_tv)
    val sendFailed = stringResource(R.string.proxy_send_failed)
    val aTv = stringResource(R.string.proxy_the_tv)
    SectionCard(stringResource(R.string.proxy_send_to_tv)) {
        Text(stringResource(R.string.proxy_send_steps), color = VlcMuted, style = MaterialTheme.typography.bodyMedium)
        if (!busy && !sentOk) key(scan) {
            PairingScanner(Modifier.fillMaxWidth().height(260.dp).clip(RoundedCornerShape(20.dp))) { text ->
                val link = ProxyTransfer.parseKeyLink(text)
                if (link == null) { status = notCode; scan++; return@PairingScanner }
                busy = true
                status = context.getString(R.string.proxy_sending)
                scope.launch {
                    val store = PairingStore(context)
                    val token = store.accountToken
                    val tvName = viewModel.tvs.firstOrNull { it.deviceId == link.deviceId }?.name ?: aTv
                    val sent = if (token == null) CommandSend.Failed else runCatching {
                        CatalogClient(store.apiBaseUrl, store).postCommand(
                            token, ProxyTransfer.COMMAND, targetDeviceId = link.deviceId,
                            arguments = buildJsonObject {
                                put(ProxyTransfer.ARG_REQUEST, link.requestId)
                                put(ProxyTransfer.ARG_SEALED, ProxyTransfer.seal(link, proxy))
                            },
                        )
                    }.getOrDefault(CommandSend.Failed)
                    // Never log the proxy or the sealed bytes: only whether it went.
                    PairLog.i("Telegram proxy to a TV: ${sent::class.simpleName}")
                    status = when (sent) {
                        is CommandSend.Accepted -> context.getString(R.string.proxy_sent, tvName)
                        CommandSend.TargetGone -> unknownTv
                        else -> sendFailed
                    }
                    busy = false
                    if (sent is CommandSend.Accepted) sentOk = true else scan++
                }
            }
        }
        status?.let { Text(it, color = Color.White, style = MaterialTheme.typography.bodyMedium) }
        TextButton(onClick = onDone) { Text(stringResource(R.string.ui_done_11a676)) }
    }
}

@Composable
private fun typeName(type: TelegramProxy.Type): String = when (type) {
    TelegramProxy.Type.MTPROTO -> stringResource(R.string.proxy_mtproto)
    TelegramProxy.Type.SOCKS5 -> stringResource(R.string.proxy_socks5)
    TelegramProxy.Type.HTTP -> stringResource(R.string.proxy_http)
}
