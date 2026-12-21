package io.greycode.vos.engine

import android.content.Context
import android.system.Os
import android.system.OsConstants
import io.greycode.vos.vm.Snapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Captures, restores, and deletes real container filesystem snapshots under
 * `filesDir/vms/<vmId>/snapshots/<snapId>/`, preserving POSIX permissions and symlinks.
 */
object SnapshotManager {
    private const val COPY_BUF_BYTES = 256 * 1024

    fun snapshotsDir(context: Context, vmId: String): File =
        File(context.filesDir, "vms/$vmId/snapshots")

    fun snapshotDir(context: Context, vmId: String, snapId: String): File =
        File(snapshotsDir(context, vmId), snapId)

    fun hasData(context: Context, vmId: String, snap: Snapshot): Boolean =
        snap.id.isNotBlank() && File(snapshotDir(context, vmId, snap.id), "data").exists()

    suspend fun take(context: Context, vmId: String, nextIndex: Int): Result<Snapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val rootless = File(context.filesDir, "vms/$vmId/guest/rootless")
            val srcData = File(rootless, "data")
            if (!srcData.exists()) {
                error("Start and set up the machine at least once before taking a snapshot")
            }
            val snapId = "snap_${System.currentTimeMillis()}"
            val stageDir = File(snapshotsDir(context, vmId), ".$snapId.tmp")
            val finalDir = snapshotDir(context, vmId, snapId)
            stageDir.deleteRecursively()
            try {
                var totalBytes = 0L
                val buf = ByteArray(COPY_BUF_BYTES)
                totalBytes += copyTreePreservingLinks(srcData, File(stageDir, "data"), buf)

                val srcTawc = File(rootless, "tawcroot")
                val dstTawc = File(stageDir, "tawcroot")
                val owners = File(srcTawc, "owners")
                if (owners.isFile) {
                    totalBytes += copyTreePreservingLinks(owners, File(dstTawc, "owners"), buf)
                }
                val ids = File(srcTawc, "ids")
                if (ids.exists()) {
                    totalBytes += copyTreePreservingLinks(ids, File(dstTawc, "ids"), buf)
                }

                finalDir.parentFile?.mkdirs()
                check(stageDir.renameTo(finalDir)) { "Could not finalize snapshot folder" }
                val time = SimpleDateFormat("MMM d · HH:mm", Locale.US).format(Date())
                Snapshot(
                    name = "Snapshot $nextIndex",
                    time = time,
                    size = formatBytes(totalBytes),
                    id = snapId,
                )
            } catch (t: Throwable) {
                stageDir.deleteRecursively()
                throw t
            }
        }
    }

    suspend fun restore(context: Context, vmId: String, snap: Snapshot): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (snap.id.isBlank()) error("This legacy snapshot entry has no saved data")
            val snapDir = snapshotDir(context, vmId, snap.id)
            val snapData = File(snapDir, "data")
            if (!snapData.exists()) error("Snapshot data missing on disk")

            val rootless = File(context.filesDir, "vms/$vmId/guest/rootless")
            val dstData = File(rootless, "data")
            val backupOld = File(rootless, ".data_restore_old_${System.currentTimeMillis()}")
            val buf = ByteArray(COPY_BUF_BYTES)

            // Stage into temporary directory inside rootless/ before swapping so failed copies don't wipe data.
            val staged = File(rootless, ".data_restore_new_${System.currentTimeMillis()}")
            staged.deleteRecursively()
            try {
                copyTreePreservingLinks(snapData, staged, buf)
                if (dstData.exists()) {
                    check(dstData.renameTo(backupOld)) { "Could not prepare existing guest data for restore" }
                }
                if (!staged.renameTo(dstData)) {
                    if (backupOld.exists()) backupOld.renameTo(dstData)
                    error("Could not activate restored snapshot data")
                }
                backupOld.deleteRecursively()

                val snapTawc = File(snapDir, "tawcroot")
                val dstTawc = File(rootless, "tawcroot")
                val snapOwners = File(snapTawc, "owners")
                if (snapOwners.isFile) {
                    copyTreePreservingLinks(snapOwners, File(dstTawc, "owners"), buf)
                }
                val snapIds = File(snapTawc, "ids")
                if (snapIds.exists()) {
                    File(dstTawc, "ids").deleteRecursively()
                    copyTreePreservingLinks(snapIds, File(dstTawc, "ids"), buf)
                }
                File(rootless, "tawcroot-pathcache").delete()
                Unit
            } catch (t: Throwable) {
                staged.deleteRecursively()
                throw t
            }
        }
    }

    suspend fun delete(context: Context, vmId: String, snap: Snapshot) = withContext(Dispatchers.IO) {
        if (snap.id.isNotBlank()) {
            snapshotDir(context, vmId, snap.id).deleteRecursively()
        }
    }

    internal fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        val gb = b / (1024.0 * 1024.0 * 1024.0)
        if (gb >= 1.0) return String.format(Locale.US, "%.1f GB", gb)
        val mb = (b / (1024.0 * 1024.0)).toLong().coerceAtLeast(1)
        return "$mb MB"
    }

    private fun copyTreePreservingLinks(src: File, dst: File, buf: ByteArray): Long {
        val st = runCatching { Os.lstat(src.path) }.getOrNull() ?: return 0L
        val mode = st.st_mode and 0b111_111_111_111 // keep rwx + sticky/suid/sgid bits if applicable
        if (OsConstants.S_ISLNK(st.st_mode)) {
            dst.parentFile?.mkdirs()
            runCatching { dst.delete() }
            val target = Os.readlink(src.path)
            Os.symlink(target, dst.path)
            return target.length.toLong()
        }
        if (OsConstants.S_ISDIR(st.st_mode)) {
            if (!dst.isDirectory && !dst.mkdirs()) return 0L
            var total = 0L
            for (child in src.listFiles().orEmpty()) {
                total += copyTreePreservingLinks(child, File(dst, child.name), buf)
            }
            runCatching { Os.chmod(dst.path, mode and 0b111_111_111) }
            return total
        }
        if (!OsConstants.S_ISREG(st.st_mode)) return 0L
        dst.parentFile?.mkdirs()
        var copied = 0L
        src.inputStream().use { input ->
            dst.outputStream().use { out ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    copied += n
                }
            }
        }
        runCatching { Os.chmod(dst.path, mode and 0b111_111_111) }
        return copied
    }
}
