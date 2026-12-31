package io.greycode.vos.ui.screens

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.KeyboardType
import io.greycode.vos.host.Telemetry
import io.greycode.vos.ui.MachineStorage
import io.greycode.vos.ui.components.Bar
import io.greycode.vos.ui.components.ChoiceChip
import io.greycode.vos.ui.components.DeviceFrame
import io.greycode.vos.ui.components.IconBtn
import io.greycode.vos.ui.components.PillButton
import io.greycode.vos.ui.components.SegmentedGroup
import io.greycode.vos.ui.components.SegmentedInfoRow
import io.greycode.vos.ui.components.SegmentedPageRow
import io.greycode.vos.ui.components.SegmentedRow
import io.greycode.vos.ui.components.SegmentedSwitchRow
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableFloatStateOf
import kotlin.math.roundToInt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import io.greycode.vos.ui.AppViewModel
import io.greycode.vos.ui.Routes
import io.greycode.vos.ui.components.BackBar
import io.greycode.vos.ui.components.CardRows
import io.greycode.vos.ui.components.InfoRow
import io.greycode.vos.ui.components.NbIcon
import io.greycode.vos.ui.components.NbIcons
import io.greycode.vos.ui.components.NbToggle
import io.greycode.vos.ui.components.PrimaryButton
import io.greycode.vos.ui.components.SecondaryButton
import io.greycode.vos.ui.components.SectionLabel
import io.greycode.vos.ui.components.SelectCard
import io.greycode.vos.ui.components.StatusDot
import io.greycode.vos.vm.Catalog
import io.greycode.vos.vm.Snapshot
import io.greycode.vos.vm.VmConfig
import io.greycode.vos.vm.VmStatus
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.ui.theme.mono
import io.greycode.vos.ui.theme.ui

private data class SysToggle(val key: String, val icon: ImageVector, val label: String, val sub: String, val on: (VmConfig) -> Boolean)

private val sysToggles = listOf(
    SysToggle("root", NbIcons.Root, "Root (Container su)", "User-space su inside this machine only") { it.root },
    SysToggle("xposed", NbIcons.Extension, "Vector (Xposed)", "Load Xposed modules via Vector v2.2 (all Android versions)") { it.xposed },
    SysToggle("gms", NbIcons.Shop, "Google services", "Play Store and Play Services") { it.gms },
    SysToggle("keepAlive", NbIcons.ScreenOff, "Run with screen off", "For AFK games · uses more battery") { it.keepAlive },
)

private data class Maint(val icon: ImageVector, val k: String, val sub: String, val danger: Boolean = false, val toast: String)

@Composable
fun DetailScreen(vm: AppViewModel, nav: NavHostController, id: String) {
    val vms by vm.vms.collectAsStateWithLifecycle()
    val states by vm.states.collectAsStateWithLifecycle()
    val healthMap by vm.healthLatest.collectAsStateWithLifecycle()
    val frames by vm.frames.collectAsStateWithLifecycle()
    val snapshotBusyMap by vm.snapshotBusy.collectAsStateWithLifecycle()
    // Deleting removes the machine while this screen is still up.
    val v = vms.firstOrNull { it.id == id } ?: return
    val st = vm.status(v)
    val engState = states[v.id]
    val booting = engState as? io.greycode.vos.engine.VmState.Booting
    val health = healthMap[v.id]
    val active = st == VmStatus.Running || st == VmStatus.Booting
    val p = Catalog.preset(v.preset)
    val cores = v.effectiveCores(vm.host.cpuCores)
    val ramGb = v.effectiveRamGb(vm.host.ramGb)
    val snapBusy = snapshotBusyMap[v.id]

    var menuOpen by remember { mutableStateOf(false) }
    var renameOpen by remember { mutableStateOf(false) }
    var renameText by remember(v.name) { mutableStateOf(v.name) }
    var confirmDelete by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var pickPreset by remember { mutableStateOf(false) }
    var pickRes by remember { mutableStateOf(false) }
    var editResources by remember { mutableStateOf(false) }
    var storage by remember { mutableStateOf<MachineStorage?>(null) }

    LaunchedEffect(v.id, st) {
        storage = vm.machineStorage(v.id)
    }

    val frame = vm.lastFrameFile(v.id)
    val thumb = remember(frames[v.id], frame.lastModified()) {
        if (frame.isFile) runCatching {
            BitmapFactory.decodeFile(frame.path, BitmapFactory.Options().apply { inSampleSize = 4 })
                ?.asImageBitmap()
        }.getOrNull() else null
    }
    val heroBg by animateColorAsState(if (active) Nb.HeroActive else Nb.HeroIdle, tween(280), label = "detailHeroBg")
    val heroBorder by animateColorAsState(if (active) Nb.HeroActiveBorder else Nb.Divider, tween(280), label = "detailHeroBorder")

    Column(
        Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        // Top bar with Rename / Delete overflow menu
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBtn(NbIcons.Back) { nav.popBackStack() }
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(v.name, style = ui(Nb.T16, 700), maxLines = 1)
                Text(
                    Catalog.rom(v.romId).short + " · " + Catalog.mode(v.engine).name,
                    style = mono(Nb.T11, 400, Nb.Text3),
                )
            }
            Box {
                IconBtn(NbIcons.MoreVert, Nb.Text2) { menuOpen = true }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    containerColor = Nb.Surface2,
                ) {
                    DropdownMenuItem(
                        text = { Text("Rename", style = ui(Nb.T14, 500)) },
                        leadingIcon = { NbIcon(NbIcons.Edit, 18.dp, Nb.Text2) },
                        onClick = {
                            menuOpen = false
                            renameText = v.name
                            renameOpen = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Delete machine", style = ui(Nb.T14, 500, Nb.Red)) },
                        leadingIcon = { NbIcon(NbIcons.Delete, 18.dp, Nb.Red) },
                        onClick = {
                            menuOpen = false
                            confirmDelete = true
                        },
                    )
                }
            }
        }

        // Droidmony-style 32dp color-shifting Hero Card with DeviceFrame
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Nb.R36))
                .background(heroBg)
                .border(1.dp, heroBorder, RoundedCornerShape(Nb.R36))
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                DeviceFrame(bitmap = thumb, running = active, width = 62.dp, height = 104.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatusDot(statusColor(st), size = 8.dp)
                        Text(statusLabel(st), style = ui(Nb.T16, 700))
                    }
                    Text(
                        "${v.res} · ${v.refreshLabel(vm.host.maxRefreshHz)}",
                        style = mono(Nb.T12, 400, Nb.Text2),
                    )
                    Text(
                        "${p.name} · $cores cores · $ramGb GB",
                        style = ui(Nb.T12_5, 400, Nb.Text3),
                    )
                    vm.failure(v.id)?.let { f ->
                        Text(f.message, style = ui(Nb.T12, 500, Nb.Red).copy(lineHeight = Nb.T12 * 1.35))
                        if (f.logsDir != null) Text("Logs: ${f.logsDir}", style = mono(Nb.T10_5, 400, Nb.Text3))
                    }
                }
            }

            AnimatedVisibility(booting != null) {
                booting?.let { b ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Bar(b.pct, Nb.Surface3, Nb.Accent, 7.dp, 4.dp)
                        Text(
                            "${(b.pct * 100).toInt()}% · ${b.logLine}",
                            style = mono(Nb.T11_5, 400, Nb.Text2),
                        )
                    }
                }
            }

            if (active) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PrimaryButton("Enter", Modifier.weight(1f), NbIcons.OpenInFull) { nav.navigate(Routes.run(v.id)) }
                    SecondaryButton("Power off", NbIcons.Power) {
                        vm.stop(v.id)
                        vm.showToast("Machine powered off")
                    }
                }
            } else {
                val label = if (st == VmStatus.Killed) "Resume" else "Start"
                PrimaryButton(label, Modifier.fillMaxWidth(), NbIcons.Play) {
                    vm.start(v.id)
                    nav.navigate(Routes.run(v.id))
                }
            }
        }

        // Group 1: Droidmony-style segmented navigation pages
        val perfSub = if (st == VmStatus.Running && health != null) {
            val cpu = health.cpuPct.takeIf { it >= 0f }?.let { "CPU ${it.toInt()}% · " }.orEmpty()
            cpu + Telemetry.formatBytes(health.ramBytes) + " · " +
                (if (health.socTempC > 0) "SoC ${health.socTempC}°C" else "${health.tempC}°C")
        } else "${p.name} · $cores cores · $ramGb GB"

        val spoofSub = io.greycode.vos.bridge.Spoof.resolvedSim(v.spoof, vm.host.hostSim())?.let { sim ->
            if (v.spoof.place == "Real location") sim.carrier else "${v.spoof.place} · ${sim.carrier}"
        } ?: if (v.spoof.region == "Off" && v.spoof.place == "Real location") "Carrier, GPS, camera, Wi-Fi" else "${v.spoof.place} · ${v.spoof.region}"

        val drawerCount = v.hardware.hostAppDrawerApps.size
        val allowedCount = v.hardware.notificationAllowedApps.size
        val appsSub = when {
            !v.hardware.notificationForwarding -> if (drawerCount == 0) "Launch, pin & notify" else "$drawerCount in drawer · notifications off"
            allowedCount == 0 -> if (drawerCount == 0) "Pick apps to notify" else "$drawerCount in drawer · pick apps"
            else -> "$allowedCount apps notify"
        }

        SegmentedGroup(
            items = listOf(
                Triple(NbIcons.Chart, "Performance", perfSub) to { nav.navigate(Routes.performance(v.id)) },
                Triple(NbIcons.Spoof, "Spoof & hardware", spoofSub) to {
                    vm.openSpoof(v.id)
                    nav.navigate(Routes.spoof(v.id))
                },
                Triple(NbIcons.Transfer, "Apps & transfer", "Browser Wi-Fi drop · APKs · files") to { nav.navigate(Routes.transfer(v.id)) },
                Triple(NbIcons.Apps, "VM apps & shortcuts", appsSub) to { nav.navigate(Routes.apps(v.id)) },
            ),
            title = "Controls",
        ) { (meta, action), shape ->
            SegmentedPageRow(shape, meta.first, meta.second, meta.third, badgeActive = meta.second == "Performance" && st == VmStatus.Running, onClick = action)
        }

        // Group 2: Developer & Diagnostics (Droidmony's signature pages!)
        SegmentedGroup(
            items = listOf(
                Triple(NbIcons.Text, "Logs & diagnostics", "Boot · kmsg · engine · tombstones · zip") to { nav.navigate(Routes.logs(v.id)) },
                Triple(NbIcons.Terminal, if (v.root) "Root shell" else "Guest shell", if (st == VmStatus.Running) "Run commands inside ${v.name}" else "Start machine to open shell") to { nav.navigate(Routes.shell(v.id)) },
                Triple(NbIcons.DeveloperMode, "Guest ADB", "127.0.0.1:${vm.adbPort(v.id)} · tap to copy") to { vm.copyAdb(v.id) },
            ),
            title = "Developer & diagnostics",
        ) { (meta, action), shape ->
            SegmentedPageRow(shape, meta.first, meta.second, meta.third, onClick = action)
        }

        // Group 3: System toggles (Vector enabled across ALL Android versions; GMS toggle shown for all ROMs)
        val romInfo = Catalog.rom(v.romId)
        val hasGappsRom = romInfo.gms
        val matchingGapps = Catalog.gappsRomFor(romInfo.sdk)
        val settingsState by vm.settings.collectAsStateWithLifecycle()
        SegmentedGroup(
            items = buildList {
                sysToggles.forEach { t -> add(t as Any) }
                add("notif")
                if (v.gms) {
                    add("register")
                    add("clear_gms")
                }
                if (!hasGappsRom && matchingGapps != null) add("install_gms")
            },
            title = "System & Google",
        ) { item, shape ->
            when (item) {
                is SysToggle -> SegmentedSwitchRow(
                    shape,
                    item.icon,
                    item.label,
                    when {
                        item.key == "xposed" && !settingsState.enableVector -> "Disabled globally in App Settings"
                        item.key == "gms" && !hasGappsRom && v.gms -> "Enabled · applies if Google apps or microG are installed"
                        item.key == "gms" && !hasGappsRom -> "Off · turn on if Google apps or microG are installed"
                        else -> item.sub
                    },
                    if (item.key == "xposed") item.on(v) && settingsState.enableVector else item.on(v),
                ) {
                    if (item.key == "xposed" && !settingsState.enableVector) {
                        vm.showToast("Enable Vector in App Settings first")
                    } else {
                        vm.toggle(v.id, item.key)
                    }
                }
                "notif" -> SegmentedSwitchRow(
                    shape,
                    NbIcons.Notifications,
                    "Push notifications to host",
                    "Forward alerts from selected VM apps",
                    v.hardware.notificationForwarding,
                ) { vm.toggleNotificationForwarding(v.id) }
                "install_gms" -> SegmentedRow(
                    shape = shape,
                    leading = { NbIcon(NbIcons.Shop, 20.dp, Nb.Accent) },
                    title = "Install Google services (Android ${io.greycode.vos.engine.modern.GuestProps.release(romInfo.sdk)})",
                    subtitle = "Create a ${matchingGapps!!.name} machine matching this Android version",
                    onClick = {
                        if (vm.startGappsWizardFor(romInfo.sdk)) nav.navigate(Routes.Wizard)
                    },
                    trailing = { NbIcon(NbIcons.ChevronRight, 20.dp, Nb.Text3) },
                )
                "clear_gms" -> SegmentedRow(
                    shape = shape,
                    leading = { NbIcon(NbIcons.Clean, 20.dp, Nb.Text2) },
                    title = "Clear Google Play data",
                    subtitle = "Clears Play Services, GSF & Play Store data (recommended after registering)",
                    onClick = { vm.clearGooglePlayData(v.id) },
                    trailing = { NbIcon(NbIcons.ChevronRight, 20.dp, Nb.Text3) },
                )
                else -> SegmentedRow(
                    shape = shape,
                    leading = { NbIcon(NbIcons.Shop, 20.dp, Nb.Accent) },
                    title = "Register with Google",
                    subtitle = "Fixes \"device is not certified\" · copies this machine's GSF ID",
                    onClick = { vm.registerWithGoogle(v.id) },
                    trailing = { NbIcon(NbIcons.ChevronRight, 20.dp, Nb.Text3) },
                )
            }
        }

        // Group 4: Snapshots
        Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
            Row(Modifier.padding(start = 10.dp, end = 4.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Snapshots", style = ui(Nb.T13, 600, Nb.Accent), modifier = Modifier.weight(1f))
                PillButton(
                    text = snapBusy ?: "+ Take",
                    bg = Nb.AccentContainer,
                    fg = Nb.Accent,
                    weight = 600,
                ) { if (snapBusy == null) vm.takeSnapshot(v.id) }
            }
            if (v.snapshots.isEmpty()) {
                SegmentedGroup(items = listOf(Snapshot("No snapshots yet", "Stop machine, then tap Take to save state", "—"))) { s, shape ->
                    SegmentedRow(shape, leading = { NbIcon(NbIcons.History, 20.dp, Nb.Text3) }, title = s.name, subtitle = s.time, titleWeight = 400)
                }
            } else {
                SegmentedGroup(items = v.snapshots) { s, shape ->
                    val canRestore = s.id.isNotBlank() && snapBusy == null
                    SegmentedRow(
                        shape = shape,
                        leading = { NbIcon(NbIcons.History, 20.dp, Nb.Text3) },
                        title = s.name,
                        subtitle = "${s.time} · ${s.size}",
                        subMono = true,
                        titleWeight = 400,
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (s.id.isNotBlank()) "Restore" else "Legacy",
                                style = ui(Nb.T13, 500, if (canRestore) Nb.Accent else Nb.Text4),
                                modifier = Modifier.clip(RoundedCornerShape(Nb.R8))
                                    .clickable(enabled = snapBusy == null) { vm.restoreSnapshot(v.id, s) }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                            )
                            Box(
                                Modifier.size(34.dp).clip(CircleShape).background(Nb.Surface2)
                                    .clickable(enabled = snapBusy == null) { vm.deleteSnapshot(v.id, s) },
                                contentAlignment = Alignment.Center,
                            ) {
                                NbIcon(NbIcons.Delete, 17.dp, Nb.Red)
                            }
                        }
                    }
                }
            }
        }

        // Group 5: Real Storage Breakdown (from Droidmony)
        SegmentedGroup(
            items = listOf(
                Triple(NbIcons.Storage, "Total size", storage?.let { Telemetry.formatBytes(it.totalBytes) } ?: "Calculating…"),
                Triple(NbIcons.Apps, "Apps & data", storage?.let { Telemetry.formatBytes(it.dataBytes) } ?: "Calculating…"),
                Triple(NbIcons.Memory, "Free on phone", storage?.let { Telemetry.formatBytes(it.freePhoneBytes) } ?: "…"),
            ),
            title = "Storage",
        ) { (icon, title, value), shape ->
            SegmentedInfoRow(shape, icon, title, value)
        }

        // Group 6: Maintenance
        SegmentedGroup(
            items = listOf(
                Maint(NbIcons.Share, "Export diagnostics zip", "Share logs, kmsg, tombstones & device info", toast = ""),
                Maint(NbIcons.Build, "Repair boot", "Reset system files, keep apps and data", toast = "System files restored"),
                Maint(NbIcons.Clean, "Trim cache", "Free space used by guest caches", toast = "Freed cache"),
                Maint(NbIcons.RestartAlt, "Factory reset", "Erase everything in this machine", danger = true, toast = "Hold to confirm reset"),
                Maint(NbIcons.Delete, "Delete machine", "Remove it and free its storage", danger = true, toast = ""),
            ),
            title = "Maintenance",
        ) { m, shape ->
            val c = if (m.danger) Nb.Red else Nb.Text
            SegmentedRow(
                shape = shape,
                leading = { NbIcon(m.icon, 20.dp, if (m.danger) Nb.Red else Nb.Text3) },
                title = m.k,
                subtitle = m.sub,
                titleColor = c,
                titleWeight = 400,
                onClick = {
                    when (m.k) {
                        "Delete machine" -> confirmDelete = true
                        "Export diagnostics zip" -> vm.exportDiagnostics()
                        else -> vm.showToast(m.toast)
                    }
                },
            )
        }
    }

    if (renameOpen) {
        Dialog(onDismissRequest = { renameOpen = false }) {
            Column(
                Modifier.widthIn(max = 420.dp).fillMaxWidth().clip(RoundedCornerShape(Nb.R28)).background(Nb.Bg).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("Rename machine", style = ui(Nb.T16, 600))
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R16)).background(Nb.Surface)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    BasicTextField(
                        value = renameText,
                        onValueChange = { if (it.length <= 40) renameText = it },
                        singleLine = true,
                        textStyle = ui(Nb.T15, 500, Nb.Text),
                        cursorBrush = SolidColor(Nb.Accent),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    PrimaryButton("Save", Modifier.weight(1f)) {
                        vm.renameMachine(v.id, renameText)
                        renameOpen = false
                    }
                    PillButton("Cancel") { renameOpen = false }
                }
            }
        }
    }

    if (confirmDelete) {
        Dialog(onDismissRequest = { if (!deleting) confirmDelete = false }) {
            Column(
                Modifier.widthIn(max = 420.dp).fillMaxWidth().clip(RoundedCornerShape(Nb.R24)).background(Nb.Bg).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("Delete ${v.name}?", style = ui(Nb.T16, 600))
                Text(
                    "This stops the machine and erases its system, apps, data and snapshots. It cannot be undone.",
                    style = ui(Nb.T14, 400, Nb.Text2).copy(lineHeight = Nb.T14 * 1.5),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.weight(1f).height(52.dp).clip(RoundedCornerShape(Nb.RPill)).background(Nb.Red)
                            .clickable(enabled = !deleting) {
                                deleting = true
                                vm.deleteMachine(v.id) {
                                    confirmDelete = false
                                    nav.popBackStack(Routes.Home, inclusive = false)
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) { Text(if (deleting) "Deleting…" else "Delete", style = ui(Nb.T16, 600, Nb.Bg)) }
                    PillButton("Cancel") { if (!deleting) confirmDelete = false }
                }
            }
        }
    }

    if (pickPreset) {
        ChoiceDialog(
            title = "Performance preset",
            options = Catalog.presets.map { Triple(it.id, it.name, it.sub) },
            selected = v.preset,
            onDismiss = { pickPreset = false },
            onSelect = {
                vm.setPreset(v.id, it)
                pickPreset = false
            },
        )
    }

    if (pickRes) {
        DisplayDialog(
            initialRes = v.res,
            initialRefreshHz = v.refreshHz,
            presetFps = p.fps,
            hostNativeRes = vm.host.nativeResolution,
            hostMaxRefreshHz = vm.host.maxRefreshHz,
            hostRefreshRates = vm.host.supportedRefreshRates,
            onDismiss = { pickRes = false },
            onSave = { newRes, newHz ->
                vm.setDisplay(v.id, newRes, newHz)
                pickRes = false
            },
        )
    }

    if (editResources) {
        ResourceDialog(
            initialCores = cores,
            initialRamGb = ramGb,
            maxCores = vm.host.cpuCores,
            maxRamGb = vm.host.ramGb,
            presetCores = p.cores,
            presetRamGb = p.ramGb,
            onDismiss = { editResources = false },
            onSave = { c, r ->
                val isPreset = c == p.cores && r == p.ramGb
                vm.setResources(v.id, if (isPreset) null else c, if (isPreset) null else r)
                editResources = false
            },
            onReset = {
                vm.setResources(v.id, null, null)
                editResources = false
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DisplayDialog(
    initialRes: String,
    initialRefreshHz: Int?,
    presetFps: Int,
    hostNativeRes: String,
    hostMaxRefreshHz: Int,
    hostRefreshRates: List<Int>,
    onDismiss: () -> Unit,
    onSave: (res: String, refreshHz: Int?) -> Unit,
) {
    val presetResList = remember(hostNativeRes) {
        (Catalog.resolutions + hostNativeRes).distinct()
    }
    val initialParsed = Catalog.parseResolution(initialRes) ?: (720 to 1600)
    var customResMode by remember { mutableStateOf(initialRes !in presetResList) }
    var selectedRes by remember { mutableStateOf(initialRes) }
    var widthText by remember { mutableStateOf(initialParsed.first.toString()) }
    var heightText by remember { mutableStateOf(initialParsed.second.toString()) }

    val rateChoices = remember(hostRefreshRates, hostMaxRefreshHz) {
        (hostRefreshRates + listOf(60, 90, 120).filter { it <= hostMaxRefreshHz }).distinct().sortedDescending()
    }
    val isStandardRate = initialRefreshHz == null || initialRefreshHz == 0 || initialRefreshHz in rateChoices
    var customHzMode by remember { mutableStateOf(!isStandardRate) }
    var selectedHz by remember { mutableStateOf(initialRefreshHz) }
    var hzText by remember {
        mutableStateOf((initialRefreshHz?.takeIf { it > 0 } ?: hostMaxRefreshHz).toString())
    }

    val maxAllowedHz = maxOf(hostMaxRefreshHz, 240)
    val parsedW = widthText.toIntOrNull()
    val parsedH = heightText.toIntOrNull()
    val validRes = if (!customResMode) {
        true
    } else {
        parsedW != null && parsedH != null && parsedW in 360..2160 && parsedH in 640..4096
    }
    val parsedCustomHz = hzText.toIntOrNull()
    val validHz = !customHzMode || (parsedCustomHz != null && parsedCustomHz in 24..maxAllowedHz)

    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.widthIn(max = 420.dp).fillMaxWidth().clip(RoundedCornerShape(Nb.R24)).background(Nb.Bg).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("Display & refresh rate", style = ui(Nb.T16, 600))

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Resolution", style = ui(Nb.T12, 500, Nb.Text2))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    presetResList.forEach { r ->
                        val label = if (r == hostNativeRes && r !in Catalog.resolutions) "$r (Native)" else r
                        ChoiceChip(label, !customResMode && selectedRes == r, isMono = true) {
                            customResMode = false
                            selectedRes = r
                            Catalog.parseResolution(r)?.let { (w, h) ->
                                widthText = w.toString()
                                heightText = h.toString()
                            }
                        }
                    }
                    ChoiceChip("Custom", customResMode) { customResMode = true }
                }
                if (customResMode) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        NumericDialogField("Width (360-2160)", widthText, Modifier.weight(1f)) { widthText = it.filter(Char::isDigit).take(4) }
                        Text("×", style = mono(Nb.T14, 500, Nb.Text3))
                        NumericDialogField("Height (640-4096)", heightText, Modifier.weight(1f)) { heightText = it.filter(Char::isDigit).take(4) }
                    }
                    if (!validRes) {
                        Text("Enter width 360–2160 and height 640–4096.", style = ui(Nb.T11, 400, Nb.Red))
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Refresh rate (Host max: $hostMaxRefreshHz Hz)", style = ui(Nb.T12, 500, Nb.Text2))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceChip("Preset ($presetFps)", !customHzMode && selectedHz == null) {
                        customHzMode = false
                        selectedHz = null
                    }
                    ChoiceChip("Max ($hostMaxRefreshHz Hz)", !customHzMode && selectedHz == 0) {
                        customHzMode = false
                        selectedHz = 0
                    }
                    rateChoices.filter { it != hostMaxRefreshHz }.forEach { hz ->
                        ChoiceChip("$hz Hz", !customHzMode && selectedHz == hz, isMono = true) {
                            customHzMode = false
                            selectedHz = hz
                        }
                    }
                    ChoiceChip("Custom", customHzMode) { customHzMode = true }
                }
                if (customHzMode) {
                    NumericDialogField("Refresh rate Hz (24-$maxAllowedHz)", hzText, Modifier.fillMaxWidth()) {
                        hzText = it.filter(Char::isDigit).take(3)
                    }
                    if (!validHz) {
                        Text("Enter 24–$maxAllowedHz Hz.", style = ui(Nb.T11, 400, Nb.Red))
                    }
                }
            }

            Text(
                "Even pixel dimensions apply on next start.",
                style = ui(Nb.T12, 400, Nb.Text3),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                PrimaryButton("Apply", Modifier.weight(1f)) {
                    if (!validRes || !validHz) return@PrimaryButton
                    val outRes = if (customResMode) Catalog.formatResolution(parsedW!!, parsedH!!) else selectedRes
                    val outHz = if (customHzMode) parsedCustomHz!! else selectedHz
                    onSave(outRes, outHz)
                }
                PillButton("Cancel", onClick = onDismiss)
            }
        }
    }
}

@Composable
private fun NumericDialogField(hint: String, value: String, modifier: Modifier, onValue: (String) -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(hint, style = ui(Nb.T11, 400, Nb.Text3))
        Box(
            Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface)
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValue,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                textStyle = mono(Nb.T14, 500, Nb.Text),
                cursorBrush = SolidColor(Nb.Accent),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
internal fun ResourceDialog(
    initialCores: Int,
    initialRamGb: Int,
    maxCores: Int,
    maxRamGb: Int,
    presetCores: Int,
    presetRamGb: Int,
    onDismiss: () -> Unit,
    onSave: (Int, Int) -> Unit,
    onReset: () -> Unit,
) {
    var coresSlider by remember { mutableFloatStateOf(initialCores.toFloat()) }
    var ramSlider by remember { mutableFloatStateOf(initialRamGb.toFloat()) }
    val c = coresSlider.roundToInt().coerceIn(1, maxCores)
    val r = ramSlider.roundToInt().coerceIn(1, maxRamGb)

    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.widthIn(max = 420.dp).fillMaxWidth().clip(RoundedCornerShape(Nb.R24)).background(Nb.Bg).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("CPU · memory cap", style = ui(Nb.T16, 600), modifier = Modifier.weight(1f))
                Text(
                    "Preset ($presetCores · ${presetRamGb}G)",
                    style = ui(Nb.T12, 500, Nb.Accent),
                    modifier = Modifier.clip(RoundedCornerShape(Nb.R8)).clickable(onClick = onReset).padding(horizontal = 6.dp, vertical = 4.dp),
                )
            }
            ResourceSlider("CPU cores", "$c / $maxCores cores", coresSlider, maxCores) { coresSlider = it }
            ResourceSlider("RAM size", "$r / $maxRamGb GB", ramSlider, maxRamGb) { ramSlider = it }
            Text(
                "Memory cap is a budget for the guest's memory killer up to the device's $maxRamGb GB. Applies on next start.",
                style = ui(Nb.T12, 400, Nb.Text3).copy(lineHeight = Nb.T12 * 1.45),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                PrimaryButton("Apply", Modifier.weight(1f)) { onSave(c, r) }
                PillButton("Cancel", onClick = onDismiss)
            }
        }
    }
}

@Composable
private fun ResourceSlider(label: String, valueText: String, value: Float, maxValue: Int, onChange: (Float) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = ui(Nb.T14, 500), modifier = Modifier.weight(1f))
            Text(valueText, style = mono(Nb.T12, 500, Nb.Accent))
        }
        Slider(
            value = value.coerceIn(1f, maxValue.coerceAtLeast(2).toFloat()),
            onValueChange = onChange,
            enabled = maxValue > 1,
            valueRange = 1f..maxValue.coerceAtLeast(2).toFloat(),
            steps = (maxValue - 2).coerceAtLeast(0),
            colors = SliderDefaults.colors(
                thumbColor = Nb.Accent,
                activeTrackColor = Nb.Accent,
                inactiveTrackColor = Nb.Surface3,
                activeTickColor = Nb.OnAccent,
                inactiveTickColor = Nb.Text4,
            ),
        )
    }
}

@Composable
internal fun ChoiceDialog(
    title: String,
    options: List<Triple<String, String, String>>,
    selected: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.widthIn(max = 420.dp).fillMaxWidth().clip(RoundedCornerShape(Nb.R24)).background(Nb.Bg).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = ui(Nb.T16, 600), modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
            options.forEach { (key, label, desc) ->
                val sel = key == selected
                SelectCard(sel, { onSelect(key) }) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(label, style = ui(Nb.T15, 500))
                        Text(desc, style = ui(Nb.T12, 400, Nb.Text3).copy(lineHeight = Nb.T12 * 1.4))
                    }
                    if (sel) NbIcon(NbIcons.CheckCircle, 22.dp, Nb.Accent)
                }
            }
        }
    }
}

/** The guest's last frame, saved when it was minimized, with live memory and temperature. */
@Composable
private fun MachinePreview(vm: AppViewModel, id: String, res: String, booting: Boolean) {
    val frames by vm.frames.collectAsStateWithLifecycle()
    val stamp = frames[id] ?: 0L
    val file = vm.lastFrameFile(id)
    val bitmap = remember(stamp, file.lastModified()) {
        if (file.isFile) runCatching { android.graphics.BitmapFactory.decodeFile(file.path)?.asImageBitmap() }.getOrNull() else null
    }
    val health by remember(id) { vm.health(id) }.collectAsStateWithLifecycle(null)
    val (w, h) = res.split('×', 'x').map { it.trim().toFloatOrNull() ?: 1f }.let { (it.getOrElse(0) { 9f }) to (it.getOrElse(1) { 16f }) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
        Box(
            Modifier.height(360.dp).aspectRatio(w / h).clip(RoundedCornerShape(Nb.R20)).background(Nb.BgDeep)
                .border(1.dp, Nb.Surface3, RoundedCornerShape(Nb.R20)),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                androidx.compose.foundation.Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Text(if (booting) "starting…" else "guest screen", style = mono(Nb.T11, 400, Nb.Text4))
            }
        }
        val hh = health
        if (hh != null) {
            val ram = String.format(java.util.Locale.US, "%.1f GB", hh.ramBytes / 1e9)
            Text("RAM $ram · ${hh.tempC}°C", style = mono(Nb.T11, 400, Nb.Text3))
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(title)
        content()
    }
}

@Composable
private fun Tile(icon: ImageVector, label: String, sub: String, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(Nb.R20)).background(Nb.Surface).clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        NbIcon(icon, 24.dp, Nb.Accent)
        Text(label, style = ui(Nb.T13, 500))
        Text(sub, style = mono(Nb.T10_5), textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
    }
}
