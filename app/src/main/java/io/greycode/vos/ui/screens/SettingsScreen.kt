package io.greycode.vos.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import io.greycode.vos.BuildConfig
import io.greycode.vos.host.HostInfo
import io.greycode.vos.settings.AppSettings
import io.greycode.vos.settings.MinimizeMode
import io.greycode.vos.settings.NavButtons
import io.greycode.vos.settings.ScreenFit
import io.greycode.vos.ui.AppViewModel
import io.greycode.vos.ui.Routes
import io.greycode.vos.ui.components.BackBar
import io.greycode.vos.ui.components.NbIcon
import io.greycode.vos.ui.components.NbIcons
import io.greycode.vos.ui.components.PillButton
import io.greycode.vos.ui.components.PrimaryButton
import io.greycode.vos.ui.components.SegmentedGroup
import io.greycode.vos.ui.components.SegmentedRow
import io.greycode.vos.ui.components.SegmentedSwitchRow
import io.greycode.vos.ui.components.SelectCard
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.ui.theme.mono
import io.greycode.vos.ui.theme.ui
import io.greycode.vos.vm.Catalog
import io.greycode.vos.xiaomi.OemGuide

private data class Option(val key: String, val label: String, val description: String)

private sealed interface Item {
    data class Switch(val icon: ImageVector, val title: String, val sub: String, val on: (AppSettings) -> Boolean, val flip: (AppSettings) -> AppSettings) : Item
    data class Choice(val icon: ImageVector, val title: String, val options: List<Option>, val selected: (AppSettings) -> String, val pick: (AppSettings, String) -> AppSettings) : Item
    data class Link(val icon: ImageVector, val title: String, val sub: String, val onClick: () -> Unit) : Item
    data class Info(val icon: ImageVector, val title: String, val sub: String) : Item
}

/**
 * Droidmony-inspired Material 3 Expressive Settings screen using segmented grouped lists.
 * Adds Performance HUD toggle, Diagnostics zip export, and GitHub update checking.
 */
@Composable
fun SettingsScreen(vm: AppViewModel, nav: NavHostController) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val update by vm.latestUpdate.collectAsStateWithLifecycle()
    var dialog by remember { mutableStateOf<Item.Choice?>(null) }
    var showUpdateDialog by remember { mutableStateOf(false) }
    val gpuFallback = remember(s.gpuAcceleration) { vm.gpuFallbackActive() }

    val sections = listOf(
        "Machine defaults" to listOf(
            Item.Choice(
                NbIcons.Balance, "Default preset",
                Catalog.presets.map { Option(it.id, it.name, it.sub) }, { it.defaultPreset }, { a, k -> a.copy(defaultPreset = k) },
            ),
            Item.Switch(NbIcons.Screen, "Keep screen on", "Stop the phone from sleeping while a machine is on screen", { it.keepScreenOn }) { it.copy(keepScreenOn = !it.keepScreenOn) },
        ),
        "Display" to listOf(
            Item.Choice(
                NbIcons.Touch, "On-screen buttons",
                NavButtons.entries.map { Option(it.name, it.label, it.description) }, { it.navButtons.name },
                { a, k -> a.copy(navButtons = NavButtons.valueOf(k)) },
            ),
            Item.Choice(
                NbIcons.Fullscreen, "Screen fit",
                ScreenFit.entries.map { Option(it.name, it.label, it.description) }, { it.screenFit.name },
                { a, k -> a.copy(screenFit = ScreenFit.valueOf(k)) },
            ),
            Item.Switch(NbIcons.Phone, "Avoid camera cutout", "Keep the guest screen below the camera hole", { it.avoidCutout }) { it.copy(avoidCutout = !it.avoidCutout) },
            Item.Switch(
                NbIcons.Touch, "Block host edge gestures",
                "Prevent left, right and bottom swipes inside guest gesture navigation from triggering your phone's gestures",
                { it.blockHostGestures },
            ) { it.copy(blockHostGestures = !it.blockHostGestures) },
            Item.Switch(
                NbIcons.Gamepad, "Forward hardware buttons",
                "Emulate phone volume, mute, media, camera, menu and keyboard buttons inside the running guest",
                { it.forwardHardwareKeys },
            ) { it.copy(forwardHardwareKeys = !it.forwardHardwareKeys) },
            Item.Choice(
                NbIcons.Touch, "Minimize gesture",
                MinimizeMode.entries.map { Option(it.name, it.label, it.description) }, { it.minimizeMode.name },
                { a, k -> a.copy(minimizeMode = MinimizeMode.valueOf(k)) },
            ),
            Item.Switch(
                NbIcons.Touch, "Floating sidebar",
                "Show the OnePlus-style edge sidebar with quick controls (Minimize, Back, Home, Recents, HUD, Restart, Power off), system info, app install and files",
                { it.hoverButton },
            ) { it.copy(hoverButton = !it.hoverButton) },
            Item.Switch(
                NbIcons.Speed, "Performance HUD",
                "Show a draggable FPS, CPU, RAM, temp and power pill over full-screen guests",
                { it.perfHud },
            ) { it.copy(perfHud = !it.perfHud) },
        ),
        "Engine" to listOf(
            Item.Switch(
                NbIcons.Speed, "GPU acceleration",
                when {
                    s.gpuAcceleration && gpuFallback -> "This phone's GPU did not start a machine, so VOS uses software rendering. Turn this off and on to try the GPU again"
                    vm.host.softwareRenderingSafe -> "Render machines on the phone's GPU. Off is slower, but works without GPU support. Applies on next start"
                    else -> "Render machines on the phone's GPU. Software rendering crashes on this chip. Applies on next start"
                },
                { it.gpuAcceleration },
            ) { it.copy(gpuAcceleration = !it.gpuAcceleration) },
            Item.Switch(
                NbIcons.Speed, "Skia Vulkan HWUI (experimental)",
                "Use Vulkan directly for guest UI instead of OpenGL over ANGLE. Requires GPU acceleration; may crash in LineageOS 20 BlobCache. Applies on next start",
                { it.skiaVulkan },
            ) { it.copy(skiaVulkan = !it.skiaVulkan) },
            Item.Switch(NbIcons.Internet, "Guest internet access", "Give machines a private network behind the phone's connection", { it.guestInternet }) { it.copy(guestInternet = !it.guestInternet) },
            Item.Choice(
                NbIcons.Internet, "Default network mode",
                listOf(
                    Option("host_wifi", "Wi-Fi (Host)", "Share the phone's Wi-Fi scan list and connect when host Wi-Fi is connected; fall back to mobile data otherwise"),
                    Option("sim_wifi", "Wi-Fi (Simulated)", "Use the simulated VOS-WiFi network"),
                    Option("ethernet", "Ethernet", "Use virtual wired Ethernet (eth0)"),
                    Option("mobile", "Mobile data only", "Disable Wi-Fi and Ethernet so guests use mobile data from the host"),
                ),
                { it.defaultNetworkMode },
                { a, k -> a.copy(defaultNetworkMode = k) },
            ),
            Item.Choice(
                NbIcons.Phone, "Default SIM mode",
                listOf(
                    Option("simulated", "Simulated SIM", "Emulate a virtual SIM card in the guest"),
                    Option("host_share", "Host SIM share", "Mirror carrier, country and network state from the phone's SIM"),
                    Option("off", "Off", "Disable SIM card simulation"),
                ),
                { it.defaultSimMode },
                { a, k -> a.copy(defaultSimMode = k) },
            ),
            Item.Switch(
                NbIcons.Phone, "Simulate both cameras",
                "Emulate both front and back cameras with animated virtual feeds instead of physical host cameras",
                { it.simulateBothCameras },
            ) { it.copy(simulateBothCameras = !it.simulateBothCameras) },
            Item.Switch(
                NbIcons.Lock, "Disable guest lock screen",
                "Off by default so the lock screen stays enabled (with AOD/Doze stability fixes applied automatically). Applies on next start",
                { it.disableGuestLockscreen },
            ) { it.copy(disableGuestLockscreen = !it.disableGuestLockscreen) },
            Item.Switch(
                NbIcons.Extension, "Vector (Xposed framework)",
                "Enable Vector v2.2 on all Android versions (10, 13, 16, 17). Off disables Xposed globally. Applies on next start",
                { it.enableVector },
            ) { it.copy(enableVector = !it.enableVector) },
            Item.Link(
                NbIcons.Clean, "Clear Google Play data",
                "Force-stop and clear Play Services, GSF & Play Store app data (fixes device certification after registering)",
            ) { vm.clearGooglePlayData() },
            Item.Switch(
                NbIcons.Memory, "Low memory mode",
                "Android Go settings, smaller app heaps and fewer cached apps in Modern machines. Applies from the next start",
                { it.lowMemory },
            ) { it.copy(lowMemory = !it.lowMemory) },
            Item.Switch(NbIcons.Bug, "Save boot logs", "Copy guest logs to /sdcard/VOS/logs when a machine fails to start", { it.saveBootLogs }) { it.copy(saveBootLogs = !it.saveBootLogs) },
            Item.Link(NbIcons.Share, "Export diagnostics zip", "Bundle device info, engine logs, kmsg, tombstones and ANRs into one .zip") { vm.exportDiagnostics() },
            Item.Switch(NbIcons.Terminal, "Show technical info", "Kernel, ABI and engine details on machine cards", { it.technicalInfo }) { it.copy(technicalInfo = !it.technicalInfo) },
        ),
        "Phone" to listOf(
            Item.Link(
                NbIcons.Tune,
                OemGuide.of(vm.host.oem, vm.host.osName).name,
                "Autostart, battery, floating windows, process limit",
            ) { nav.navigate(Routes.Setup) },
            Item.Info(NbIcons.Memory, vm.host.deviceName, "${vm.host.socName} · ${vm.host.gpu} · ${vm.host.ramGb} GB · ${vm.host.osVersion}"),
        ),
        "About" to listOf(
            Item.Switch(
                NbIcons.Download,
                "Check for updates",
                "Query GitHub releases once on startup (sends no personal or device info)",
                { it.checkUpdates },
            ) { it.copy(checkUpdates = !it.checkUpdates) },
            Item.Link(
                NbIcons.Refresh,
                "App updates",
                update?.let { "v${it.version} available — tap for release notes" } ?: "Installed v${BuildConfig.VERSION_NAME} · tap to check",
            ) {
                if (update != null) showUpdateDialog = true else vm.checkUpdates(manual = true)
            },
            Item.Info(NbIcons.Info, "VOS", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"),
            Item.Info(
                NbIcons.Memory, "Engines",
                if (HostInfo.realEngines) "VOS Rootless Engine (GPL-3.0) · tawcroot (MIT)" else "Demo engine (this device is not arm64)",
            ),
            Item.Info(
                NbIcons.Info, "Logo attribution",
                "The Android robot is reproduced or modified from work created and shared by Google and used according to terms described in the Creative Commons 3.0 Attribution License.",
            ),
        ),
    )

    Column(
        Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        BackBar(title = "Settings") { nav.popBackStack() }
        sections.forEach { (title, items) ->
            SegmentedGroup(items = items, title = title) { item, shape ->
                when (item) {
                    is Item.Switch -> SegmentedSwitchRow(shape, item.icon, item.title, item.sub, item.on(s)) {
                        vm.updateSettings(item.flip)
                    }
                    is Item.Choice -> SegmentedRow(
                        shape = shape,
                        leading = { NbIcon(item.icon, 20.dp, Nb.Text3) },
                        title = item.title,
                        onClick = { dialog = item },
                        trailing = {
                            val sel = item.options.firstOrNull { it.key == item.selected(s) }
                            Text(sel?.label.orEmpty(), style = mono(Nb.T12, 500, Nb.Accent))
                        },
                    )
                    is Item.Link -> SegmentedRow(
                        shape = shape,
                        leading = { NbIcon(item.icon, 20.dp, Nb.Text3) },
                        title = item.title,
                        subtitle = item.sub,
                        onClick = item.onClick,
                        trailing = { NbIcon(NbIcons.ChevronRight, 20.dp, Nb.Text3) },
                    )
                    is Item.Info -> SegmentedRow(
                        shape = shape,
                        leading = { NbIcon(item.icon, 20.dp, Nb.Text3) },
                        title = item.title,
                        subtitle = item.sub,
                        titleWeight = 400,
                    )
                }
            }
        }
    }

    dialog?.let { d ->
        Dialog(onDismissRequest = { dialog = null }) {
            Column(
                Modifier.widthIn(max = 420.dp).fillMaxWidth().clip(RoundedCornerShape(Nb.R28)).background(Nb.Bg).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(d.title, style = ui(Nb.T16, 600), modifier = Modifier.padding(start = 6.dp, bottom = 4.dp))
                d.options.forEach { o ->
                    val sel = o.key == d.selected(s)
                    SelectCard(sel, {
                        vm.updateSettings { d.pick(it, o.key) }
                        dialog = null
                    }) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(o.label, style = ui(Nb.T15, 500))
                            Text(o.description, style = ui(Nb.T12, 400, Nb.Text3).copy(lineHeight = Nb.T12 * 1.4))
                        }
                        if (sel) NbIcon(NbIcons.CheckCircle, 22.dp, Nb.Accent)
                    }
                }
            }
        }
    }

    if (showUpdateDialog) {
        update?.let { rel ->
            Dialog(onDismissRequest = { showUpdateDialog = false }) {
                Column(
                    Modifier
                        .widthIn(max = 420.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Nb.R28))
                        .background(Nb.Bg)
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Text("VOS v${rel.version}", style = ui(Nb.T16, 700))
                    Text(
                        rel.body.ifBlank { "A newer release is available on GitHub." }.take(1200),
                        style = ui(Nb.T13, 400, Nb.Text2).copy(lineHeight = Nb.T13 * 1.45),
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        PrimaryButton("Open GitHub", Modifier.weight(1f), NbIcons.Download) {
                            showUpdateDialog = false
                            vm.openReleasePage(rel.pageUrl)
                        }
                        PillButton("Later") { showUpdateDialog = false }
                    }
                }
            }
        }
    }
}
