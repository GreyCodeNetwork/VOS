package io.greycode.vos.ui.screens

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import io.greycode.vos.engine.VmState
import io.greycode.vos.host.Telemetry
import io.greycode.vos.ui.AppViewModel
import io.greycode.vos.ui.Routes
import io.greycode.vos.ui.components.Bar
import io.greycode.vos.ui.components.DeviceFrame
import io.greycode.vos.ui.components.EmptyStateCard
import io.greycode.vos.ui.components.IconBadge
import io.greycode.vos.ui.components.NbIcon
import io.greycode.vos.ui.components.NbIcons
import io.greycode.vos.ui.components.PillButton
import io.greycode.vos.ui.components.PrimaryButton
import io.greycode.vos.ui.components.SecondaryButton
import io.greycode.vos.ui.components.StatusDot
import io.greycode.vos.ui.components.Tag
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.ui.theme.mono
import io.greycode.vos.ui.theme.ui
import io.greycode.vos.vm.Catalog
import io.greycode.vos.vm.Health
import io.greycode.vos.vm.VmConfig
import io.greycode.vos.vm.VmStatus
import java.util.Locale

fun statusLabel(s: VmStatus) = when (s) {
    VmStatus.Running -> "Running"
    VmStatus.Booting -> "Starting"
    VmStatus.Killed -> "Stopped by system"
    VmStatus.Stopped -> "Powered off"
}

fun statusColor(s: VmStatus) = when (s) {
    VmStatus.Running -> Nb.Accent
    VmStatus.Booting -> Nb.Amber
    VmStatus.Killed -> Nb.Amber
    VmStatus.Stopped -> Nb.PoweredOff
}

/** "2 min ago", "3 h ago", "2 days ago". */
fun agoText(ms: Long?): String {
    if (ms == null) return "earlier"
    val min = ((System.currentTimeMillis() - ms) / 60_000).coerceAtLeast(1)
    return when {
        min < 60 -> "$min min ago"
        min < 48 * 60 -> "${min / 60} h ago"
        else -> "${min / (24 * 60)} days ago"
    }
}

fun chipsFor(v: VmConfig) = listOfNotNull(
    "ROOT".takeIf { v.root },
    "VECTOR".takeIf { v.xposed },
    "GMS".takeIf { v.gms },
    v.spoof.region.takeIf { it != "Off" },
    Catalog.preset(v.preset).name.uppercase(),
)

/**
 * Droidmony-inspired Material 3 Expressive Home dashboard:
 * - Spacious title + running count subtitle + quick pill icon buttons.
 * - Optional update & killed-by-OEM banners.
 * - Compact host telemetry card (RAM bar, temp pill, free storage).
 * - 32dp color-shifting hero VM cards with drawn metallic DeviceFrame, live metrics strip
 *   while running, boot progress bar while starting, and inline Start / Enter + Off buttons.
 */
@Composable
fun HomeScreen(vm: AppViewModel, nav: NavHostController) {
    val vms by vm.vms.collectAsStateWithLifecycle()
    val states by vm.states.collectAsStateWithLifecycle()
    val temp by vm.hostTemp.collectAsStateWithLifecycle()
    val ram by vm.ram.collectAsStateWithLifecycle()
    val healthMap by vm.healthLatest.collectAsStateWithLifecycle()
    val frames by vm.frames.collectAsStateWithLifecycle()
    val update by vm.latestUpdate.collectAsStateWithLifecycle()

    val running = vms.filter { vm.status(it) == VmStatus.Running || vm.status(it) == VmStatus.Booting }
    val ramUsed = running.sumOf { (ram[it.id] ?: 0L) / 1e9 }
    val total = vm.host.ramGb
    val killed = vms.firstOrNull { vm.status(it) == VmStatus.Killed }
    val freeStorage = remember(vms.size) { Telemetry.formatBytes(vm.freeStorageBytes()) }

    Box(Modifier.fillMaxSize().background(Nb.Bg)) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 104.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Expressive header
            Row(
                Modifier.fillMaxWidth().padding(start = 4.dp, top = 6.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Machines", style = ui(Nb.T28, 700))
                    Text(
                        when {
                            vms.isEmpty() -> "No containers yet"
                            running.isNotEmpty() -> "${running.size} of ${vms.size} running"
                            vms.size == 1 -> "1 container"
                            else -> "${vms.size} containers"
                        },
                        style = ui(Nb.T13, 400, Nb.Text3),
                    )
                }
                TonalHeaderButton(NbIcons.Tune) { nav.navigate(Routes.Setup) }
                TonalHeaderButton(NbIcons.Settings) { nav.navigate(Routes.Settings) }
            }

            // GitHub update banner (when available)
            update?.let { rel ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Nb.R24))
                        .background(Nb.HeroActive)
                        .border(BorderStroke(1.dp, Nb.HeroActiveBorder), RoundedCornerShape(Nb.R24))
                        .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    IconBadge(NbIcons.Download, active = true, size = 38.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("VOS v${rel.version} available", style = ui(Nb.T14, 600))
                        Text("Tap to view release notes on GitHub", style = ui(Nb.T12, 400, Nb.Text2))
                    }
                    PillButton("Open", Nb.Accent, Nb.OnAccent, 600) { vm.openReleasePage(rel.pageUrl) }
                }
            }

            // Killed-by-OEM recovery banner
            if (killed != null) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Nb.R24))
                        .background(Nb.BannerBg)
                        .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    NbIcon(NbIcons.Warning, 22.dp, Nb.BannerFg)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("${killed.name} was stopped by ${vm.host.osName}", style = ui(Nb.T14, 500))
                        Text("Last state saved ${agoText(killed.lastSeenMs)}", style = ui(Nb.T12, 400, Nb.BannerSub))
                    }
                    PillButton("Resume", Nb.BannerFg, Nb.BannerOnFg, 600) {
                        vm.start(killed.id)
                        nav.navigate(Routes.run(killed.id))
                    }
                }
            }

            // Host telemetry card
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Nb.R28))
                    .background(Nb.Surface)
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("${vm.host.deviceName} · ${vm.host.osName}", style = ui(Nb.T15, 600))
                        Text("${vm.host.socName} · $total GB · $freeStorage free", style = mono(Nb.T11_5))
                    }
                    Row(
                        Modifier
                            .height(30.dp)
                            .clip(RoundedCornerShape(Nb.RPill))
                            .background(Nb.Surface2)
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        NbIcon(NbIcons.Thermostat, 15.dp, if (temp >= 42) Nb.Amber else Nb.Text2)
                        Text("$temp°C", style = mono(Nb.T11_5, 500, if (temp >= 42) Nb.Amber else Nb.Text2))
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row {
                        Text("Memory used by machines", style = ui(Nb.T12, 400, Nb.Text3), modifier = Modifier.weight(1f))
                        Text(String.format(Locale.US, "%.1f / %d GB", ramUsed, total), style = mono(Nb.T12, 500, Nb.Text))
                    }
                    Bar((ramUsed / total).toFloat(), Nb.Surface3, Nb.Accent, 7.dp, 4.dp)
                }
            }

            // Empty state or Expressive Hero Machine Cards
            if (vms.isEmpty()) {
                EmptyStateCard(
                    icon = NbIcons.Phone,
                    title = "No virtual machines yet",
                    subtitle = "Create a rootless Android container with its own apps, Google Play, hardware bridges and snapshots.",
                    actionLabel = "Create your first machine",
                    onAction = { nav.navigate(Routes.Wizard) },
                )
            } else {
                vms.forEach { v ->
                    val st = vm.status(v)
                    val engState = states[v.id]
                    val frame = vm.lastFrameFile(v.id)
                    val thumb = remember(frames[v.id], frame.lastModified()) {
                        if (frame.isFile) runCatching {
                            BitmapFactory.decodeFile(frame.path, BitmapFactory.Options().apply { inSampleSize = 4 })
                                ?.asImageBitmap()
                        }.getOrNull() else null
                    }
                    MachineHeroCard(
                        vmConfig = v,
                        status = st,
                        engineState = engState,
                        health = healthMap[v.id],
                        thumb = thumb,
                        onOpen = { nav.navigate(Routes.detail(v.id)) },
                        onStartOrEnter = {
                            if (st == VmStatus.Stopped || st == VmStatus.Killed) vm.start(v.id)
                            nav.navigate(Routes.run(v.id))
                        },
                        onStop = {
                            vm.stop(v.id)
                            vm.showToast("${v.name} powered off")
                        },
                    )
                }
            }
        }

        // Expressive extended pill FAB
        if (vms.isNotEmpty()) {
            Row(
                Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = 18.dp, bottom = 20.dp)
                    .shadow(16.dp, RoundedCornerShape(Nb.R20))
                    .clip(RoundedCornerShape(Nb.R20))
                    .background(Nb.Accent)
                    .clickable { nav.navigate(Routes.Wizard) }
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NbIcon(NbIcons.Add, 22.dp, Nb.OnAccent)
                Text("New machine", style = ui(Nb.T15, 600, Nb.OnAccent))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MachineHeroCard(
    vmConfig: VmConfig,
    status: VmStatus,
    engineState: VmState?,
    health: Health?,
    thumb: androidx.compose.ui.graphics.ImageBitmap?,
    onOpen: () -> Unit,
    onStartOrEnter: () -> Unit,
    onStop: () -> Unit,
) {
    val active = status == VmStatus.Running || status == VmStatus.Booting
    val bg by animateColorAsState(if (active) Nb.HeroActive else Nb.HeroIdle, tween(280), label = "heroBg")
    val border by animateColorAsState(if (active) Nb.HeroActiveBorder else Nb.Divider, tween(280), label = "heroBorder")
    val booting = engineState as? VmState.Booting

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Nb.R36))
            .background(bg)
            .border(BorderStroke(1.dp, border), RoundedCornerShape(Nb.R36))
            .clickable(onClick = onOpen)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            DeviceFrame(bitmap = thumb, running = active, width = 56.dp, height = 92.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(vmConfig.name, style = ui(Nb.T16, 700), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatusDot(statusColor(status), size = 7.dp)
                    Text(
                        if (booting != null) "${(booting.pct * 100).toInt()}% · Starting" else statusLabel(status),
                        style = ui(Nb.T12_5, 500, if (active) Nb.Text else Nb.Text2),
                    )
                    Text("·", style = ui(Nb.T12, 400, Nb.PoweredOff))
                    Text(Catalog.rom(vmConfig.romId).short, style = mono(Nb.T11_5))
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    chipsFor(vmConfig).forEach { Tag(it) }
                }
            }
        }

        AnimatedVisibility(booting != null) {
            booting?.let { b ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Bar(b.pct, Nb.Surface3, Nb.Accent, 6.dp, 3.dp)
                    Text(b.logLine, style = mono(Nb.T11, 400, Nb.Text2), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        AnimatedVisibility(status == VmStatus.Running && health != null) {
            health?.let { h ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Nb.R16))
                        .background(Nb.Bg.copy(alpha = 0.45f))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    HeroMetric("FPS", if (h.fps >= 0) "${h.fps}" else "—")
                    HeroMetric("CPU", h.cpuPct.takeIf { it >= 0f }?.let { "${it.toInt()}%" } ?: "—")
                    HeroMetric("Memory", Telemetry.formatBytes(h.ramBytes))
                    HeroMetric("Temp", if (h.socTempC > 0) "${h.socTempC}°C" else "${h.tempC}°C")
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (active) {
                PrimaryButton("Enter", Modifier.weight(1f), NbIcons.OpenInFull, onClick = onStartOrEnter)
                SecondaryButton("Off", NbIcons.Power, onClick = onStop)
            } else {
                val label = if (status == VmStatus.Killed) "Resume" else "Start"
                PrimaryButton(label, Modifier.weight(1f), NbIcons.Play, onClick = onStartOrEnter)
            }
        }
    }
}

@Composable
private fun RowScope.HeroMetric(label: String, value: String) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(value, style = mono(Nb.T14, 600, Nb.Text))
        Text(label, style = ui(Nb.T11, 400, Nb.Text3))
    }
}

@Composable
private fun TonalHeaderButton(icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    Box(
        Modifier
            .size(42.dp)
            .clip(CircleShape)
            .background(Nb.Surface)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        NbIcon(icon, 20.dp, Nb.Text2)
    }
}
