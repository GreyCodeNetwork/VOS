package io.greycode.vos.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import io.greycode.vos.ui.AppViewModel
import io.greycode.vos.ui.components.BackBar
import io.greycode.vos.ui.components.CardRows
import io.greycode.vos.ui.components.InfoRow
import io.greycode.vos.ui.components.NbIcon
import io.greycode.vos.ui.components.NbIcons
import io.greycode.vos.ui.components.NbToggle
import io.greycode.vos.ui.components.PrimaryButton
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.ui.theme.mono
import io.greycode.vos.ui.theme.ui
import io.greycode.vos.vm.GuestApp
import io.greycode.vos.vm.VmStatus

@Composable
fun AppsScreen(vm: AppViewModel, nav: NavHostController, id: String) {
    val vms by vm.vms.collectAsStateWithLifecycle()
    vm.states.collectAsStateWithLifecycle().value
    val v = vms.firstOrNull { it.id == id } ?: return
    val running = vm.status(v) == VmStatus.Running
    val allAppsMap by vm.guestApps.collectAsStateWithLifecycle()
    val iconsMap by vm.guestAppIcons.collectAsStateWithLifecycle()
    val loading by vm.guestAppsLoading.collectAsStateWithLifecycle()

    var showSystem by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }

    LaunchedEffect(id, running) {
        vm.refreshGuestApps(id)
    }

    val allApps = allAppsMap[id].orEmpty()
    val allowedSet = remember(v.hardware.notificationAllowedApps) { v.hardware.notificationAllowedApps.toSet() }
    val filtered = remember(allApps, showSystem, query) {
        val q = query.trim().lowercase()
        allApps.filter { app ->
            (showSystem || !app.isSystem || app.pkg in allowedSet) &&
                (q.isEmpty() || app.label.lowercase().contains(q) || app.pkg.lowercase().contains(q))
        }
    }

    Column(
        Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        BackBar { nav.popBackStack() }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Apps & notifications", style = ui(Nb.T26, 600).copy(lineHeight = Nb.T26 * 1.15))
                Text(
                    "${v.name} · pin icons with VM badge or forward alerts",
                    style = ui(Nb.T13, 400, Nb.Text2),
                )
            }
            if (running) {
                Box(
                    Modifier.size(40.dp).clip(CircleShape).background(Nb.Surface)
                        .clickable(enabled = !loading) { vm.refreshGuestApps(id) },
                    contentAlignment = Alignment.Center,
                ) {
                    if (loading) {
                        CircularProgressIndicator(Modifier.size(18.dp), color = Nb.Accent, strokeWidth = 2.dp)
                    } else {
                        NbIcon(NbIcons.Refresh, 20.dp, Nb.Text2)
                    }
                }
            }
        }

        // Master notification forwarding toggle
        CardRows(listOf("master")) {
            InfoRow(
                NbIcons.Notifications,
                "Push notifications to host",
                if (v.hardware.notificationForwarding) "${allowedSet.size} apps selected" else "Paused for this machine",
                onClick = { vm.toggleNotificationForwarding(id) },
            ) { NbToggle(v.hardware.notificationForwarding) }
        }

        if (!running) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R20)).background(Nb.Surface).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    if (allApps.isEmpty()) "Start ${v.name} to list installed apps, load their icons, and pin shortcuts."
                    else "Showing saved apps from last run. Start ${v.name} to refresh apps and icons.",
                    style = ui(Nb.T13, 400, Nb.Text2).copy(lineHeight = Nb.T13 * 1.45),
                )
                PrimaryButton("Start ${v.name}", Modifier.fillMaxWidth(), NbIcons.Play) {
                    vm.start(id)
                }
            }
        }

        // Search + System apps filter row
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(Nb.RPill))
                    .background(Nb.Surface)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (query.isEmpty()) {
                    Text("Search VM apps", style = ui(Nb.T14, 400, Nb.Text3))
                }
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = ui(Nb.T14, 400, Nb.Text),
                    cursorBrush = SolidColor(Nb.Accent),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Box(
                Modifier.height(44.dp).clip(RoundedCornerShape(Nb.RPill))
                    .background(if (showSystem) Nb.Accent.copy(alpha = 0.18f) else Nb.Surface)
                    .border(
                        width = 1.dp,
                        color = if (showSystem) Nb.Accent else Nb.Surface2,
                        shape = RoundedCornerShape(Nb.RPill),
                    )
                    .clickable { showSystem = !showSystem }
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "System",
                    style = ui(Nb.T13, 500, if (showSystem) Nb.Accent else Nb.Text2),
                )
            }
        }

        if (filtered.isEmpty()) {
            Text(
                when {
                    loading -> "Loading apps from ${v.name}…"
                    allApps.isEmpty() -> "No apps loaded yet."
                    else -> "No matching apps."
                },
                style = ui(Nb.T13, 400, Nb.Text3),
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 12.dp),
            )
        } else {
            Text(
                "Tap the home-screen icon to pin a badged shortcut. Toggle the switch to push notifications from that app.",
                style = ui(Nb.T12, 400, Nb.Text3).copy(lineHeight = Nb.T12 * 1.4),
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            CardRows(filtered) { app ->
                GuestAppRow(
                    vm = vm,
                    vmId = id,
                    app = app,
                    rawIconKey = iconsMap["$id:${app.pkg}"],
                    notifyEnabled = app.pkg in allowedSet,
                    masterEnabled = v.hardware.notificationForwarding,
                    onPin = { vm.pinGuestAppShortcut(id, app) },
                    onToggleNotify = { vm.toggleAppNotification(id, app.pkg) },
                )
            }
        }
    }
}

@Composable
private fun GuestAppRow(
    vm: AppViewModel,
    vmId: String,
    app: GuestApp,
    rawIconKey: android.graphics.Bitmap?,
    notifyEnabled: Boolean,
    masterEnabled: Boolean,
    onPin: () -> Unit,
    onToggleNotify: () -> Unit,
) {
    val badgedBitmap = remember(vmId, app.pkg, rawIconKey) {
        vm.previewBadgedIcon(vmId, app)
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 66.dp)
            .clickable { onToggleNotify() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Image(
            bitmap = badgedBitmap.asImageBitmap(),
            contentDescription = "${app.label} shortcut icon",
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(44.dp),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                app.label,
                style = ui(Nb.T14, 500, Nb.Text),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                app.pkg,
                style = mono(Nb.T11, 400, if (notifyEnabled && masterEnabled) Nb.Accent else Nb.Text3),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            Modifier.size(38.dp).clip(CircleShape).background(Nb.Surface2)
                .clickable { onPin() },
            contentAlignment = Alignment.Center,
        ) {
            NbIcon(NbIcons.AddToHome, 19.dp, Nb.Text)
        }
        Box(Modifier.alpha(if (masterEnabled) 1f else 0.45f)) {
            NbToggle(notifyEnabled)
        }
    }
}
