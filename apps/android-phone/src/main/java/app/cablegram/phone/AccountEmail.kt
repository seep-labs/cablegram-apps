package app.cablegram.phone

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/**
 * An account made with Telegram has no email. Adding one (an address, then the code mailed to it) lets the person get
 * back in without Telegram and receive account mail.
 */
@Composable
internal fun AddEmailForm(viewModel: PhoneViewModel) {
    val sentTo = viewModel.addEmailSentTo
    var email by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable(sentTo) { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (sentTo == null) {
            val canSend = email.trim().contains("@") && !viewModel.addEmailBusy
            OutlinedTextField(
                value = email,
                onValueChange = { email = it },
                modifier = Modifier.fillMaxWidth().maestro("add_email_address"),
                singleLine = true,
                label = { Text(stringResource(R.string.ui_email_address_f2488f)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (canSend) viewModel.startAddEmail(email) }),
            )
            Button(
                onClick = { viewModel.startAddEmail(email) },
                enabled = canSend,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).maestro("add_email_send"),
            ) { Text(stringResource(R.string.ui_email_me_a_code_88d420)) }
        } else {
            OutlinedTextField(
                value = code,
                onValueChange = { code = it.filter(Char::isDigit).take(6) },
                modifier = Modifier.fillMaxWidth().maestro("add_email_code"),
                singleLine = true,
                label = { Text(stringResource(R.string.ui_code_340f46)) },
                supportingText = { Text(stringResource(R.string.add_email_code_sent, sentTo)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (code.length == 6 && !viewModel.addEmailBusy) viewModel.verifyAddEmail(code) }),
            )
            Button(
                onClick = { viewModel.verifyAddEmail(code) },
                enabled = code.length == 6 && !viewModel.addEmailBusy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).maestro("add_email_confirm"),
            ) { Text(stringResource(R.string.add_email_confirm)) }
            TextButton(onClick = viewModel::changeAddEmailAddress, enabled = !viewModel.addEmailBusy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.ui_use_a_different_email_b73370))
            }
        }
        viewModel.addEmailMessage?.let { StatusNote(it) }
    }
}

/** Account settings: the email row for an account that has none. */
@Composable
internal fun AddEmailSection(viewModel: PhoneViewModel) {
    if (viewModel.accountHasEmail != false) return
    SectionCard(stringResource(R.string.add_email_title)) {
        Text(stringResource(R.string.add_email_body), color = VlcMuted, style = MaterialTheme.typography.bodySmall)
        AddEmailForm(viewModel)
    }
}

/** Right after signing in to an account without an email, once: suggest adding one. */
@Composable
internal fun AddEmailSuggestion(viewModel: PhoneViewModel) {
    if (!viewModel.addEmailSuggested) return
    AlertDialog(
        onDismissRequest = viewModel::dismissAddEmailSuggestion,
        title = { Text(stringResource(R.string.add_email_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.add_email_body))
                AddEmailForm(viewModel)
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = viewModel::dismissAddEmailSuggestion, modifier = Modifier.maestro("add_email_not_now")) {
                Text(stringResource(R.string.add_email_not_now))
            }
        },
    )
}

/**
 * Connecting another Telegram account than the one the Cablegram account uses replaces it, and TVs signed in with the
 * old one sign out of Telegram. Keeping the old one is the default.
 */
@Composable
internal fun TelegramReplaceDialog(viewModel: PhoneViewModel) {
    val prompt = viewModel.telegramReplacePrompt ?: return
    AlertDialog(
        modifier = Modifier.maestroRoot(),
        onDismissRequest = { viewModel.answerTelegramReplace(false) },
        title = { Text(stringResource(R.string.telegram_replace_title)) },
        text = { Text(stringResource(R.string.telegram_replace_body, prompt.currentName, prompt.newName)) },
        confirmButton = {
            Button(onClick = { viewModel.answerTelegramReplace(false) }, modifier = Modifier.maestro("telegram_replace_keep")) {
                Text(stringResource(R.string.telegram_replace_keep, prompt.currentName))
            }
        },
        dismissButton = {
            TextButton(onClick = { viewModel.answerTelegramReplace(true) }, modifier = Modifier.maestro("telegram_replace_anyway")) {
                Text(stringResource(R.string.telegram_replace_anyway))
            }
        },
    )
}
