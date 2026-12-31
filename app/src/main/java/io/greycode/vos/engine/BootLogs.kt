package io.greycode.vos.engine

import android.content.Context
import android.os.Build
import android.os.Environment
import android.util.Log
import io.greycode.vos.BuildConfig
import io.greycode.vos.host.HostInfo
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Saves everything needed to diagnose a failed boot to /sdcard/VOS/logs/<machine>-<time>/,
 * so no adb is needed. Falls back to Android/data/io.greycode.vos/files/logs without storage permission.
 * Also supports one-tap zip bundling of runtime/crash logs for issue reporting.
 */
object BootLogs {
    fun save(context: Context, machine: String, texts: Map<String, String>, files: Map<String, File>): String? {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val name = machine.replace(Regex("[^A-Za-z0-9._-]"), "_") + "-" + stamp
        val roots = listOfNotNull(
            File(Environment.getExternalStorageDirectory(), "VOS/logs"),
            context.getExternalFilesDir("logs"),
        )
        for (root in roots) {
            val dir = File(root, name)
            try {
                if (!dir.mkdirs() && !dir.isDirectory) continue
                texts.forEach { (n, t) -> File(dir, n).writeText(t) }
                files.forEach { (n, f) -> copyAny(f, File(dir, n)) }
                return dir.path
            } catch (e: Exception) {
                Log.w("VosLogs", "could not save logs to $dir", e)
            }
        }
        return null
    }

    /**
     * Bundles host metadata, per-machine engine/kernel/tombstone/ANR logs, and the most recent
     * saved boot-failure directories into a single compact zip file.
     * Returns the saved zip path, or null if no writable location was available.
     */
    fun exportZip(context: Context, host: HostInfo, vmIds: List<Pair<String, String>>): String? {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val fileName = "vos-diagnostics-$stamp.zip"
        val roots = listOfNotNull(
            File(Environment.getExternalStorageDirectory(), "VOS/logs"),
            context.getExternalFilesDir("logs"),
        )
        for (root in roots) {
            val outFile = File(root, fileName)
            try {
                if (!root.mkdirs() && !root.isDirectory) continue
                ZipOutputStream(BufferedOutputStream(FileOutputStream(outFile))).use { zip ->
                    val info = buildString {
                        appendLine("VOS: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                        appendLine("Time: $stamp")
                        appendLine("Device: ${host.deviceName} (${Build.MANUFACTURER} ${Build.MODEL})")
                        appendLine("SoC: ${host.socName} (${host.socModel})")
                        appendLine("GPU: ${host.gpu} (${io.greycode.vos.host.DeviceCompat.gpuFamily(host.gpu).label})")
                        appendLine("RAM: ${host.ramGb} GB · Cores: ${host.cpuCores}")
                        appendLine("OS: ${host.osVersion} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${host.oem}")
                        appendLine("Vulkan 1.1: ${host.hasVulkan11} · SW safe: ${host.softwareRenderingSafe} · arm64: ${host.isArm64}")
                        appendLine("Blocker: ${host.blocker ?: "none"}")
                        val kernel = runCatching { File("/proc/version").readText().trim() }.getOrDefault("unknown")
                        appendLine("Kernel: $kernel")
                        appendLine("Machines: ${vmIds.joinToString { "${it.second} (${it.first})" }}")
                    }
                    putText(zip, "device-info.txt", info)

                    val seen = HashSet<String>()
                    for ((id, name) in vmIds) {
                        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                        val guest = File(context.filesDir, "vms/$id/guest")
                        if (!guest.isDirectory) continue
                        putPath(zip, seen, "machines/$safe/engine-logs", File(guest, "rootless/logs"))
                        putPath(zip, seen, "machines/$safe/kmsg.txt", File(guest, "rootless/rootfs/dev/kmsg"))
                        putPath(zip, seen, "machines/$safe/tombstones", File(guest, "rootless/data/tombstones"))
                        putPath(zip, seen, "machines/$safe/anr", File(guest, "rootless/data/anr"))
                    }

                    // Include up to the 5 most recent saved boot-failure directories.
                    val recentDirs = root.listFiles()
                        ?.filter { it.isDirectory }
                        ?.sortedByDescending { it.lastModified() }
                        ?.take(5)
                        .orEmpty()
                    for (dir in recentDirs) {
                        putPath(zip, seen, "saved/${dir.name}", dir)
                    }
                }
                return outFile.path
            } catch (e: Exception) {
                Log.w("VosLogs", "could not export diagnostics zip to $outFile", e)
                outFile.delete()
            }
        }
        return null
    }

    private fun putText(zip: ZipOutputStream, entryName: String, content: String) {
        zip.putNextEntry(ZipEntry(entryName))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun putPath(zip: ZipOutputStream, seen: MutableSet<String>, entryBase: String, src: File) {
        if (!src.exists()) return
        if (src.isDirectory) {
            src.listFiles()?.sortedBy { it.name }?.forEach { child ->
                putPath(zip, seen, "$entryBase/${child.name}", child)
            }
            return
        }
        if (!src.isFile || !seen.add(entryBase)) return
        runCatching {
            val len = src.length()
            zip.putNextEntry(ZipEntry(entryBase))
            src.inputStream().use { input ->
                if (len > MAX) input.skip(len - MAX)
                input.copyTo(zip)
            }
            zip.closeEntry()
        }
    }

    private fun copyAny(src: File, dest: File) {
        if (src.isDirectory) {
            dest.mkdirs()
            src.listFiles()?.forEach { copyAny(it, File(dest, it.name)) }
        } else if (src.isFile) {
            // Logs can be huge; the last 2 MB is what matters.
            val len = src.length()
            src.inputStream().use { i ->
                if (len > MAX) i.skip(len - MAX)
                dest.outputStream().use { i.copyTo(it) }
            }
        }
    }

    fun tail(f: File, lines: Int): List<String> = runCatching {
        val len = f.length()
        f.inputStream().use { i ->
            if (len > 64_000) i.skip(len - 64_000)
            i.bufferedReader().readLines().takeLast(lines)
        }
    }.getOrDefault(emptyList())

    private const val MAX = 2L * 1024 * 1024
}
