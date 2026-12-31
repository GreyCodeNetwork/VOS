package io.greycode.vos.engine

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.view.MotionEvent
import android.view.Surface
import androidx.core.content.ContextCompat
import io.greycode.vos.adb.GuestEntry
import io.greycode.vos.service.Heartbeat
import io.greycode.vos.service.VmProtocol
import io.greycode.vos.service.VmService
import io.greycode.vos.settings.AppSettings
import io.greycode.vos.vm.Catalog
import io.greycode.vos.vm.GuestApp
import io.greycode.vos.vm.Health
import io.greycode.vos.vm.VmConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Thrown when every machine slot is busy. */
class NoFreeSlotException : IllegalStateException("All machine slots are in use")


/** Which VmService slot (process) each running machine uses. UI process only. */
class SlotRegistry(context: Context) {
    private val prefs = context.getSharedPreferences("slots", Context.MODE_PRIVATE)

    fun slotOf(vmId: String): Int? = prefs.getInt(vmId, 0).takeIf { it > 0 }

    fun assign(vmId: String): Int {
        slotOf(vmId)?.let { return it }
        val used = prefs.all.values.filterIsInstance<Int>().toSet()
        val free = (1..VmService.SLOTS).firstOrNull { it !in used } ?: throw NoFreeSlotException()
        prefs.edit().putInt(vmId, free).apply()
        return free
    }

    fun release(vmId: String) = prefs.edit().remove(vmId).apply()
}

/**
 * The engine the UI uses. Each machine runs in its own VmService process; this class starts,
 * binds and stops those services, and turns lost connections into [VmState.Killed].
 */
class ServiceEngine(private val context: Context, private val settings: () -> AppSettings) : VmEngine {
    private val json = Json { encodeDefaults = true }
    /** vmId → engine mode, for machines started from this process. */
    private val modes = ConcurrentHashMap<String, String>()
    private val slots = SlotRegistry(context)
    private val states = ConcurrentHashMap<String, MutableStateFlow<VmState>>()
    private val healths = ConcurrentHashMap<String, MutableSharedFlow<Health>>()
    private val guestClipboard = MutableSharedFlow<String>(extraBufferCapacity = 8)
    private val guestPkgRemoved = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 8)
    private val links = ConcurrentHashMap<String, Link>()
    private val pendingSurface = ConcurrentHashMap<String, android.os.Bundle>()
    private val calls = ConcurrentHashMap<Int, kotlinx.coroutines.CompletableDeferred<Result<String>>>()
    private val nextCall = java.util.concurrent.atomic.AtomicInteger(1)

    /** Runs [op] in the machine's process and waits for its answer. */
    private suspend fun request(vmId: String, op: String, timeoutMs: Long, fill: android.os.Bundle.() -> Unit): Result<String> {
        val l = links[vmId] ?: return Result.failure(IllegalStateException("Start the machine first"))
        val id = nextCall.getAndIncrement()
        val d = kotlinx.coroutines.CompletableDeferred<Result<String>>()
        calls[id] = d
        val data = android.os.Bundle().apply { putInt("call", id); putString("op", op); fill() }
        if (!l.call(data)) {
            calls.remove(id)
            return Result.failure(IllegalStateException("Start the machine first"))
        }
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { d.await() }
            ?: Result.failure<String>(java.io.IOException("The machine did not answer in time")).also { calls.remove(id) }
    }

    private fun stateFlow(id: String) = states.getOrPut(id) { MutableStateFlow(VmState.Stopped) }
    private fun healthFlow(id: String) = healths.getOrPut(id) { MutableSharedFlow(replay = 1, extraBufferCapacity = 4) }

    /** A binding to one machine's service. */
    private inner class Link(val vmId: String) : ServiceConnection {
        var remote: Messenger? = null
        var userStopped = false

        @SuppressLint("HandlerLeak")
        val inbox = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                when (msg.what) {
                    VmProtocol.MSG_STATE -> stateFlow(vmId).value = VmProtocol.bundleToState(msg.data)
                    VmProtocol.MSG_HEALTH -> healthFlow(vmId).tryEmit(VmProtocol.bundleToHealth(msg.data))
                    VmProtocol.MSG_RESULT -> {
                        val d = msg.data
                        calls.remove(d.getInt("call"))?.complete(
                            if (d.getBoolean("ok")) Result.success(d.getString("text").orEmpty())
                            else Result.failure(java.io.IOException(d.getString("text").orEmpty().ifBlank { "The machine did not answer" })),
                        )
                    }
                    VmProtocol.MSG_CLIPBOARD -> msg.data.getString("text")?.let { guestClipboard.tryEmit(it) }
                    VmProtocol.MSG_PKG_REMOVED -> {
                        val removedVm = msg.data.getString("vmId") ?: vmId
                        val pkg = msg.data.getString("pkg")
                        if (!pkg.isNullOrBlank()) guestPkgRemoved.tryEmit(removedVm to pkg)
                    }
                }
            }
        })

        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            remote = Messenger(service)
            send(VmProtocol.MSG_REGISTER)
            // A display that was attached before the service answered.
            pendingSurface.remove(vmId)?.let { post(VmProtocol.MSG_SURFACE, it) }
        }

        fun post(what: Int, data: android.os.Bundle?, arg1: Int = 0, arg2: Int = 0) {
            val r = remote
            if (r == null) {
                if (what == VmProtocol.MSG_SURFACE && data != null) pendingSurface[vmId] = data
                return
            }
            try {
                r.send(Message.obtain(null, what).apply { this.data = data; this.arg1 = arg1; this.arg2 = arg2 })
            } catch (_: RemoteException) {
            }
        }

        /** The machine's process died: stopped by us, or killed by the system. */
        override fun onServiceDisconnected(name: ComponentName?) {
            remote = null
            val hb = Heartbeat.read(context, vmId)
            val current = stateFlow(vmId).value
            stateFlow(vmId).value = when {
                current is VmState.Failed -> current // keep the reason and the log path on screen
                userStopped || hb == null || hb.stopped -> VmState.Stopped
                else -> VmState.Killed(hb.timeMs)
            }
            unlink(vmId)
        }

        /** Sends a request whose answer comes back as MSG_RESULT. */
        fun call(data: android.os.Bundle): Boolean {
            val r = remote ?: return false
            return try {
                r.send(Message.obtain(null, VmProtocol.MSG_CALL).apply { this.data = data; replyTo = inbox })
                true
            } catch (_: RemoteException) {
                false
            }
        }

        fun send(what: Int) {
            try {
                remote?.send(Message.obtain(null, what).apply { replyTo = inbox })
            } catch (_: RemoteException) {
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())

    private fun link(vmId: String, slot: Int) {
        if (links.containsKey(vmId)) return
        val l = Link(vmId)
        links[vmId] = l
        // No BIND_AUTO_CREATE: we only attach to a service that was started (and is still alive).
        context.bindService(Intent(context, VmService.classFor(slot)), l, 0)
        watch(l)
    }

    /** Until the service answers, keep checking its heartbeat: a dead process never connects. */
    private fun watch(l: Link) {
        main.postDelayed({
            if (links[l.vmId] !== l || l.remote != null) return@postDelayed
            val hb = Heartbeat.read(context, l.vmId)
            when {
                hb == null || hb.stopped -> { stateFlow(l.vmId).value = VmState.Stopped; unlink(l.vmId) }
                !hb.fresh() -> { stateFlow(l.vmId).value = VmState.Killed(hb.timeMs); unlink(l.vmId) }
                else -> watch(l)
            }
        }, Heartbeat.INTERVAL_MS)
    }

    private fun unlink(vmId: String) {
        val l = links.remove(vmId) ?: return
        l.send(VmProtocol.MSG_UNREGISTER)
        runCatching { context.unbindService(l) }
        slots.release(vmId)
    }

    override suspend fun prepare(vm: VmConfig, onProgress: (Float, String) -> Unit) {
        // Phase 3: rootfs extraction happens in the machine's process.
        onProgress(1f, "Ready")
    }

    override suspend fun start(vm: VmConfig, surface: Surface?) {
        val st = stateFlow(vm.id)
        if (st.value is VmState.Running || st.value is VmState.Booting) return
        modes[vm.id] = vm.engine
        val slot = slots.assign(vm.id)
        val intent = Intent(context, VmService.classFor(slot))
            .setAction(VmProtocol.ACTION_START)
            .putExtra(VmProtocol.EXTRA_VM, json.encodeToString(VmConfig.serializer(), vm))
            .putExtra(VmProtocol.EXTRA_SETTINGS, json.encodeToString(AppSettings.serializer(), settings()))
        ContextCompat.startForegroundService(context, intent)
        st.value = VmState.Booting(0f, "", emptyList())
        link(vm.id, slot)
    }

    override fun attachSurface(vmId: String, surface: Surface?, width: Int, height: Int) {
        val data = android.os.Bundle().apply {
            if (surface != null) putParcelable("surface", surface)
            putInt("w", width)
            putInt("h", height)
        }
        links[vmId]?.post(VmProtocol.MSG_SURFACE, data)
            ?: run { pendingSurface[vmId] = data }
    }

    override fun sendInput(vmId: String, ev: MotionEvent) {
        links[vmId]?.post(VmProtocol.MSG_INPUT, android.os.Bundle().apply { putParcelable("ev", ev) })
    }

    override fun sendKey(vmId: String, keycode: Int) {
        links[vmId]?.post(VmProtocol.MSG_KEY, null, keycode, 0)
    }

    override fun sendKeyEvent(vmId: String, keycode: Int, down: Boolean) {
        links[vmId]?.post(VmProtocol.MSG_KEY, null, keycode, if (down) 1 else 2)
    }

    override fun setVisible(vmId: String, visible: Boolean) {
        links[vmId]?.post(VmProtocol.MSG_VISIBLE, null, if (visible) 1 else 0)
    }

    override suspend fun stop(vmId: String) {
        val l = links[vmId]
        if (l?.remote != null) {
            l.userStopped = true
            l.send(VmProtocol.MSG_STOP)
        } else {
            slots.slotOf(vmId)?.let { slot ->
                runCatching { context.startService(Intent(context, VmService.classFor(slot)).setAction(VmProtocol.ACTION_STOP)) }
            }
            unlink(vmId)
        }
        stateFlow(vmId).value = VmState.Stopped
    }

    override suspend fun restart(vmId: String) {
        val l = links[vmId] ?: return
        if (l.remote != null) {
            stateFlow(vmId).value = VmState.Booting(0.42f, "Restarting…", listOf("[vos] restarting machine…"))
            l.send(VmProtocol.MSG_RESTART)
        }
    }

    override fun state(vmId: String): StateFlow<VmState> = stateFlow(vmId)

    override fun health(vmId: String): Flow<Health> = healthFlow(vmId)

    override suspend fun installApk(vmId: String, apks: List<File>): Result<String> =
        request(vmId, VmProtocol.OP_INSTALL, 300_000) { putStringArrayList("files", ArrayList(apks.map { it.path })) }

    override suspend fun screenshot(vmId: String): Result<File> =
        request(vmId, VmProtocol.OP_SCREENSHOT, 15_000) { }.map { File(it) }

    override suspend fun listGuestDir(vmId: String, guestDir: String): Result<List<GuestEntry>> =
        request(vmId, VmProtocol.OP_LIST_DIR, 30_000) { putString("guestPath", guestDir) }
            .mapCatching { raw -> json.decodeFromString(ListSerializer(GuestEntry.serializer()), raw) }

    override suspend fun pushFile(vmId: String, hostFile: File, guestDir: String): Result<String> =
        request(vmId, VmProtocol.OP_PUSH_FILE, 300_000) {
            putString("hostPath", hostFile.path)
            putString("guestPath", guestDir)
        }

    override suspend fun pullFile(vmId: String, guestFilePath: String, hostDir: File): Result<File> =
        request(vmId, VmProtocol.OP_PULL_FILE, 300_000) {
            putString("guestPath", guestFilePath)
            putString("hostPath", hostDir.path)
        }.map { File(it) }

    override suspend fun applySpoof(vmId: String, spoof: io.greycode.vos.vm.SpoofProfile): Result<Unit> =
        request(vmId, VmProtocol.OP_SPOOF, 60_000) { putString("spoof", json.encodeToString(io.greycode.vos.vm.SpoofProfile.serializer(), spoof)) }.map { }

    override suspend fun moveLocation(vmId: String, lat: Double, lng: Double): Result<Unit> =
        request(vmId, VmProtocol.OP_MOVE, 5_000) {
            putDouble("lat", lat)
            putDouble("lng", lng)
        }.map { }

    override suspend fun applyHardware(vmId: String, hardware: io.greycode.vos.vm.HardwareProfile): Result<Unit> =
        request(vmId, VmProtocol.OP_HARDWARE, 60_000) { putString("hardware", json.encodeToString(io.greycode.vos.vm.HardwareProfile.serializer(), hardware)) }.map { }

    override suspend fun applyGms(vmId: String, enabled: Boolean): Result<Unit> =
        request(vmId, VmProtocol.OP_GMS, 30_000) { putBoolean("enabled", enabled) }.map { }

    override suspend fun clearGmsData(vmId: String): Result<Unit> =
        request(vmId, VmProtocol.OP_CLEAR_GMS, 30_000) { }.map { }

    override suspend fun touchFingerprint(vmId: String, fingerId: Int, match: Boolean): Result<Unit> =
        request(vmId, VmProtocol.OP_TOUCH_FP, 5_000) {
            putInt("fingerId", fingerId)
            putBoolean("match", match)
        }.map { }

    override suspend fun syncShared(vmId: String): Result<Unit> = request(vmId, VmProtocol.OP_SYNC, 300_000) { }.map { }

    override suspend fun pushClipboard(vmId: String, text: String): Result<Unit> =
        request(vmId, VmProtocol.OP_CLIPBOARD, 5_000) { putString("text", text) }.map { }

    override fun clipboardEvents(): Flow<String> = guestClipboard

    override fun guestPackageRemovedEvents(): Flow<Pair<String, String>> = guestPkgRemoved

    override suspend fun listGuestApps(vmId: String): Result<List<GuestApp>> =
        request(vmId, VmProtocol.OP_LIST_APPS, 15_000) { }
            .mapCatching { raw -> json.decodeFromString(ListSerializer(GuestApp.serializer()), raw) }

    override suspend fun getGuestAppIcon(vmId: String, pkg: String, outFile: File): Result<File> =
        request(vmId, VmProtocol.OP_APP_ICON, 10_000) {
            putString("pkg", pkg)
            putString("hostPath", outFile.path)
        }.map { File(it.ifBlank { outFile.path }) }

    override suspend fun launchGuestApp(vmId: String, pkg: String): Result<Unit> =
        request(vmId, VmProtocol.OP_LAUNCH_APP, 15_000) { putString("pkg", pkg) }.map { }

    override suspend fun reconnect(vm: VmConfig): Boolean {
        val hb = Heartbeat.read(context, vm.id)
        val slot = slots.slotOf(vm.id) ?: hb?.slot
        if (hb == null || hb.stopped || !hb.fresh() || !hb.alive() || slot == null) {
            slots.release(vm.id)
            stateFlow(vm.id).value = if (hb != null && hb.stopped) VmState.Stopped else VmState.Killed(hb?.timeMs ?: vm.lastSeenMs)
            return false
        }
        stateFlow(vm.id).value = if (hb.state == Heartbeat.BOOTING) VmState.Booting(0f, "", emptyList()) else VmState.Running
        link(vm.id, slot)
        return true
    }
}
