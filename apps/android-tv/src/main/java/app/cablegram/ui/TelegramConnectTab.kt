package app.cablegram.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Text
import app.cablegram.R
import app.cablegram.TvTelegramStatus

/** Whether the menu offers the Telegram tab: when this TV is signed in, or could sign in, to Telegram. */
fun TvTelegramStatus.offersTelegramTab(): Boolean = this != TvTelegramStatus.Off && this != TvTelegramStatus.ThroughPhone

/** How the viewer signs this TV in to Telegram from the Telegram tab. */
private enum class ConnectMethod { CablegramApp, TelegramQr }

/**
 * The Telegram tab while this TV isn't signed in to Telegram. The viewer picks how: with the Cablegram app on their phone
 * (it approves this TV, or first connects Telegram when the account has none yet), or by scanning a Telegram QR code
 * here. For an account whose Telegram is connected already, a two-step password is collected before anything goes to
 * Telegram (see [TvTelegramStatus.NotSignedIn]); the login link then goes to the phone and shows as the QR code alike.
 */
@Composable
fun TelegramConnectTab(
    status: TvTelegramStatus,
    onConnect: () -> Unit,
    onCancel: () -> Unit,
    onPassword: (String) -> Unit,
    onAskPhone: () -> Unit,
    onCancelPasswordRequest: () -> Unit,
    onSignInWithoutPassword: () -> Unit,
    /** Asks Cablegram again whether the account has Telegram now (the phone may have just connected it). */
    onRecheck: () -> Unit,
    onBackToMenu: () -> Unit,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    var method by remember { mutableStateOf<ConnectMethod?>(null) }
    val noTelegramYet = status == TvTelegramStatus.CanConnect
    // No Telegram on this account yet and the viewer chose the QR code: this TV signs in by itself.
    LaunchedEffect(method, noTelegramYet) {
        if (noTelegramYet && method == ConnectMethod.TelegramQr) onConnect()
    }
    // ...or chose the Cablegram app: wait for the phone to connect Telegram, then go on as for a connected account.
    LaunchedEffect(method, noTelegramYet) {
        while (noTelegramYet && method == ConnectMethod.CablegramApp) {
            kotlinx.coroutines.delay(5_000)
            onRecheck()
        }
    }
    val notSignedIn = status as? TvTelegramStatus.NotSignedIn
    LaunchedEffect(method, notSignedIn?.twoStep) {
        if (method != null && notSignedIn?.twoStep == false) onSignInWithoutPassword()
    }
    val askPassword = status is TvTelegramStatus.NeedsPassword || (method != null && notSignedIn != null && notSignedIn.twoStep != false)
    if (askPassword) {
        BackHandler { if (status is TvTelegramStatus.NeedsPassword) onBackToMenu() else method = null }
        TelegramPasswordStep(
            status, onPassword, onAskPhone, onCancelPasswordRequest,
            onNoPassword = if (notSignedIn != null && notSignedIn.twoStep == null) onSignInWithoutPassword else null,
        ) {
            Button(onClick = { method = null; onBackToMenu() }, colors = ButtonDefaults.colors(containerColor = PanelRaised)) {
                Text(ui.getString(R.string.ui_back_to_library_008e42))
            }
        }
        return
    }
    val backToLibrary = ui.getString(R.string.ui_back_to_library_008e42) to onBackToMenu
    // Where Telegram is blocked, connecting never finishes without one (issue #242).
    val useProxy = (app.cablegram.telegram.TelegramProxies.active?.let { ui.getString(R.string.proxy_via, it.address) } ?: ui.getString(R.string.proxy_entry)) to
        { app.cablegram.TvProxyRequests.panelOpen = true }
    val useQr = ui.getString(R.string.tg_tab_use_qr) to { method = ConnectMethod.TelegramQr }
    when {
        status is TvTelegramStatus.WaitingForPhone && !status.standalone && method == ConnectMethod.CablegramApp -> {
            BackHandler(onBack = onBackToMenu)
            TelegramTabMessage(listOf(ui.getString(R.string.tg_tab_phone_allow)), actions = listOf(useQr, backToLibrary))
        }
        status is TvTelegramStatus.WaitingForPhone -> {
            BackHandler(onBack = onBackToMenu)
            TelegramQrPanel(status, onCancel = { method = null; onCancel() }.takeIf { status.standalone }, onBackToMenu = onBackToMenu)
        }
        (noTelegramYet || notSignedIn != null) && method == null -> {
            BackHandler(onBack = onBackToMenu)
            TelegramTabMessage(
                listOf(ui.getString(R.string.tg_tab_intro), ui.getString(R.string.tg_tab_choose_hint)),
                actions = listOf(
                    ui.getString(R.string.tg_tab_choose_cablegram) to { method = ConnectMethod.CablegramApp },
                    ui.getString(R.string.tg_tab_choose_telegram) to { method = ConnectMethod.TelegramQr },
                    useProxy,
                    backToLibrary,
                ),
            )
        }
        noTelegramYet && method == ConnectMethod.CablegramApp -> {
            BackHandler { method = null }
            TelegramTabMessage(
                emptyList(),
                steps = listOf(ui.getString(R.string.tg_tab_app_step_open), ui.getString(R.string.tg_tab_app_step_import), ui.getString(R.string.tg_tab_app_step_wait)),
                actions = listOf(useQr, ui.getString(R.string.ui_back_76900f) to { method = null }),
            )
        }
        status is TvTelegramStatus.Problem -> {
            BackHandler(onBack = onBackToMenu)
            TelegramTabMessage(listOf(status.message), error = true, actions = listOf(useProxy, backToLibrary))
        }
        else -> {
            BackHandler(onBack = onBackToMenu)
            TelegramTabMessage(listOf(ui.getString(R.string.ui_connecting_to_telegram_06a2ff)), actions = listOf(useProxy, backToLibrary))
        }
    }
}

@Composable
private fun TelegramTabMessage(
    lines: List<String>,
    error: Boolean = false,
    steps: List<String> = emptyList(),
    actions: List<Pair<String, () -> Unit>>,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    val focus = remember { FocusRequester() }
    LaunchedEffect(actions.size, lines, steps) { withFrameNanos { }; runCatching { focus.requestFocus() } }
    Column(
        Modifier.fillMaxSize().background(InkDeep).padding(horizontal = 48.dp, vertical = 32.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(ui.getString(R.string.tg_tab_title), color = Paper, fontSize = 34.sp, fontWeight = FontWeight.Bold)
        lines.forEach { Text(it, color = if (error) Coral else Muted, fontSize = 18.sp, lineHeight = 25.sp) }
        NumberedSteps(steps)
        Text(ui.getString(R.string.ui_cablegram_is_an_unofficial_app_not_made_or_endorsed_by_5de578), color = Slate, fontSize = 14.sp, lineHeight = 19.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            actions.forEachIndexed { i, (label, onClick) ->
                val last = i == actions.lastIndex && actions.size > 1
                Button(
                    onClick = onClick,
                    modifier = if (i == 0) Modifier.focusRequester(focus) else Modifier,
                    colors = if (last || actions.size == 1) ButtonDefaults.colors(containerColor = PanelRaised) else ButtonDefaults.colors(),
                ) { Text(label) }
            }
        }
    }
}

@Composable
private fun NumberedSteps(steps: List<String>) {
    steps.forEachIndexed { i, step ->
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("${i + 1}", color = Cyan, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(step, color = Paper, fontSize = 20.sp, lineHeight = 27.sp)
        }
    }
}

/** The Telegram login QR code, large enough to scan from the sofa, with the steps beside it. */
@Composable
private fun TelegramQrPanel(status: TvTelegramStatus.WaitingForPhone, onCancel: (() -> Unit)?, onBackToMenu: () -> Unit) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { focus.requestFocus() } }
    Row(
        Modifier.fillMaxSize().background(InkDeep).padding(horizontal = 48.dp, vertical = 32.dp),
        horizontalArrangement = Arrangement.spacedBy(48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(ui.getString(R.string.tg_tab_title), color = Paper, fontSize = 34.sp, fontWeight = FontWeight.Bold)
            if (!status.standalone) {
                Text(ui.getString(R.string.tg_tab_or_approve), color = Cyan, fontSize = 18.sp, lineHeight = 25.sp)
            }
            NumberedSteps(listOf(R.string.tg_tab_step_open, R.string.tg_tab_step_devices, R.string.tg_tab_step_scan).map(ui::getString))
            Text(ui.getString(R.string.tg_tab_after_scan), color = Muted, fontSize = 16.sp, lineHeight = 22.sp)
            Text(ui.getString(R.string.ui_this_tv_gets_its_own_session_end_it_any_time_in_telegr_ad0e0a), color = Muted, fontSize = 16.sp, lineHeight = 22.sp)
            Text(ui.getString(R.string.ui_cablegram_is_an_unofficial_app_not_made_or_endorsed_by_5de578), color = Slate, fontSize = 14.sp, lineHeight = 19.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onBackToMenu, modifier = Modifier.focusRequester(focus), colors = ButtonDefaults.colors(containerColor = PanelRaised)) {
                    Text(ui.getString(R.string.ui_back_to_library_008e42))
                }
                if (onCancel != null) {
                    Button(onClick = onCancel, colors = ButtonDefaults.colors(containerColor = PanelRaised)) { Text(ui.getString(R.string.ui_cancel_19766e)) }
                }
            }
        }
        Box(
            Modifier.size(320.dp).background(Color.White, RoundedCornerShape(16.dp)).padding(10.dp),
            contentAlignment = Alignment.Center,
        ) {
            val qr = remember(status.link) { createQrBitmap(status.link, 600, margin = 1).asImageBitmap() }
            Image(bitmap = qr, contentDescription = ui.getString(R.string.tg_qr_description), modifier = Modifier.fillMaxSize())
        }
    }
}
