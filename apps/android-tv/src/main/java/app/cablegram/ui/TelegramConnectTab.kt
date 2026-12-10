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

/**
 * The Telegram tab while this TV isn't signed in to Telegram: a Telegram QR code with the steps to scan it, so the viewer
 * can sign in right here. For an account with no Telegram yet the code shows at once (as "Connect Telegram on this TV" in
 * Settings); for an account whose Telegram is already connected elsewhere, the viewer first chooses to sign this TV in,
 * since a two-step password is collected before anything goes to Telegram (see [TvTelegramStatus.NotSignedIn]).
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
    onBackToMenu: () -> Unit,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    // The viewer chose "Connect this TV" for an account whose Telegram is connected elsewhere.
    var signInChosen by remember { mutableStateOf(false) }
    // No Telegram on this account yet: start at once, so the tab opens on the QR code.
    LaunchedEffect(status == TvTelegramStatus.CanConnect) {
        if (status == TvTelegramStatus.CanConnect) onConnect()
    }
    val notSignedIn = status as? TvTelegramStatus.NotSignedIn
    LaunchedEffect(signInChosen, notSignedIn?.twoStep) {
        if (signInChosen && notSignedIn?.twoStep == false) onSignInWithoutPassword()
    }
    val askPassword = status is TvTelegramStatus.NeedsPassword || (signInChosen && notSignedIn != null && notSignedIn.twoStep != false)
    if (askPassword) {
        BackHandler { if (status is TvTelegramStatus.NeedsPassword) onBackToMenu() else signInChosen = false }
        TelegramPasswordStep(
            status, onPassword, onAskPhone, onCancelPasswordRequest,
            onNoPassword = if (notSignedIn != null && notSignedIn.twoStep == null) onSignInWithoutPassword else null,
        ) {
            Button(onClick = { signInChosen = false; onBackToMenu() }, colors = ButtonDefaults.colors(containerColor = PanelRaised)) {
                Text(ui.getString(R.string.ui_back_to_library_008e42))
            }
        }
        return
    }
    BackHandler(onBack = onBackToMenu)
    when (status) {
        is TvTelegramStatus.WaitingForPhone -> TelegramQrPanel(status, onCancel = onCancel.takeIf { status.standalone }, onBackToMenu = onBackToMenu)
        is TvTelegramStatus.NotSignedIn -> TelegramTabMessage(
            ui.getString(R.string.tg_tab_intro),
            primary = ui.getString(R.string.ui_connect_this_tv_8474b0) to { signInChosen = true },
            onBackToMenu = onBackToMenu,
        )
        is TvTelegramStatus.Problem -> TelegramTabMessage(status.message, error = true, onBackToMenu = onBackToMenu)
        else -> TelegramTabMessage(ui.getString(R.string.ui_connecting_to_telegram_06a2ff), onBackToMenu = onBackToMenu)
    }
}

@Composable
private fun TelegramTabMessage(
    message: String,
    error: Boolean = false,
    primary: Pair<String, () -> Unit>? = null,
    onBackToMenu: () -> Unit,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    val focus = remember { FocusRequester() }
    LaunchedEffect(primary != null) { withFrameNanos { }; runCatching { focus.requestFocus() } }
    Column(
        Modifier.fillMaxSize().background(InkDeep).padding(horizontal = 48.dp, vertical = 32.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(ui.getString(R.string.tg_tab_title), color = Paper, fontSize = 34.sp, fontWeight = FontWeight.Bold)
        Text(message, color = if (error) Coral else Muted, fontSize = 18.sp, lineHeight = 25.sp)
        Text(ui.getString(R.string.ui_cablegram_is_an_unofficial_app_not_made_or_endorsed_by_5de578), color = Slate, fontSize = 14.sp, lineHeight = 19.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (primary != null) {
                Button(onClick = primary.second, modifier = Modifier.focusRequester(focus)) { Text(primary.first) }
                Button(onClick = onBackToMenu, colors = ButtonDefaults.colors(containerColor = PanelRaised)) { Text(ui.getString(R.string.ui_back_to_library_008e42)) }
            } else {
                Button(onClick = onBackToMenu, modifier = Modifier.focusRequester(focus), colors = ButtonDefaults.colors(containerColor = PanelRaised)) {
                    Text(ui.getString(R.string.ui_back_to_library_008e42))
                }
            }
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
            listOf(R.string.tg_tab_step_open, R.string.tg_tab_step_devices, R.string.tg_tab_step_scan).forEachIndexed { i, step ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("${i + 1}", color = Cyan, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(ui.getString(step), color = Paper, fontSize = 20.sp, lineHeight = 27.sp)
                }
            }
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
