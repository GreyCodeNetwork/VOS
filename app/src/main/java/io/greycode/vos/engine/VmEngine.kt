package io.greycode.vos.engine

import android.view.MotionEvent
import android.view.Surface
import io.greycode.vos.adb.GuestEntry
import io.greycode.vos.vm.GuestApp
import io.greycode.vos.vm.HardwareProfile
import io.greycode.vos.vm.Health
import io.greycode.vos.vm.SpoofProfile
import io.greycode.vos.vm.VmConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import java.io.File

sealed interface VmState {
    data object Stopped : VmState
    /** [log] holds every boot log line so far; [logLine] is the newest; [hasFrame] is true once the guest presents its boot animation. */
    data class Booting(val pct: Float, val logLine: String, val log: List<String>, val hasFrame: Boolean = false) : VmState
    data object Running : VmState
    /** The system stopped the machine. [lastSeenMs] is when it was last known alive. */
    data class Killed(val lastSeenMs: Long?) : VmState
    /** Start failed. [logsDir] is where the guest's logs were saved, if they could be. */
    data class Failed(val message: String, val logsDir: String?, val log: List<String> = emptyList()) : VmState
}

/** The UI talks only to this. FakeEngine for UI work, the native engines for real guests. */
interface VmEngine {
    suspend fun prepare(vm: VmConfig, onProgress: (Float, String) -> Unit) // download and extract the system
    suspend fun start(vm: VmConfig, surface: Surface?)                    // boot, attach display
    /** Full ↔ floating window. [width]/[height] are the view's size in pixels (touch scaling). */
    fun attachSurface(vmId: String, surface: Surface?, width: Int = 0, height: Int = 0)
    fun sendInput(vmId: String, ev: MotionEvent)
    /** Guest navigation keys (KeyEvent.KEYCODE_BACK, _HOME, _APP_SWITCH, _VOLUME_UP, _POWER, ...). */
    fun sendKey(vmId: String, keycode: Int) = Unit
    /** Raw key press or release for physical host button forwarding (supports holds). */
    fun sendKeyEvent(vmId: String, keycode: Int, down: Boolean) = if (down) sendKey(vmId, keycode) else Unit
    /** The machine's screen is shown (true) or minimized (false). The Battery preset pauses while hidden. */
    fun setVisible(vmId: String, visible: Boolean) = Unit
    suspend fun stop(vmId: String)
    /** Cleanly restarts a running guest without closing its host service slot. */
    suspend fun restart(vmId: String) = Unit
    fun state(vmId: String): StateFlow<VmState>
    fun health(vmId: String): Flow<Health>
    /** Installs an app in the running guest. [apks] is the base APK followed by its split APKs.
     * Returns the package manager's answer.
     */
    suspend fun installApk(vmId: String, apks: List<File>): Result<String>
    /** Lists files and folders in [guestDir] inside the running guest. */
    suspend fun listGuestDir(vmId: String, guestDir: String): Result<List<GuestEntry>> =
        Result.failure(UnsupportedOperationException("Guest file browsing is not supported"))
    /** Copies [hostFile] into [guestDir] inside the running guest. */
    suspend fun pushFile(vmId: String, hostFile: File, guestDir: String): Result<String> =
        Result.failure(UnsupportedOperationException("Host to guest file transfer is not supported"))
    /** Copies [guestFilePath] from the running guest into [hostDir]. */
    suspend fun pullFile(vmId: String, guestFilePath: String, hostDir: File): Result<File> =
        Result.failure(UnsupportedOperationException("Guest to host file transfer is not supported"))
    /** Applies a spoof profile to the running guest; the rest applies from the next start. */
    suspend fun applySpoof(vmId: String, spoof: SpoofProfile): Result<Unit> = Result.success(Unit)
    /** Saves the running guest's screen as a PNG the app can read, and returns it. The caller deletes it. */
    suspend fun screenshot(vmId: String): Result<File> = Result.failure(UnsupportedOperationException("Screenshots are not supported"))
    /** Moves the simulated position only: cheap enough to call many times while walking the pin. */
    suspend fun moveLocation(vmId: String, lat: Double, lng: Double): Result<Unit> = Result.success(Unit)
    /** Updates virtual hardware bridge settings (SIM share, Camera, Wi-Fi, GNSS, Sensors). */
    suspend fun applyHardware(vmId: String, hardware: HardwareProfile): Result<Unit> = Result.success(Unit)
    /** Enables or disables installed Google services / GApps packages live inside a running guest. */
    suspend fun applyGms(vmId: String, enabled: Boolean): Result<Unit> = Result.success(Unit)
    /** Force-stops and clears app data for Google Play Services, GSF and Play Store inside a running guest. */
    suspend fun clearGmsData(vmId: String): Result<Unit> = Result.success(Unit)
    /** Sends a virtual fingerprint sensor touch (or mismatch) to the guest biometrics HAL. */
    suspend fun touchFingerprint(vmId: String, fingerId: Int = 1, match: Boolean = true): Result<Unit> = Result.success(Unit)
    /** Brings the shared folder up to date (the engine shares it live, so nothing to copy). */
    suspend fun syncShared(vmId: String): Result<Unit> = Result.success(Unit)
    /** Pushes host clipboard text into the running guest. */
    suspend fun pushClipboard(vmId: String, text: String): Result<Unit> = Result.success(Unit)
    /** Emits text copied inside a running guest. */
    fun clipboardEvents(): Flow<String> = emptyFlow()
    /** Emits `(vmId, guestPkg)` whenever a guest app is uninstalled inside a running VM. */
    fun guestPackageRemovedEvents(): Flow<Pair<String, String>> = emptyFlow()
    /** Lists launchable apps installed inside the running guest. */
    suspend fun listGuestApps(vmId: String): Result<List<GuestApp>> =
        Result.failure(UnsupportedOperationException("Guest app listing is not supported"))
    /** Writes the launcher icon PNG for [pkg] inside the running guest directly to [outFile]. */
    suspend fun getGuestAppIcon(vmId: String, pkg: String, outFile: File): Result<File> =
        Result.failure(UnsupportedOperationException("Guest app icons are not supported"))
    /** Launches [pkg] inside the running guest. */
    suspend fun launchGuestApp(vmId: String, pkg: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Guest app launching is not supported"))
    /**
     * Reconnects to a machine that was running when the app last closed.
     * Returns false and reports [VmState.Killed] if the system stopped it meanwhile.
     */
    suspend fun reconnect(vm: VmConfig): Boolean
}
