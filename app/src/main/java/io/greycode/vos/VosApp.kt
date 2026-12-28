package io.greycode.vos

import android.app.Application
import io.greycode.vos.bridge.HostStubManager
import io.greycode.vos.bridge.LauncherShortcuts
import io.greycode.vos.engine.ServiceEngine
import io.greycode.vos.engine.VmEngine
import io.greycode.vos.engine.VmState
import io.greycode.vos.host.HostInfo
import io.greycode.vos.overlay.HoverService
import io.greycode.vos.service.Notifications
import io.greycode.vos.settings.SettingsStore
import io.greycode.vos.settings.SetupStore
import io.greycode.vos.vm.Catalog
import io.greycode.vos.vm.GuestApp
import io.greycode.vos.vm.VmRepository
import io.greycode.vos.xiaomi.SetupChecks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Manual wiring; the app is small enough not to need Hilt.
 * This class also runs in every machine process (":vm1"…), where none of the UI objects are needed.
 */
class VosApp : Application() {
    lateinit var host: HostInfo
    lateinit var repo: VmRepository
    lateinit var engine: VmEngine
    lateinit var settings: SettingsStore
    lateinit var setup: SetupStore
    lateinit var checks: SetupChecks

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stateWatchers = mutableMapOf<String, Job>()
    private val wasRunning = ConcurrentHashMap<String, Boolean>()
    private val stubSyncJobs = ConcurrentHashMap<String, Job>()
    private val stubJson = Json { ignoreUnknownKeys = true }

    val isUiProcess: Boolean get() = getProcessName() == packageName

    override fun onCreate() {
        super.onCreate()
        // Load embedded roms/catalog.json in both UI and :vmN processes.
        Catalog.init(this)
        if (!isUiProcess) return
        Notifications.ensureChannels(this)
        host = HostInfo(this)
        repo = VmRepository(this)
        settings = SettingsStore(this)
        setup = SetupStore(this)
        checks = SetupChecks(this)
        // Each machine runs in its own VmService process with the container engine.
        engine = ServiceEngine(this) { settings.settings.value }
        appScope.launch(Dispatchers.IO) {
            HostStubManager.refreshInstalledState(this@VosApp)
        }
        observeHover()
        observeGuestPackageRemovals()
    }

    private fun observeHover() {
        appScope.launch { settings.settings.collect { syncHover() } }
        appScope.launch {
            repo.vms.collect { list ->
                val ids = list.map { it.id }.toSet()
                stateWatchers.keys.filter { it !in ids }.toList().forEach {
                    stateWatchers.remove(it)?.cancel()
                    wasRunning.remove(it)
                    stubSyncJobs.remove(it)?.cancel()
                }
                for (vm in list) {
                    if (vm.id !in stateWatchers) {
                        stateWatchers[vm.id] = appScope.launch {
                            engine.state(vm.id).collect { st ->
                                syncHover()
                                handleStubLifecycle(vm.id, st)
                            }
                        }
                    }
                }
                syncHover()
            }
        }
    }

    private fun handleStubLifecycle(vmId: String, st: VmState) {
        val nowRunning = st == VmState.Running
        val prevRunning = wasRunning.put(vmId, nowRunning)
        if (nowRunning && prevRunning != true) {
            val curVm = repo.get(vmId) ?: return
            stubSyncJobs[vmId]?.cancel()
            stubSyncJobs[vmId] = appScope.launch(Dispatchers.IO) {
                val cachedApps = loadCachedApps(vmId)
                // Give VosBridge a moment right after transition to Running if icons need fetching.
                HostStubManager.syncOnVmRunning(this@VosApp, curVm, cachedApps) { pkg ->
                    val outFile = LauncherShortcuts.iconFile(this@VosApp, vmId, pkg)
                    var bmp: android.graphics.Bitmap? = null
                    repeat(3) { attempt ->
                        if (bmp != null) return@repeat
                        val res = engine.getGuestAppIcon(vmId, pkg, outFile)
                        if (res.isSuccess) {
                            bmp = LauncherShortcuts.loadCachedIcon(this@VosApp, vmId, pkg)
                        } else if (attempt < 2) {
                            delay(1500)
                        }
                    }
                    bmp
                }
            }
        } else if (!nowRunning && st !is VmState.Booting && prevRunning == true) {
            val curVm = repo.get(vmId) ?: return
            stubSyncJobs[vmId]?.cancel()
            stubSyncJobs[vmId] = appScope.launch(Dispatchers.IO) {
                HostStubManager.syncOnVmStopped(this@VosApp, curVm)
            }
        }
    }

    private fun observeGuestPackageRemovals() {
        appScope.launch {
            engine.guestPackageRemovedEvents().collect { (vmId, pkg) ->
                repo.update(vmId) { cur ->
                    cur.copy(
                        hardware = cur.hardware.copy(
                            hostAppDrawerApps = cur.hardware.hostAppDrawerApps.filterNot { it == pkg },
                            notificationAllowedApps = cur.hardware.notificationAllowedApps.filterNot { it == pkg },
                        ),
                    )
                }
                HostStubManager.uninstallAppStub(this@VosApp, vmId, pkg, fallbackToPackageManager = true)
            }
        }
    }

    private fun loadCachedApps(vmId: String): List<GuestApp> {
        val f = File(filesDir, "vms/$vmId/guest_apps.json")
        if (!f.isFile) return emptyList()
        return runCatching {
            stubJson.decodeFromString(ListSerializer(GuestApp.serializer()), f.readText())
        }.getOrElse { emptyList() }
    }

    fun syncHover() {
        if (!isUiProcess) return
        val running = repo.vms.value.filter { engine.state(it.id).value == VmState.Running }
        val enabled = settings.settings.value.hoverButton || running.any { it.spoof.joystick }
        HoverService.sync(this, enabled, running.firstOrNull()?.name)
    }
}
