package io.greycode.vos.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import io.greycode.vos.ui.AppViewModel
import io.greycode.vos.ui.components.BackBar
import io.greycode.vos.ui.components.CardRows
import io.greycode.vos.ui.components.ChoiceChip
import io.greycode.vos.ui.components.InfoRow
import io.greycode.vos.ui.components.KeyValueRow
import io.greycode.vos.ui.components.ListCard
import io.greycode.vos.ui.components.LocationMapCard
import io.greycode.vos.ui.components.NbIcons
import io.greycode.vos.ui.components.NbToggle
import io.greycode.vos.ui.components.PrimaryButton
import io.greycode.vos.ui.components.SectionLabel
import io.greycode.vos.vm.Catalog
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.ui.theme.mono
import io.greycode.vos.ui.theme.ui
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.KeyboardType
import io.greycode.vos.bridge.Spoof
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpoofScreen(vm: AppViewModel, nav: NavHostController, id: String) {
    val vms by vm.vms.collectAsStateWithLifecycle()
    val v = vms.firstOrNull { it.id == id } ?: return
    val sp by vm.spoofDraft.collectAsStateWithLifecycle()
    val hw by vm.hwDraft.collectAsStateWithLifecycle()
    val rg = Catalog.region(sp.region)
    val sim = Spoof.resolvedSim(sp, vm.host.hostSim())
    val catalogPlace = Catalog.places.firstOrNull { it.name == sp.place }
    val activeLat = sp.lat ?: catalogPlace?.lat
    val activeLng = sp.lng ?: catalogPlace?.lng
    val coordsLabel = if (activeLat != null && activeLng != null) {
        String.format(Locale.ROOT, "%.4f, %.4f", activeLat, activeLng)
    } else {
        "device GPS"
    }
    val edit = { change: (io.greycode.vos.vm.SpoofProfile) -> io.greycode.vos.vm.SpoofProfile -> vm.spoofDraft.value = change(vm.spoofDraft.value) }
    val editHw = { change: (io.greycode.vos.vm.HardwareProfile) -> io.greycode.vos.vm.HardwareProfile -> vm.hwDraft.value = change(vm.hwDraft.value) }
    var editingId by remember { mutableStateOf<Spoof.Id?>(null) }

    Column(
        Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        BackBar(title = "Spoof profile", trailing = v.name) { nav.popBackStack() }
        LocationMapCard(
            placeLabel = sp.place,
            coordsLabel = coordsLabel,
            selectedLat = activeLat,
            selectedLng = activeLng,
            onSelectLocation = { label, lat, lng ->
                edit { it.copy(place = label, lat = lat, lng = lng) }
            },
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel("Location")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Catalog.places.forEach { p ->
                    ChoiceChip(p.name, p.name == sp.place) { edit { it.copy(place = p.name, lat = p.lat, lng = p.lng) } }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel("Region · SIM · timezone")
            ListCard {
                InfoRow(
                    NbIcons.Internet, "Simulate SIM & carrier",
                    "Sets active SIM state and carrier properties in the guest",
                    iconTint = Nb.Text3, padV = 12.dp,
                    onClick = { edit { it.copy(simulateSim = !it.simulateSim) } },
                ) { NbToggle(sp.simulateSim) }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Catalog.regions.forEach { r ->
                    ChoiceChip(r.code, r.code == sp.region, isMono = true, squared = true) { edit { it.copy(region = r.code) } }
                }
            }
            if (sp.region == "Custom" && sp.simulateSim) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SimField("Carrier name", sp.customCarrier, Modifier.fillMaxWidth()) { txt -> edit { it.copy(customCarrier = txt) } }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SimField("MCC", sp.customMcc, Modifier.weight(1f), KeyboardType.Number) { txt -> edit { it.copy(customMcc = txt.take(3)) } }
                        SimField("MNC", sp.customMnc, Modifier.weight(1f), KeyboardType.Number) { txt -> edit { it.copy(customMnc = txt.take(3)) } }
                        SimField("Country", sp.customCountry, Modifier.weight(1f)) { txt -> edit { it.copy(customCountry = txt.take(2)) } }
                    }
                }
            }
            CardRows(
                listOf(
                    "SIM state" to if (sim != null) "READY (${sim.country.uppercase()})" else "Absent",
                    "Carrier" to (sim?.carrier ?: "—"),
                    "MCC / MNC" to (sim?.let { "${it.mcc} / ${it.mnc}" } ?: "—"),
                    "Timezone" to rg.tz,
                    "Locale" to rg.locale,
                )
            ) { (k, value) ->
                KeyValueRow(k, value, kSize = Nb.T13, vSize = Nb.T12_5)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel("Device identity")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Catalog.devices.forEach { d -> ChoiceChip(d, d == sp.device) { edit { it.copy(device = d) } } }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel("Device IDs")
            CardRows(Spoof.Id.entries) { d ->
                Box(Modifier.clickable { editingId = d }) {
                    KeyValueRow(d.label, d.shown(v.id, sp), kSize = Nb.T13, vSize = Nb.T12_5)
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip("New random device", false) { edit { Spoof.randomIdentity(it) } }
                ChoiceChip("Defaults", false) { edit { it.copy(serial = null, androidId = null, device = Catalog.devices[0]) } }
            }
            Text(
                "Tap a value to change it. Serial numbers are generated per machine — never from your real phone. Changing Android ID also gives every app inside the machine a new ID on next start.",
                style = ui(Nb.T11, 400, Nb.Text3).copy(lineHeight = Nb.T11 * 1.45),
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
        ListCard {
            InfoRow(
                NbIcons.Gamepad, "Map joystick", "Walk the pin with a floating joystick while apps are open", iconTint = Nb.Text3,
                padV = 14.dp, onClick = { edit { it.copy(joystick = !it.joystick) } },
            ) { NbToggle(sp.joystick) }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel("SIM bridge mode")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("simulated" to "Simulated", "host_share" to "Host SIM share", "off" to "Off").forEach { (k, label) ->
                    ChoiceChip(label, hw.simMode == k) {
                        editHw { it.copy(simMode = k) }
                        edit { it.copy(simulateSim = k != "off") }
                    }
                }
            }
            if (hw.simMode != "off") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("NR" to "5G NR", "LTE" to "4G LTE", "HSPA" to "3G HSPA").forEach { (k, label) ->
                        ChoiceChip(label, hw.simNetworkType == k) { editHw { it.copy(simNetworkType = k) } }
                    }
                }
            }
            if (hw.simMode == "simulated") {
                SimField("Phone number", hw.simPhoneNumber, Modifier.fillMaxWidth(), KeyboardType.Phone) { txt ->
                    editHw { it.copy(simPhoneNumber = txt) }
                }
                SimField("ICCID", hw.simIccid, Modifier.fillMaxWidth(), KeyboardType.Number) { txt ->
                    editHw { it.copy(simIccid = txt.take(20)) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SimField("IMSI", hw.simImsi, Modifier.weight(1f), KeyboardType.Number) { txt ->
                        editHw { it.copy(simImsi = txt.take(15)) }
                    }
                    SimField("IMEI", hw.simImei, Modifier.weight(1f), KeyboardType.Number) { txt ->
                        editHw { it.copy(simImei = txt.take(15)) }
                    }
                }
            } else if (hw.simMode == "host_share") {
                val hostSim = vm.host.hostSim()
                CardRows(
                    listOf(
                        "Host carrier" to (hostSim?.let { "${it.carrier} (${it.mcc}/${it.mnc})" } ?: "Unavailable (using profile)"),
                        "Host country" to (hostSim?.country?.uppercase()?.takeIf { it.isNotBlank() } ?: "—"),
                        "Data network" to hw.simNetworkType,
                    )
                ) { (k, value) ->
                    KeyValueRow(k, value, kSize = Nb.T13, vSize = Nb.T12_5)
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel("Virtual camera")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    "host_both" to "Host both",
                    "host_back" to "Host back",
                    "host_front" to "Host front",
                    "simulated" to "Simulate both",
                    "stream" to "Custom stream",
                    "off" to "Off",
                ).forEach { (k, label) ->
                    ChoiceChip(label, hw.cameraMode == k) { editHw { it.copy(cameraMode = k) } }
                }
            }
            if (hw.cameraMode == "stream") {
                SimField("Video file or RTSP/HTTP stream URL", hw.cameraStreamUri, Modifier.fillMaxWidth()) { txt ->
                    editHw { it.copy(cameraStreamUri = txt) }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel("Network · GNSS · Sensors")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip("Wi-Fi: Host", !hw.ethernetEnabled && hw.wifiMode == "host_mirror") {
                    editHw { it.copy(ethernetEnabled = false, wifiMode = "host_mirror") }
                }
                ChoiceChip("Wi-Fi: Sim", !hw.ethernetEnabled && hw.wifiMode == "simulated") {
                    editHw { it.copy(ethernetEnabled = false, wifiMode = "simulated") }
                }
                ChoiceChip("Ethernet", hw.ethernetEnabled) {
                    editHw { it.copy(ethernetEnabled = true, wifiMode = "off") }
                }
                ChoiceChip("Mobile data only", !hw.ethernetEnabled && hw.wifiMode == "off") {
                    editHw { it.copy(ethernetEnabled = false, wifiMode = "off") }
                }
            }
            Text(
                "When Wi-Fi and Ethernet are off, mobile data connects using the host device's connection.",
                style = ui(Nb.T11, 400, Nb.Text3),
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            if (!hw.ethernetEnabled && hw.wifiMode == "simulated") {
                SimField("Simulated SSID", hw.wifiSsid, Modifier.fillMaxWidth()) { txt -> editHw { it.copy(wifiSsid = txt) } }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("auto" to "GPS: Auto", "host_gps" to "GPS: Host", "spoof" to "GPS: Spoof", "off" to "GPS: Off").forEach { (k, label) ->
                    ChoiceChip(label, hw.locationMode == k) { editHw { it.copy(locationMode = k) } }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("host" to "Sensors: Host", "simulated" to "Sensors: Sim", "off" to "Sensors: Off").forEach { (k, label) ->
                    ChoiceChip(label, hw.sensorMode == k) { editHw { it.copy(sensorMode = k) } }
                }
            }
        }
        PrimaryButton("Apply to machine") {
            vm.applySpoof(v.id)
            nav.popBackStack()
        }
        Text(
            "SIM carrier properties and mock GPS apply directly on stock .vrom images. Full Camera2, Wi-Fi (wlan0), RIL/Telephony, and non-mock GNSS HAL passthrough use VOS's custom HALs and Custom ROM (see docs/CUSTOM_ROM.md).",
            style = ui(Nb.T11, 400, Nb.Text3).copy(lineHeight = Nb.T11 * 1.45),
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }

    editingId?.let { d ->
        val current = when (d) {
            Spoof.Id.Serial -> sp.serial ?: Spoof.serial(v.id, sp)
            Spoof.Id.AndroidId -> sp.androidId.orEmpty()
        }
        var text by remember(d) { mutableStateOf(current) }
        val parsed = d.parse(text)
        Dialog(onDismissRequest = { editingId = null }) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(d.label, style = ui(Nb.T15, 600, Nb.Text))
                BasicTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    textStyle = mono(Nb.T13, 400, Nb.Text),
                    cursorBrush = SolidColor(Nb.Accent),
                    modifier = Modifier.fillMaxWidth(),
                    decorationBox = { inner ->
                        Box(
                            Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(Nb.R12)).background(Nb.Bg)
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (text.isEmpty()) Text(d.hint, style = ui(Nb.T12, 400, Nb.Text3))
                            inner()
                        }
                    },
                )
                Text(
                    if (text.isBlank() || parsed != null) d.hint else "Invalid format · ${d.hint}",
                    style = ui(Nb.T11, 400, if (text.isBlank() || parsed != null) Nb.Text3 else Nb.Red),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceChip("Random", false) { text = d.random() }
                    ChoiceChip("Default", false) {
                        edit { d.set(it, null) }
                        editingId = null
                    }
                    ChoiceChip("Cancel", false) { editingId = null }
                    ChoiceChip("Save", parsed != null) {
                        if (parsed != null) {
                            edit { d.set(it, parsed) }
                            editingId = null
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SimField(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    keyboardType: KeyboardType = KeyboardType.Text,
    onChange: (String) -> Unit,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = ui(Nb.T11, 400, Nb.Text3))
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            textStyle = mono(Nb.T13, 400, Nb.Text),
            cursorBrush = SolidColor(Nb.Accent),
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                Box(
                    Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) { inner() }
            },
        )
    }
}
