package io.greycode.vos.ui.screens

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import io.greycode.vos.adb.PairState
import io.greycode.vos.host.DeviceCompat
import io.greycode.vos.ui.AppViewModel
import io.greycode.vos.ui.Routes
import io.greycode.vos.ui.components.NbIcon
import io.greycode.vos.ui.components.NbIcons
import io.greycode.vos.ui.components.PillButton
import io.greycode.vos.ui.components.PrimaryButton
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.ui.theme.mono
import io.greycode.vos.ui.theme.ui
import io.greycode.vos.xiaomi.OemGuide

private data class Check(val key: String?, val icon: ImageVector, val title: String, val sub: String)

@Composable
fun SetupScreen(vm: AppViewModel, nav: NavHostController) {
    val done by vm.setupDone.collectAsStateWithLifecycle()
    var dialog by remember { mutableStateOf<String?>(null) }
    // Coming back from a phone settings screen: read the checks again.
    LifecycleResumeEffect(Unit) {
        vm.refreshSetup()
        onPauseOrDispose { }
    }
    val blocker = vm.host.blocker
    val engineOk = blocker == null
    val guide = remember { OemGuide.of(vm.host.oem, vm.host.osName) }
    val checks = listOfNotNull(
        Check(null, NbIcons.Memory, "Container engine", blocker ?: "Supported · arm64 · ${vm.host.osVersion}"),
        Check("autostart", NbIcons.RestartAlt, guide.autostartTitle, guide.autostartPath),
        Check("battery", NbIcons.BatterySaver, guide.batteryTitle, guide.batteryPath),
        Check("recents", NbIcons.Lock, "Lock in Recents", guide.recentsPath),
        Check("popup", NbIcons.Pip, "Floating windows", guide.popupPath).takeIf { vm.popupAvailable },
        // Android 12+ kills guest processes past 32 unless this limit is off.
        Check("processes", NbIcons.DeveloperMode, "Background process limit",
            if (Build.VERSION.SDK_INT >= DeviceCompat.PROCESS_LIMIT_TOGGLE_SDK) "Developer options › Child process restrictions"
            else "Developer options › Wireless debugging",
        ).takeIf { vm.processLimitExists },
    )
    val isDone = { c: Check -> if (c.key == null) engineOk else done[c.key] == true }
    val fix = { key: String ->
        when (key) {
            "recents", "processes" -> dialog = key
            else -> vm.openFix(key)
        }
    }

    Column(
        Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("VOS · ${guide.name.uppercase()}", style = mono(Nb.T12, 400, Nb.Accent).copy(letterSpacing = Nb.T12 * 0.08))
                Text("Prepare this phone", style = ui(Nb.T28, 600).copy(lineHeight = Nb.T28 * 1.15))
                Text(
                    "${vm.host.osName} closes background apps aggressively. These settings keep virtual machines running.",
                    style = ui(Nb.T14, 400, Nb.Text3).copy(lineHeight = Nb.T14 * 1.5),
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                checks.forEach { c ->
                    val ok = isDone(c)
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R20)).background(Nb.Surface)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        NbIcon(c.icon, 22.dp, Nb.Text3)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(c.title, style = ui(Nb.T15, 500))
                            Text(if (ok && c.key != null) "Allowed" else c.sub, style = mono(Nb.T11))
                        }
                        if (ok) NbIcon(NbIcons.CheckCircle, 22.dp, Nb.Accent)
                        else if (c.key != null) PillButton("Fix") { fix(c.key) }
                    }
                }
            }
        }
        val leave = {
            vm.finishSetup()
            if (!nav.popBackStack()) nav.navigate(Routes.Home) { popUpTo(Routes.Setup) { inclusive = true } }
        }
        val next = checks.firstOrNull { it.key != null && !isDone(it) }?.key
        // Some phones have no screen for a step, so setup can always be left.
        if (next != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) { PillButton("Skip for now") { leave() } }
        }
        PrimaryButton(if (next == null) "Continue" else "Fix all") {
            if (next == null) {
                leave()
            } else {
                // One settings screen at a time: open the next step that is not done.
                fix(next)
            }
        }
    }

    when (dialog) {
        "recents" -> SetupDialog(
            title = "Lock in Recents",
            body = guide.recentsHelp,
            confirm = "Done",
            onConfirm = { vm.confirmFix("recents"); dialog = null },
            onDismiss = { dialog = null },
        )
        "processes" -> PairingDialog(vm) { dialog = null }
    }
}

@Composable
private fun SetupDialog(title: String, body: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.widthIn(max = 420.dp).fillMaxWidth().clip(RoundedCornerShape(Nb.R24)).background(Nb.Bg).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(title, style = ui(Nb.T16, 600))
            Text(body, style = ui(Nb.T14, 400, Nb.Text2).copy(lineHeight = Nb.T14 * 1.5))
            PrimaryButton(confirm, onClick = onConfirm)
        }
    }
}

/** Wireless debugging pairing: the code can be typed here (split screen) or in the notification. */
@Composable
private fun PairingDialog(vm: AppViewModel, onDismiss: () -> Unit) {
    val state by vm.pairState.collectAsStateWithLifecycle()
    var code by remember { mutableStateOf("") }
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.widthIn(max = 420.dp).fillMaxWidth().clip(RoundedCornerShape(Nb.R24)).background(Nb.Bg).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("Background process limit", style = ui(Nb.T16, 600))
            Text(
                "A machine runs more than 32 processes, and ${vm.host.osName} stops apps past that. VOS turns the limit off through Wireless debugging on this phone. No PC needed.",
                style = ui(Nb.T14, 400, Nb.Text2).copy(lineHeight = Nb.T14 * 1.5),
            )
            if (Build.VERSION.SDK_INT >= DeviceCompat.PROCESS_LIMIT_TOGGLE_SDK && state !is PairState.Working && state != PairState.Done) {
                Text(
                    "Easiest: in Developer options, turn on Disable child process restrictions, and keep Developer options on. If your phone does not have that switch, pair below.",
                    style = ui(Nb.T13, 400, Nb.Text2).copy(lineHeight = Nb.T13 * 1.45),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillButton("Developer options") { vm.openDeveloperOptions() }
                    PillButton("I turned it on") { vm.confirmFix("processes"); onDismiss() }
                }
            }
            listOf(
                "Connect to Wi-Fi.",
                "In Wireless debugging, turn it on and tap Pair device with pairing code.",
                "Type the 6-digit code in the VOS notification, or here in split screen.",
            ).forEachIndexed { i, step ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("${i + 1}", style = mono(Nb.T13, 500, Nb.Accent))
                    Text(step, style = ui(Nb.T13, 400, Nb.Text2).copy(lineHeight = Nb.T13 * 1.45))
                }
            }
            val status = when (val s = state) {
                PairState.Idle -> null
                PairState.Searching -> "Waiting for the pairing screen…"
                is PairState.Ready -> "Pairing screen found · port ${s.port}"
                is PairState.Working -> s.step + "…"
                PairState.Done -> "Done · the limit is off"
                is PairState.Failed -> s.message
            }
            if (status != null) {
                Text(
                    status,
                    style = mono(Nb.T12, 400, when (state) {
                        is PairState.Failed -> Nb.Red
                        PairState.Done -> Nb.Green
                        else -> Nb.Text3
                    }),
                )
            }
            when (state) {
                PairState.Done -> PrimaryButton("Close", onClick = onDismiss)
                is PairState.Ready, is PairState.Failed -> {
                    BasicTextField(
                        value = code,
                        onValueChange = { code = it.filter(Char::isDigit).take(6) },
                        singleLine = true,
                        textStyle = mono(Nb.T16, 500, Nb.Text),
                        cursorBrush = SolidColor(Nb.Accent),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        decorationBox = { inner ->
                            Box(
                                Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface)
                                    .padding(horizontal = 14.dp),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                if (code.isEmpty()) Text("Pairing code", style = mono(Nb.T14, 400, Nb.Text4))
                                inner()
                            }
                        },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        PrimaryButton("Pair", Modifier.weight(1f)) { if (code.length == 6) vm.submitPairingCode(code) }
                        PillButton("Open settings") { vm.startPairing() }
                    }
                }
                is PairState.Working -> Unit
                else -> PrimaryButton("Open Wireless debugging") { vm.startPairing() }
            }
        }
    }
}
