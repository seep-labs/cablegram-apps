package app.cablegram.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.OutlinedButton
import androidx.tv.material3.Text
import android.content.res.Resources
import app.cablegram.R
import app.cablegram.telegram.TgException

/** Pure state machine for standalone TV Telegram sign-in, testable on the JVM. */
enum class StandaloneStep { Consent, Qr, Phone, Code, Password, BotCompleting, Error }

data class StandaloneSignInState(
    val step: StandaloneStep = StandaloneStep.Consent,
    val ageConfirmed: Boolean = false,
    val qrLink: String? = null,
    val phone: String = "+",
    val code: String = "",
    val passwordTriesLeft: Int = 3,
    val errorText: String? = null,
    /** Terms and privacy versions from the server, shown on the consent screen and accepted with it. */
    val termsVersion: String? = null,
    val privacyVersion: String? = null,
    /** TDLib is waiting for a phone number: only then can the number be sent. */
    val phoneReady: Boolean = false,
    /** Several Cablegram accounts use this Telegram: the person picks one in the Cablegram bot. */
    val choosingAccount: Boolean = false,
)

fun mapStandaloneTgError(e: TgException, triesLeft: Int, res: Resources): Pair<String, Boolean> {
    val retry = e.retryAfterSeconds
    if (retry != null) {
        val mins = ((retry + 59) / 60).coerceAtLeast(1)
        return res.getQuantityString(R.plurals.tg_try_again_minutes, mins, mins) to false
    }
    return when {
        e.name.contains("PHONE_NUMBER_INVALID") -> res.getString(R.string.tg_phone_invalid) to false
        e.name.contains("PHONE_CODE_INVALID") || e.name.contains("PHONE_CODE_EXPIRED") -> res.getString(R.string.tg_code_wrong) to false
        e.name.contains("PASSWORD_HASH_INVALID") -> {
            if (triesLeft <= 1) res.getString(R.string.tg_password_too_many) to true
            else res.getQuantityString(R.plurals.tg_password_wrong, triesLeft - 1, triesLeft - 1) to false
        }
        else -> res.getString(R.string.tg_sign_in_failed) to false
    }
}

@Composable
fun TelegramSignInConsentScreen(
    termsVersion: String?,
    privacyVersion: String?,
    onContinue: () -> Unit,
    onPairWithPhone: () -> Unit,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    var ageConfirmed by remember { mutableStateOf(false) }
    var ageMissing by remember { mutableStateOf(false) }
    val ageFocus = remember { FocusRequester() }
    val continueFocus = remember { FocusRequester() }
    BackHandler(onBack = onPairWithPhone)
    LaunchedEffect(Unit) { runCatching { ageFocus.requestFocus() } }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0E1016))
            .padding(48.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text(
            ui.getString(R.string.tg_sign_in_title),
            style = MaterialTheme.typography.headlineMedium,
            color = Color.White,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            if (termsVersion != null && privacyVersion != null) {
                ui.getString(R.string.tg_consent_versions, termsVersion, privacyVersion)
            } else {
                ui.getString(R.string.tg_consent)
            },
            style = MaterialTheme.typography.bodyLarge,
            color = Color(0xFFD0D4DC),
        )
        Text(
            ui.getString(R.string.tg_pair_instead_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = Color(0xFF9BA3B4),
        )
        OutlinedButton(
            onClick = {
                ageConfirmed = !ageConfirmed
                ageMissing = false
                if (ageConfirmed) runCatching { continueFocus.requestFocus() }
            },
            modifier = Modifier.focusRequester(ageFocus),
        ) {
            Text("${if (ageConfirmed) "[x]" else "[ ]"} ${ui.getString(R.string.tg_age_confirm)}")
        }
        if (ageMissing) {
            Text(ui.getString(R.string.tg_age_missing), color = Color(0xFFFF6B6B), style = MaterialTheme.typography.bodyMedium)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Button(
                onClick = { if (ageConfirmed) onContinue() else ageMissing = true },
                modifier = Modifier.focusRequester(continueFocus),
            ) {
                Text(ui.getString(R.string.ui_continue_31fbef))
            }
            OutlinedButton(onClick = onPairWithPhone) {
                Text(ui.getString(R.string.tg_pair_with_phone))
            }
            ProxyEntryButton()
        }
    }
}

@Composable
fun TelegramQrSignInScreen(
    qrBitmap: Bitmap?,
    errorText: String?,
    onUsePhoneNumber: () -> Unit,
    onCancel: () -> Unit,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    val firstFocus = remember { FocusRequester() }
    BackHandler(onBack = onCancel)
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }
    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0E1016))
            .padding(48.dp),
        horizontalArrangement = Arrangement.spacedBy(48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(
                ui.getString(R.string.tg_sign_in_title),
                style = MaterialTheme.typography.headlineMedium,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                ui.getString(R.string.tg_qr_instructions),
                style = MaterialTheme.typography.bodyLarge,
                color = Color(0xFFD0D4DC),
            )
            if (errorText != null) {
                Text(errorText, color = Color(0xFFFF6B6B), style = MaterialTheme.typography.bodyMedium)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Button(onClick = onUsePhoneNumber, modifier = Modifier.focusRequester(firstFocus)) { Text(ui.getString(R.string.tg_use_phone_number)) }
                OutlinedButton(onClick = onCancel) { Text(ui.getString(R.string.ui_cancel_19766e)) }
                ProxyEntryButton()
            }
        }
        Box(
            modifier = Modifier
                .size(280.dp)
                .background(Color.White, RoundedCornerShape(16.dp))
                .padding(6.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (qrBitmap != null) {
                Image(bitmap = qrBitmap.asImageBitmap(), contentDescription = ui.getString(R.string.tg_qr_description), modifier = Modifier.fillMaxSize())
            } else {
                Text(ui.getString(R.string.tg_qr_loading), color = Color.Black)
            }
        }
    }
}

@Composable
fun TelegramPhoneSignInScreen(
    step: StandaloneStep,
    value: String,
    errorText: String?,
    onDigit: (Char) -> Unit,
    onDelete: () -> Unit,
    onSubmitPhoneOrCode: () -> Unit,
    onSubmitPassword: (String) -> Unit,
    onBack: () -> Unit,
    onCancel: () -> Unit,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    var password by remember { mutableStateOf("") }
    val firstFocus = remember { FocusRequester() }
    BackHandler(onBack = onBack)
    LaunchedEffect(step) { runCatching { firstFocus.requestFocus() } }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0E1016))
            .padding(48.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            when (step) {
                StandaloneStep.Phone -> ui.getString(R.string.tg_enter_phone)
                StandaloneStep.Code -> ui.getString(R.string.tg_enter_code)
                else -> ui.getString(R.string.tg_password_title)
            },
            style = MaterialTheme.typography.headlineMedium,
            color = Color.White,
        )
        if (errorText != null) {
            Text(errorText, color = Color(0xFFFF6B6B), style = MaterialTheme.typography.bodyMedium)
        }
        if (step == StandaloneStep.Password) {
            BasicTextField(
                value = password,
                onValueChange = { password = it },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                textStyle = TextStyle(color = Color.White, fontSize = 18.sp),
                cursorBrush = SolidColor(Color.White),
                modifier = Modifier
                    .focusRequester(firstFocus)
                    .width(360.dp)
                    .border(1.dp, Color(0xFF3E4554), RoundedCornerShape(8.dp))
                    .padding(14.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Button(onClick = { onSubmitPassword(password) }) { Text(ui.getString(R.string.tg_submit)) }
                OutlinedButton(onClick = onCancel) { Text(ui.getString(R.string.ui_cancel_19766e)) }
            }
        } else {
            Text(value, style = MaterialTheme.typography.headlineSmall, color = Color.White)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (d in "1234567890") {
                    OutlinedButton(
                        onClick = { onDigit(d) },
                        modifier = if (d == '1') Modifier.focusRequester(firstFocus) else Modifier,
                    ) { Text(d.toString()) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                OutlinedButton(onClick = onDelete) { Text(ui.getString(R.string.ui_delete_e2d0a5)) }
                Button(onClick = onSubmitPhoneOrCode) { Text(ui.getString(R.string.ui_next_1ff57a)) }
                OutlinedButton(onClick = onCancel) { Text(ui.getString(R.string.ui_cancel_19766e)) }
            }
        }
    }
}

/** "Can't connect? Use a proxy", or the proxy in use: where Telegram is blocked, sign-in never starts without one (issue #242). */
@Composable
internal fun ProxyEntryButton() {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    val saved by app.cablegram.telegram.TelegramProxies.saved.collectAsState()
    OutlinedButton(onClick = { app.cablegram.TvProxyRequests.panelOpen = true }) {
        Text(saved?.takeIf { it.enabled }?.let { ui.getString(R.string.proxy_via, it.address) } ?: ui.getString(R.string.proxy_entry))
    }
}
