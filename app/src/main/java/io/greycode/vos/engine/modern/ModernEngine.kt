package io.greycode.vos.engine.modern

import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import io.greycode.vos.adb.GuestAdb
import io.greycode.vos.adb.GuestEntry
import io.greycode.vos.adb.VosAdb
import io.greycode.vos.bridge.HostApps
import io.greycode.vos.bridge.SharedFolder
import io.greycode.vos.bridge.Spoof
import io.greycode.vos.bridge.hw.GuestCamera
import io.greycode.vos.bridge.hw.HwBridgeServer
import io.greycode.vos.engine.BootLogs
import io.greycode.vos.engine.ProcUtil
import io.greycode.vos.engine.VmEngine
import io.greycode.vos.engine.VmState
import io.greycode.vos.engine.rom.CustomRomInstaller
import io.greycode.vos.engine.rom.RomStore
import io.greycode.vos.host.DeviceCompat
import io.greycode.vos.host.GpuFallback
import io.greycode.vos.host.HostInfo
import io.greycode.vos.settings.AppSettings
import io.greycode.vos.vm.Catalog
import io.greycode.vos.vm.GuestApp
import io.greycode.vos.vm.HardwareProfile
import io.greycode.vos.vm.Health
import io.greycode.vos.vm.SpoofProfile
import io.greycode.vos.vm.VmConfig
import com.hexadecinull.vineos.`native`.VineRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

/**
 * Modern mode: Wayondroid's rootless engine (tawcroot + binderd + gfxstream) booting a Waydroid
 * LineageOS 20 image. Runs inside the machine's VmService process; the helper is its child.
 */
class ModernEngine(
    private val context: Context,
    private val settings: AppSettings,
    slot: Int = 1,
) : VmEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val host = HostInfo(context)
    private val roms = RomStore(context)
    private val base = File(context.filesDir, "vms")
    private val adbPort = GuestAdb.portForSlot(slot)
    private val adbKeyLine by lazy { runCatching { VosAdb.publicKeyLine(context) }.getOrNull() }
    private val state = MutableStateFlow<VmState>(VmState.Stopped)
    private val _clipboardEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    private val _pkgRemovedEvents = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 8)
    private val log = ArrayList<String>()
    private var vm: VmConfig? = null
    private var helper: HelperLink? = null
    private var hwBridge: HwBridgeServer? = null
    private var display = 0L
    private var surface: Surface? = null
    private var viewW = 0
    private var viewH = 0
    private var watchdog: Job? = null
    private var eventsJob: Job? = null
    private var compileJob: Job? = null
    private val gpuFallback = GpuFallback(context)
    private var gpuInUse = false
    private var fallbackJob: Job? = null
    /** Software rendering replaced the GPU during this start; remembered once the guest is up. */
    private var retriedWithoutGpu = false
    /** True once the guest compositor has presented at least one frame during the current boot. */
    @Volatile private var bootHasFrame = false
    /** One boot attempt. Failures reported by an attempt that was already replaced are ignored. */
    private val attempt = AtomicInteger()

    private fun guestDir(id: String) = File(base, "$id/guest")

    private fun line(text: String, pct: Float) {
        synchronized(log) {
            log += text
            while (log.size > 200) log.removeAt(0)
        }
        state.value = VmState.Booting(pct, text, synchronized(log) { log.toList() }, hasFrame = bootHasFrame)
    }

    override suspend fun prepare(vm: VmConfig, onProgress: (Float, String) -> Unit) = withContext(Dispatchers.IO) {
        val dir = guestDir(vm.id)
        // Unpacked for good: the images are gone (dropImages)
        if (File(dir, UNPACKED).isFile) {
            // Never unpack over it: that starts with erasing the machine's data
            if (!File(dir, "rootless/rootfs/system/bin/init").exists()) throw IOException("This machine's system files are damaged")
            return@withContext
        }
        if (File(dir, "system.img").isFile) return@withContext
        val rom = Catalog.rom(vm.romId)
        try {
            prepareSource(rom, rom.source, vm, dir, isBackup = false, onProgress = onProgress)
        } catch (e: IOException) {
            val backup = rom.backup
            val outOfSpace = e.message?.contains("Not enough free storage", ignoreCase = true) == true
            if (backup == null || outOfSpace) throw e
            onProgress(0f, "Primary ROM unavailable, switching to backup link")
            prepareSource(rom, backup, vm, dir, isBackup = true, onProgress = onProgress)
        }
    }

    private fun effectiveRom(v: VmConfig): Catalog.Rom {
        val base = Catalog.rom(v.romId)
        if (base.source != Catalog.Source.Import) return base
        val dir = guestDir(v.id)
        val sdk = v.customSdk
            ?: GuestProps.readRootfsSdk(dir)
            ?: CustomRomInstaller.readManifestApiLevel(dir)
            ?: base.sdk
        return base.copy(sdk = sdk)
    }

    private suspend fun prepareSource(
        rom: Catalog.Rom,
        src: Catalog.Source,
        vm: VmConfig,
        dir: File,
        isBackup: Boolean,
        onProgress: (Float, String) -> Unit,
    ) {
        if (src is Catalog.Source.Import) {
            val sysSrc = vm.customSystemSource ?: vm.importUri
                ?: throw IOException("No system image, zip, or .vrom was chosen")
            val venSrc = vm.customVendorSource?.takeIf { it.isNotBlank() }
            val sysWeight = if (venSrc != null) 0.45f else 0.7f
            val sysStage = roms.acquireCustomSource(vm.id, "system", sysSrc, "Preparing system") { p, t ->
                onProgress(p * sysWeight, t)
            }
            val venStage = if (venSrc != null) {
                roms.acquireCustomSource(vm.id, "vendor", venSrc, "Preparing vendor") { p, t ->
                    onProgress(0.45f + p * 0.25f, t)
                }
            } else {
                null
            }
            try {
                CustomRomInstaller.install(sysStage, venStage, dir, vm.name, vm.customSdk) { p, t ->
                    onProgress(0.7f + p * 0.3f, t)
                }
                roms.deleteCustomStage(vm.id)
            } catch (e: IOException) {
                val outOfSpace = e.message?.contains("Not enough free storage", ignoreCase = true) == true
                if (!outOfSpace) roms.deleteCustomStage(vm.id)
                throw e
            }
            return
        }
        if (src is Catalog.Source.Waydroid) {
            val (system, vendor) = roms.ensureWaydroid(src) { p, t -> onProgress(p * 0.7f, t) }
            unpackWaydroid(rom, system, vendor, dir) { p, t -> onProgress(0.7f + p * 0.3f, t) }
            return
        }
        val vrom = if (isBackup && src is Catalog.Source.File) {
            roms.ensureFile(src, "${rom.id}-backup.vrom") { p, t -> onProgress(p * 0.7f, t) }
        } else {
            roms.ensure(rom, vm.id, vm.importUri) { p, t -> onProgress(p * 0.7f, t) }
        }
        unpackVrom(vrom, dir) { p, t -> onProgress(0.7f + p * 0.3f, t) }
        if (!isBackup) roms.delete(rom, vm.id) // imported copies are not kept twice
    }

    /** Waydroid's release: one zip with system.img, one with vendor.img. system.img is renamed last. */
    private fun unpackWaydroid(rom: Catalog.Rom, system: File, vendor: File, dir: File, progress: (Float, String) -> Unit) {
        dir.mkdirs()
        ZipFile(vendor).use { v ->
            ZipFile(system).use { s ->
                val wanted = listOf("vendor.img" to v, "system.img" to s).map { (name, zip) ->
                    Triple(name, zip, zip.getEntry(name) ?: throw IOException("The download has no $name"))
                }
                val need = wanted.sumOf { it.third.size }
                checkSpace(dir, need)
                File(dir, "manifest.json").writeText(
                    """{"kind":"waydroid","name":"${rom.name}","androidVersion":"${GuestProps.release(rom.sdk)}","apiLevel":${rom.sdk}}""" + "\n",
                )
                var done = 0L
                for ((name, zip, entry) in wanted) {
                    // The store checked the whole zip's SHA-256 after the download; the zip has each file's CRC.
                    extractImage(zip, entry, File(dir, name), null) { n ->
                        done += n
                        progress(done.toFloat() / need, "Unpacking $name · ${RomStore.mb(done)} / ${RomStore.mb(need)}")
                    }
                }
            }
        }
    }

    private fun checkSpace(dir: File, need: Long) {
        val free = dir.usableSpace
        if (free < need + 1_000_000_000L) {
            throw IOException("Not enough free storage: needs ${RomStore.mb(need + 1_000_000_000L)}, ${RomStore.mb(free)} free")
        }
    }

    /** Copies one zip entry to [out] through a .part file, checking its SHA-256 when [expected] is given. */
    private fun extractImage(zip: ZipFile, entry: java.util.zip.ZipEntry, out: File, expected: String?, onBytes: (Long) -> Unit) {
        val part = File(out.path + ".part")
        val md = MessageDigest.getInstance("SHA-256")
        zip.getInputStream(entry).use { input ->
            part.outputStream().buffered(1 shl 18).use { os ->
                val buf = ByteArray(1 shl 18)
                var pending = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (expected != null) md.update(buf, 0, n)
                    os.write(buf, 0, n)
                    pending += n
                    if (pending > 20_000_000) {
                        onBytes(pending)
                        pending = 0
                    }
                }
                onBytes(pending)
            }
        }
        if (expected != null && !md.digest().joinToString("") { "%02x".format(it) }.equals(expected, true)) {
            part.delete()
            throw IOException("${out.name} is damaged (checksum mismatch). Delete the machine and download again.")
        }
        if (!part.renameTo(out)) throw IOException("Could not save ${out.name}")
    }

    /** .vrom = zip with manifest.json (sha256 per image), system.img and optional vendor.img. */
    private fun unpackVrom(vrom: File, dir: File, progress: (Float, String) -> Unit) {
        dir.mkdirs()
        ZipFile(vrom).use { zip ->
            val manifestText = zip.getEntry("manifest.json")?.let { e -> zip.getInputStream(e).bufferedReader().use { it.readText() } }
                ?: throw IOException("This ROM file has no manifest.json")
            val sums = runCatching {
                Json.parseToJsonElement(manifestText).jsonObject["sha256"]?.jsonObject
                    ?.mapValues { it.value.jsonPrimitive.content }
            }.getOrNull().orEmpty()
            val wanted = listOf("vendor.img", "system.img").mapNotNull { n -> zip.getEntry(n)?.let { n to it } }
            if (wanted.none { it.first == "system.img" }) throw IOException("This ROM file has no system.img")
            val need = wanted.sumOf { it.second.size }
            checkSpace(dir, need)
            File(dir, "manifest.json").writeText(manifestText)
            var done = 0L
            for ((name, entry) in wanted) {
                extractImage(zip, entry, File(dir, name), sums[name]) { n ->
                    done += n
                    progress(done.toFloat() / need, "Unpacking $name · ${RomStore.mb(done)} / ${RomStore.mb(need)}")
                }
            }
        }
    }

    override suspend fun start(vm: VmConfig, surface: Surface?) {
        this.vm = vm
        if (surface != null) this.surface = surface
        synchronized(log) { log.clear() }
        retriedWithoutGpu = false
        bootHasFrame = false
        line("[vos] Starting ${vm.name}", 0f)
        try {
            // Before the download, not after it.
            host.blocker?.let { return fail(it) }
            prepare(vm) { p, t -> line(t, p * 0.4f) }
            val guestGpu = effectiveRom(vm).sdk >= 33
            val renderer = DeviceCompat.chooseRenderer(
                settings.gpuAcceleration && guestGpu, host.hasVulkan11, gpuFallback.active, host.softwareRenderingSafe,
            )
            when (renderer) {
                DeviceCompat.Renderer.SoftwareNoVulkan -> line("[vos] this phone has no Vulkan 1.1: software rendering", 0.41f)
                DeviceCompat.Renderer.SoftwareGpuFailed ->
                    line("[vos] the GPU did not work here before: software rendering (Settings › GPU acceleration tries it again)", 0.41f)
                else -> Unit
            }
            boot(vm, gpu = renderer == DeviceCompat.Renderer.Gpu)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    /** One boot attempt with the given renderer. */
    private suspend fun boot(vm: VmConfig, gpu: Boolean) {
        val current = attempt.incrementAndGet()
        gpuInUse = gpu
        bootHasFrame = false
        // The last boot's kernel log or powerctl signal must not affect this boot.
        File(guestDir(vm.id), "rootless/rootfs/dev/kmsg").let { if (it.isFile) it.delete() }
        File(guestDir(vm.id), "rootless/rootfs/dev/.vos_powerctl").let { if (it.isFile) it.delete() }
        line("[vos] starting rootless engine", 0.42f)
        val link = HelperLink(scope, listOf(nativeLib("libvine_helper.so"), "--rootless", "--base", base.path))
        helper = link
        eventsJob?.cancel()
        eventsJob = scope.launch { link.events.collect { onEvent(current, it) } }
        link.connect()
        val p = Catalog.preset(vm.preset)
        val fps = vm.effectiveRefreshHz(host.maxRefreshHz)
        val cores = vm.effectiveCores(host.cpuCores)
        val ramGb = vm.effectiveRamGb(host.ramGb)
        val (w, h) = (Catalog.parseResolution(vm.res) ?: (720 to 1600))
        val dm = context.resources.displayMetrics
        // The short side: a tablet or a phone held sideways reports its long side as the width.
        val dpi = (dm.densityDpi * w / minOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(1)).coerceIn(160, 640)
        val limitS = DeviceCompat.bootLimitSeconds(gpu, host.ramGb, host.cpuCores)
        line("[vos] boot ${w}x$h @ $fps · ${cores}c ${ramGb}GB · ${if (gpu) "GPU (gfxstream)" else "software rendering"}", 0.45f)
        // The rootfs only exists after the first boot extracts it, so this applies from the second boot.
        // VOS's engine build applies these on every start, from the first boot.
        val rom = effectiveRom(vm)
        val vkHwui = gpu && settings.skiaVulkan
        hwBridge?.stop()
        wifiSyncJob?.cancel()
        val tawcrootDir = File(guestDir(vm.id), "rootless/tawcroot")
        hwBridge = HwBridgeServer(
            context = context,
            host = host,
            scope = scope,
            initialVm = vm,
            tawcrootDir = tawcrootDir,
            onHostWifiChanged = {
                val curVm = this@ModernEngine.vm
                if (curVm != null && state.value is VmState.Running) {
                    wifiSyncJob?.cancel()
                    wifiSyncJob = scope.launch { applyNetworkTransport(curVm, explicitSwitch = false) }
                }
            },
            onGuestClipboardChanged = { text -> _clipboardEvents.tryEmit(text) },
            onGuestPackageRemoved = { pkg -> _pkgRemovedEvents.tryEmit(vm.id to pkg) },
        ).also { it.start() }
        // Android ID changed: drop settings_ssaid.xml before boot so apps receive fresh per-app IDs.
        forgetAppIds(vm)
        val useVector = settings.enableVector && vm.xposed
        val vectorDir = if (useVector) {
            VectorStore.ensureReady(context) { msg -> line("[vos] $msg", 0.45f) }
        } else null
        if (useVector && vectorDir == null) {
            line("[vos] Vector v2.2 unavailable (offline or checksum mismatch); starting without Xposed", 0.45f)
        }
        val effectiveVm = if (settings.enableVector) vm else vm.copy(xposed = false)
        GuestProps.writeOverlay(
            guestDir(vm.id), rom, settings.lowMemory, effectiveVm, context.applicationInfo.nativeLibraryDir,
            context.assets, vkHwui, host.hostSim(), adbPort = adbPort, adbPublicKeyLine = adbKeyLine,
            cameras = GuestCamera.describe(context, vm.hardware), vectorDir = vectorDir,
            disableLockscreen = settings.disableGuestLockscreen,
        )
        if (vm.root) line("[vos] root on (su)", 0.46f)
        if (vm.shared) line("[vos] shared folder: /sdcard/VOS ↔ /sdcard/Host", 0.46f)
        if (settings.lowMemory) line("[vos] low memory mode on", 0.46f)
        if (vkHwui) line("[vos] HWUI renderer: Skia (Vulkan) · experimental", 0.46f)
        if (settings.gpuAcceleration && rom.sdk < 33) line("[vos] Android ${GuestProps.release(rom.sdk)} has no ANGLE: software rendering", 0.46f)
        val reply = link.request(
            "start", vm.id, guestDir(vm.id).path,
            "ram_mb=${ramGb * 1024}",
            "cpu_cores=$cores",
            "data_size_mb=16384",
            "width=$w", "height=$h", "dpi=$dpi",
            "refresh=$fps",
            "network=${if (settings.guestInternet) "nat" else "none"}",
            "graphics=${if (gpu) "gfxstream" else "cpu"}",
            "boot_timeout=$limitS",
            "qemu32=0",
            timeoutMs = 180_000,
        )
        if (!reply.ok) return fail(reply.payload.ifBlank { "The machine could not be started" })
        openDisplay()
        watchdog = scope.launch { watchBoot(vm, current, limitS) }
    }

    /** A failed attempt: once per start, a likely GPU driver failure is retried with software rendering. */
    private suspend fun failAttempt(from: Int, message: String) {
        val retry = synchronized(attempt) {
            if (from != attempt.get()) return
            val v = vm
            val ok = v != null && gpuInUse && !retriedWithoutGpu && state.value is VmState.Booting &&
                host.softwareRenderingSafe && DeviceCompat.mayBeGpuFailure(message)
            if (ok) {
                retriedWithoutGpu = true
                attempt.incrementAndGet()
            }
            if (ok) v else null
        } ?: return fail(message)
        // Its own job: the caller may be the watchdog, which is stopped here.
        fallbackJob = scope.launch {
            watchdog?.cancel()
            line("[vos] $message", 0.42f)
            if (settings.saveBootLogs) collectLogs(retry, "$message (retrying with software rendering)")
            line("[vos] trying again with software rendering", 0.42f)
            closeDisplay()
            shutdownHelper(retry.id)
            ensureActive()
            try {
                boot(retry, gpu = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private suspend fun shutdownHelper(vmId: String) {
        val h = helper ?: return
        runCatching { h.request("stop", vmId, timeoutMs = 30_000) }
        runCatching { h.request("quit", timeoutMs = 8_000) }
        h.destroy()
        helper = null
    }

    private fun onEvent(from: Int, e: HelperEvent) {
        if (from != attempt.get()) return
        when (e.name) {
            "state" -> {
                if (e.fields.getOrNull(0) != vm?.id) return
                when (e.fields.getOrNull(1)) {
                    "running" -> {
                        watchdog?.cancel()
                        state.value = VmState.Running
                        if (retriedWithoutGpu) gpuFallback.remember()
                        openDisplay()
                        // Start battery sync immediately so ROMs whose healthd reports
                        // no battery (e.g. Android 16) do not trigger shutdown,battery
                        // before tuneRunningGuest finishes.
                        startBatterySync()
                        scope.launch { tuneRunningGuest() }
                    }
                    "error" -> scope.launch { failAttempt(from, e.fields.getOrNull(2).orEmpty().ifBlank { "The machine stopped unexpectedly" }) }
                    "stopped" -> if (state.value !is VmState.Failed) state.value = VmState.Stopped
                    "shutdown" -> scope.launch { handleGuestShutdown(from) }
                    "reboot" -> scope.launch { handleGuestReboot(from, "Guest requested restart") }
                }
            }
            "helper_exit" -> if (state.value is VmState.Booting || state.value is VmState.Running) {
                scope.launch { failAttempt(from, e.fields.firstOrNull().orEmpty()) }
            }
        }
    }

    private suspend fun handleGuestShutdown(from: Int) {
        val v = synchronized(attempt) {
            if (from != attempt.get()) return
            attempt.incrementAndGet()
            vm
        } ?: return
        watchdog?.cancel()
        compileJob?.cancel()
        locationJob?.cancel()
        batteryJob?.cancel()
        wifiSyncJob?.cancel()
        hwBridge?.stop()
        hwBridge = null
        closeDisplay()
        shutdownHelper(v.id)
        if (state.value !is VmState.Failed) state.value = VmState.Stopped
    }

    private suspend fun handleGuestReboot(from: Int, reason: String) {
        val v = synchronized(attempt) {
            if (from != attempt.get()) return
            attempt.incrementAndGet()
            vm
        } ?: return
        watchdog?.cancel()
        compileJob?.cancel()
        locationJob?.cancel()
        batteryJob?.cancel()
        wifiSyncJob?.cancel()
        hwBridge?.stop()
        hwBridge = null
        closeDisplay()
        shutdownHelper(v.id)
        synchronized(log) { log.clear() }
        bootHasFrame = false
        line("[vos] $reason — restarting…", 0.42f)
        try {
            boot(v, gpu = gpuInUse)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * When a new Android ID is chosen, delete settings_ssaid.xml before boot so every app
     * receives a fresh app-scoped ID (apps never read the system's raw android_id directly).
     */
    private fun forgetAppIds(vm: VmConfig) {
        val id = vm.spoof.androidId ?: return
        if (runCatching { File(guestDir(vm.id), ID_APPLIED).readText() }.getOrNull() == id) return
        val users = File(guestDir(vm.id), "rootless/data/system/users/0")
        for (n in listOf("settings_ssaid.xml", "settings_ssaid.xml.fallback")) File(users, n).delete()
    }

    /** Settings Android reads at runtime: cached so unchanged values do not stall every boot. */
    private suspend fun tuneRunningGuest() {
        val h = helper ?: return
        val id = vm?.id ?: return
        val rom = vm?.let { effectiveRom(it) }
        val cmds = (if (settings.lowMemory) GuestProps.RUNTIME_COMMANDS else GuestProps.FULL_RUNTIME_COMMANDS) + rom?.afterBoot.orEmpty()
        val lockKey = if (settings.disableGuestLockscreen) "lock=off-v2" else "lock=on-v2"
        // Google services off: Play Services, GSF, Play Store and companion GApps are disabled (never removed).
        val gmsEnabled = vm?.gms != false
        val verb = if (gmsEnabled) "enable" else "disable-user --user 0"
        // device_config and pm persist across boots and each pm spawns a Java process:
        // run them only when something changed instead of freezing the first 10-20s of every boot.
        val applied = File(guestDir(id), APPLIED)
        val key = (cmds.map { it.joinToString(" ") } + lockKey + "gms=$verb").joinToString("\n")
        if (runCatching { applied.readText() }.getOrNull() != key) {
            var ok = true
            for (cmd in cmds) {
                ok = runCatching { h.request("exec", id, "8000", *cmd.toTypedArray(), timeoutMs = 10_000).ok }.getOrDefault(false) && ok
            }
            val lockShell = if (settings.disableGuestLockscreen) GuestProps.LOCKSCREEN_OFF_SHELL else GuestProps.LOCKSCREEN_STABILITY_SHELL
            ok = runCatching { sh(lockShell, 20_000) }.isSuccess && ok
            ok = runCatching { toggleGmsPackages(gmsEnabled) }.isSuccess && ok
            if (ok) applied.writeText(key)
        }
        val tuned = File(guestDir(id), TUNED)
        if (runCatching { tuned.readText() }.getOrNull() != GuestProps.TUNED_VERSION) {
            val shell = if (tuned.isFile) GuestProps.TUNE_SHELL else GuestProps.FIRST_BOOT_SHELL
            if (exitOk(runCatching { sh(shell, 60_000) }.getOrDefault(""))) tuned.writeText(GuestProps.TUNED_VERSION)
        }
        val compiled = File(guestDir(id), COMPILED)
        if (!compiled.isFile) {
            compileJob?.cancel()
            compileJob = scope.launch {
                delay(120_000)
                if (exitOk(runCatching { sh(GuestProps.COMPILE, 30 * 60_000) }.getOrDefault(""))) compiled.writeText("1")
            }
        }
        val newId = vm?.spoof?.androidId
        val idApplied = File(guestDir(id), ID_APPLIED)
        if (newId != null && runCatching { idApplied.readText() }.getOrNull() != newId &&
            exitOk(runCatching { sh("settings put secure android_id ${Spoof.quote(newId)}", 10_000) }.getOrDefault(""))
        ) idApplied.writeText(newId)
        vm?.spoof?.let { p ->
            if (p.region != "Off" || p.simulateSim) {
                runCatching { sh(Spoof.liveCommands(p, host.hostSim()).joinToString("; "), 20_000) }
            } else {
                // The guest still follows the phone's time zone
                runCatching { sh(Spoof.timeZoneCommands(p).joinToString("; "), 20_000) }
            }
            startLocation(p)
        }
        vm?.let { applyNetworkTransport(it) }
        ensureGuestAdb()
        runCatching { dropImages(id) }
    }

    /**
     * The system booted from its unpacked files, so the images they came from (about 2 GB) can go.
     * The mark first: without it and without images the helper would not start the machine.
     */
    private fun dropImages(id: String) {
        val dir = guestDir(id)
        if (state.value !is VmState.Running || !File(dir, "rootless/rootfs/system/bin/init").exists()) return
        val mark = File(dir, UNPACKED)
        mark.writeText("1")
        if (!mark.isFile) return
        File(dir, "system.img").delete()
        File(dir, "vendor.img").delete()
    }

    /** Ensures guest `adbd` is enabled, authorized for VOS, and listening on [adbPort]. */
    private suspend fun ensureGuestAdb() {
        val hexPort = String.format(Locale.ROOT, "%04X", adbPort)
        val cmd = buildString {
            append("mkdir -p /data/misc/adb && chmod 755 /data/misc/adb; ")
            append("if [ -f /system/product/etc/vos_adb_keys ]; then cp -f /system/product/etc/vos_adb_keys /data/misc/adb/adb_keys && chmod 644 /data/misc/adb/adb_keys; fi; ")
            append("settings put global adb_enabled 1; ")
            append("setprop persist.adb.tcp.port $adbPort; ")
            append("setprop service.adb.tcp.port $adbPort; ")
            append("setprop sys.usb.config adb; ")
            append("if ! grep -qi ':$hexPort .* 0A ' /proc/net/tcp /proc/net/tcp6 2>/dev/null; then stop adbd; start adbd; fi")
        }
        runCatching { sh(cmd, 15_000) }
    }

    /** Runs a shell command line in the guest as root. Returns "exit=N" and the output. */
    private suspend fun sh(cmd: String, timeoutMs: Long): String {
        val h = helper ?: throw IOException("The machine is not running")
        val id = vm?.id ?: throw IOException("The machine is not running")
        val r = h.request("exec", id, timeoutMs.toString(), "sh", "-c", cmd, timeoutMs = timeoutMs + 5_000)
        if (!r.ok) throw IOException(r.payload.ifBlank { "The guest did not run the command" })
        return r.payload
    }

    private fun exitOk(out: String) = out.lineSequence().firstOrNull() == "exit=0"

    override suspend fun installApk(vmId: String, apks: List<File>): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (state.value !is VmState.Running) throw IOException("Start the machine first")
            if (apks.isEmpty()) throw IOException("No APK was given")
            for (apk in apks) {
                if (!apk.isFile) throw IOException("Missing APK: ${apk.name}")
            }
            HostApps.cpuMismatch(apks, guestAbis())?.let { throw IOException(it) }
            // The guest's /data is a folder of this app, so the APKs are staged there directly.
            val stage = File(guestDir(vmId), "rootless/data/local/tmp/vos-${System.currentTimeMillis()}")
            if (!stage.mkdirs()) throw IOException("Could not stage the APK in the machine")
            stage.setReadable(true, false)
            stage.setExecutable(true, false)
            try {
                val names = apks.mapIndexed { i, f ->
                    val n = if (i == 0) "base.apk" else "split_$i.apk"
                    f.copyTo(File(stage, n), overwrite = true).setReadable(true, false)
                    n
                }
                val g = "/data/local/tmp/${stage.name}"
                val out = if (names.size == 1) {
                    sh("pm install -r -t -S ${apks.first().length()} < $g/base.apk", 240_000)
                } else {
                    val created = sh("pm install-create -r -t", 30_000)
                    val session = Regex("""\[(\d+)]""").find(created)?.groupValues?.get(1)
                        ?: throw IOException(pmError(created))
                    for ((idx, n) in names.withIndex()) {
                        val size = apks[idx].length()
                        val w = sh("pm install-write -S $size $session $n - < $g/$n", 180_000)
                        if ("Success" !in w) {
                            runCatching { sh("pm install-abandon $session", 15_000) }
                            throw IOException(pmError(w))
                        }
                    }
                    sh("pm install-commit $session", 240_000)
                }
                if ("Success" !in out) throw IOException(pmError(out))
                "Success"
            } finally {
                stage.deleteRecursively()
            }
        }
    }

    private suspend fun guestAbis(): List<String> =
        runCatching { sh("getprop ro.product.cpu.abilist", 10_000) }.getOrDefault("").lineSequence().drop(1).firstOrNull()
            .orEmpty().trim().split(',').filter { it.isNotEmpty() }

    private fun pmError(out: String) =
        GuestAdb.extractPmError(out).ifBlank { "The package manager refused the app" }

    override suspend fun listGuestDir(vmId: String, guestDir: String): Result<List<GuestEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            if (state.value !is VmState.Running) throw IOException("Start the machine first")
            val dir = guestDir.trimEnd('/').ifEmpty { "/" }
            val out = sh(GuestAdb.listDirCommand(dir), 15_000)
            if (out.contains("NB_ERR_NODIR")) throw IOException("Directory not found: $dir")
            GuestAdb.parseStatListing(out)
        }
    }

    override suspend fun pushFile(vmId: String, hostFile: File, guestDir: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (state.value !is VmState.Running) throw IOException("Start the machine first")
            if (!hostFile.isFile) throw IOException("Source file missing: ${hostFile.name}")
            val dstDir = guestDir.trimEnd('/').ifEmpty { "/sdcard/Download" }
            val dstPath = "$dstDir/${hostFile.name}"

            if (vm?.shared == true) {
                GuestAdb.tryCopyDirectToShared(hostFile, dstDir)?.let { return@runCatching it }
            }

            val stageDir = File(guestDir(vmId), "rootless/data/local/tmp/.nb_push_${System.currentTimeMillis()}")
            if (!stageDir.mkdirs()) throw IOException("Could not stage ${hostFile.name}")
            stageDir.setReadable(true, false)
            stageDir.setExecutable(true, false)
            try {
                val stagedHost = File(stageDir, "file")
                hostFile.copyTo(stagedHost, overwrite = true).setReadable(true, false)
                val guestStage = "/data/local/tmp/${stageDir.name}/file"
                val q = GuestAdb::quote
                val cmd = "mkdir -p ${q(dstDir)} && cp -f ${q(guestStage)} ${q(dstPath)} && chmod 664 ${q(dstPath)} && " +
                    "case ${q(dstPath)} in /sdcard/*|/data/media/*|/storage/*) chown 1023:1023 ${q(dstPath)} 2>/dev/null || true ;; esac && " +
                    "echo NB_OK"
                val res = sh(cmd, 120_000)
                if (!res.contains("NB_OK")) {
                    throw IOException(pmError(res).ifBlank { "Could not write $dstPath" })
                }
                dstPath
            } finally {
                stageDir.deleteRecursively()
            }
        }
    }

    override suspend fun pullFile(vmId: String, guestFilePath: String, hostDir: File): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            if (state.value !is VmState.Running) throw IOException("Start the machine first")
            if (!hostDir.isDirectory && !hostDir.mkdirs()) {
                throw IOException("Cannot access ${hostDir.path} (grant storage permission)")
            }
            val name = guestFilePath.substringAfterLast('/').ifBlank { "file" }
            val dst = File(hostDir, name)

            if (vm?.shared == true) {
                GuestAdb.tryCopyDirectFromShared(guestFilePath, dst)?.let { return@runCatching it }
            }

            val stageDir = File(guestDir(vmId), "rootless/data/local/tmp/.nb_pull_${System.currentTimeMillis()}")
            if (!stageDir.mkdirs()) throw IOException("Could not stage $name")
            stageDir.setReadable(true, false)
            stageDir.setExecutable(true, false)
            try {
                val stagedHost = File(stageDir, "file")
                val guestStage = "/data/local/tmp/${stageDir.name}/file"
                val q = GuestAdb::quote
                val res = sh("cp -f ${q(guestFilePath)} ${q(guestStage)} && chmod 644 ${q(guestStage)} && echo NB_OK", 120_000)
                if (!res.contains("NB_OK") || !stagedHost.isFile) {
                    throw IOException(pmError(res).ifBlank { "Could not read $guestFilePath" })
                }
                stagedHost.copyTo(dst, overwrite = true)
                dst
            } finally {
                stageDir.deleteRecursively()
            }
        }
    }

    override suspend fun applySpoof(vmId: String, spoof: SpoofProfile): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val v = vm ?: throw IOException("The machine is not running")
            vm = v.copy(spoof = spoof)
            // Device identity and the rest apply from the next start.
            val rom = effectiveRom(v)
            val vkHwui = gpuInUse && settings.skiaVulkan
            val sim = host.hostSim()
            GuestProps.writeOverlay(
                guestDir(vmId), rom, settings.lowMemory, vm!!, context.applicationInfo.nativeLibraryDir,
                context.assets, vkHwui, sim, adbPort = adbPort, adbPublicKeyLine = adbKeyLine,
                cameras = GuestCamera.describe(context, vm!!.hardware),
                vectorDir = if (settings.enableVector && vm!!.xposed) VectorStore.cachedDir(context) else null,
                disableLockscreen = settings.disableGuestLockscreen,
            )
            hwBridge?.updateConfig(vm!!)
            if (state.value !is VmState.Running) return@runCatching
            val out = sh(Spoof.liveCommands(spoof, sim).joinToString("; "), 20_000)
            val newId = spoof.androidId
            val idApplied = File(guestDir(vmId), ID_APPLIED)
            if (newId != null && runCatching { idApplied.readText() }.getOrNull() != newId) {
                if (exitOk(runCatching { sh("settings put secure android_id ${Spoof.quote(newId)}", 10_000) }.getOrDefault(""))) {
                    idApplied.writeText(newId)
                }
            }
            startLocation(spoof)
            if (!exitOk(out)) {
                throw IOException(out.lineSequence().drop(1).lastOrNull { it.isNotBlank() } ?: "The guest refused the region settings")
            }
        }
    }

    /** Takes a screenshot from inside the guest session (needed when GPU layers aren't copied by PixelCopy). */
    override suspend fun screenshot(vmId: String): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val name = "data/local/tmp/vos-frame.png"
            val f = File(guestDir(vmId), "rootless/$name")
            f.delete()
            // Run through init so screencap inherits the guest session's display & libraries.
            val out = sh(
                "setprop ctl.start vos-frame; i=0; while [ \$i -lt 60 ]; do sleep 0.1; i=\$((i+1)); " +
                    "[ -s /$name ] && [ \"\$(getprop init.svc.vos-frame)\" = stopped ] && exit 0; done; exit 1",
                10_000,
            )
            if (!exitOk(out)) throw IOException("No screenshot: ${out.take(200)}")
            f
        }
    }

    override suspend fun moveLocation(vmId: String, lat: Double, lng: Double): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val v = vm ?: throw IOException("The machine is not running")
            val moved = v.copy(spoof = v.spoof.movedTo(lat, lng))
            vm = moved
            hwBridge?.moveLocation(moved)
            Unit
        }
    }

    /** Enables or disables installed Google Services / GApps packages (and force-stops them when disabling). */
    private suspend fun toggleGmsPackages(enabled: Boolean) {
        val verb = if (enabled) "enable" else "disable-user --user 0"
        val listFlag = if (enabled) "-d" else "-e"
        val stopSuffix = if (enabled) "" else " && am force-stop %s >/dev/null 2>&1"
        val cmds = GuestProps.GMS_PACKAGES.joinToString("; ") { p ->
            val stop = if (stopSuffix.isEmpty()) "" else String.format(Locale.ROOT, stopSuffix, p)
            "echo \"${'$'}pkgs\" | grep -qx package:$p && { pm $verb $p >/dev/null 2>&1$stop; }"
        }
        sh("pkgs=\"${'$'}(pm list packages $listFlag)\"; $cmds; true", 30_000)
    }

    override suspend fun applyGms(vmId: String, enabled: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val v = vm ?: throw IOException("The machine is not running")
            vm = v.copy(gms = enabled)
            if (state.value !is VmState.Running) return@runCatching
            toggleGmsPackages(enabled)
            // Keep vos.applied cache aligned so the next boot does not re-enable/disable unnecessarily.
            val rom = effectiveRom(v)
            val cmds = (if (settings.lowMemory) GuestProps.RUNTIME_COMMANDS else GuestProps.FULL_RUNTIME_COMMANDS) + rom.afterBoot
            val lockKey = if (settings.disableGuestLockscreen) "lock=off-v2" else "lock=on-v2"
            val verb = if (enabled) "enable" else "disable-user --user 0"
            File(guestDir(vmId), APPLIED).writeText((cmds.map { it.joinToString(" ") } + lockKey + "gms=$verb").joinToString("\n"))
        }
    }

    override suspend fun clearGmsData(vmId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (state.value !is VmState.Running) throw IOException("Start the machine first")
            val pkgs = listOf(
                "com.google.android.gms",
                "com.google.android.gsf",
                "com.google.android.gsf.login",
                "com.android.vending",
            )
            val cmds = pkgs.joinToString("; ") { p ->
                "pm path $p >/dev/null 2>&1 && { am force-stop $p >/dev/null 2>&1; pm clear $p >/dev/null 2>&1; }"
            }
            sh("$cmds; true", 30_000)
            Unit
        }
    }

    override suspend fun touchFingerprint(vmId: String, fingerId: Int, match: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val bridge = hwBridge ?: throw IOException("Guest bridge is not running")
            if (!bridge.pushFingerprintTouch(fingerId, match)) {
                throw IOException("Virtual fingerprint sensor is not connected")
            }
            Unit
        }
    }

    override suspend fun applyHardware(vmId: String, hardware: HardwareProfile): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val v = vm ?: throw IOException("The machine is not running")
            val updated = v.copy(hardware = hardware)
            vm = updated
            val rom = effectiveRom(updated)
            val vkHwui = gpuInUse && settings.skiaVulkan
            val sim = host.hostSim()
            GuestProps.writeOverlay(
                guestDir(vmId), rom, settings.lowMemory, updated, context.applicationInfo.nativeLibraryDir,
                context.assets, vkHwui, sim, adbPort = adbPort, adbPublicKeyLine = adbKeyLine,
                cameras = GuestCamera.describe(context, updated.hardware),
                vectorDir = if (settings.enableVector && updated.xposed) VectorStore.cachedDir(context) else null,
                disableLockscreen = settings.disableGuestLockscreen,
            )
            hwBridge?.updateConfig(updated)
            if (state.value is VmState.Running) {
                startLocation(updated.spoof)
                applyNetworkTransport(updated)
            }
        }
    }

    /**
     * Switches guest network transport between Ethernet (eth0), Wi-Fi (wlan0), and Mobile Data (radio0).
     * When `explicitSwitch` is false (triggered by host Wi-Fi change), guest Wi-Fi is only connected or
     * updated if Wi-Fi is already enabled inside the guest system; otherwise mobile data stays active.
     */
    private suspend fun applyNetworkTransport(v: VmConfig, explicitSwitch: Boolean = true) {
        if (!settings.guestInternet) {
            runCatching { sh("service call ethernet 13 i32 0; cmd wifi set-wifi-enabled disabled; cmd phone data disable", 10_000) }
            return
        }
        val sdk = effectiveRom(v).sdk
        // On Android 10 (API 29) there is no AIDL wifi supplicant HAL yet; only Ethernet/RIL run.
        if (sdk < 33) return
        val hw = v.hardware
        if (hw.ethernetEnabled) {
            if (explicitSwitch) {
                runCatching { sh("cmd wifi set-verbose-logging disabled; service call ethernet 13 i32 1; cmd wifi set-wifi-enabled disabled; cmd phone data enable", 15_000) }
            }
            return
        }
        if (hw.wifiMode == "off") {
            if (explicitSwitch) {
                runCatching { sh("cmd wifi set-verbose-logging disabled; service call ethernet 13 i32 0; cmd wifi set-wifi-enabled disabled; cmd phone data enable", 15_000) }
            }
            return
        }
        if (!explicitSwitch && hw.wifiMode != "host_mirror") return

        if (!explicitSwitch) {
            val status = runCatching { sh("cmd wifi status", 5_000) }.getOrDefault("")
            if ("Wifi is enabled" !in status) {
                // Guest user turned Wi-Fi off: keep Wi-Fi off and ensure mobile data stays enabled.
                runCatching { sh("cmd phone data enable", 8_000) }
                return
            }
        } else {
            runCatching { sh("cmd wifi set-verbose-logging disabled; service call ethernet 13 i32 0; cmd phone data enable; cmd wifi set-wifi-enabled enabled; sleep 1", 12_000) }
        }

        val snap = hwBridge?.syncWifiNow()
        val targetSsid = when {
            hw.wifiMode == "simulated" -> hw.wifiSsid.takeIf { it.isNotBlank() }
            snap?.connected == true -> snap.activeSsid?.takeIf { it.isNotBlank() }
            else -> null
        }

        val forgetCmd = "for n in \$(cmd wifi list-networks 2>/dev/null | awk 'NR>1{print \$1}'); do cmd wifi forget-network \"\$n\"; done"
        val wifiCmd = if (targetSsid != null) {
            val safe = targetSsid.replace("\r", "").replace("\n", "").replace("\u0000", "")
            val quoted = "'" + safe.replace("'", "'\"'\"'") + "'"
            "cmd wifi start-scan; sleep 1; cmd wifi connect-network $quoted open"
        } else {
            // Host is not connected to Wi-Fi: forget saved Wi-Fi configs so guest falls back to mobile data
            // while still exposing live host Wi-Fi scan results when guest Wi-Fi is enabled.
            "$forgetCmd; cmd wifi start-scan; cmd phone data enable"
        }
        runCatching { sh(wifiCmd, 15_000) }
    }

    private var locationJob: Job? = null
    private var batteryJob: Job? = null
    private var wifiSyncJob: Job? = null

    /** Mirrors the host battery's level, temperature, and charging flags into the guest. */
    private fun startBatterySync() {
        batteryJob?.cancel()
        batteryJob = scope.launch {
            var prev: HostInfo.BatterySnapshot? = null
            while (isActive && state.value is VmState.Running) {
                val b = host.battery()
                if (b != null && b != prev) {
                    val cmd = listOf(
                        "cmd battery set present 1",
                        "cmd battery set level ${b.level}",
                        "cmd battery set temp ${b.tempDeciC}",
                        "cmd battery set ac ${if (b.ac) 1 else 0}",
                        "cmd battery set usb ${if (b.usb) 1 else 0}",
                        "cmd battery set wireless ${if (b.wireless) 1 else 0}",
                        "cmd battery set status ${b.status}",
                    ).joinToString(" && ")
                    if (runCatching { sh(cmd, 10_000) }.isSuccess) prev = b
                }
                delay(15_000)
            }
        }
    }

    /** Runs [sh] safely inside coroutines without swallowing [CancellationException]. */
    private suspend fun shSafe(cmd: String, timeoutMs: Long): String? = try {
        sh(cmd, timeoutMs)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    /**
     * Location through Android's native vos-gnss AIDL HAL when available, with mock-provider
     * fallback ("cmd location") only if no native GNSS HAL exists in the image.
     */
    private fun startLocation(p: SpoofProfile) {
        locationJob?.cancel()
        val v = vm ?: return
        val sdk = effectiveRom(v).sdk
        val hw = v.hardware
        if (sdk < 31) {
            // Android 10 (API 29) has no AIDL IGnss HAL or `cmd location providers add-test-provider`.
            // Route location updates through VosBridge's mock-location receiver.
            val clearCmd = "am broadcast -n io.greycode.vos.guestbridge/.VosMockLocationReceiver -a io.greycode.vos.guestbridge.CLEAR_MOCK_LOCATION"
            if (hw.locationMode == "off") {
                locationJob = scope.launch { shSafe(clearCmd, 10_000) }
                return
            }
            locationJob = scope.launch {
                shSafe("appops set io.greycode.vos.guestbridge android:mock_location allow; settings put secure location_mode 3", 12_000)
                while (isActive && state.value is VmState.Running) {
                    val curVm = vm ?: v
                    val coords = hwBridge?.currentLocationCoords()
                        ?: (curVm.spoof.lat?.let { lat -> curVm.spoof.lng?.let { lng -> lat to lng } })
                    if (coords != null) {
                        val cmd = String.format(
                            Locale.ROOT,
                            "am broadcast -n io.greycode.vos.guestbridge/.VosMockLocationReceiver " +
                                "-a io.greycode.vos.guestbridge.SET_MOCK_LOCATION " +
                                "--es lat %.6f --es lng %.6f --ef acc 5.0",
                            coords.first, coords.second,
                        )
                        shSafe(cmd, 10_000)
                    }
                    for (i in 1..4) {
                        delay(1_000)
                        val now = vm?.spoof
                        if (now?.lat != curVm.spoof.lat || now?.lng != curVm.spoof.lng) break
                    }
                }
            }
            return
        }
        val providers = listOf("gps", "network")
        val removeMockCmd = providers.joinToString("; ") { "nb-runas 2000 cmd location providers remove-test-provider $it 2>/dev/null" }
        if (hw.locationMode == "off") {
            locationJob = scope.launch {
                shSafe(removeMockCmd, 15_000)
            }
            return
        }
        locationJob = scope.launch {
            val checkCmd = "[ \"\$(getprop init.svc.vos-gnss)\" = \"running\" ] || " +
                "service check android.hardware.gnss.IGnss/default 2>/dev/null | grep -q 'found'; echo \"RC=\$?\""
            var checkOut = shSafe(checkCmd, 12_000)
            if (checkOut == null || !checkOut.contains("RC=0")) {
                delay(400)
                ensureActive()
                checkOut = shSafe(checkCmd, 12_000)
            }
            ensureActive()
            // Never install mock test-providers if exec failed (checkOut == null) or native GNSS is present;
            // adding a test-provider overrides hardware IGnss and stops LocationManager from polling HwBridgeServer.
            val hasNativeGnss = checkOut == null || checkOut.contains("RC=0")
            if (hasNativeGnss) {
                shSafe("$removeMockCmd; cmd location set-location-enabled true", 15_000)
                return@launch
            }
            val setup = listOf("appops set com.android.shell android:mock_location allow", "cmd location set-location-enabled true") +
                providers.flatMap {
                    listOf(
                        "nb-runas 2000 cmd location providers add-test-provider $it",
                        "nb-runas 2000 cmd location providers set-test-provider-enabled $it true",
                    )
                }
            shSafe(setup.joinToString("; "), 20_000)
            while (isActive && state.value is VmState.Running) {
                val curVm = vm ?: v
                val coords = hwBridge?.currentLocationCoords()
                    ?: (curVm.spoof.lat?.let { lat -> curVm.spoof.lng?.let { lng -> lat to lng } })
                if (coords != null) {
                    val at = String.format(Locale.ROOT, "%.6f,%.6f", coords.first, coords.second)
                    val update = providers.joinToString("; ") {
                        "nb-runas 2000 cmd location providers set-test-provider-location $it --location $at --accuracy 5"
                    }
                    shSafe(update, 10_000)
                }
                // Sooner when the pin moves (joystick), otherwise every 4 seconds.
                for (i in 1..4) {
                    delay(1_000)
                    val now = vm?.spoof
                    if (now?.lat != curVm.spoof.lat || now?.lng != curVm.spoof.lng) break
                }
            }
        }
    }

    private var paused = false

    /** Battery preset: freeze the guest while its screen is minimized (CPU and battery, not RAM). */
    override fun setVisible(vmId: String, visible: Boolean) {
        val v = vm ?: return
        if (v.preset != "battery" || state.value !is VmState.Running) return
        val h = helper ?: return
        if (!visible && !paused) {
            paused = true
            scope.launch { h.request("pause", vmId) }
        } else if (visible && paused) {
            paused = false
            scope.launch { h.request("resume", vmId) }
        }
    }

    /** While booting: shows the guest's kernel log and stops a crash loop instead of spinning forever. */
    private suspend fun watchBoot(vm: VmConfig, from: Int, limitS: Int) {
        val started = System.currentTimeMillis()
        val kmsg = File(guestDir(vm.id), "rootless/rootfs/dev/kmsg")
        var shown = 0
        var lastSize = -1L
        var lastChange = started
        var lastKmsgCheck = 0L
        while (scope.isActive && from == attempt.get() && state.value is VmState.Booting) {
            delay(if (bootHasFrame) 1500L else 500L)
            // Attach display as soon as vine_wl publishes vinefb so the guest's original boot animation shows live.
            if (display == 0L) openDisplay()
            if (!bootHasFrame && display != 0L && VineRuntime.isLoaded) {
                val info = runCatching { VineRuntime.displayInfo(display) }.getOrNull()
                if (info != null && ((info.size >= 5 && info[4] > 0L) || (info.size >= 6 && info[5] > 0L))) {
                    bootHasFrame = true
                    val cur = state.value as? VmState.Booting
                    if (cur != null) state.value = cur.copy(hasFrame = true)
                }
            }
            val now = System.currentTimeMillis()
            if (now - lastKmsgCheck < 2000L) continue
            lastKmsgCheck = now
            val size = kmsg.length()
            if (size != lastSize) {
                lastSize = size
                lastChange = now
            } else if (now - lastChange > 5 * 60_000) {
                return failAttempt(from, "The guest stopped making progress (no new boot messages for 5 minutes)")
            }
            val lines = BootLogs.tail(kmsg, 400)
            val zygoteStarts = lines.count { "starting service 'zygote'" in it }
            val fresh = lines.takeLast(6).filter { it.isNotBlank() }
            if (fresh.isNotEmpty() && lines.size != shown) {
                shown = lines.size
                val elapsed = (now - started) / 1000f
                fresh.takeLast(2).forEach { line(it.substringAfter("> ").take(160), (0.5f + elapsed / 600f).coerceAtMost(0.95f)) }
            }
            if (zygoteStarts >= 8) return failAttempt(from, "The guest keeps restarting (zygote crashed $zygoteStarts times)")
            if (now - started > limitS * 1000L) {
                return failAttempt(from, "The guest did not finish booting in ${limitS / 60} minutes")
            }
        }
    }

    private suspend fun fail(message: String) {
        if (state.value is VmState.Failed) return
        val v = vm
        line("[vos] $message", 1f)
        var dir: String? = null
        if (v != null && settings.saveBootLogs) {
            line("[vos] saving logs…", 1f)
            dir = collectLogs(v, message)
            line(if (dir != null) "[vos] logs saved to $dir" else "[vos] could not save logs", 1f)
        }
        state.value = VmState.Failed(message, dir, synchronized(log) { log.toList() })
        compileJob?.cancel()
        wifiSyncJob?.cancel()
        hwBridge?.stop()
        hwBridge = null
        runCatching { helper?.request("kill", v?.id.orEmpty(), timeoutMs = 10_000) }
        closeDisplay()
    }

    private suspend fun collectLogs(v: VmConfig, message: String): String? {
        val h = helper
        val guest = guestDir(v.id)
        val texts = LinkedHashMap<String, String>()
        texts["summary.txt"] = buildString {
            appendLine("VOS ${context.packageManager.getPackageInfo(context.packageName, 0).versionName}")
            appendLine("Machine: ${v.name} (${v.id}) · ${v.romId} · ${v.preset} (${v.effectiveCores(host.cpuCores)}c ${v.effectiveRamGb(host.ramGb)}GB) · ${v.res}")
            appendLine("Phone: ${host.deviceName} · ${host.osVersion} · ${host.socName} · ${host.gpu}")
            appendLine("Android: ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}) · ${host.oem}")
            appendLine("GPU acceleration: ${settings.gpuAcceleration} · used: $gpuInUse · Vulkan 1.1: ${host.hasVulkan11} · software rendering safe: ${host.softwareRenderingSafe}")
            appendLine("Failure: $message")
        }
        if (h != null) {
            runCatching { h.request("diag", v.id, timeoutMs = 15_000) }.getOrNull()?.let { texts["diag.txt"] = it.payload }
            // The guest's own logcat explains crashes; it works as long as the guest's logd is up.
            runCatching { h.request("exec", v.id, "15000", "logcat", "-d", "-b", "all", timeoutMs = 20_000) }.getOrNull()
                ?.let { texts["guest-logcat.txt"] = it.payload }
            texts["engine-stderr.txt"] = h.stderrTail()
        }
        texts["vos-boot.txt"] = synchronized(log) { log.joinToString("\n") }
        return BootLogs.save(
            context, v.name, texts,
            mapOf(
                "engine-logs" to File(guest, "rootless/logs"),
                "kmsg.txt" to File(guest, "rootless/rootfs/dev/kmsg"),
                "tombstones" to File(guest, "rootless/data/tombstones"),
                "anr" to File(guest, "rootless/data/anr"),
            ),
        )
    }

    private fun openDisplay() {
        val v = vm ?: return
        val s = surface ?: return
        if (!VineRuntime.isLoaded) return
        val fb = File(guestDir(v.id), "shared/vinefb")
        if (!fb.exists()) return
        if (display == 0L) {
            display = VineRuntime.openDisplay(fb.path)
            if (display == 0L) return
            VineRuntime.setDisplayFrameRate(display, v.effectiveRefreshHz(host.maxRefreshHz))
        }
        VineRuntime.attachSurface(display, s)
        VineRuntime.startRendering(display)
    }

    private fun closeDisplay() {
        if (display != 0L) {
            runCatching { VineRuntime.stopRendering(display) }
            runCatching { VineRuntime.closeDisplay(display) }
            display = 0L
        }
    }

    override fun attachSurface(vmId: String, surface: Surface?, width: Int, height: Int) {
        this.surface = surface
        viewW = width
        viewH = height
        if (surface == null) {
            if (display != 0L) runCatching { VineRuntime.detachSurface(display) }
        } else openDisplay()
    }

    override fun sendInput(vmId: String, ev: MotionEvent) {
        val h = helper ?: return
        if (viewW <= 0 || viewH <= 0) return
        val masked = ev.actionMasked
        val sb = StringBuilder("touch ").append(masked).append(' ').append(ev.actionIndex).append(' ').append(ev.pointerCount)
        for (i in 0 until ev.pointerCount) {
            sb.append(' ').append(ev.getPointerId(i)).append(' ')
            sb.append(String.format(Locale.ROOT, "%.4f %.4f", (ev.getX(i) / viewW).coerceIn(0f, 1f), (ev.getY(i) / viewH).coerceIn(0f, 1f)))
        }
        h.send("agent_send", vmId, sb.toString())
    }

    override fun sendKey(vmId: String, keycode: Int) {
        val h = helper ?: return
        h.send("agent_send", vmId, "key $keycode 1")
        h.send("agent_send", vmId, "key $keycode 0")
    }

    override fun sendKeyEvent(vmId: String, keycode: Int, down: Boolean) {
        val h = helper ?: return
        h.send("agent_send", vmId, "key $keycode ${if (down) 1 else 0}")
    }

    override suspend fun restart(vmId: String) {
        val current = attempt.get()
        handleGuestReboot(current, "Restarting machine")
    }

    override suspend fun stop(vmId: String) {
        attempt.incrementAndGet()
        fallbackJob?.cancelAndJoin()
        watchdog?.cancel()
        compileJob?.cancel()
        locationJob?.cancel()
        batteryJob?.cancel()
        wifiSyncJob?.cancel()
        hwBridge?.stop()
        hwBridge = null
        // Powered off while still starting (a stuck boot): keep the logs that show where it hung.
        val v = vm
        if (v != null && state.value is VmState.Booting && settings.saveBootLogs) {
            runCatching { collectLogs(v, "Powered off while starting") }
        }
        closeDisplay()
        shutdownHelper(vmId)
        if (state.value !is VmState.Failed) state.value = VmState.Stopped
    }

    override fun state(vmId: String): StateFlow<VmState> = state

    override suspend fun pushClipboard(vmId: String, text: String): Result<Unit> = runCatching {
        hwBridge?.pushClipboardToGuest(text)
    }

    override fun clipboardEvents(): Flow<String> = _clipboardEvents

    override fun guestPackageRemovedEvents(): Flow<Pair<String, String>> = _pkgRemovedEvents

    override suspend fun listGuestApps(vmId: String): Result<List<GuestApp>> = withContext(Dispatchers.IO) {
        val bridge = hwBridge
        if (bridge != null && bridge.hasAppBridge()) {
            val res = bridge.listGuestApps()
            if (res.isSuccess) return@withContext res
        }
        GuestAdb.listLauncherApps(context, adbPort)
    }

    override suspend fun getGuestAppIcon(vmId: String, pkg: String, outFile: File): Result<File> = withContext(Dispatchers.IO) {
        val bridge = hwBridge ?: return@withContext Result.failure(IOException("Guest bridge is not running"))
        bridge.fetchGuestAppIcon(pkg).mapCatching { png ->
            outFile.parentFile?.mkdirs()
            outFile.writeBytes(png)
            outFile
        }
    }

    override suspend fun launchGuestApp(vmId: String, pkg: String): Result<Unit> = withContext(Dispatchers.IO) {
        val bridge = hwBridge
        if (bridge != null && bridge.hasAppBridge()) {
            val res = bridge.launchGuestApp(pkg)
            if (res.isSuccess) return@withContext res
        }
        GuestAdb.launchApp(context, pkg, adbPort)
    }

    /** Reads the unsigned 32-bit guest frame counter directly from the vinefb header (works even with no surface attached). */
    private fun readVineFbFrameCount(fb: File, buf: ByteArray): Long {
        if (!fb.isFile) return -1L
        return runCatching {
            RandomAccessFile(fb, "r").use { raf ->
                if (raf.read(buf, 0, 40) < 40) return -1L
            }
            val bb = ByteBuffer.wrap(buf, 0, 40).order(ByteOrder.LITTLE_ENDIAN)
            if (bb.getInt(0) != 0x31424656 || bb.getInt(4) != 1) return -1L
            bb.getInt(36).toLong() and 0xFFFF_FFFFL
        }.getOrDefault(-1L)
    }

    override fun health(vmId: String): Flow<Health> = flow {
        var prevTicks = emptyMap<Int, Long>()
        var prevNet = 0L to 0L
        var prevFrames = -1L
        var prevAtMs = 0L
        var cachedSoc = 0
        var lastSocAtMs = 0L
        val fbFile = File(guestDir(vmId), "shared/vinefb")
        val fbHeader = ByteArray(40)
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        while (true) {
            val nowMs = android.os.SystemClock.elapsedRealtime()
            val pids = ProcUtil.descendants(android.os.Process.myPid()) + android.os.Process.myPid()
            val ram = ProcUtil.pssBytes(pids)
            val curTicks = ProcUtil.ticksByPid(pids)
            val elapsed = if (prevAtMs == 0L) 0L else nowMs - prevAtMs
            val cpuPct = if (elapsed in 1..15_000L && prevTicks.isNotEmpty()) {
                io.greycode.vos.host.Telemetry.cpuLoadPercent(prevTicks, curTicks, elapsed, cores)
            } else -1f
            // Real internal FPS: VineRuntime.displayInfo ({open, rendering, w, h, guest_frames, frames_drawn})
            // with direct vinefb header fallback so Live FPS works even when minimized or switching VMs.
            val displayFrames = if (display != 0L && VineRuntime.isLoaded) {
                runCatching {
                    val info = VineRuntime.displayInfo(display)
                    when {
                        info.size >= 5 && info[4] > 0L -> info[4] and 0xFFFF_FFFFL
                        info.size >= 6 && info[5] > 0L -> info[5]
                        else -> -1L
                    }
                }.getOrDefault(-1L)
            } else -1L
            val curFrames = if (displayFrames >= 0L) displayFrames else readVineFbFrameCount(fbFile, fbHeader)
            val fps = if (elapsed in 1..15_000L && curFrames >= 0L && prevFrames >= 0L) {
                val delta = if (curFrames >= prevFrames) curFrames - prevFrames
                else ((curFrames + 0x1_0000_0000L) - prevFrames)
                ((delta * 1000L) / elapsed).toInt().coerceIn(0, 240)
            } else -1
            val curNet = host.uidNetBytes()
            val downBps = if (elapsed in 1..15_000L && curNet.first >= prevNet.first) {
                ((curNet.first - prevNet.first) * 1000L) / elapsed
            } else 0L
            val upBps = if (elapsed in 1..15_000L && curNet.second >= prevNet.second) {
                ((curNet.second - prevNet.second) * 1000L) / elapsed
            } else 0L
            if (lastSocAtMs == 0L || nowMs - lastSocAtMs >= 5_000L) {
                cachedSoc = host.socTempC()
                lastSocAtMs = nowMs
            }
            val batTemp = host.tempC()
            val watts = host.powerWatts()
            prevTicks = curTicks
            prevNet = curNet
            prevFrames = curFrames
            prevAtMs = nowMs
            emit(
                Health(
                    fps = fps,
                    tempC = batTemp,
                    ramBytes = ram,
                    throttled = batTemp >= 42,
                    cpuPct = cpuPct,
                    socTempC = cachedSoc,
                    watts = watts,
                    downBps = downBps,
                    upBps = upBps,
                )
            )
            delay(1000)
        }
    }

    override suspend fun reconnect(vm: VmConfig) = state.value is VmState.Running

    private fun nativeLib(name: String) = File(context.applicationInfo.nativeLibraryDir, name).path

    companion object {
        /** In a machine's guest folder once its images are deleted; the helper (rootless_prep.cpp) looks for it too. */
        private const val UNPACKED = "vos.unpacked"
        private const val APPLIED = "vos.applied"
        private const val TUNED = "vos.tuned"
        private const val COMPILED = "vos.compiled"
        private const val ID_APPLIED = "vos.id"
        val KEYS = intArrayOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_APP_SWITCH)
    }
}
