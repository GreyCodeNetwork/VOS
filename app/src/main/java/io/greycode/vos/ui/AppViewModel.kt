package io.greycode.vos.ui

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import io.greycode.vos.adb.GuestAdb
import io.greycode.vos.adb.GuestEntry
import io.greycode.vos.adb.HostAdb
import io.greycode.vos.adb.PairState
import io.greycode.vos.adb.PairingService
import io.greycode.vos.adb.ProcessLimit
import io.greycode.vos.engine.BootLogs
import io.greycode.vos.engine.MachineFiles
import io.greycode.vos.engine.NoFreeSlotException
import io.greycode.vos.engine.SnapshotManager
import io.greycode.vos.service.Heartbeat
import io.greycode.vos.service.VmService
import io.greycode.vos.xiaomi.XiaomiIntents
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.greycode.vos.VosApp
import io.greycode.vos.host.AppUpdates
import io.greycode.vos.host.GpuFallback
import io.greycode.vos.host.HostInfo
import io.greycode.vos.host.ReleaseCheck
import io.greycode.vos.engine.VmState
import io.greycode.vos.settings.AppSettings
import io.greycode.vos.vm.Catalog
import io.greycode.vos.vm.GuestApp
import io.greycode.vos.vm.HardwareProfile
import io.greycode.vos.vm.Health
import io.greycode.vos.vm.Snapshot
import io.greycode.vos.vm.SpoofProfile
import io.greycode.vos.vm.VmConfig
import io.greycode.vos.vm.VmStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import io.greycode.vos.bridge.HostApp
import io.greycode.vos.bridge.HostApps
import io.greycode.vos.bridge.HostStubManager
import io.greycode.vos.bridge.LanDrop
import io.greycode.vos.bridge.LauncherShortcuts
import io.greycode.vos.bridge.SharedFolder
import io.greycode.vos.bridge.StubInstallMethod
import io.greycode.vos.bridge.StubInstallResult
import io.greycode.vos.bridge.StubUninstallResult
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class WizardDraft(
    val engine: String = Catalog.MODERN,
    val rom: String = "a13gapps",
    /** "file" (manual file selection) or "url" (download link) for Custom / Import ROM. */
    val importMode: String = "file",
    /** content:// URI and display name of the imported system (.vrom, .zip, or system.img). */
    val importUri: String? = null,
    val importName: String? = null,
    /** Optional content:// URI and display name of the imported vendor (.zip or vendor.img). */
    val vendorUri: String? = null,
    val vendorName: String? = null,
    /** Download links for system (img/zip/vrom) and optional vendor (img/zip). */
    val systemUrl: String = "",
    val vendorUrl: String = "",
    /** Optional Android API level override for custom/imported ROMs (null = auto/13). */
    val customSdk: Int? = null,
    val name: String,
    val preset: String,
    val res: String = "1080×2400",
    val refreshHz: Int? = null,
    val root: Boolean = true,
    val xposed: Boolean = true,
    val gms: Boolean = false,
    val keepAlive: Boolean = true,
    val shared: Boolean = true,
)

sealed interface UiEvent {
    data object AskNotifications : UiEvent
    /** Storage, to save boot logs and use the shared folder in /sdcard/VOS. */
    data object AskStorage : UiEvent
    /** Runtime permissions required for host Camera, GPS, Wi-Fi SSID, or SIM sharing. */
    data class AskPermissions(val perms: List<String>) : UiEvent
}

data class SharedFile(val icon: String, val name: String, val meta: String)
data class MachineStorage(val totalBytes: Long, val dataBytes: Long, val freePhoneBytes: Long)
data class LogFileItem(val label: String, val group: String, val file: File?, val inlineText: String? = null)

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as VosApp
    val host = app.host
    private val repo = app.repo
    private val engine = app.engine

    val vms: StateFlow<List<VmConfig>> = repo.vms
    val settings: StateFlow<AppSettings> = app.settings.settings
    val setupFinished: Boolean get() = app.setup.finished

    /** Setup row key → done. Real checks where HyperOS reports them, the user's word otherwise. */
    private val _setupDone = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val setupDone: StateFlow<Map<String, Boolean>> = _setupDone.asStateFlow()
    val pairState = ProcessLimit.state

    /** One-shot requests to the activity, e.g. the notification permission prompt. */
    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<UiEvent> = _events.asSharedFlow()

    private val _states = MutableStateFlow<Map<String, VmState>>(emptyMap())
    val states: StateFlow<Map<String, VmState>> = _states.asStateFlow()
    private val watched = mutableSetOf<String>()

    private val _toast = MutableStateFlow<String?>(null)
    val toast: StateFlow<String?> = _toast.asStateFlow()
    private var toastJob: Job? = null

    private val _hostTemp = MutableStateFlow(host.tempC())
    val hostTemp: StateFlow<Int> = _hostTemp.asStateFlow()

    // Wizard
    private val _draft = MutableStateFlow(newDraft())
    val draft: StateFlow<WizardDraft> = _draft.asStateFlow()
    val wizardStep = MutableStateFlow(0)

    // Spoof & hardware bridge editor
    val spoofDraft = MutableStateFlow(SpoofProfile())
    val hwDraft = MutableStateFlow(HardwareProfile())

    /** Machine whose display should open, set by a notification tap or pinned shortcut. */
    val openVm = MutableStateFlow<String?>(null)
    /** Machine requested to minimize back to its DetailScreen card (from the floating sidebar). */
    val minimizeVm = MutableStateFlow<String?>(null)
    private var launchJob: Job? = null

    // Guest apps & notifications
    private val _guestApps = MutableStateFlow<Map<String, List<GuestApp>>>(emptyMap())
    val guestApps: StateFlow<Map<String, List<GuestApp>>> = _guestApps.asStateFlow()
    private val _guestAppIcons = MutableStateFlow<Map<String, Bitmap>>(emptyMap())
    val guestAppIcons: StateFlow<Map<String, Bitmap>> = _guestAppIcons.asStateFlow()
    private val _guestAppsLoading = MutableStateFlow(false)
    val guestAppsLoading: StateFlow<Boolean> = _guestAppsLoading.asStateFlow()
    private val _stubBusy = MutableStateFlow<Set<String>>(emptySet())
    val stubBusy: StateFlow<Set<String>> = _stubBusy.asStateFlow()
    private val _snapshotBusy = MutableStateFlow<Map<String, String>>(emptyMap())
    val snapshotBusy: StateFlow<Map<String, String>> = _snapshotBusy.asStateFlow()
    val installedStubPkgs: StateFlow<Set<String>> = HostStubManager.installedStubPkgs
    private val appsJson = Json { ignoreUnknownKeys = true }

    // Running screen
    val floating = MutableStateFlow(false)
    val ballOpen = MutableStateFlow(false)

    // Transfer
    val transferTab = MutableStateFlow("apps")
    private val _hostApps = MutableStateFlow<List<HostApp>>(emptyList())
    val hostApps: StateFlow<List<HostApp>> = _hostApps.asStateFlow()
    private var lanDropServer: LanDrop? = null
    private var lanDropJob: Job? = null
    private val _lanDrop = MutableStateFlow(LanDrop.Snapshot())
    val lanDrop: StateFlow<LanDrop.Snapshot> = _lanDrop.asStateFlow()
    private val _copied = MutableStateFlow<Set<String>>(emptySet())
    val copied: StateFlow<Set<String>> = _copied.asStateFlow()
    private val _installing = MutableStateFlow<Set<String>>(emptySet())
    val installing: StateFlow<Set<String>> = _installing.asStateFlow()

    @Volatile
    private var lastSyncedClip: String? = null
    private val clipboardManager = app.getSystemService(ClipboardManager::class.java)
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { syncHostClipboard() }

    private val _sharedFiles = MutableStateFlow<List<SharedFile>>(emptyList())
    /** The newest files in the shared folder (/sdcard/VOS). */
    val sharedFiles: StateFlow<List<SharedFile>> = _sharedFiles.asStateFlow()

    private val _guestFiles = MutableStateFlow<List<GuestEntry>>(emptyList())
    val guestFiles: StateFlow<List<GuestEntry>> = _guestFiles.asStateFlow()

    /** Real memory (PSS) per machine, from the engines' health reports. */
    private val _ram = MutableStateFlow<Map<String, Long>>(emptyMap())
    val ram: StateFlow<Map<String, Long>> = _ram.asStateFlow()

    /** Latest full Health sample per machine (CPU, SoC/battery temp, Watts, net speed). */
    private val _healthLatest = MutableStateFlow<Map<String, Health>>(emptyMap())
    val healthLatest: StateFlow<Map<String, Health>> = _healthLatest.asStateFlow()

    /** Rolling 60-sample Health history per machine for sparkline curves. */
    private val _healthHistory = MutableStateFlow<Map<String, List<Health>>>(emptyMap())
    val healthHistory: StateFlow<Map<String, List<Health>>> = _healthHistory.asStateFlow()

    /** Newer GitHub release, when available. */
    private val _latestUpdate = MutableStateFlow<ReleaseCheck.Release?>(null)
    val latestUpdate: StateFlow<ReleaseCheck.Release?> = _latestUpdate.asStateFlow()

    init {
        refreshSetup()
        viewModelScope.launch {
            repo.vms.collect { list -> list.forEach { watch(it.id) } }
        }
        viewModelScope.launch {
            while (true) {
                _hostTemp.value = host.tempC()
                delay(3000)
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            AppUpdates.cachedLatest(app)?.let { _latestUpdate.value = it }
            if (settings.value.checkUpdates) {
                runCatching { AppUpdates.check(app) }.onSuccess { _latestUpdate.value = it }
            }
        }
        // Machines that were running when the app last closed: reattach, or learn HyperOS killed them.
        repo.vms.value.filter { it.lastStatus == VmStatus.Running }.forEach { vm ->
            viewModelScope.launch { engine.reconnect(vm) }
        }
        viewModelScope.launch {
            ProcessLimit.state.collect { if (it == PairState.Done) refreshSetup() }
        }
        clipboardManager?.addPrimaryClipChangedListener(clipListener)
        viewModelScope.launch {
            engine.clipboardEvents().collect { text ->
                if (text.isNotEmpty() && text != lastSyncedClip) {
                    lastSyncedClip = text
                    runCatching {
                        clipboardManager?.setPrimaryClip(ClipData.newPlainText("vos", text))
                    }
                }
            }
        }
    }

    override fun onCleared() {
        stopLanDrop()
        clipboardManager?.removePrimaryClipChangedListener(clipListener)
        super.onCleared()
    }

    fun syncHostClipboard() {
        val active = repo.vms.value.filter { status(it) == VmStatus.Running && it.hardware.clipboardSync }
        if (active.isEmpty()) return
        val text = runCatching {
            clipboardManager?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(app)?.toString()
        }.getOrNull() ?: return
        if (text.isEmpty() || text == lastSyncedClip) return
        lastSyncedClip = text
        active.forEach { vm ->
            viewModelScope.launch { engine.pushClipboard(vm.id, text) }
        }
    }

    fun toggleClipboardSync(id: String) {
        val vm = repo.get(id) ?: return
        val next = !vm.hardware.clipboardSync
        repo.update(id) { it.copy(hardware = it.hardware.copy(clipboardSync = next)) }
        val updated = repo.get(id) ?: return
        if (status(updated) == VmStatus.Running) {
            viewModelScope.launch {
                engine.applyHardware(id, updated.hardware)
                if (next) syncHostClipboard()
            }
        }
    }

    private fun watch(id: String) {
        if (!watched.add(id)) return
        viewModelScope.launch {
            engine.health(id).collect { h ->
                _ram.update { it + (id to h.ramBytes) }
                _healthLatest.update { it + (id to h) }
                _healthHistory.update { map ->
                    val next = (map[id].orEmpty() + h).takeLast(60)
                    map + (id to next)
                }
            }
        }
        viewModelScope.launch {
            engine.state(id).collect { st ->
                _states.update { it + (id to st) }
                when (st) {
                    VmState.Running -> {
                        repo.update(id) { it.copy(lastStatus = VmStatus.Running, lastSeenMs = null) }
                        syncHostClipboard()
                    }
                    VmState.Stopped -> {
                        val prev = repo.get(id)?.lastStatus
                        if (prev == VmStatus.Running || prev == VmStatus.Booting) {
                            repo.update(id) { it.copy(lastStatus = VmStatus.Stopped, lastSeenMs = null) }
                        }
                    }
                    is VmState.Killed -> repo.update(id) {
                        it.copy(lastStatus = VmStatus.Killed, lastSeenMs = st.lastSeenMs ?: it.lastSeenMs ?: System.currentTimeMillis())
                    }
                    else -> Unit
                }
            }
        }
    }

    fun status(vm: VmConfig): VmStatus = when (_states.value[vm.id]) {
        is VmState.Booting -> VmStatus.Booting
        VmState.Running -> VmStatus.Running
        is VmState.Killed -> VmStatus.Killed
        else -> if (vm.lastStatus == VmStatus.Killed) VmStatus.Killed else VmStatus.Stopped
    }

    fun health(id: String) = engine.health(id)

    /** Real engines draw into a SurfaceView; the demo engine (emulators) has no guest display. */
    val hasGuestDisplay: Boolean get() = HostInfo.realEngines

    fun attachSurface(id: String, surface: android.view.Surface?, w: Int, h: Int) = engine.attachSurface(id, surface, w, h)
    fun sendInput(id: String, ev: android.view.MotionEvent) = engine.sendInput(id, ev)
    /** VM currently shown full-screen so physical host buttons (volume, media, camera, etc.) forward into it. */
    @Volatile var activeKeyVmId: String? = null

    fun sendKey(id: String, keycode: Int) = engine.sendKey(id, keycode)

    /** Forwards physical host system/hardware keys to the running guest when enabled. */
    fun handleHostKey(event: android.view.KeyEvent): Boolean {
        val id = activeKeyVmId ?: return false
        if (!settings.value.forwardHardwareKeys) return false
        val code = event.keyCode
        if (code !in FORWARDED_KEYS) return false
        val action = event.action
        if (action == android.view.KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0) engine.sendKeyEvent(id, code, true)
            return true
        }
        if (action == android.view.KeyEvent.ACTION_UP) {
            engine.sendKeyEvent(id, code, false)
            return true
        }
        return false
    }
    fun setVisible(id: String, visible: Boolean) {
        if (visible) hideJob?.cancel()
        engine.setVisible(id, visible)
    }

    private var hideJob: Job? = null

    /**
     * Keeps a snapshot for the machine card before hiding the guest. With GPU acceleration the
     * host cannot always copy the display layer, so a missing or black frame triggers a guest screencap.
     */
    fun minimized(id: String, copy: Bitmap?) {
        if (copy != null && !isBlack(copy)) {
            saveLastFrame(id, copy)
            engine.setVisible(id, false)
            return
        }
        copy?.recycle()
        hideJob?.cancel()
        hideJob = viewModelScope.launch {
            if (states.value[id] == VmState.Running) withContext(Dispatchers.IO) {
                engine.screenshot(id).onSuccess { f ->
                    val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 }
                    android.graphics.BitmapFactory.decodeFile(f.path, opts)?.let { saveLastFrame(id, it) }
                    f.delete()
                }.onFailure { android.util.Log.w("VOS", "No card picture: ${it.message}") }
            }
            // Last: the Battery preset pauses the guest here. Re-opening the machine cancels this job.
            engine.setVisible(id, false)
        }
    }

    private fun isBlack(bmp: Bitmap): Boolean {
        if (bmp.width < 2 || bmp.height < 2) return true
        for (y in 0 until 24) for (x in 0 until 24) {
            val p = bmp.getPixel(x * (bmp.width - 1) / 23, y * (bmp.height - 1) / 23)
            if ((p and 0xF8F8F8) != 0) return false
        }
        return true
    }

    /** When each machine's last frame was saved; the machine card reloads its picture on change. */
    private val _frames = MutableStateFlow<Map<String, Long>>(emptyMap())
    val frames: StateFlow<Map<String, Long>> = _frames.asStateFlow()

    fun lastFrameFile(id: String) = File(app.filesDir, "vms/$id/last.jpg")

    /** Keeps the guest's screen at minimize time for the machine card (VMOS-style). */
    fun saveLastFrame(id: String, bmp: Bitmap) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val f = lastFrameFile(id)
                f.parentFile?.mkdirs()
                val tmp = File(f.path + ".tmp")
                tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 82, it) }
                tmp.renameTo(f)
                _frames.update { it + (id to System.currentTimeMillis()) }
            }
            bmp.recycle()
        }
    }

    /** True once: the first time a guest fills the screen, to explain the minimize gesture. */
    fun firstFullScreen(): Boolean {
        val p = app.getSharedPreferences("hints", android.content.Context.MODE_PRIVATE)
        if (p.getBoolean("three_finger", false)) return false
        p.edit().putBoolean("three_finger", true).apply()
        return true
    }

    fun showToast(text: String) {
        toastJob?.cancel()
        _toast.value = text
        toastJob = viewModelScope.launch {
            delay(2200)
            _toast.value = null
        }
    }

    // ---- Setup
    /** Re-reads every check; the setup screen calls this each time it comes back into view. */
    fun refreshSetup() {
        app.setup.refresh()
        val flags = app.setup.done.value
        val c = app.checks
        _setupDone.value = mapOf(
            "autostart" to (c.autostart() ?: (flags["autostart"] == true)),
            "battery" to c.battery(),
            "recents" to (flags["recents"] == true),
            "popup" to c.popup(),
            "processes" to (flags["processes"] == true || c.processLimitOff()),
        )
    }

    /** Opens the OEM screen for a setup row. Rows the phone cannot report count as done once opened. */
    fun openFix(key: String) {
        when (key) {
            "autostart" -> {
                XiaomiIntents.autostart(app, host.oem)
                if (app.checks.autostart() == null) app.setup.mark("autostart")
            }
            "battery" -> XiaomiIntents.battery(app, host.oem)
            "popup" -> XiaomiIntents.popup(app, host.oem)
        }
    }

    /** The user confirmed a step VOS cannot check (Lock in Recents). */
    fun confirmFix(key: String) {
        app.setup.mark(key)
        refreshSetup()
    }

    /** Starts pairing with Wireless debugging and opens its settings screen. */
    fun startPairing() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) _events.tryEmit(UiEvent.AskNotifications)
        if (ProcessLimit.state.value !is PairState.Working) ProcessLimit.reset()
        PairingService.start(app)
        XiaomiIntents.wirelessDebugging(app)
    }

    /** Android 14+: "Disable child process restrictions" is a switch there, so pairing is not needed. */
    fun openDeveloperOptions() {
        XiaomiIntents.wirelessDebugging(app)
    }

    fun submitPairingCode(code: String) {
        viewModelScope.launch { ProcessLimit.pairAndFix(app, code) }
    }

    fun finishSetup() {
        app.setup.finished = true
    }

    val popupAvailable: Boolean get() = app.checks.popupAvailable
    val processLimitExists: Boolean get() = app.checks.processLimitExists

    // ---- Settings
    fun gpuFallbackActive(): Boolean = GpuFallback(app).active

    fun updateSettings(change: (AppSettings) -> AppSettings) {
        val prev = app.settings.settings.value
        app.settings.update(change)
        val cur = app.settings.settings.value
        // Switching GPU acceleration by hand is a request to try the GPU again.
        if (cur.gpuAcceleration != prev.gpuAcceleration) GpuFallback(app).clear()

        val simCamChanged = cur.simulateBothCameras != prev.simulateBothCameras
        val simModeChanged = cur.defaultSimMode != prev.defaultSimMode
        val netModeChanged = cur.defaultNetworkMode != prev.defaultNetworkMode
        if (!simCamChanged && !simModeChanged && !netModeChanged) return

        val curVms = repo.vms.value.toList()
        curVms.forEach { entry ->
            repo.update(entry.id) { existing ->
                var hw = existing.hardware
                var sp = existing.spoof
                if (simCamChanged && hw.cameraMode != "off" && hw.cameraMode != "stream") {
                    hw = hw.copy(cameraMode = if (cur.simulateBothCameras) "simulated" else "host_both")
                }
                if (simModeChanged) {
                    hw = hw.copy(simMode = cur.defaultSimMode)
                    sp = sp.copy(simulateSim = cur.defaultSimMode != "off")
                }
                if (netModeChanged) {
                    hw = when (cur.defaultNetworkMode) {
                        "ethernet" -> hw.copy(ethernetEnabled = true, wifiMode = "off")
                        "sim_wifi" -> hw.copy(ethernetEnabled = false, wifiMode = "simulated")
                        "mobile" -> hw.copy(ethernetEnabled = false, wifiMode = "off")
                        else -> hw.copy(ethernetEnabled = false, wifiMode = "host_mirror")
                    }
                }
                existing.copy(hardware = hw, spoof = sp)
            }
            val updated = repo.get(entry.id) ?: return@forEach
            if (status(updated) == VmStatus.Running) {
                viewModelScope.launch {
                    if (simModeChanged) engine.applySpoof(entry.id, updated.spoof)
                    engine.applyHardware(entry.id, updated.hardware)
                }
            }
        }
    }

    // ---- Machines
    fun start(id: String) {
        val vm = repo.get(id) ?: return
        floating.value = false
        ballOpen.value = false
        requestMissingHwPermissions(vm.hardware)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) _events.tryEmit(UiEvent.AskNotifications)
        if (app.settings.settings.value.saveBootLogs &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) _events.tryEmit(UiEvent.AskStorage)
        val wasKilled = status(vm) == VmStatus.Killed
        viewModelScope.launch {
            try {
                engine.start(vm, null)
                if (wasKilled) showToast("Resumed from last saved state")
            } catch (_: NoFreeSlotException) {
                showToast("Stop a machine first · ${VmService.SLOTS} can run at once")
            }
        }
    }

    fun stop(id: String) {
        viewModelScope.launch {
            engine.stop(id)
            repo.update(id) { it.copy(lastStatus = VmStatus.Stopped) }
        }
    }

    fun restart(id: String) {
        viewModelScope.launch {
            engine.restart(id)
            showToast("Restarting machine…")
        }
    }

    fun requestMinimize(vmId: String) {
        minimizeVm.value = vmId
    }

    /** The engine's failure for this machine, if its last start failed. */
    fun failure(id: String): VmState.Failed? = _states.value[id] as? VmState.Failed

    /** Stops the machine if needed, then erases it and everything in it. */
    fun deleteMachine(id: String, done: () -> Unit) {
        val vm = repo.get(id) ?: return
        viewModelScope.launch {
            val st = status(vm)
            if (st == VmStatus.Running || st == VmStatus.Booting) engine.stop(id)
            withContext(Dispatchers.IO) {
                repeat(10) { if (Heartbeat.read(app, id)?.fresh() == true && Heartbeat.read(app, id)?.stopped == false) delay(500) }
                LauncherShortcuts.removeShortcutsForVm(app, id)
                HostStubManager.removeAllForVm(app, id, allowPackageManagerFallback = true)
                MachineFiles.delete(app, id)
            }
            repo.remove(id)
            showToast("${vm.name} deleted")
            done()
        }
    }

    /** Handles taps on a VM notification, guest app notification, or pinned home-screen shortcut. */
    fun openFromIntent(vmId: String, launchPkg: String?) {
        val vm = repo.get(vmId) ?: return
        openVm.value = vmId
        if (launchPkg.isNullOrBlank()) return
        launchJob?.cancel()
        launchJob = viewModelScope.launch {
            val st = status(vm)
            if (st != VmStatus.Running && st != VmStatus.Booting) {
                start(vmId)
            }
            var ready = false
            for (i in 0 until 120) {
                val cur = repo.get(vmId) ?: return@launch
                if (status(cur) == VmStatus.Running) {
                    ready = true
                    break
                }
                if (_states.value[vmId] is VmState.Failed) return@launch
                delay(1000)
            }
            if (!ready) return@launch
            // Give VosBridge/adbd time to connect after boot completes on cold start
            var lastErr: String? = null
            for (attempt in 0 until 10) {
                val res = engine.launchGuestApp(vmId, launchPkg)
                if (res.isSuccess) return@launch
                lastErr = res.exceptionOrNull()?.message
                delay(1500)
            }
            showToast(lastErr ?: "Could not open app inside ${vm.name}")
        }
    }

    private fun guestAppsCacheFile(vmId: String) = File(app.filesDir, "vms/$vmId/guest_apps.json")

    fun loadCachedGuestApps(vmId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val f = guestAppsCacheFile(vmId)
            if (f.isFile) {
                runCatching {
                    val list = appsJson.decodeFromString(ListSerializer(GuestApp.serializer()), f.readText())
                    _guestApps.update { it + (vmId to list) }
                    loadCachedIcons(vmId, list)
                }
            }
        }
    }

    private fun loadCachedIcons(vmId: String, apps: List<GuestApp>) {
        val found = mutableMapOf<String, Bitmap>()
        for (a in apps) {
            val key = "$vmId:${a.pkg}"
            if (_guestAppIcons.value.containsKey(key)) continue
            LauncherShortcuts.loadCachedIcon(app, vmId, a.pkg)?.let { found[key] = it }
        }
        if (found.isNotEmpty()) _guestAppIcons.update { it + found }
    }

    fun refreshGuestApps(vmId: String) {
        val vm = repo.get(vmId) ?: return
        loadCachedGuestApps(vmId)
        viewModelScope.launch(Dispatchers.IO) { HostStubManager.refreshInstalledState(app) }
        if (status(vm) != VmStatus.Running) return
        _guestAppsLoading.value = true
        viewModelScope.launch {
            val res = engine.listGuestApps(vmId)
            _guestAppsLoading.value = false
            res.onSuccess { list ->
                _guestApps.update { it + (vmId to list) }
                withContext(Dispatchers.IO) {
                    runCatching {
                        val f = guestAppsCacheFile(vmId)
                        f.parentFile?.mkdirs()
                        f.writeText(appsJson.encodeToString(ListSerializer(GuestApp.serializer()), list))
                    }
                    loadCachedIcons(vmId, list)
                }
                val livePkgs = list.mapTo(HashSet()) { it.pkg }
                val missingPkgs = (
                    repo.get(vmId)?.hardware?.hostAppDrawerApps.orEmpty() +
                        HostStubManager.entriesForVm(app, vmId).map { it.guestPkg }
                    ).distinct().filter { it !in livePkgs }
                if (missingPkgs.isNotEmpty()) {
                    repo.update(vmId) { cur ->
                        cur.copy(
                            hardware = cur.hardware.copy(
                                hostAppDrawerApps = cur.hardware.hostAppDrawerApps.filter { it in livePkgs },
                                notificationAllowedApps = cur.hardware.notificationAllowedApps.filter { it in livePkgs },
                            ),
                        )
                    }
                    launch(Dispatchers.IO) {
                        for (pkg in missingPkgs) {
                            HostStubManager.uninstallAppStub(app, vmId, pkg, fallbackToPackageManager = true)
                        }
                    }
                }
                // Fetch missing icons in background (non-system first for snappy preview)
                launch(Dispatchers.IO) {
                    val ordered = list.sortedBy { it.isSystem }
                    for (a in ordered) {
                        val key = "$vmId:${a.pkg}"
                        if (_guestAppIcons.value.containsKey(key)) continue
                        val outFile = LauncherShortcuts.iconFile(app, vmId, a.pkg)
                        val iconRes = engine.getGuestAppIcon(vmId, a.pkg, outFile)
                        if (iconRes.isSuccess) {
                            LauncherShortcuts.loadCachedIcon(app, vmId, a.pkg)?.let { bmp ->
                                _guestAppIcons.update { it + (key to bmp) }
                            }
                        }
                    }
                }
            }.onFailure { err ->
                showToast(err.message ?: "Could not load VM apps")
            }
        }
    }

    fun toggleNotificationForwarding(id: String) {
        val vm = repo.get(id) ?: return
        val next = !vm.hardware.notificationForwarding
        repo.update(id) { it.copy(hardware = it.hardware.copy(notificationForwarding = next)) }
        val updated = repo.get(id) ?: return
        if (next && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) _events.tryEmit(UiEvent.AskNotifications)
        if (status(updated) == VmStatus.Running) {
            viewModelScope.launch { engine.applyHardware(id, updated.hardware) }
        }
    }

    fun toggleAppNotification(vmId: String, pkg: String) {
        val vm = repo.get(vmId) ?: return
        val cur = vm.hardware.notificationAllowedApps.toMutableSet()
        val added = if (pkg in cur) {
            cur.remove(pkg); false
        } else {
            cur.add(pkg); true
        }
        repo.update(vmId) { it.copy(hardware = it.hardware.copy(notificationAllowedApps = cur.sorted())) }
        val updated = repo.get(vmId) ?: return
        if (added && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) _events.tryEmit(UiEvent.AskNotifications)
        if (status(updated) == VmStatus.Running) {
            viewModelScope.launch { engine.applyHardware(vmId, updated.hardware) }
        }
    }

    fun hasHostAdbPaired(): Boolean = HostAdb.hasPairedIdentity(app)

    fun refreshHostStubs() {
        viewModelScope.launch(Dispatchers.IO) {
            HostStubManager.refreshInstalledState(app)
        }
    }

    fun toggleHostAppDrawerOnlyWhileRunning(vmId: String) {
        val vm = repo.get(vmId) ?: return
        val next = !vm.hardware.hostAppDrawerOnlyWhileRunning
        repo.update(vmId) { it.copy(hardware = it.hardware.copy(hostAppDrawerOnlyWhileRunning = next)) }
        val updated = repo.get(vmId) ?: return
        val isRunning = status(updated) == VmStatus.Running
        viewModelScope.launch(Dispatchers.IO) {
            if (next && !isRunning) {
                HostStubManager.syncOnVmStopped(app, updated)
            } else if (!next && updated.hardware.hostAppDrawerApps.isNotEmpty()) {
                val cached = _guestApps.value[vmId].orEmpty()
                HostStubManager.syncOnVmRunning(app, updated, cached) { pkg ->
                    val outFile = LauncherShortcuts.iconFile(app, vmId, pkg)
                    if (isRunning) engine.getGuestAppIcon(vmId, pkg, outFile)
                    LauncherShortcuts.loadCachedIcon(app, vmId, pkg)
                }
            }
        }
    }

    fun toggleGuestAppDrawerShortcut(vmId: String, guestApp: GuestApp) {
        val vm = repo.get(vmId) ?: return
        val key = "$vmId:${guestApp.pkg}"
        if (key in _stubBusy.value) return
        val stubPkg = HostStubManager.stubPackageFor(vmId, guestApp.pkg)
        val currentlyEnabled = guestApp.pkg in vm.hardware.hostAppDrawerApps
        val currentlyInstalled = HostStubManager.isPackageInstalled(app, stubPkg)

        viewModelScope.launch {
            _stubBusy.update { it + key }
            try {
                if (currentlyEnabled || currentlyInstalled) {
                    repo.update(vmId) { cur ->
                        cur.copy(hardware = cur.hardware.copy(hostAppDrawerApps = cur.hardware.hostAppDrawerApps.filterNot { it == guestApp.pkg }))
                    }
                    when (val res = HostStubManager.uninstallAppStub(app, vmId, guestApp.pkg, fallbackToPackageManager = true)) {
                        StubUninstallResult.AlreadyAbsent -> showToast("Removed ${guestApp.label} from host app list")
                        is StubUninstallResult.Uninstalled -> showToast(
                            if (res.method == StubInstallMethod.Adb) "Removed ${guestApp.label} from host app list"
                            else "Confirm removal for ${guestApp.label}",
                        )
                        is StubUninstallResult.Failed -> showToast(res.message)
                    }
                    return@launch
                }

                val updatedApps = (vm.hardware.hostAppDrawerApps + guestApp.pkg).distinct().sorted()
                repo.update(vmId) { cur ->
                    cur.copy(hardware = cur.hardware.copy(hostAppDrawerApps = updatedApps))
                }
                val isRunning = status(vm) == VmStatus.Running
                if (vm.hardware.hostAppDrawerOnlyWhileRunning && !isRunning) {
                    showToast("${guestApp.label} will appear in host app list when ${vm.name} runs")
                    return@launch
                }

                var bmp = _guestAppIcons.value[key]
                    ?: withContext(Dispatchers.IO) { LauncherShortcuts.loadCachedIcon(app, vmId, guestApp.pkg) }
                if (bmp == null && isRunning) {
                    val outFile = LauncherShortcuts.iconFile(app, vmId, guestApp.pkg)
                    engine.getGuestAppIcon(vmId, guestApp.pkg, outFile)
                    bmp = withContext(Dispatchers.IO) { LauncherShortcuts.loadCachedIcon(app, vmId, guestApp.pkg) }
                    if (bmp != null) _guestAppIcons.update { it + (key to bmp) }
                }

                when (val res = HostStubManager.installAppStub(app, vmId, guestApp.pkg, guestApp.label, bmp, fallbackToPackageManager = true)) {
                    is StubInstallResult.Installed -> showToast(
                        if (res.method == StubInstallMethod.Adb) "Added ${guestApp.label} to host app list"
                        else "Confirm install for ${guestApp.label}",
                    )
                    is StubInstallResult.Failed -> showToast(res.message)
                }
            } finally {
                _stubBusy.update { it - key }
            }
        }
    }

    fun previewAppIcon(vmId: String, guestApp: GuestApp): Bitmap {
        val raw = _guestAppIcons.value["$vmId:${guestApp.pkg}"]
        return LauncherShortcuts.unbadgedIconBitmap(raw, guestApp.label, 128)
    }

    fun pinGuestAppShortcut(vmId: String, guestApp: GuestApp) {
        val vm = repo.get(vmId) ?: return
        viewModelScope.launch {
            var bmp = _guestAppIcons.value["$vmId:${guestApp.pkg}"]
                ?: withContext(Dispatchers.IO) { LauncherShortcuts.loadCachedIcon(app, vmId, guestApp.pkg) }
            if (bmp == null && status(vm) == VmStatus.Running) {
                val outFile = LauncherShortcuts.iconFile(app, vmId, guestApp.pkg)
                engine.getGuestAppIcon(vmId, guestApp.pkg, outFile)
                bmp = withContext(Dispatchers.IO) { LauncherShortcuts.loadCachedIcon(app, vmId, guestApp.pkg) }
                if (bmp != null) _guestAppIcons.update { it + ("$vmId:${guestApp.pkg}" to bmp) }
            }
            val res = withContext(Dispatchers.Main) {
                LauncherShortcuts.pinAppShortcut(app, vmId, vm.name, guestApp.pkg, guestApp.label, bmp)
            }
            res.onSuccess {
                showToast("Shortcut requested for ${guestApp.label}")
            }.onFailure { err ->
                showToast(err.message ?: "Could not add shortcut")
            }
        }
    }

    fun previewBadgedIcon(vmId: String, guestApp: GuestApp): Bitmap {
        val raw = _guestAppIcons.value["$vmId:${guestApp.pkg}"]
        return LauncherShortcuts.badgeIcon(app, raw, guestApp.label, 128)
    }

    fun launchGuestApp(vmId: String, pkg: String) {
        openFromIntent(vmId, pkg)
    }

    fun toggle(id: String, key: String) {
        val vm = repo.get(id) ?: return
        val nextGms = if (key == "gms") !vm.gms else vm.gms
        repo.update(id) {
            when (key) {
                "root" -> it.copy(root = !it.root)
                "xposed" -> it.copy(xposed = !it.xposed)
                "gms" -> it.copy(gms = nextGms)
                else -> it.copy(keepAlive = !it.keepAlive)
            }
        }
        if (key == "gms" && status(vm) == VmStatus.Running) {
            showToast(if (nextGms) "Enabling Google services…" else "Disabling Google services…")
            viewModelScope.launch {
                engine.applyGms(id, nextGms)
                    .onSuccess { showToast(if (nextGms) "Google services enabled" else "Google services disabled") }
                    .onFailure { showToast(it.message ?: "Applies on next restart") }
            }
            return
        }
        if (status(vm) == VmStatus.Running && key != "keepAlive") showToast("Applies on next restart")
    }

    fun setPreset(id: String, preset: String) {
        val vm = repo.get(id) ?: return
        if (vm.preset == preset) return
        repo.update(id) { it.copy(preset = preset) }
        val st = status(vm)
        if (st == VmStatus.Running || st == VmStatus.Booting) showToast("Applies on next restart")
    }

    fun setDisplay(id: String, res: String, refreshHz: Int?) {
        val vm = repo.get(id) ?: return
        val normalizedRes = Catalog.parseResolution(res)?.let { (w, h) -> Catalog.formatResolution(w, h) } ?: vm.res
        val normalizedHz = when {
            refreshHz == null -> null
            refreshHz <= 0 -> 0
            else -> refreshHz.coerceIn(24, maxOf(host.maxRefreshHz, 240))
        }
        if (vm.res == normalizedRes && vm.refreshHz == normalizedHz) return
        repo.update(id) { it.copy(res = normalizedRes, refreshHz = normalizedHz) }
        val st = status(vm)
        if (st == VmStatus.Running || st == VmStatus.Booting) showToast("Applies on next restart")
    }

    fun setResolution(id: String, res: String) {
        val vm = repo.get(id) ?: return
        setDisplay(id, res, vm.refreshHz)
    }

    /** Sets custom CPU core count and RAM cap (or clears to follow the preset when null). */
    fun setResources(id: String, cores: Int?, ramGb: Int?) {
        val vm = repo.get(id) ?: return
        val c = cores?.coerceIn(1, host.cpuCores)
        val r = ramGb?.coerceIn(1, host.ramGb)
        if (vm.cpuCores == c && vm.ramGb == r) return
        repo.update(id) { it.copy(cpuCores = c, ramGb = r) }
        val st = status(vm)
        if (st == VmStatus.Running || st == VmStatus.Booting) showToast("Applies on next restart")
    }

    fun takeSnapshot(id: String) {
        val vm = repo.get(id) ?: return
        if (id in _snapshotBusy.value) return
        val st = status(vm)
        if (st == VmStatus.Running || st == VmStatus.Booting) {
            showToast("Stop ${vm.name} first to take a snapshot")
            return
        }
        viewModelScope.launch {
            _snapshotBusy.update { it + (id to "Saving…") }
            try {
                val res = SnapshotManager.take(app, id, vm.snapshots.size + 1)
                res.onSuccess { snap ->
                    repo.update(id) { it.copy(snapshots = listOf(snap) + it.snapshots) }
                    showToast("${snap.name} saved (${snap.size})")
                }.onFailure { err ->
                    showToast(err.message ?: "Snapshot failed")
                }
            } finally {
                _snapshotBusy.update { it - id }
            }
        }
    }

    fun restoreSnapshot(id: String, snap: Snapshot) {
        val vm = repo.get(id) ?: return
        if (id in _snapshotBusy.value) return
        val st = status(vm)
        if (st == VmStatus.Running || st == VmStatus.Booting) {
            showToast("Stop ${vm.name} first to restore a snapshot")
            return
        }
        viewModelScope.launch {
            _snapshotBusy.update { it + (id to "Restoring…") }
            try {
                val res = SnapshotManager.restore(app, id, snap)
                res.onSuccess {
                    showToast("Restored ${snap.name}")
                }.onFailure { err ->
                    showToast(err.message ?: "Could not restore snapshot")
                }
            } finally {
                _snapshotBusy.update { it - id }
            }
        }
    }

    fun deleteSnapshot(id: String, snap: Snapshot) {
        val vm = repo.get(id) ?: return
        if (id in _snapshotBusy.value) return
        viewModelScope.launch {
            _snapshotBusy.update { it + (id to "Deleting…") }
            try {
                SnapshotManager.delete(app, id, snap)
                repo.update(id) { cur ->
                    val next = if (snap.id.isNotBlank()) {
                        cur.snapshots.filterNot { it.id == snap.id }
                    } else {
                        cur.snapshots.filterNot { it.name == snap.name && it.time == snap.time && it.size == snap.size }
                    }
                    cur.copy(snapshots = next)
                }
                showToast("Deleted ${snap.name}")
            } finally {
                _snapshotBusy.update { it - id }
            }
        }
    }

    fun adbPort(vmId: String): Int = GuestAdb.portForVm(app, vmId)

    fun copyAdb(vmId: String? = null) {
        val port = if (vmId != null) adbPort(vmId) else GuestAdb.PORT
        val cmd = "adb connect 127.0.0.1:$port"
        val cm = app.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("adb", cmd))
        showToast("$cmd copied")
    }

    fun ensureStoragePermission() {
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            _events.tryEmit(UiEvent.AskStorage)
        }
    }

    // ---- Wizard
    private fun newDraft() = WizardDraft(name = "Machine " + (repo.vms.value.size + 1), preset = app.settings.settings.value.defaultPreset, res = host.defaultResolution)

    private fun displayNameOf(uri: Uri): String {
        runCatching { app.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val name = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
        return name ?: "chosen file"
    }

    fun setDraftImport(uri: Uri) {
        val name = displayNameOf(uri)
        _draft.update { it.copy(importMode = "file", importUri = uri.toString(), importName = name) }
    }

    fun setDraftVendor(uri: Uri) {
        val name = displayNameOf(uri)
        _draft.update { it.copy(importMode = "file", vendorUri = uri.toString(), vendorName = name) }
    }

    fun clearDraftVendor() {
        _draft.update { it.copy(vendorUri = null, vendorName = null) }
    }

    fun resetWizard() {
        _draft.value = newDraft()
        wizardStep.value = 0
    }

    fun editDraft(change: (WizardDraft) -> WizardDraft) = _draft.update(change)

    /** Creates the machine and starts it. Returns the new id. */
    fun createFromDraft(): String {
        val d = _draft.value
        val s = app.settings.settings.value
        val isImport = Catalog.rom(d.rom).source == Catalog.Source.Import
        val sysSrc = if (!isImport) null else if (d.importMode == "url") d.systemUrl.trim().ifBlank { null } else d.importUri
        val venSrc = if (!isImport) null else if (d.importMode == "url") d.vendorUrl.trim().ifBlank { null } else d.vendorUri
        val camMode = if (s.simulateBothCameras) "simulated" else "host_both"
        val (eth, wifiMode) = when (s.defaultNetworkMode) {
            "ethernet" -> true to "off"
            "sim_wifi" -> false to "simulated"
            "mobile" -> false to "off"
            else -> false to "host_mirror"
        }
        val vm = VmConfig(
            id = repo.newId(), name = d.name.ifBlank { "Machine" }, engine = d.engine, romId = d.rom,
            importUri = if (isImport && d.importMode == "file") d.importUri else null,
            customSystemSource = sysSrc,
            customVendorSource = venSrc,
            customSdk = if (isImport) d.customSdk else null,
            preset = d.preset, res = d.res, refreshHz = d.refreshHz,
            root = d.root, xposed = d.xposed, gms = d.gms || Catalog.rom(d.rom).gms, keepAlive = d.keepAlive, shared = d.shared,
            spoof = SpoofProfile(simulateSim = s.defaultSimMode != "off"),
            hardware = HardwareProfile(
                simMode = s.defaultSimMode,
                cameraMode = camMode,
                wifiMode = wifiMode,
                ethernetEnabled = eth,
            ),
        )
        repo.add(vm)
        start(vm.id)
        return vm.id
    }

    // ---- Spoof
    fun openSpoof(id: String) {
        val vm = repo.get(id)
        spoofDraft.value = vm?.spoof ?: SpoofProfile()
        hwDraft.value = vm?.hardware ?: HardwareProfile()
    }

    fun applySpoof(id: String) {
        val p = spoofDraft.value
        val hw = hwDraft.value
        val catalogPlace = Catalog.places.firstOrNull { it.name == p.place }
        val profile = if (catalogPlace != null) {
            p.copy(lat = catalogPlace.lat, lng = catalogPlace.lng)
        } else {
            p
        }
        val oldVm = repo.get(id)
        val needsRestart = oldVm != null && (
            oldVm.spoof.device != profile.device ||
                oldVm.spoof.serial != profile.serial ||
                oldVm.spoof.androidId != profile.androidId
            )
        repo.update(id) { it.copy(spoof = profile, hardware = hw) }
        requestMissingHwPermissions(hw)
        if (profile.joystick && !app.checks.popup()) {
            // The joystick is a floating window, so it needs the same permission as the sidebar.
            showToast("Allow floating windows to use the joystick")
            openFix("popup")
        }
        val vm = repo.get(id) ?: return
        if (status(vm) == VmStatus.Running) {
            viewModelScope.launch {
                val res = engine.applySpoof(id, profile)
                engine.applyHardware(id, hw)
                res.onSuccess {
                    if (!profile.joystick || app.checks.popup()) {
                        showToast(if (needsRestart) "Applied · restart machine for new device IDs" else "Profile applied · reopen apps to refresh")
                    }
                }.onFailure {
                    showToast("Apply failed: ${it.message ?: "unknown error"}")
                }
            }
        } else if (!profile.joystick || app.checks.popup()) {
            showToast(if (needsRestart) "Saved · applies on next start" else "Profile saved")
        }
    }

    private fun requestMissingHwPermissions(hw: HardwareProfile) {
        val needed = ArrayList<String>()
        needed += Manifest.permission.RECORD_AUDIO
        if (hw.cameraMode == "host_both" || hw.cameraMode == "host_back" || hw.cameraMode == "host_front") {
            needed += Manifest.permission.CAMERA
        }
        if (hw.locationMode == "host_gps" || hw.locationMode == "auto" || hw.wifiMode == "host_mirror") {
            needed += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (hw.simMode == "host_share") {
            needed += Manifest.permission.READ_PHONE_STATE
            if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.READ_PHONE_NUMBERS
        }
        val missing = needed.distinct().filter {
            ContextCompat.checkSelfPermission(app, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) _events.tryEmit(UiEvent.AskPermissions(missing))
    }

    /** Reads the shared folder (machines see it live as /sdcard/Host). */
    fun refreshShared(vmId: String) {
        ensureStoragePermission()
        viewModelScope.launch {
            _sharedFiles.value = listShared()
            refreshGuestFiles(vmId)
        }
    }

    fun refreshGuestFiles(vmId: String, guestDir: String = "/sdcard/Download") {
        val vm = repo.get(vmId) ?: return
        if (status(vm) != VmStatus.Running) {
            _guestFiles.value = emptyList()
            return
        }
        viewModelScope.launch {
            val port = adbPort(vmId)
            val res = GuestAdb.listGuestDir(app, guestDir, port)
                .let { if (it.isFailure) engine.listGuestDir(vmId, guestDir) else it }
            _guestFiles.value = res.getOrDefault(emptyList()).filter { !it.isDir }.take(12)
        }
    }

    private suspend fun listShared(): List<SharedFile> = withContext(Dispatchers.IO) {
        val root = SharedFolder.hostDir()
        val day = SimpleDateFormat("MMM d", Locale.US)
        SharedFolder.hostFiles().sortedByDescending { it.mtimeSec }.take(12).map { e ->
            val ext = e.path.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val icon = when (ext) {
                "png", "jpg", "jpeg", "webp", "gif", "heic" -> "image"
                "zip", "apk", "7z", "rar", "gz", "tar" -> "zip"
                else -> "text"
            }
            val size = File(root, e.path).length().let { b ->
                if (b >= 1_000_000) String.format(Locale.US, "%.1f MB", b / 1e6) else "${(b + 999) / 1000} KB"
            }
            val ms = e.mtimeSec * 1000
            val diffDays = ((System.currentTimeMillis() - ms) / 86_400_000L)
            val whenText = when (diffDays) { 0L -> "today"; 1L -> "yesterday"; else -> day.format(Date(ms)) }
            SharedFile(icon, e.path, "$size · $whenText")
        }
    }

    fun openWeb(url: String) {
        runCatching { app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { showToast("No browser to open $url") }
    }

    /**
     * Google's own way to use the Play Store on a device it did not certify: its owner registers the
     * Google services ID on google.com/android/uncertified. The ID is in the machine's gservices.db.
     */
    /**
     * Clears Google Play Services, Google Services Framework and Play Store app data
     * (live via `pm clear` when running, or by removing cached app data directories when stopped).
     * Helpful when registering a machine with Google for certification does not take effect immediately.
     */
    fun clearGooglePlayData(id: String? = null) {
        viewModelScope.launch {
            val targets = if (id != null) {
                listOfNotNull(repo.get(id))
            } else {
                val running = repo.vms.value.filter { status(it) == VmStatus.Running }
                running.ifEmpty { repo.vms.value.filter { it.gms || Catalog.rom(it.romId).gms } }
            }
            if (targets.isEmpty()) {
                showToast("No machine with Google services found")
                return@launch
            }
            var cleared = 0
            for (target in targets) {
                if (status(target) == VmStatus.Running) {
                    if (engine.clearGmsData(target.id).isSuccess) cleared++
                } else {
                    val ok = withContext(Dispatchers.IO) { clearGmsDataOffline(target.id) }
                    if (ok) cleared++
                }
            }
            showToast(
                when {
                    cleared == 0 -> "Could not clear Google Play data"
                    targets.size == 1 -> "Cleared Google Play data on ${targets.first().name}"
                    else -> "Cleared Google Play data on $cleared machines"
                },
            )
        }
    }

    private fun clearGmsDataOffline(id: String): Boolean {
        val root = File(app.filesDir, "vms/$id/guest/rootless")
        val pkgs = listOf("com.google.android.gms", "com.google.android.gsf", "com.google.android.gsf.login", "com.android.vending")
        val subdirs = listOf("shared_prefs", "databases", "cache", "code_cache", "files", "no_backup")
        var touched = false
        for (base in listOf("data/data", "data/user/0", "data/user_de/0")) {
            for (pkg in pkgs) {
                val pkgDir = File(root, "$base/$pkg")
                if (!pkgDir.isDirectory) continue
                touched = true
                for (sub in subdirs) {
                    val dir = File(pkgDir, sub)
                    if (dir.exists()) runCatching { dir.deleteRecursively() }
                }
            }
        }
        return touched
    }

    fun registerWithGoogle(id: String) {
        viewModelScope.launch {
            val gsf = withContext(Dispatchers.IO) {
                runCatching { googleIdFromDb(id) }.getOrNull()
                    ?: runCatching { googleIdViaGuest(id) }.getOrNull()
            }
            if (gsf == null) return@launch showToast("Start the machine and give Google services a minute first")
            app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Google services ID", gsf))
            showToast("ID $gsf copied: paste it on Google's page")
            delay(1500)
            openWeb("https://www.google.com/android/uncertified")
        }
    }

    /**
     * Reads the GSF Android ID from SQLite across all Android 10–17 database paths,
     * copying the main DB plus `-wal` and `-shm` files so WAL transactions are preserved.
     */
    private fun googleIdFromDb(id: String): String? {
        val root = File(app.filesDir, "vms/$id/guest/rootless")
        val candidates = listOf(
            File(root, "data/data/com.google.android.gsf/databases/gservices.db"),
            File(root, "data/user/0/com.google.android.gsf/databases/gservices.db"),
            File(root, "data/user_de/0/com.google.android.gsf/databases/gservices.db"),
        )
        val tmpDir = File(app.cacheDir, "gsf_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            for (db in candidates) {
                if (!db.isFile) continue
                val copy = File(tmpDir, "gservices.db")
                for (suffix in listOf("", "-wal", "-shm")) {
                    val src = File(db.path + suffix)
                    if (src.isFile) runCatching { src.copyTo(File(copy.path + suffix), overwrite = true) }
                }
                val found = runCatching {
                    android.database.sqlite.SQLiteDatabase.openDatabase(
                        copy.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
                    ).use { d ->
                        d.rawQuery("SELECT value FROM main WHERE name='android_id'", null).use { c ->
                            if (c.moveToFirst()) c.getString(0) else null
                        }
                    }
                }.getOrNull()
                if (!found.isNullOrBlank() && found != "0" && found.all(Char::isDigit)) return found
            }
            return null
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    /** Live fallback for Android 14–17 guests via content provider query over GuestAdb. */
    private suspend fun googleIdViaGuest(id: String): String? {
        val vm = repo.get(id) ?: return null
        if (status(vm) != VmStatus.Running) return null
        val res = runGuestShell(id, "content query --uri content://com.google.android.gsf.gservices --where \"name='android_id'\"")
        val out = res.getOrNull().orEmpty()
        return Regex("""value=(\d{5,})""").find(out)?.groupValues?.get(1)
    }

    /** Pre-fills the New Machine wizard with the Google-Services ROM matching [sdk]. */
    fun startGappsWizardFor(sdk: Int): Boolean {
        val match = Catalog.gappsRomFor(sdk) ?: return false
        resetWizard()
        editDraft { it.copy(rom = match.id, gms = true) }
        return true
    }

    private fun reason(e: Throwable) = e.message?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()

    // ---- Transfer
    fun loadHostApps() {
        if (_hostApps.value.isNotEmpty()) return
        viewModelScope.launch {
            _hostApps.value = withContext(Dispatchers.IO) { HostApps.list(app) }
        }
    }

    fun copyApp(vmId: String, a: HostApp) {
        val key = vmId + a.pkg
        if (key in _copied.value || key in _installing.value) return
        val vm = repo.get(vmId) ?: return
        if (status(vm) != VmStatus.Running) {
            showToast("Could not install ${a.name} · Start the machine first")
            return
        }
        _installing.update { it + key }
        showToast("Installing ${a.name}…")
        viewModelScope.launch {
            try {
                val port = adbPort(vmId)
                val res = GuestAdb.installApks(app, a.apks, vm.shared, port)
                    .let { if (it.isFailure) engine.installApk(vmId, a.apks) else it }
                res.onSuccess {
                    _copied.update { it + key }
                    showToast("${a.name} installed in ${vm.name}")
                }.onFailure { showToast("Could not install ${a.name}" + reason(it)) }
            } finally {
                _installing.update { it - key }
            }
        }
    }

    fun installApkFrom(vmId: String, uri: Uri) {
        val vm = repo.get(vmId) ?: return
        if (status(vm) != VmStatus.Running) {
            showToast("Start ${vm.name} first")
            return
        }
        viewModelScope.launch {
            var tempFile: File? = null
            var label = "APK"
            try {
                val (file, name) = withContext(Dispatchers.IO) {
                    val name = queryDisplayName(uri) ?: "app.apk"
                    val out = copyUriToTempFile(uri, "install-", ".apk")
                    out to name.removeSuffix(".apk")
                }
                tempFile = file
                label = name
                showToast("Installing $name…")
                val port = adbPort(vmId)
                val res = GuestAdb.installApks(app, listOf(file), vm.shared, port)
                    .let { if (it.isFailure) engine.installApk(vmId, listOf(file)) else it }
                res.onSuccess { showToast("$name installed in ${vm.name}") }
                    .onFailure { showToast("Could not install $name" + reason(it)) }
            } catch (e: Throwable) {
                showToast("Could not install $label" + reason(e))
            } finally {
                withContext(Dispatchers.IO) { tempFile?.delete() }
            }
        }
    }

    fun sendFileToMachine(vmId: String, uri: Uri, guestDir: String = "/sdcard/Download") {
        val vm = repo.get(vmId) ?: return
        viewModelScope.launch {
            var tempFile: File? = null
            var name = "file"
            try {
                val staged = withContext(Dispatchers.IO) {
                    name = sanitizeFileName(queryDisplayName(uri) ?: "file_${System.currentTimeMillis()}")
                    val dir = File(app.cacheDir, "xfer_${System.currentTimeMillis()}").apply { mkdirs() }
                    val out = File(dir, name)
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        out.outputStream().use { input.copyTo(it) }
                    } ?: throw java.io.IOException("Could not open selected file")
                    out
                }
                tempFile = staged
                if (status(vm) == VmStatus.Running) {
                    showToast("Sending $name…")
                    val port = adbPort(vmId)
                    val res = GuestAdb.copyHostToGuest(app, staged, guestDir, vm.shared, port)
                        .let { if (it.isFailure) engine.pushFile(vmId, staged, guestDir) else it }
                    res.onSuccess { dst ->
                        showToast("Sent $name → $dst")
                        refreshShared(vmId)
                    }.onFailure { showToast("Could not send $name" + reason(it)) }
                } else if (vm.shared) {
                    ensureStoragePermission()
                    withContext(Dispatchers.IO) {
                        val sharedDir = SharedFolder.hostDir()
                        if (!sharedDir.isDirectory && !sharedDir.mkdirs()) {
                            throw java.io.IOException("Cannot access /sdcard/VOS")
                        }
                        staged.copyTo(File(sharedDir, name), overwrite = true)
                    }
                    showToast("Saved $name to /sdcard/VOS")
                    _sharedFiles.value = listShared()
                } else {
                    showToast("Start ${vm.name} first")
                }
            } catch (e: Throwable) {
                showToast("Could not send $name" + reason(e))
            } finally {
                withContext(Dispatchers.IO) { tempFile?.parentFile?.deleteRecursively() }
            }
        }
    }

    fun pullGuestFile(vmId: String, guestFilePath: String) {
        val vm = repo.get(vmId) ?: return
        if (status(vm) != VmStatus.Running) {
            showToast("Start ${vm.name} first")
            return
        }
        ensureStoragePermission()
        val name = guestFilePath.substringAfterLast('/').ifBlank { "file" }
        showToast("Saving $name…")
        viewModelScope.launch {
            val hostDir = SharedFolder.hostDir()
            val port = adbPort(vmId)
            val res = GuestAdb.copyGuestToHost(app, guestFilePath, hostDir, vm.shared, port)
                .let { if (it.isFailure) engine.pullFile(vmId, guestFilePath, hostDir) else it }
            res.onSuccess { saved ->
                showToast("Saved to /sdcard/VOS/${saved.name}")
                _sharedFiles.value = listShared()
            }.onFailure { showToast("Could not pull $name" + reason(it)) }
        }
    }

    fun startLanDrop() {
        if (lanDropServer != null && _lanDrop.value.open) return
        stopLanDrop()
        runCatching {
            val srv = LanDrop(app, onExpired = {
                lanDropServer = null
                lanDropJob?.cancel()
                lanDropJob = null
                _lanDrop.value = LanDrop.Snapshot()
            })
            lanDropServer = srv
            lanDropJob = viewModelScope.launch {
                srv.state.collect { _lanDrop.value = it }
            }
            if (_lanDrop.value.ips.isEmpty()) {
                showToast("Connect to Wi-Fi or hotspot to reach this phone")
            }
        }.onFailure {
            showToast("Could not start Wi-Fi transfer" + reason(it))
        }
    }

    fun stopLanDrop() {
        lanDropJob?.cancel()
        lanDropJob = null
        lanDropServer?.close()
        lanDropServer = null
        _lanDrop.value = LanDrop.Snapshot()
    }

    fun copyLanDropUrl(url: String) {
        val cm = app.getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("VOS Wi-Fi Transfer URL", url))
        showToast("Transfer link copied")
    }

    fun installLanDropFile(vmId: String, item: LanDrop.Received) {
        val vm = repo.get(vmId) ?: return
        if (status(vm) != VmStatus.Running) {
            showToast("Start ${vm.name} first")
            return
        }
        if (!item.file.isFile) {
            showToast("File is no longer available")
            return
        }
        val label = item.name.removeSuffix(".apk")
        showToast("Installing $label…")
        viewModelScope.launch {
            val port = adbPort(vmId)
            val res = GuestAdb.installApks(app, listOf(item.file), vm.shared, port)
                .let { if (it.isFailure) engine.installApk(vmId, listOf(item.file)) else it }
            res.onSuccess { showToast("$label installed in ${vm.name}") }
                .onFailure { showToast("Could not install $label" + reason(it)) }
        }
    }

    fun sendLanDropFile(vmId: String, item: LanDrop.Received, guestDir: String = "/sdcard/Download") {
        val vm = repo.get(vmId) ?: return
        if (!item.file.isFile) {
            showToast("File is no longer available")
            return
        }
        viewModelScope.launch {
            if (status(vm) == VmStatus.Running) {
                showToast("Sending ${item.name}…")
                val port = adbPort(vmId)
                val res = GuestAdb.copyHostToGuest(app, item.file, guestDir, vm.shared, port)
                    .let { if (it.isFailure) engine.pushFile(vmId, item.file, guestDir) else it }
                res.onSuccess { dst ->
                    showToast("Sent ${item.name} → $dst")
                    refreshShared(vmId)
                }.onFailure { showToast("Could not send ${item.name}" + reason(it)) }
            } else if (vm.shared) {
                ensureStoragePermission()
                runCatching {
                    withContext(Dispatchers.IO) {
                        val sharedDir = SharedFolder.hostDir()
                        if (!sharedDir.isDirectory && !sharedDir.mkdirs()) {
                            throw java.io.IOException("Cannot access /sdcard/VOS")
                        }
                        item.file.copyTo(File(sharedDir, item.name), overwrite = true)
                    }
                    showToast("Saved ${item.name} to /sdcard/VOS")
                    _sharedFiles.value = listShared()
                }.onFailure { showToast("Could not save ${item.name}" + reason(it)) }
            } else {
                showToast("Start ${vm.name} first")
            }
        }
    }

    fun exportDiagnostics() {
        ensureStoragePermission()
        showToast("Packing diagnostics…")
        viewModelScope.launch {
            val path = withContext(Dispatchers.IO) {
                val machines = repo.vms.value.map { it.id to it.name }
                BootLogs.exportZip(app, host, machines)
            }
            if (path != null) {
                showToast("Saved $path")
            } else {
                showToast("Could not save diagnostics zip")
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? =
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    private fun copyUriToTempFile(uri: Uri, prefix: String, suffix: String): File {
        val out = File.createTempFile(prefix, suffix, app.cacheDir)
        val input = app.contentResolver.openInputStream(uri)
            ?: run {
                out.delete()
                throw java.io.IOException("Could not open selected file")
            }
        input.use { src ->
            out.outputStream().use { dst -> src.copyTo(dst) }
        }
        if (out.length() == 0L) {
            out.delete()
            throw java.io.IOException("Selected file is empty")
        }
        return out
    }

    private fun sanitizeFileName(raw: String): String =
        raw.substringAfterLast('/').substringAfterLast('\\').ifBlank { "file" }

    fun renameMachine(id: String, newName: String) {
        val clean = newName.trim().take(40)
        if (clean.isEmpty()) return
        repo.update(id) { it.copy(name = clean) }
        showToast("Renamed to $clean")
    }

    suspend fun machineStorage(id: String): MachineStorage = withContext(Dispatchers.IO) {
        val root = File(app.filesDir, "vms/$id")
        val data = File(root, "guest/rootless/data")
        val free = runCatching {
            val st = android.os.StatFs(app.filesDir.path)
            st.availableBlocksLong * st.blockSizeLong
        }.getOrDefault(0L)
        MachineStorage(
            totalBytes = dirSize(root),
            dataBytes = dirSize(data),
            freePhoneBytes = free,
        )
    }

    private fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val children = cur.listFiles() ?: continue
            for (c in children) {
                if (c.isFile) total += c.length()
                else if (c.isDirectory && !java.nio.file.Files.isSymbolicLink(c.toPath())) {
                    stack.add(c)
                }
            }
        }
        return total
    }

    fun availableHostRamBytes(): Long = runCatching {
        val mi = android.app.ActivityManager.MemoryInfo()
        app.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(mi)
        mi.availMem
    }.getOrDefault(0L)

    fun freeStorageBytes(): Long = runCatching {
        val st = android.os.StatFs(app.filesDir.path)
        st.availableBlocksLong * st.blockSizeLong
    }.getOrDefault(0L)

    suspend fun runGuestShell(vmId: String, command: String): Result<String> = withContext(Dispatchers.IO) {
        val vm = repo.get(vmId) ?: return@withContext Result.failure(java.io.IOException("Machine not found"))
        if (status(vm) != VmStatus.Running) {
            return@withContext Result.failure(java.io.IOException("Start ${vm.name} first"))
        }
        val port = adbPort(vmId)
        val cmd = command.trim()
        if (cmd.isEmpty()) return@withContext Result.success("")
        GuestAdb.withConnection(app, port) { adb ->
            val wrapped = if (vm.root) "su -c ${GuestAdb.quote(cmd)} 2>&1 || sh -c ${GuestAdb.quote(cmd)} 2>&1"
            else "sh -c ${GuestAdb.quote(cmd)} 2>&1"
            GuestAdb.shell(adb, wrapped)
        }
    }

    suspend fun listMachineLogs(vmId: String): List<LogFileItem> = withContext(Dispatchers.IO) {
        val out = ArrayList<LogFileItem>()
        val st = _states.value[vmId]
        val bootLines = when (st) {
            is VmState.Booting -> st.log
            is VmState.Failed -> st.log
            else -> emptyList()
        }
        if (bootLines.isNotEmpty()) {
            out += LogFileItem("Boot console (live)", "Session", null, bootLines.joinToString("\n"))
        }
        val guest = File(app.filesDir, "vms/$vmId/guest")
        val kmsg = File(guest, "rootless/rootfs/dev/kmsg")
        if (kmsg.isFile) out += LogFileItem("kmsg", "Kernel", kmsg)
        File(guest, "rootless/logs").listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }?.forEach {
            out += LogFileItem(it.name, "Engine", it)
        }
        File(guest, "rootless/data/tombstones").listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }?.take(15)?.forEach {
            out += LogFileItem(it.name, "Crashes", it)
        }
        File(guest, "rootless/data/anr").listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }?.take(10)?.forEach {
            out += LogFileItem(it.name, "ANR", it)
        }
        out
    }

    suspend fun readLogFile(item: LogFileItem): String = withContext(Dispatchers.IO) {
        item.inlineText?.let { return@withContext it }
        val f = item.file ?: return@withContext ""
        if (!f.isFile) return@withContext "(File no longer exists)"
        runCatching {
            val len = f.length()
            val max = 160_000L
            f.inputStream().use { inp ->
                if (len > max) inp.skip(len - max)
                val prefix = if (len > max) "… showing last ${max / 1000} KB …\n\n" else ""
                prefix + inp.bufferedReader().readText()
            }
        }.getOrElse { "Could not read ${f.name}: ${it.message}" }
    }

    fun checkUpdates(manual: Boolean = true) {
        if (manual) showToast("Checking GitHub releases…")
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { AppUpdates.check(app) } }
            res.onSuccess { rel ->
                _latestUpdate.value = rel
                if (manual) {
                    if (rel != null) showToast("Update available: v${rel.version}")
                    else showToast("You are on the latest version")
                }
            }.onFailure {
                if (manual) showToast("Could not check for updates" + reason(it))
            }
        }
    }

    fun openReleasePage(url: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(intent)
        }.onFailure { showToast("Could not open browser") }
    }

    companion object {
        private val FORWARDED_KEYS = setOf(
            android.view.KeyEvent.KEYCODE_VOLUME_UP,
            android.view.KeyEvent.KEYCODE_VOLUME_DOWN,
            android.view.KeyEvent.KEYCODE_VOLUME_MUTE,
            android.view.KeyEvent.KEYCODE_CAMERA,
            android.view.KeyEvent.KEYCODE_MENU,
            android.view.KeyEvent.KEYCODE_SEARCH,
            android.view.KeyEvent.KEYCODE_ESCAPE,
            android.view.KeyEvent.KEYCODE_HEADSETHOOK,
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY,
            android.view.KeyEvent.KEYCODE_MEDIA_PAUSE,
            android.view.KeyEvent.KEYCODE_MEDIA_STOP,
            android.view.KeyEvent.KEYCODE_MEDIA_NEXT,
            android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            android.view.KeyEvent.KEYCODE_DPAD_UP,
            android.view.KeyEvent.KEYCODE_DPAD_DOWN,
            android.view.KeyEvent.KEYCODE_DPAD_LEFT,
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
            android.view.KeyEvent.KEYCODE_DPAD_CENTER,
            android.view.KeyEvent.KEYCODE_ENTER,
            android.view.KeyEvent.KEYCODE_DEL,
            android.view.KeyEvent.KEYCODE_FORWARD_DEL,
            android.view.KeyEvent.KEYCODE_TAB,
            android.view.KeyEvent.KEYCODE_SPACE,
        )
    }
}
