package io.greycode.vos.bridge

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import io.greycode.vos.adb.HostAdb
import io.greycode.vos.vm.GuestApp
import io.greycode.vos.vm.VmConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class HostStubEntry(
    val vmId: String,
    val guestPkg: String,
    val stubPkg: String,
    val label: String,
    val versionCode: Int = 1,
)

enum class StubInstallMethod { Adb, PackageManager }

sealed interface StubInstallResult {
    data class Installed(val method: StubInstallMethod) : StubInstallResult
    data class Failed(val message: String) : StubInstallResult
}

sealed interface StubUninstallResult {
    data object AlreadyAbsent : StubUninstallResult
    data class Uninstalled(val method: StubInstallMethod) : StubUninstallResult
    data class Failed(val message: String) : StubUninstallResult
}

/**
 * Orchestrates building, installing, syncing, and removing dynamic mini stub APKs on the host phone
 * so guest VM apps can appear in the host's App Drawer (without a VOS icon badge).
 *
 * Uses silent host Wireless Debugging ADB (`HostAdb`) first, falling back to Android
 * `PackageInstaller` when ADB is unavailable.
 */
object HostStubManager {
    private const val STUB_PKG_PREFIX = "io.greycode.vos.shortcut."
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val storeLock = Any()
    private val adbMutex = Mutex()

    private val _installedStubPkgs = MutableStateFlow<Set<String>>(emptySet())
    val installedStubPkgs: StateFlow<Set<String>> = _installedStubPkgs.asStateFlow()

    @Volatile
    private var cachedTemplateBytes: ByteArray? = null

    private fun storeFile(context: Context): File = File(context.filesDir, "host_stubs.json")

    private fun readEntries(context: Context): MutableList<HostStubEntry> = synchronized(storeLock) {
        val f = storeFile(context)
        if (!f.isFile) return mutableListOf()
        return runCatching {
            json.decodeFromString(ListSerializer(HostStubEntry.serializer()), f.readText()).toMutableList()
        }.getOrElse { mutableListOf() }
    }

    private fun writeEntries(context: Context, list: List<HostStubEntry>) = synchronized(storeLock) {
        val f = storeFile(context)
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.writeText(json.encodeToString(ListSerializer(HostStubEntry.serializer()), list))
        tmp.renameTo(f)
    }

    private fun upsertEntry(context: Context, entry: HostStubEntry) = synchronized(storeLock) {
        val list = readEntries(context)
        val idx = list.indexOfFirst { it.stubPkg == entry.stubPkg }
        if (idx >= 0) list[idx] = entry else list.add(entry)
        writeEntries(context, list)
    }

    fun entriesForVm(context: Context, vmId: String): List<HostStubEntry> =
        readEntries(context).filter { it.vmId == vmId }

    fun stubPackageFor(vmId: String, guestPkg: String): String =
        StubApkBuilder.stubPackageName(vmId, guestPkg)

    fun queryInstalledStubPackages(context: Context): Set<String> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
        }.getOrElse { emptyList() }
        val found = resolved.mapNotNull { it.activityInfo?.packageName }
            .filter { it.startsWith(STUB_PKG_PREFIX) }
            .toMutableSet()
        // Also verify any recorded stub packages directly in case a launcher filter differs.
        for (e in readEntries(context)) {
            if (e.stubPkg !in found && isPackageInstalled(context, e.stubPkg)) {
                found.add(e.stubPkg)
            }
        }
        return found
    }

    fun refreshInstalledState(context: Context): Set<String> {
        val set = queryInstalledStubPackages(context)
        _installedStubPkgs.value = set
        return set
    }

    fun isPackageInstalled(context: Context, pkg: String): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(pkg, 0)
        }
        true
    }.getOrDefault(false)

    private fun installedVersionCode(context: Context, pkg: String): Int = runCatching {
        val pi = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(pkg, 0)
        }
        pi.longVersionCode.toInt()
    }.getOrDefault(0)

    private fun templateBytes(context: Context): ByteArray {
        cachedTemplateBytes?.let { return it }
        return context.assets.open(StubApkBuilder.TEMPLATE_ASSET).use { it.readBytes() }.also {
            cachedTemplateBytes = it
        }
    }

    private fun buildApkToCache(
        context: Context,
        vmId: String,
        guestPkg: String,
        label: String,
        rawIconBitmap: Bitmap?,
    ): Pair<HostStubEntry, File> {
        val stubPkg = stubPackageFor(vmId, guestPkg)
        val existing = readEntries(context).firstOrNull { it.stubPkg == stubPkg }
        val installedVer = installedVersionCode(context, stubPkg)
        val nextVer = maxOf(existing?.versionCode ?: 0, installedVer) + 1
        val safeLabel = label.ifBlank { guestPkg }
        val iconPng = LauncherShortcuts.unbadgedIconPng(rawIconBitmap, safeLabel)
        val signer = StubSigner.get(context)
        val apkBytes = StubApkBuilder.buildStubApk(
            templateApkBytes = templateBytes(context),
            stubPackageName = stubPkg,
            appLabel = safeLabel,
            vmId = vmId,
            guestPkg = guestPkg,
            hostPkg = context.packageName,
            iconPngBytes = iconPng,
            versionCode = nextVer,
            privateKey = signer.privateKey,
            certificate = signer.certificate,
        )
        val dir = File(context.cacheDir, "stubs").apply { mkdirs() }
        val apkFile = File(dir, "$stubPkg.apk")
        apkFile.writeBytes(apkBytes)
        val entry = HostStubEntry(vmId, guestPkg, stubPkg, safeLabel, nextVer)
        upsertEntry(context, entry)
        return entry to apkFile
    }

    suspend fun installAppStub(
        context: Context,
        vmId: String,
        guestPkg: String,
        label: String,
        rawIconBitmap: Bitmap?,
        fallbackToPackageManager: Boolean = true,
    ): StubInstallResult = withContext(Dispatchers.IO) {
        runCatching {
            val (entry, apkFile) = buildApkToCache(context, vmId, guestPkg, label, rawIconBitmap)
            try {
                val adbRes = adbMutex.withLock {
                    HostAdb.withConnection(context) { adb ->
                        HostAdb.installApk(adb, apkFile)
                    }
                }
                if (adbRes.isSuccess) {
                    refreshInstalledState(context)
                    return@runCatching StubInstallResult.Installed(StubInstallMethod.Adb)
                }
                if (!fallbackToPackageManager) {
                    val reason = adbRes.exceptionOrNull()?.message ?: "Wireless ADB unavailable"
                    return@runCatching StubInstallResult.Failed(reason)
                }
                installViaPackageInstaller(context, entry.stubPkg, apkFile)
                StubInstallResult.Installed(StubInstallMethod.PackageManager)
            } finally {
                apkFile.delete()
            }
        }.getOrElse { err ->
            StubInstallResult.Failed(err.message ?: err.javaClass.simpleName)
        }
    }

    private fun installViaPackageInstaller(context: Context, stubPkg: String, apkFile: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(stubPkg)
        }
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            val bytes = apkFile.readBytes()
            session.openWrite("base.apk", 0, bytes.size.toLong()).use { out ->
                out.write(bytes)
                session.fsync(out)
            }
            val pi = StubPackageStatusReceiver.pendingIntent(
                context = context,
                requestCode = (stubPkg.hashCode() and 0x0FFF_FFFF),
                action = "io.greycode.vos.STUB_INSTALL",
                stubPkg = stubPkg,
            )
            session.commit(pi.intentSender)
        } catch (t: Throwable) {
            runCatching { session.abandon() }
            throw t
        } finally {
            session.close()
        }
    }

    suspend fun uninstallAppStub(
        context: Context,
        vmId: String,
        guestPkg: String,
        fallbackToPackageManager: Boolean = true,
    ): StubUninstallResult = uninstallStubPkg(
        context = context,
        stubPkg = stubPackageFor(vmId, guestPkg),
        fallbackToPackageManager = fallbackToPackageManager,
    )

    suspend fun uninstallStubPkg(
        context: Context,
        stubPkg: String,
        fallbackToPackageManager: Boolean = true,
    ): StubUninstallResult = withContext(Dispatchers.IO) {
        if (!isPackageInstalled(context, stubPkg)) {
            refreshInstalledState(context)
            return@withContext StubUninstallResult.AlreadyAbsent
        }
        val adbRes = adbMutex.withLock {
            HostAdb.withConnection(context) { adb ->
                HostAdb.uninstallPackage(adb, stubPkg)
            }
        }
        if (adbRes.isSuccess) {
            refreshInstalledState(context)
            return@withContext StubUninstallResult.Uninstalled(StubInstallMethod.Adb)
        }
        if (!fallbackToPackageManager) {
            val reason = adbRes.exceptionOrNull()?.message ?: "Wireless ADB unavailable"
            return@withContext StubUninstallResult.Failed(reason)
        }
        runCatching {
            val pi = StubPackageStatusReceiver.pendingIntent(
                context = context,
                requestCode = (stubPkg.hashCode() and 0x0FFF_FFFF) or 0x1000_0000,
                action = "io.greycode.vos.STUB_UNINSTALL",
                stubPkg = stubPkg,
            )
            context.packageManager.packageInstaller.uninstall(stubPkg, pi.intentSender)
            StubUninstallResult.Uninstalled(StubInstallMethod.PackageManager)
        }.getOrElse {
            runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_DELETE, Uri.parse("package:$stubPkg"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                StubUninstallResult.Uninstalled(StubInstallMethod.PackageManager)
            }.getOrElse { err ->
                StubUninstallResult.Failed(err.message ?: err.javaClass.simpleName)
            }
        }
    }

    /**
     * Installs missing dynamic stub APKs for [vm] over a single silent ADB session when the VM starts.
     */
    suspend fun syncOnVmRunning(
        context: Context,
        vm: VmConfig,
        cachedApps: List<GuestApp>,
        fetchIcon: suspend (pkg: String) -> Bitmap?,
    ) = withContext(Dispatchers.IO) {
        val selected = vm.hardware.hostAppDrawerApps
        if (selected.isEmpty()) {
            refreshInstalledState(context)
            return@withContext
        }
        val labels = cachedApps.associate { it.pkg to it.label }
        val recordedLabels = entriesForVm(context, vm.id).associate { it.guestPkg to it.label }
        val toInstall = ArrayList<Pair<HostStubEntry, File>>()
        try {
            for (pkg in selected) {
                val stubPkg = stubPackageFor(vm.id, pkg)
                if (isPackageInstalled(context, stubPkg)) continue
                val label = labels[pkg] ?: recordedLabels[pkg] ?: pkg
                val bmp = LauncherShortcuts.loadCachedIcon(context, vm.id, pkg) ?: runCatching { fetchIcon(pkg) }.getOrNull()
                toInstall.add(buildApkToCache(context, vm.id, pkg, label, bmp))
            }
            if (toInstall.isEmpty()) {
                refreshInstalledState(context)
                return@withContext
            }
            if (!HostAdb.hasPairedIdentity(context)) return@withContext
            adbMutex.withLock {
                HostAdb.withConnection(context) { adb ->
                    for ((entry, apkFile) in toInstall) {
                        runCatching { HostAdb.installApk(adb, apkFile) }
                            .onFailure { android.util.Log.w("VosHostStub", "sync install ${entry.stubPkg} failed: ${it.message}") }
                    }
                }
            }
            refreshInstalledState(context)
        } finally {
            for ((_, f) in toInstall) f.delete()
        }
    }

    /**
     * Silently removes temporary dynamic stub APKs via ADB when [vm] stops (if enabled).
     */
    suspend fun syncOnVmStopped(context: Context, vm: VmConfig) = withContext(Dispatchers.IO) {
        if (!vm.hardware.hostAppDrawerOnlyWhileRunning) {
            refreshInstalledState(context)
            return@withContext
        }
        val installed = queryInstalledStubPackages(context)
        val targets = vm.hardware.hostAppDrawerApps
            .map { stubPackageFor(vm.id, it) }
            .plus(entriesForVm(context, vm.id).map { it.stubPkg })
            .distinct()
            .filter { it in installed }
        if (targets.isEmpty()) {
            _installedStubPkgs.value = installed
            return@withContext
        }
        if (!HostAdb.hasPairedIdentity(context)) return@withContext
        adbMutex.withLock {
            HostAdb.withConnection(context) { adb ->
                for (stubPkg in targets) {
                    runCatching { HostAdb.uninstallPackage(adb, stubPkg) }
                }
            }
        }
        refreshInstalledState(context)
    }

    /**
     * Removes all stub APKs belonging to [vmId] when the machine itself is deleted.
     */
    suspend fun removeAllForVm(context: Context, vmId: String, allowPackageManagerFallback: Boolean = true) =
        withContext(Dispatchers.IO) {
            val installed = queryInstalledStubPackages(context)
            val entries = entriesForVm(context, vmId)
            val targets = entries.map { it.stubPkg }.filter { it in installed }
            if (targets.isNotEmpty() && HostAdb.hasPairedIdentity(context)) {
                adbMutex.withLock {
                    HostAdb.withConnection(context) { adb ->
                        for (stubPkg in targets) {
                            runCatching { HostAdb.uninstallPackage(adb, stubPkg) }
                        }
                    }
                }
            }
            val remaining = queryInstalledStubPackages(context).let { now -> targets.filter { it in now } }
            if (allowPackageManagerFallback) {
                for (stubPkg in remaining) {
                    uninstallStubPkg(context, stubPkg, fallbackToPackageManager = true)
                }
            }
            val keep = readEntries(context).filter { it.vmId != vmId }
            writeEntries(context, keep)
            refreshInstalledState(context)
        }
}
