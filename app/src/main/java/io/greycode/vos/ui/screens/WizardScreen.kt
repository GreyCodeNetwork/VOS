package io.greycode.vos.ui.screens

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import io.greycode.vos.engine.rom.RomStore
import io.greycode.vos.ui.AppViewModel
import io.greycode.vos.ui.Routes
import io.greycode.vos.ui.WizardDraft
import io.greycode.vos.ui.components.BackBar
import io.greycode.vos.ui.components.CardRows
import io.greycode.vos.ui.components.ChoiceChip
import io.greycode.vos.ui.components.InfoRow
import io.greycode.vos.ui.components.KeyValueRow
import io.greycode.vos.ui.components.NbIcon
import io.greycode.vos.ui.components.NbIcons
import io.greycode.vos.ui.components.NbToggle
import io.greycode.vos.ui.components.PrimaryButton
import io.greycode.vos.ui.components.SelectCard
import io.greycode.vos.ui.components.Tag
import io.greycode.vos.vm.Catalog
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.ui.theme.mono
import io.greycode.vos.ui.theme.ui

private val titles = listOf("Choose a system", "Performance", "Features", "Review")

private data class WizToggle(val label: String, val sub: String, val on: (WizardDraft) -> Boolean, val flip: (WizardDraft) -> WizardDraft)

private val wizToggles = listOf(
    WizToggle("Root (Container su)", "User-space su inside the machine · phone stays unrooted", { it.root }, { it.copy(root = !it.root) }),
    WizToggle("Vector (Xposed)", "Load Xposed modules via Vector v2.2 (all Android versions)", { it.xposed }, { it.copy(xposed = !it.xposed) }),
    WizToggle("Google services", "Adds about 400 MB", { it.gms }, { it.copy(gms = !it.gms) }),
    WizToggle("Shared folder", "/sdcard/VOS ↔ /sdcard/Host", { it.shared }, { it.copy(shared = !it.shared) }),
    WizToggle("Run with screen off", "Keeps AFK apps alive", { it.keepAlive }, { it.copy(keepAlive = !it.keepAlive) }),
)

fun tagColor(tag: String) = when (tag) {
    "STABLE" -> Nb.Green
    "BETA" -> Nb.BetaTag
    else -> Nb.ChipText
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WizardScreen(vm: AppViewModel, nav: NavHostController) {
    val step by vm.wizardStep.collectAsStateWithLifecycle()
    val d by vm.draft.collectAsStateWithLifecycle()
    val back = { if (step == 0) nav.popBackStack() else vm.wizardStep.value = step - 1 }
    val systemPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.setDraftImport(uri)
    }
    val vendorPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.setDraftVendor(uri)
    }
    val isImportRom = Catalog.rom(d.rom).source == Catalog.Source.Import
    val isUrlMode = d.importMode == "url"
    val systemUrlValid = RomStore.isHttpUrl(d.systemUrl)
    val vendorUrlValid = d.vendorUrl.isBlank() || RomStore.isHttpUrl(d.vendorUrl)
    val needsFile = isImportRom && !isUrlMode && d.importUri == null
    val needsValidUrl = isImportRom && isUrlMode && (!systemUrlValid || !vendorUrlValid)
    BackHandler(enabled = step > 0) { vm.wizardStep.value = step - 1 }

    Column(
        Modifier.fillMaxSize().systemBarsPadding().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        BackBar(if (step == 0) NbIcons.Close else NbIcons.Back, "New machine", "${step + 1} / 4", trailingSize = Nb.T12) { back() }
        Row(Modifier.padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            repeat(4) { i ->
                Box(Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(2.dp)).background(if (i <= step) Nb.Accent else Nb.Surface3))
            }
        }
        Text(titles[step], style = ui(Nb.T24, 600), modifier = Modifier.padding(start = 4.dp, top = 4.dp))

        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (step) {
                0 -> {
                    Catalog.romsFor(d.engine).forEach { r ->
                        val sel = r.id == d.rom
                        val isImport = r.source == Catalog.Source.Import
                        SelectCard(sel, {
                            vm.editDraft { it.copy(rom = r.id) }
                        }) {
                            NbIcon(NbIcons.rom(r.id), 22.dp, if (sel) Nb.Accent else Nb.Text3)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(r.name, style = ui(Nb.T15, 500))
                                    Tag(r.tag, tagColor(r.tag), small = true)
                                }
                                val importSummary = when {
                                    !isImport || !sel -> r.sub
                                    isUrlMode && systemUrlValid -> "Link: ${d.systemUrl.trim()}"
                                    !isUrlMode && d.importName != null -> buildString {
                                        append(d.importName)
                                        if (d.vendorName != null) append(" + ${d.vendorName}")
                                    }
                                    else -> r.sub
                                }
                                Text(importSummary, style = mono(Nb.T11), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (isImport && sel) {
                            CustomRomPanel(
                                d = d,
                                systemUrlValid = systemUrlValid,
                                vendorUrlValid = vendorUrlValid,
                                onMode = { mode -> vm.editDraft { it.copy(importMode = mode) } },
                                onPickSystem = { systemPicker.launch(arrayOf("*/*")) },
                                onPickVendor = { vendorPicker.launch(arrayOf("*/*")) },
                                onClearVendor = { vm.clearDraftVendor() },
                                onSystemUrl = { u -> vm.editDraft { it.copy(systemUrl = u) } },
                                onVendorUrl = { u -> vm.editDraft { it.copy(vendorUrl = u) } },
                                onSdk = { sdk -> vm.editDraft { it.copy(customSdk = sdk) } },
                            )
                        }
                    }
                }

                1 -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val presetResList = remember(vm.host.nativeResolution) {
                        (Catalog.resolutions + vm.host.nativeResolution).distinct()
                    }
                    val parsedInit = Catalog.parseResolution(d.res) ?: (1080 to 2400)
                    var customResMode by remember(d.res) { mutableStateOf(d.res !in presetResList) }
                    var widthText by remember(d.res) { mutableStateOf(parsedInit.first.toString()) }
                    var heightText by remember(d.res) { mutableStateOf(parsedInit.second.toString()) }

                    val rateChoices = remember(vm.host.supportedRefreshRates, vm.host.maxRefreshHz) {
                        (vm.host.supportedRefreshRates + listOf(60, 90, 120).filter { it <= vm.host.maxRefreshHz }).distinct().sortedDescending()
                    }
                    val isStandardHz = d.refreshHz == null || d.refreshHz == 0 || d.refreshHz in rateChoices
                    var customHzMode by remember(d.refreshHz) { mutableStateOf(!isStandardHz) }
                    var hzText by remember(d.refreshHz) { mutableStateOf((d.refreshHz?.takeIf { it > 0 } ?: vm.host.maxRefreshHz).toString()) }

                    Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Name", style = ui(Nb.T12, 400, Nb.Text3))
                        BasicTextField(
                            value = d.name,
                            onValueChange = { n -> vm.editDraft { it.copy(name = n) } },
                            singleLine = true,
                            textStyle = ui(Nb.T15),
                            cursorBrush = SolidColor(Nb.Accent),
                            modifier = Modifier.fillMaxWidth(),
                            decorationBox = { inner ->
                                Box(
                                    Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface)
                                        .padding(horizontal = 14.dp),
                                    contentAlignment = Alignment.CenterStart,
                                ) { inner() }
                            },
                        )
                    }
                    Catalog.presets.forEach { p ->
                        val sel = p.id == d.preset
                        SelectCard(sel, { vm.editDraft { it.copy(preset = p.id) } }) {
                            NbIcon(NbIcons.preset(p.id), 22.dp, if (sel) Nb.Accent else Nb.Text3)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(p.name, style = ui(Nb.T15, 500))
                                Text(p.sub, style = mono(Nb.T11))
                            }
                        }
                    }
                    Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Resolution", style = ui(Nb.T12, 400, Nb.Text3))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            presetResList.forEach { r ->
                                val label = if (r == vm.host.nativeResolution && r !in Catalog.resolutions) "$r (Native)" else r
                                ChoiceChip(label, !customResMode && r == d.res, isMono = true) {
                                    customResMode = false
                                    vm.editDraft { it.copy(res = r) }
                                }
                            }
                            ChoiceChip("Custom", customResMode) { customResMode = true }
                        }
                        if (customResMode) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                WizNumericField("Width", widthText, Modifier.weight(1f)) { txt ->
                                    val clean = txt.filter(Char::isDigit).take(4)
                                    widthText = clean
                                    val w = clean.toIntOrNull()
                                    val h = heightText.toIntOrNull()
                                    if (w != null && h != null && w in 360..2160 && h in 640..4096) {
                                        vm.editDraft { it.copy(res = Catalog.formatResolution(w, h)) }
                                    }
                                }
                                Text("×", style = mono(Nb.T14, 500, Nb.Text3))
                                WizNumericField("Height", heightText, Modifier.weight(1f)) { txt ->
                                    val clean = txt.filter(Char::isDigit).take(4)
                                    heightText = clean
                                    val w = widthText.toIntOrNull()
                                    val h = clean.toIntOrNull()
                                    if (w != null && h != null && w in 360..2160 && h in 640..4096) {
                                        vm.editDraft { it.copy(res = Catalog.formatResolution(w, h)) }
                                    }
                                }
                            }
                        }
                    }
                    Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val p = Catalog.preset(d.preset)
                        val maxHostHz = vm.host.maxRefreshHz
                        Text("Refresh rate (Host max: $maxHostHz Hz)", style = ui(Nb.T12, 400, Nb.Text3))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            ChoiceChip("Preset (${p.fps})", !customHzMode && d.refreshHz == null) {
                                customHzMode = false
                                vm.editDraft { it.copy(refreshHz = null) }
                            }
                            ChoiceChip("Max ($maxHostHz Hz)", !customHzMode && d.refreshHz == 0) {
                                customHzMode = false
                                vm.editDraft { it.copy(refreshHz = 0) }
                            }
                            rateChoices.filter { it != maxHostHz }.forEach { hz ->
                                ChoiceChip("$hz Hz", !customHzMode && d.refreshHz == hz, isMono = true) {
                                    customHzMode = false
                                    vm.editDraft { it.copy(refreshHz = hz) }
                                }
                            }
                            ChoiceChip("Custom", customHzMode) { customHzMode = true }
                        }
                        if (customHzMode) {
                            val maxAllowedHz = maxOf(maxHostHz, 240)
                            WizNumericField("Hz (24-$maxAllowedHz)", hzText, Modifier.fillMaxWidth()) { txt ->
                                val clean = txt.filter(Char::isDigit).take(3)
                                hzText = clean
                                val hz = clean.toIntOrNull()
                                if (hz != null && hz in 24..maxAllowedHz) {
                                    vm.editDraft { it.copy(refreshHz = hz) }
                                }
                            }
                        }
                    }
                    Text(
                        "Limits are caps, not reservations. The machine shares the phone's kernel and only uses what it needs.",
                        style = ui(Nb.T12, 400, Nb.Text3).copy(lineHeight = Nb.T12 * 1.45),
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }

                2 -> CardRows(wizToggles) { t ->
                    InfoRow(null, t.label, t.sub, titleSize = Nb.T15, padV = 14.dp, onClick = { vm.editDraft(t.flip) }) {
                        NbToggle(t.on(d))
                    }
                }

                else -> {
                    val rom = Catalog.rom(d.rom)
                    val p = Catalog.preset(d.preset)
                    val rHz = d.refreshHz
                    val fpsLabel = when {
                        rHz == null -> "${p.fps} fps"
                        rHz <= 0 -> "${vm.host.maxRefreshHz} fps (Max)"
                        else -> "$rHz fps"
                    }
                    val systemLabel = when {
                        !isImportRom -> rom.name
                        isUrlMode -> "Custom (Download link)"
                        else -> "Custom (${d.importName ?: "local file"})"
                    }
                    val vendorLabel = when {
                        !isImportRom -> null
                        isUrlMode -> d.vendorUrl.trim().takeIf { it.isNotEmpty() }
                        else -> d.vendorName
                    }
                    val extras = listOfNotNull("Root".takeIf { d.root }, "Vector".takeIf { d.xposed }, "GMS".takeIf { d.gms }, "Share".takeIf { d.shared })
                    CardRows(
                        buildList {
                            add("Name" to d.name)
                            add("System" to systemLabel)
                            if (vendorLabel != null) add("Vendor" to vendorLabel)
                            add("Preset" to p.name)
                            add("Limits" to "${p.cores} cores · ${p.ramGb} GB")
                            add("Display" to "${d.res} · $fpsLabel")
                            add("Extras" to (extras.joinToString(" · ").ifEmpty { "None" }))
                        },
                    ) { (k, v) -> KeyValueRow(k, v) }
                    Text(
                        if (isImportRom) "The custom image unpacks once. First boot takes about a minute, later boots a few seconds."
                        else "The system extracts once (${rom.size}). First boot takes about a minute, later boots a few seconds.",
                        style = ui(Nb.T12, 400, Nb.Text3).copy(lineHeight = Nb.T12 * 1.5),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                    )
                }
            }
        }
        PrimaryButton(
            when {
                step == 3 -> "Create and start"
                step == 0 && needsFile -> "Choose system file"
                else -> "Next"
            },
        ) {
            if (step == 0 && needsFile) systemPicker.launch(arrayOf("*/*"))
            else if (step == 0 && needsValidUrl) {
                vm.showToast(
                    if (!systemUrlValid) "Enter a valid http(s) link for system.img, .zip, or .vrom"
                    else "Enter a valid http(s) link for vendor.img or .zip",
                )
            } else if (step < 3) vm.wizardStep.value = step + 1
            else {
                val id = vm.createFromDraft()
                nav.navigate(Routes.run(id)) { popUpTo(Routes.Home) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CustomRomPanel(
    d: WizardDraft,
    systemUrlValid: Boolean,
    vendorUrlValid: Boolean,
    onMode: (String) -> Unit,
    onPickSystem: () -> Unit,
    onPickVendor: () -> Unit,
    onClearVendor: () -> Unit,
    onSystemUrl: (String) -> Unit,
    onVendorUrl: (String) -> Unit,
    onSdk: (Int?) -> Unit,
) {
    val sdkOptions = remember {
        listOf<Pair<Int?, String>>(
            null to "Auto",
            29 to "10",
            33 to "13",
            34 to "14",
            35 to "15",
            36 to "16",
            37 to "17",
        )
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Nb.R16))
            .background(Nb.Surface)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChoiceChip("Local files", d.importMode != "url") { onMode("file") }
            ChoiceChip("Download link", d.importMode == "url") { onMode("url") }
        }
        if (d.importMode != "url") {
            FilePickRow(
                title = "System image / zip (required)",
                subtitle = d.importName ?: "Select system.img, a .zip with system.img (+ vendor.img), or .vrom",
                selected = d.importUri != null,
                onClick = onPickSystem,
            )
            FilePickRow(
                title = "Vendor image / zip (optional)",
                subtitle = d.vendorName ?: "Select vendor.img or vendor .zip if not inside system archive",
                selected = d.vendorUri != null,
                onClear = if (d.vendorUri != null) onClearVendor else null,
                onClick = onPickVendor,
            )
        } else {
            WizUrlField(
                label = "System link (system.img, .zip, or .vrom)",
                hint = "https://.../system.zip or system.img",
                value = d.systemUrl,
                onValue = onSystemUrl,
            )
            WizUrlField(
                label = "Vendor link (optional vendor.img or .zip)",
                hint = "https://.../vendor.zip or vendor.img",
                value = d.vendorUrl,
                onValue = onVendorUrl,
            )
            if (d.systemUrl.isNotBlank() && !systemUrlValid) {
                Text("Enter a valid http:// or https:// system link", style = ui(Nb.T11_5, 400, Nb.Red))
            } else if (d.vendorUrl.isNotBlank() && !vendorUrlValid) {
                Text("Enter a valid http:// or https:// vendor link", style = ui(Nb.T11_5, 400, Nb.Red))
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Android version", style = ui(Nb.T12, 400, Nb.Text3))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                sdkOptions.forEach { (sdk, label) ->
                    ChoiceChip(label, d.customSdk == sdk, isMono = sdk != null) { onSdk(sdk) }
                }
            }
            Text(
                "Auto reads manifest.json from .vrom or defaults to Android 13 (API 33).",
                style = ui(Nb.T11_5, 400, Nb.Text4),
            )
        }
    }
}

@Composable
private fun FilePickRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClear: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Nb.R12))
            .background(Nb.Surface2)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = ui(Nb.T13, 500, if (selected) Nb.Text else Nb.Text2))
            Text(subtitle, style = mono(Nb.T11, 400, if (selected) Nb.Accent else Nb.Text3), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onClear != null) {
            Text(
                "Clear",
                style = ui(Nb.T12, 500, Nb.Text3),
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onClear)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
        } else {
            Text(if (selected) "Change" else "Choose", style = ui(Nb.T12, 500, Nb.Accent))
        }
    }
}

@Composable
private fun WizUrlField(label: String, hint: String, value: String, onValue: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = ui(Nb.T12, 400, Nb.Text3))
        BasicTextField(
            value = value,
            onValueChange = onValue,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            textStyle = mono(Nb.T12, 400, Nb.Text),
            cursorBrush = SolidColor(Nb.Accent),
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                        .clip(RoundedCornerShape(Nb.R12))
                        .background(Nb.Surface2)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isEmpty()) Text(hint, style = mono(Nb.T12, 400, Nb.Text4), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    else inner()
                }
            },
        )
    }
}

@Composable
private fun WizNumericField(hint: String, value: String, modifier: Modifier, onValue: (String) -> Unit) {
    BasicTextField(
        value = value,
        onValueChange = onValue,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        textStyle = mono(Nb.T14, 500, Nb.Text),
        cursorBrush = SolidColor(Nb.Accent),
        modifier = modifier,
        decorationBox = { inner ->
            Box(
                Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) Text(hint, style = ui(Nb.T12, 400, Nb.Text4)) else inner()
            }
        },
    )
}
