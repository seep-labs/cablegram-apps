package app.cablegram.phone

import android.text.format.DateUtils
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.cablegram.discovery.AutoAddProblem
import app.cablegram.discovery.AutoAddRule
import app.cablegram.discovery.AutoAddSkip
import app.cablegram.discovery.DiscoveryGraph
import app.cablegram.discovery.StoredChoice
import kotlinx.coroutines.launch

// Phone only (spec 008 FR-013). Shows the chosen chats with an Auto-add switch each; reads and writes only the
// discovery store through the controller, and starts a catch-up through PhoneAutoAdd.

/** Largest-file choices in GB; 0 is no limit. */
private val MAX_SIZES_GB = listOf(0, 1, 2, 4)
private const val GB = 1024L * 1024 * 1024

@Composable
internal fun AutoAddDialog(graph: DiscoveryGraph, onClose: () -> Unit) {
    val context = LocalContext.current
    val ui = context.resources
    val scope = rememberCoroutineScope()
    // Bumped after every change and run, so the list reads the store again.
    var revision by remember { mutableIntStateOf(0) }
    var confirming by remember { mutableStateOf<StoredChoice?>(null) }
    var checking by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val summary by PhoneAutoAdd.lastSummary.collectAsState()
    LaunchedEffect(summary) { revision++ }

    fun check(reason: String) {
        if (checking) return
        checking = true
        message = null
        scope.launch {
            val result = runCatching { PhoneAutoAdd.runOnce(context, reason) }.getOrNull()
            checking = false
            revision++
            message = when {
                result == null -> ui.getString(R.string.autoadd_check_unavailable)
                result.skipped == AutoAddSkip.LibraryListUnavailable -> ui.getString(R.string.autoadd_check_waiting)
                result.skipped == AutoAddSkip.Busy -> ui.getString(R.string.autoadd_checking)
                else -> ui.getQuantityString(R.plurals.autoadd_added, result.added, result.added)
            }
        }
    }

    val snapshot = remember(revision) { graph.store.snapshot() }
    val rules = snapshot.autoAdd.associateBy { it.chatId }
    val protectedChats = snapshot.scan.filter { it.protectedContent }.map { it.chatId }.toSet()

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().maestroRoot(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().navigationBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(ui.getString(R.string.autoadd_title), color = Color.White, fontSize = 22.sp)
                Text(ui.getString(R.string.autoadd_intro), color = VlcMuted)
                LazyColumn(Modifier.weight(1f).fillMaxWidth().maestro(MaestroIds.AUTO_ADD_LIST), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(snapshot.choice, key = { it.chatId }) { chat ->
                        AutoAddRow(
                            chat = chat,
                            rule = rules[chat.chatId],
                            protectedChat = chat.chatId in protectedChats,
                            onSwitch = { on ->
                                if (on) confirming = chat
                                else {
                                    graph.controller.disableAutoAdd(chat.chatId)
                                    PhoneAutoAdd.rulesChanged(context)
                                    revision++
                                }
                            },
                            onSettings = { minSeconds, maxBytes ->
                                graph.controller.enableAutoAdd(chat.chatId, minSeconds, maxBytes)
                                revision++
                            },
                        )
                    }
                }
                message?.let { Text(it, color = VlcMuted, modifier = Modifier.maestro(MaestroIds.AUTO_ADD_MESSAGE)) }
                if (rules.isNotEmpty()) {
                    Button(
                        onClick = { check("check now") },
                        enabled = !checking,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).maestro(MaestroIds.AUTO_ADD_CHECK_NOW),
                    ) { Text(if (checking) ui.getString(R.string.autoadd_checking) else ui.getString(R.string.autoadd_check_now)) }
                }
                TextButton(onClick = onClose, modifier = Modifier.fillMaxWidth().padding(bottom = 40.dp).maestro(MaestroIds.AUTO_ADD_CLOSE)) {
                    Text(ui.getString(android.R.string.ok))
                }
            }
        }
    }

    confirming?.let { chat ->
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text(ui.getString(R.string.autoadd_confirm_title, chat.title)) },
            text = { Text(ui.getString(R.string.autoadd_confirm_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirming = null
                        graph.controller.enableAutoAdd(chat.chatId, graph.store.minVideoSeconds(), 0)
                        PhoneAutoAdd.rulesChanged(context)
                        revision++
                        // The first run adds the newest few matching videos now.
                        check("turned on")
                    },
                    modifier = Modifier.maestro(MaestroIds.AUTO_ADD_CONFIRM),
                ) { Text(ui.getString(R.string.advanced_turn_on)) }
            },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text(ui.getString(R.string.picker_cancel)) } },
            modifier = Modifier.maestroRoot(),
        )
    }
}

@Composable
private fun AutoAddRow(
    chat: StoredChoice,
    rule: AutoAddRule?,
    protectedChat: Boolean,
    onSwitch: (Boolean) -> Unit,
    onSettings: (minSeconds: Int, maxBytes: Long) -> Unit,
) {
    val ui = LocalContext.current.resources
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(chat.title, color = Color.White, maxLines = 1)
                Text(
                    when {
                        protectedChat -> ui.getString(R.string.autoadd_protected)
                        rule == null -> ""
                        else -> statusText(rule, ui)
                    },
                    color = if (protectedChat || rule?.lastRun?.problem != null) VlcOrange else VlcMuted,
                    fontSize = 12.sp,
                    modifier = Modifier.maestro(MaestroIds.AUTO_ADD_STATUS),
                )
            }
            Switch(
                checked = rule != null,
                enabled = !protectedChat || rule != null,
                onCheckedChange = onSwitch,
                modifier = Modifier.maestro(MaestroIds.AUTO_ADD_SWITCH),
            )
        }
        if (rule != null) {
            Text(ui.getString(R.string.autoadd_min_title), color = VlcMuted, fontSize = 12.sp)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (seconds in MIN_LENGTHS) {
                    FilterChip(
                        selected = rule.minSeconds == seconds,
                        onClick = { onSettings(seconds, rule.maxBytes) },
                        label = { Text(if (seconds == 0) ui.getString(R.string.advanced_min_any) else ui.getString(R.string.advanced_min_option, seconds / 60)) },
                        modifier = Modifier.maestro(MaestroIds.AUTO_ADD_MIN_PREFIX + seconds),
                    )
                }
            }
            Text(ui.getString(R.string.autoadd_max_title), color = VlcMuted, fontSize = 12.sp)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (gb in MAX_SIZES_GB) {
                    FilterChip(
                        selected = rule.maxBytes == gb * GB,
                        onClick = { onSettings(rule.minSeconds, gb * GB) },
                        label = { Text(if (gb == 0) ui.getString(R.string.autoadd_max_none) else ui.getString(R.string.autoadd_max_option, gb)) },
                        modifier = Modifier.maestro(MaestroIds.AUTO_ADD_MAX_PREFIX + gb),
                    )
                }
            }
        }
    }
}

private fun statusText(rule: AutoAddRule, ui: android.content.res.Resources): String {
    val run = rule.lastRun ?: return ui.getString(R.string.autoadd_status_never)
    val whenText = DateUtils.getRelativeTimeSpanString(run.at, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
    return when (run.problem) {
        AutoAddProblem.NotMember -> ui.getString(R.string.autoadd_problem_left)
        AutoAddProblem.ProtectedChat -> ui.getString(R.string.autoadd_protected)
        AutoAddProblem.TelegramError -> ui.getString(R.string.autoadd_problem_error)
        null -> buildString {
            append(if (run.added > 0) ui.getQuantityString(R.plurals.autoadd_added, run.added, run.added) + " · " + whenText else ui.getString(R.string.autoadd_status_none, whenText))
            if (run.failed > 0) append(" · ").append(ui.getQuantityString(R.plurals.autoadd_failed, run.failed, run.failed))
        }
    }
}
