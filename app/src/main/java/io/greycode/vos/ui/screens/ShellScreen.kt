package io.greycode.vos.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import io.greycode.vos.ui.AppViewModel
import io.greycode.vos.ui.components.BackBar
import io.greycode.vos.ui.components.ChoiceChip
import io.greycode.vos.ui.components.EmptyStateCard
import io.greycode.vos.ui.components.IconBtn
import io.greycode.vos.ui.components.NbIcons
import io.greycode.vos.ui.components.PillButton
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.ui.theme.mono
import io.greycode.vos.ui.theme.ui
import io.greycode.vos.vm.VmStatus
import kotlinx.coroutines.launch

private val QUICK_COMMANDS = listOf(
    "getprop ro.build.display.id",
    "id",
    "df -h /data",
    "free -h",
    "ip addr",
    "ps -A | head -n 40",
    "logcat -d -t 50",
)

/**
 * Interactive guest root shell inspired by Droidmony's ShellPage.
 * Executes commands inside a running guest via VOS's loopback GuestAdb (uses `su` when enabled).
 */
@Composable
fun ShellScreen(vm: AppViewModel, nav: NavHostController, id: String) {
    val vms by vm.vms.collectAsStateWithLifecycle()
    vm.states.collectAsStateWithLifecycle().value
    val v = vms.firstOrNull { it.id == id } ?: return
    val running = vm.status(v) == VmStatus.Running
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()

    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val transcript = remember { mutableStateListOf<String>() }

    fun exec(raw: String) {
        val cmd = raw.trim()
        if (cmd.isEmpty() || busy) return
        input = ""
        busy = true
        transcript += "${if (v.root) "#" else "$"} $cmd"
        scope.launch {
            vm.runGuestShell(id, cmd)
                .onSuccess { out ->
                    if (out.isNotBlank()) transcript += out.trimEnd()
                }
                .onFailure { err ->
                    transcript += "! ${err.message ?: "Command failed"}"
                }
            busy = false
        }
    }

    LaunchedEffect(transcript.size) {
        if (transcript.isNotEmpty()) scroll.animateScrollTo(scroll.maxValue)
    }

    Column(
        Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .imePadding()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                BackBar(title = if (v.root) "Root Shell" else "Guest Shell", trailing = v.name) { nav.popBackStack() }
            }
            IconBtn(NbIcons.Copy, Nb.Text2) {
                val cm = ctx.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("vos-shell", transcript.joinToString("\n")))
                vm.showToast("Output copied")
            }
            IconBtn(NbIcons.Clean, Nb.Text2) { transcript.clear() }
        }

        if (!running) {
            EmptyStateCard(
                icon = NbIcons.Terminal,
                title = "${v.name} is not running",
                subtitle = "Start the machine first to open an interactive shell session.",
            )
            return@Column
        }

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            QUICK_COMMANDS.forEach { cmd ->
                ChoiceChip(
                    label = cmd.substringBefore(' '),
                    selected = false,
                    isMono = true,
                    onClick = { exec(cmd) },
                )
            }
        }

        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(Nb.R20))
                .background(Nb.Console)
                .verticalScroll(scroll)
                .horizontalScroll(rememberScrollState())
                .padding(14.dp),
        ) {
            Text(
                if (transcript.isEmpty()) "Ready (${if (v.root) "root shell" else "shell"} · ${v.name}). Type a command below or tap a quick chip."
                else transcript.joinToString("\n\n"),
                style = mono(Nb.T12, 400, Nb.ConsoleText).copy(lineHeight = Nb.T12 * 1.45),
            )
        }

        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Nb.RPill))
                .background(Nb.Surface)
                .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(if (v.root) "#" else "$", style = mono(Nb.T14, 600, Nb.Accent))
            Box(Modifier.weight(1f)) {
                if (input.isEmpty()) Text("Command…", style = ui(Nb.T13, 400, Nb.Text4))
                BasicTextField(
                    value = input,
                    onValueChange = { input = it },
                    singleLine = true,
                    textStyle = mono(Nb.T13, 400, Nb.Text),
                    cursorBrush = SolidColor(Nb.Accent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { exec(input) }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            PillButton(
                text = if (busy) "…" else "Run",
                bg = if (busy) Nb.Surface3 else Nb.Accent,
                fg = if (busy) Nb.Text3 else Nb.OnAccent,
                weight = 600,
            ) { exec(input) }
        }
    }
}
