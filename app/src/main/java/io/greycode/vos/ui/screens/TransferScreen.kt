package io.greycode.vos.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import io.greycode.vos.bridge.LanDrop
import io.greycode.vos.ui.AppViewModel
import io.greycode.vos.ui.components.CardRows
import io.greycode.vos.ui.components.BackBar
import io.greycode.vos.ui.components.InfoRow
import io.greycode.vos.ui.components.ListCard
import io.greycode.vos.ui.components.NbIcon
import io.greycode.vos.ui.components.NbIcons
import io.greycode.vos.ui.components.NbToggle
import io.greycode.vos.ui.components.PillButton
import io.greycode.vos.ui.components.SectionLabel
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.ui.theme.mono
import io.greycode.vos.ui.theme.ui
import java.util.Locale

private fun sizeText(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> String.format(Locale.US, "%.1f GB", bytes / 1e9)
    bytes >= 1_000_000 -> String.format(Locale.US, "%.1f MB", bytes / 1e6)
    else -> "${(bytes + 999) / 1000} KB"
}

@Composable
fun TransferScreen(vm: AppViewModel, nav: NavHostController, id: String) {
    val vms by vm.vms.collectAsStateWithLifecycle()
    val v = vms.firstOrNull { it.id == id } ?: return
    val tab by vm.transferTab.collectAsStateWithLifecycle()
    val apps by vm.hostApps.collectAsStateWithLifecycle()
    val copied by vm.copied.collectAsStateWithLifecycle()
    val installing by vm.installing.collectAsStateWithLifecycle()
    val clip = v.hardware.clipboardSync
    val shared by vm.sharedFiles.collectAsStateWithLifecycle()
    val guestFiles by vm.guestFiles.collectAsStateWithLifecycle()
    val lanDrop by vm.lanDrop.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.installApkFrom(v.id, uri)
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.sendFileToMachine(v.id, uri)
    }
    LaunchedEffect(Unit) { vm.loadHostApps() }
    LaunchedEffect(tab) { if (tab == "files") vm.refreshShared(v.id) }
    DisposableEffect(Unit) { onDispose { vm.stopLanDrop() } }

    Column(
        Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        BackBar(title = "Transfer", trailing = v.name) { nav.popBackStack() }
        LanDropCard(vm, v.id, lanDrop)
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.RPill)).background(Nb.Surface).padding(4.dp)) {
            listOf("apps" to "Apps", "files" to "Files").forEach { (k, label) ->
                val on = tab == k
                Box(
                    Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(Nb.RPill))
                        .background(if (on) Nb.SegmentActive else Nb.Surface).clickable { vm.transferTab.value = k },
                    contentAlignment = Alignment.Center,
                ) { Text(label, style = ui(Nb.T14, 500, if (on) Nb.Text else Nb.Text3)) }
            }
        }
        if (tab == "apps") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Copies the installed APK into the machine. App data stays on the phone.",
                    style = ui(Nb.T12_5, 400, Nb.Text3).copy(lineHeight = Nb.T12_5 * 1.45),
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                if (apps.isNotEmpty()) CardRows(apps) { a ->
                    val key = v.id + a.pkg
                    val done = key in copied
                    val busy = key in installing
                    Row(
                        Modifier.fillMaxWidth().padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        val icon = a.icon
                        if (icon != null) Image(icon.asImageBitmap(), null, Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)))
                        else Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(Nb.Surface3))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(a.name, style = ui(Nb.T14, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(sizeText(a.sizeBytes), style = mono(Nb.T11))
                        }
                        when {
                            done -> PillButton("Copied", Nb.Surface, Nb.Accent) {}
                            busy -> PillButton("Installing", Nb.Surface, Nb.Text3) {}
                            else -> PillButton("Copy") { vm.copyApp(v.id, a) }
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().height(52.dp)
                        .drawBehind {
                            drawRoundRect(
                                Nb.Outline, cornerRadius = CornerRadius(20.dp.toPx()),
                                style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))),
                            )
                        }
                        .clip(RoundedCornerShape(Nb.R20))
                        .clickable { picker.launch(arrayOf("application/vnd.android.package-archive")) },
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    NbIcon(NbIcons.UploadFile, 20.dp, Nb.Text2)
                    Text("Install APK from storage", style = ui(Nb.T14, 500, Nb.Text2))
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R20)).background(Nb.Surface).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("Shared folder", style = ui(Nb.T12, 400, Nb.Text3))
                    Text("Phone  /sdcard/VOS", style = mono(Nb.T13, 400, Nb.Text))
                    Text("Guest  /sdcard/Host", style = mono(Nb.T13, 400, Nb.Text))
                }
                Row(
                    Modifier.fillMaxWidth().height(52.dp)
                        .drawBehind {
                            drawRoundRect(
                                Nb.Outline, cornerRadius = CornerRadius(20.dp.toPx()),
                                style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))),
                            )
                        }
                        .clip(RoundedCornerShape(Nb.R20))
                        .clickable { filePicker.launch(arrayOf("*/*")) },
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    NbIcon(NbIcons.UploadFile, 20.dp, Nb.Text2)
                    Text("Send file to machine", style = ui(Nb.T14, 500, Nb.Text2))
                }
                if (shared.isNotEmpty()) {
                    SectionLabel("Shared folder")
                    CardRows(shared) { f ->
                        val icon = when (f.icon) { "image" -> NbIcons.Image; "zip" -> NbIcons.Zip; else -> NbIcons.Text }
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            NbIcon(icon, 20.dp, Nb.Text3)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(f.name, style = ui(Nb.T14), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(f.meta, style = mono(Nb.T11))
                            }
                        }
                    }
                }
                if (guestFiles.isNotEmpty()) {
                    SectionLabel("Guest /sdcard/Download")
                    CardRows(guestFiles) { e ->
                        Row(
                            Modifier.fillMaxWidth().padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            NbIcon(NbIcons.Text, 20.dp, Nb.Text3)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(e.name, style = ui(Nb.T14), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(sizeText(e.sizeBytes), style = mono(Nb.T11))
                            }
                            PillButton("Pull") { vm.pullGuestFile(v.id, e.path) }
                        }
                    }
                }
                ListCard {
                    InfoRow(
                        NbIcons.Paste, "Clipboard sync", "Copy on the phone, paste in the machine", padV = 14.dp,
                        onClick = { vm.toggleClipboardSync(v.id) },
                    ) { NbToggle(clip) }
                }
            }
        }
    }
}

@Composable
private fun LanDropCard(vm: AppViewModel, vmId: String, snap: LanDrop.Snapshot) {
    var ipIndex by remember(snap.ips) { mutableIntStateOf(0) }
    val selected = snap.ips.getOrNull(ipIndex.coerceIn(0, (snap.ips.size - 1).coerceAtLeast(0)))
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R20)).background(Nb.Surface).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            NbIcon(NbIcons.Internet, 20.dp, if (snap.open) Nb.Accent else Nb.Text2)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Send from browser (Wi-Fi)", style = ui(Nb.T14, 500))
                Text(
                    if (snap.open) "Open on a PC or phone on the same network"
                    else "Drop APKs or files from any browser — no ADB needed",
                    style = ui(Nb.T12, 400, Nb.Text3),
                )
            }
            if (snap.open) PillButton("Stop", Nb.Surface2, Nb.Text2) { vm.stopLanDrop() }
            else PillButton("Start") { vm.startLanDrop() }
        }
        if (snap.open) {
            if (selected != null) {
                val url = "http://${selected.ip}:${snap.port}/?token=${snap.token}"
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R12)).background(Nb.Bg)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        url,
                        style = mono(Nb.T11, 400, Nb.Accent),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    PillButton("Copy") { vm.copyLanDropUrl(url) }
                }
                if (snap.ips.size > 1) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        snap.ips.forEachIndexed { idx, cand ->
                            val active = idx == ipIndex
                            Text(
                                cand.iface,
                                style = mono(Nb.T11, 500, if (active) Nb.OnAccent else Nb.Text3),
                                modifier = Modifier.clip(RoundedCornerShape(Nb.RPill))
                                    .background(if (active) Nb.Accent else Nb.Bg)
                                    .clickable { ipIndex = idx }
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            } else {
                Text(
                    "No Wi-Fi or LAN IPv4 address found. Connect to Wi-Fi or turn on a hotspot.",
                    style = ui(Nb.T12, 400, Nb.Red),
                )
            }
            snap.activeFile?.let { file ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Receiving $file (${(snap.activeProgress * 100).toInt()}%)", style = ui(Nb.T12, 400, Nb.Text2))
                    LinearProgressIndicator(
                        progress = { snap.activeProgress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(Nb.RPill)),
                        color = Nb.Accent,
                        trackColor = Nb.Bg,
                    )
                }
            }
            snap.files.forEach { f ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R12)).background(Nb.Bg)
                        .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    NbIcon(if (f.isApk) NbIcons.Android else NbIcons.Text, 18.dp, Nb.Text2)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(f.name, style = ui(Nb.T13, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(sizeText(f.size), style = mono(Nb.T11))
                    }
                    if (f.isApk) {
                        PillButton("Install") { vm.installLanDropFile(vmId, f) }
                    } else {
                        PillButton("Send") { vm.sendLanDropFile(vmId, f) }
                    }
                }
            }
        }
    }
}
