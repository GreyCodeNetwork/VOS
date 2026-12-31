package io.greycode.vos.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import io.greycode.vos.host.Telemetry
import io.greycode.vos.ui.AppViewModel
import io.greycode.vos.ui.components.BackBar
import io.greycode.vos.ui.components.EmptyStateCard
import io.greycode.vos.ui.components.NbIcons
import io.greycode.vos.ui.components.SegmentedGroup
import io.greycode.vos.ui.components.SegmentedInfoRow
import io.greycode.vos.ui.components.SegmentedSwitchRow
import io.greycode.vos.ui.components.SparklineCard
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.vm.Catalog
import io.greycode.vos.vm.VmStatus
import java.util.Locale

/**
 * Live performance & hardware telemetry screen inspired by Droidmony's SpeedPage.
 * Displays rolling filled-area sparklines for CPU, memory, network and temperature,
 * plus live SoC/battery/power readouts and machine resource cap controls.
 */
@Composable
fun PerformanceScreen(vm: AppViewModel, nav: NavHostController, id: String) {
    val vms by vm.vms.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val healthMap by vm.healthLatest.collectAsStateWithLifecycle()
    val historyMap by vm.healthHistory.collectAsStateWithLifecycle()
    vm.states.collectAsStateWithLifecycle().value

    val v = vms.firstOrNull { it.id == id } ?: return
    val running = vm.status(v) == VmStatus.Running
    val latest = healthMap[id]
    val history = historyMap[id].orEmpty()
    val preset = Catalog.preset(v.preset)
    val cores = v.effectiveCores(vm.host.cpuCores)
    val ramGb = v.effectiveRamGb(vm.host.ramGb)

    var pickPreset by remember { mutableStateOf(false) }
    var pickRes by remember { mutableStateOf(false) }
    var editResources by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        BackBar(title = "Performance", trailing = v.name) { nav.popBackStack() }

        SegmentedGroup(
            items = listOf(Unit),
            note = "Shows a compact draggable FPS, CPU, RAM, temperature and power pill over the full-screen guest. Tap it to expand or collapse.",
        ) { _, shape ->
            SegmentedSwitchRow(
                shape = shape,
                icon = NbIcons.Speed,
                title = "Performance HUD",
                subtitle = "Live overlay inside full-screen view",
                checked = settings.perfHud,
                onToggle = { vm.updateSettings { it.copy(perfHud = !it.perfHud) } },
            )
        }

        if (!running && history.isEmpty()) {
            EmptyStateCard(
                icon = NbIcons.Chart,
                title = "Nothing to measure yet",
                subtitle = "Start ${v.name} to see live CPU, memory, network and temperature curves.",
            )
        } else {
            val fpsSamples = history.map { it.fps.coerceAtLeast(0).toFloat() }
            val cpuSamples = history.map { it.cpuPct.coerceAtLeast(0f) }
            val ramSamplesMb = history.map { it.ramBytes / (1024f * 1024f) }
            val netSamplesKb = history.map { (it.downBps + it.upBps) / 1024f }
            val tempSamples = history.map { (if (it.socTempC > 0) it.socTempC else it.tempC).toFloat() }

            SparklineCard(
                title = "Frame rate (internal)",
                valueText = latest?.fps?.takeIf { it >= 0 }?.let { "$it FPS" } ?: "—",
                values = fpsSamples,
                minMax = 60f,
                color = Nb.Accent,
            )
            SparklineCard(
                title = "Guest CPU",
                valueText = latest?.cpuPct?.takeIf { it >= 0f }?.let { "${it.toInt()}%" } ?: "—",
                values = cpuSamples,
                minMax = 100f,
                color = Nb.Accent,
            )
            SparklineCard(
                title = "Memory (PSS)",
                valueText = latest?.let { Telemetry.formatBytes(it.ramBytes) } ?: "—",
                values = ramSamplesMb,
                minMax = 1024f,
                color = Nb.Green,
            )
            SparklineCard(
                title = "Network throughput",
                valueText = latest?.let { "↓${Telemetry.formatRate(it.downBps)} ↑${Telemetry.formatRate(it.upBps)}" } ?: "—",
                values = netSamplesKb,
                minMax = 128f,
                color = Nb.Accent,
            )
            SparklineCard(
                title = if ((latest?.socTempC ?: 0) > 0) "SoC temperature" else "Battery temperature",
                valueText = latest?.let {
                    val t = if (it.socTempC > 0) it.socTempC else it.tempC
                    "$t°C"
                } ?: "—",
                values = tempSamples,
                minMax = 60f,
                color = Nb.Amber,
            )
        }

        val infoRows = buildList {
            if ((latest?.fps ?: -1) > 0) add(Triple(NbIcons.Speed, "Frame rate", "${latest!!.fps} FPS"))
            if ((latest?.socTempC ?: 0) > 0) add(Triple(NbIcons.Thermostat, "SoC temperature", "${latest!!.socTempC}°C"))
            add(Triple(NbIcons.Thermostat, "Battery temperature", "${latest?.tempC ?: vm.host.tempC()}°C"))
            add(
                Triple(
                    NbIcons.Bolt,
                    "Power draw (whole phone)",
                    when {
                        latest == null -> "—"
                        latest.watts < 0f -> "Plugged in"
                        latest.watts > 0f -> String.format(Locale.US, "%.1f W", latest.watts)
                        else -> "Calibrating…"
                    },
                )
            )
            add(Triple(NbIcons.Memory, "Free phone RAM", Telemetry.formatBytes(vm.availableHostRamBytes())))
            add(Triple(NbIcons.Speed, "GPU driver", io.greycode.vos.host.DeviceCompat.gpuFamily(vm.host.gpu).label))
            add(Triple(NbIcons.Warning, "Thermal guard", if (latest?.throttled == true) "Throttling (≥42°C)" else "Normal (limit 42°C)"))
        }
        SegmentedGroup(items = infoRows, title = "Hardware telemetry") { (icon, title, value), shape ->
            SegmentedInfoRow(shape, icon, title, value)
        }

        val controls = listOf(
            Triple(NbIcons.preset(preset.id), "Preset", preset.name),
            Triple(NbIcons.Memory, "CPU · memory cap", "$cores cores · $ramGb GB"),
            Triple(NbIcons.AspectRatio, "Display", "${v.res} · ${v.refreshLabel(vm.host.maxRefreshHz)}"),
        )
        SegmentedGroup(
            items = controls,
            title = "Limits",
            note = "Changes apply the next time the machine starts.",
        ) { (icon, title, value), shape ->
            SegmentedInfoRow(
                shape = shape,
                icon = icon,
                title = title,
                value = value,
                onClick = {
                    when (title) {
                        "Preset" -> pickPreset = true
                        "CPU · memory cap" -> editResources = true
                        "Display" -> pickRes = true
                    }
                },
            )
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
            presetFps = preset.fps,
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
            presetCores = preset.cores,
            presetRamGb = preset.ramGb,
            onDismiss = { editResources = false },
            onSave = { c, r ->
                val isPreset = c == preset.cores && r == preset.ramGb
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
