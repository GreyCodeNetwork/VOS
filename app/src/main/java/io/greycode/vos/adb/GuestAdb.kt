package io.greycode.vos.adb

import android.content.Context
import io.greycode.vos.bridge.SharedFolder
import io.greycode.vos.service.Heartbeat
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.interfaces.RSAPublicKey

/** Entry returned when browsing folders inside the running guest over ADB. */
@Serializable
data class GuestEntry(val name: String, val path: String, val isDir: Boolean, val sizeBytes: Long)

/**
 * Talks directly to the running Wayondroid guest's adbd on 127.0.0.1:<port> (default 5556) using
 * VosAdb. Binary transfers use ADB's native `sync:` protocol (`SEND`/`RECV`) or the live
 * `/sdcard/VOS` <-> `/sdcard/Host` shared mount when applicable.
 */
object GuestAdb {
    const val HOST = "127.0.0.1"
    const val PORT = 5556
    private const val SYNC_DATA_MAX = 64 * 1024
    private const val SYNC_FILE_MODE = 436 // 0664 octal

    fun portForSlot(slot: Int): Int = 5555 + slot.coerceIn(1, 4)

    fun portForVm(context: Context, vmId: String): Int {
        val hbSlot = Heartbeat.read(context, vmId)?.slot
        val prefSlot = context.getSharedPreferences("slots", Context.MODE_PRIVATE).getInt(vmId, 0).takeIf { it > 0 }
        return portForSlot(hbSlot ?: prefSlot ?: 1)
    }

    internal fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    suspend fun <T> withConnection(
        context: Context,
        port: Int = PORT,
        block: (VosAdb) -> T,
    ): Result<T> = withContext(Dispatchers.IO) {
        runCatching {
            val adb = VosAdb.newConnection(context).apply {
                setThrowOnUnauthorised(true)
            }
            try {
                if (!adb.connect(HOST, port)) {
                    throw IOException("Could not connect to guest ADB ($HOST:$port)")
                }
                block(adb)
            } finally {
                runCatching { adb.disconnect() }
            }
        }
    }

    fun shell(adb: VosAdb, command: String): String =
        adb.openStream("shell:$command").use { stream ->
            val out = ByteArrayOutputStream()
            val input = stream.openInputStream()
            val buf = ByteArray(8192)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            } catch (e: IOException) {
                // libadb ends finished shell streams with "Stream closed" after draining buffered data
                if (!stream.isClosed && out.size() == 0) throw e
            }
            out.toString(Charsets.UTF_8.name())
        }

    suspend fun isReachable(context: Context, port: Int = PORT): Boolean =
        withConnection(context, port) { adb -> shell(adb, "echo nb_ok").contains("nb_ok") }.getOrDefault(false)

    /** Installs one base APK (and optional split APKs) into the guest via ADB. */
    suspend fun installApks(
        context: Context,
        apks: List<File>,
        sharedMounted: Boolean,
        port: Int = PORT,
    ): Result<String> = withConnection(context, port) { adb ->
        if (apks.isEmpty()) throw IOException("No APK provided")
        for (apk in apks) {
            if (!apk.isFile) throw IOException("Missing APK: ${apk.name}")
        }
        val tag = ".nb_adb_${System.currentTimeMillis()}"
        val guestTmpDir = "/data/local/tmp/$tag"
        val hostStageDir = if (sharedMounted) File(SharedFolder.hostDir(), tag) else null
        try {
            val mk = shell(adb, "mkdir -p ${quote(guestTmpDir)} && chmod 755 ${quote(guestTmpDir)} && echo NB_OK")
            if (!mk.contains("NB_OK")) throw IOException("Cannot prepare $guestTmpDir: ${mk.trim()}")
            val guestFiles = apks.mapIndexed { idx, src ->
                val name = if (idx == 0) "base.apk" else "split_$idx.apk"
                val guestDst = "$guestTmpDir/$name"
                pushIntoGuest(adb, src, guestDst, hostStageDir?.let { File(it, name) }, "${SharedFolder.GUEST_DIR}/$tag/$name")
                name to guestDst
            }
            val out = if (guestFiles.size == 1) {
                val size = apks.first().length()
                shell(adb, "pm install -r -t -S $size < ${quote(guestFiles.first().second)}")
            } else {
                val created = shell(adb, "pm install-create -r -t")
                val sid = Regex("""\[(\d+)]""").find(created)?.groupValues?.get(1)
                    ?: throw IOException(extractPmError(created).ifBlank { "install-create failed: ${created.trim()}" })
                for ((idx, pair) in guestFiles.withIndex()) {
                    val size = apks[idx].length()
                    val wr = shell(adb, "pm install-write -S $size $sid ${quote(pair.first)} - < ${quote(pair.second)}")
                    if (!wr.contains("Success")) {
                        runCatching { shell(adb, "pm install-abandon $sid") }
                        throw IOException(extractPmError(wr).ifBlank { "install-write failed: ${wr.trim()}" })
                    }
                }
                shell(adb, "pm install-commit $sid")
            }
            if (!out.contains("Success")) throw IOException(extractPmError(out).ifBlank { "pm install failed" })
            "Success"
        } finally {
            runCatching { shell(adb, "rm -rf ${quote(guestTmpDir)}") }
            runCatching { hostStageDir?.deleteRecursively() }
        }
    }

    internal fun extractPmError(out: String): String {
        val lines = out.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("exit=") }
            .toList()
        return lines.firstOrNull { it.startsWith("Failure") || it.startsWith("Error:") }
            ?: lines.lastOrNull { !it.startsWith("at ") && !it.startsWith("java.") && !it.startsWith("Exception ") }
            ?: lines.firstOrNull()
            ?: ""
    }

    /** Lists files and folders in [guestDir] inside the guest via ADB. */
    suspend fun listGuestDir(
        context: Context,
        guestDir: String,
        port: Int = PORT,
    ): Result<List<GuestEntry>> = withConnection(context, port) { adb ->
        val dir = guestDir.trimEnd('/').ifEmpty { "/" }
        val out = shell(adb, listDirCommand(dir))
        if (out.contains("NB_ERR_NODIR")) throw IOException("Directory not found: $dir")
        parseStatListing(out)
    }

    internal fun listDirCommand(guestDir: String): String {
        val dir = guestDir.trimEnd('/').ifEmpty { "/" }
        val prefix = if (dir == "/") "" else dir
        return "if [ ! -d ${quote(dir)} ]; then echo NB_ERR_NODIR; exit 1; fi; " +
            "for f in ${quote(prefix)}/*; do [ -e \"\$f\" ] || continue; stat -L -c '%F|%s|%n' \"\$f\"; done"
    }

    internal fun parseStatListing(output: String): List<GuestEntry> =
        output.lineSequence()
            .map { it.trim() }
            .filter { it.contains('|') }
            .mapNotNull { line ->
                val parts = line.split('|', limit = 3)
                if (parts.size < 3) return@mapNotNull null
                val isDir = parts[0].contains("directory", ignoreCase = true)
                val size = parts[1].toLongOrNull() ?: 0L
                val rawPath = parts[2]
                val path = if (rawPath.startsWith("//")) "/" + rawPath.trimStart('/') else rawPath
                val name = path.substringAfterLast('/')
                if (name.isEmpty() || name.startsWith(".nb_")) return@mapNotNull null
                GuestEntry(name = name, path = path, isDir = isDir, sizeBytes = size)
            }
            .sortedWith(compareBy<GuestEntry> { !it.isDir }.thenBy { it.name.lowercase() })
            .toList()

    /** Copies [hostFile] from the phone into [guestDirPath] in the guest via ADB. */
    suspend fun copyHostToGuest(
        context: Context,
        hostFile: File,
        guestDirPath: String,
        sharedMounted: Boolean,
        port: Int = PORT,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (!hostFile.isFile) throw IOException("Source file missing: ${hostFile.name}")
            val dstDir = guestDirPath.trimEnd('/').ifEmpty { "/sdcard/Download" }
            val dstPath = "$dstDir/${hostFile.name}"

            // Fast path when targeting the live shared folder (/sdcard/Host)
            if (sharedMounted) {
                tryCopyDirectToShared(hostFile, dstDir)?.let { return@runCatching it }
            }

            withConnection(context, port) { adb ->
                shell(adb, "mkdir -p ${quote(dstDir)}")
                try {
                    syncPush(adb, hostFile, dstPath)
                } catch (pushErr: IOException) {
                    val stagePath = "/data/local/tmp/.nb_xfer_${System.currentTimeMillis()}"
                    try {
                        syncPush(adb, hostFile, stagePath)
                        val mv = shell(
                            adb,
                            "su -c ${quote("mkdir -p ${quote(dstDir)} && cp -f ${quote(stagePath)} ${quote(dstPath)} && chmod 664 ${quote(dstPath)} && echo NB_OK")}",
                        )
                        if (!mv.contains("NB_OK")) throw pushErr
                    } finally {
                        runCatching { shell(adb, "rm -f ${quote(stagePath)}") }
                    }
                }
                dstPath
            }.getOrThrow()
        }
    }

    /** Copies [guestFilePath] from the guest into [hostDir] on the phone via ADB. */
    suspend fun copyGuestToHost(
        context: Context,
        guestFilePath: String,
        hostDir: File,
        sharedMounted: Boolean,
        port: Int = PORT,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val name = guestFilePath.substringAfterLast('/').ifBlank { "file" }
            if (!hostDir.isDirectory && !hostDir.mkdirs()) throw IOException("Cannot access ${hostDir.path}")
            val dst = File(hostDir, name)

            // Fast path when pulling from the live shared folder (/sdcard/Host)
            if (sharedMounted) {
                tryCopyDirectFromShared(guestFilePath, dst)?.let { return@runCatching it }
            }

            withConnection(context, port) { adb ->
                try {
                    syncPull(adb, guestFilePath, dst)
                } catch (pullErr: IOException) {
                    val stagePath = "/data/local/tmp/.nb_pull_${System.currentTimeMillis()}"
                    try {
                        val cp = shell(
                            adb,
                            "su -c ${quote("cp -f ${quote(guestFilePath)} ${quote(stagePath)} && chmod 644 ${quote(stagePath)} && echo NB_OK")}",
                        )
                        if (!cp.contains("NB_OK")) throw pullErr
                        syncPull(adb, stagePath, dst)
                    } finally {
                        runCatching { shell(adb, "rm -f ${quote(stagePath)}") }
                    }
                }
                dst
            }.getOrThrow()
        }
    }

    private fun isUnderSharedDir(guestDir: String): Boolean =
        guestDir == SharedFolder.GUEST_DIR || guestDir.startsWith(SharedFolder.GUEST_DIR + "/")

    internal fun tryCopyDirectToShared(hostFile: File, guestDir: String): String? {
        val dstDir = guestDir.trimEnd('/').ifEmpty { return null }
        if (!isUnderSharedDir(dstDir)) return null
        val rel = dstDir.removePrefix(SharedFolder.GUEST_DIR).trimStart('/')
        if (rel.contains("..")) return null
        val hostTargetDir = if (rel.isEmpty()) SharedFolder.hostDir() else File(SharedFolder.hostDir(), rel)
        if (!hostTargetDir.isDirectory && !hostTargetDir.mkdirs()) return null
        val directDst = File(hostTargetDir, hostFile.name)
        return if (runCatching { hostFile.copyTo(directDst, overwrite = true) }.isSuccess) "$dstDir/${hostFile.name}" else null
    }

    internal fun tryCopyDirectFromShared(guestFilePath: String, hostDst: File): File? {
        if (!guestFilePath.startsWith(SharedFolder.GUEST_DIR + "/")) return null
        val rel = guestFilePath.removePrefix(SharedFolder.GUEST_DIR + "/")
        if (rel.contains("..")) return null
        val directSrc = File(SharedFolder.hostDir(), rel)
        if (!directSrc.isFile || !directSrc.canRead()) return null
        return runCatching {
            directSrc.copyTo(hostDst, overwrite = true)
            hostDst
        }.getOrNull()
    }

    private fun pushIntoGuest(
        adb: VosAdb,
        src: File,
        guestDst: String,
        stageHostFile: File?,
        guestStagePath: String,
    ) {
        try {
            syncPush(adb, src, guestDst)
            return
        } catch (syncErr: IOException) {
            if (stageHostFile != null) {
                runCatching {
                    stageHostFile.parentFile?.mkdirs()
                    src.copyTo(stageHostFile, overwrite = true)
                    stageHostFile.setReadable(true, false)
                    val res = shell(adb, "cp -f ${quote(guestStagePath)} ${quote(guestDst)} && echo NB_OK")
                    if (res.contains("NB_OK")) return
                }
            }
            throw syncErr
        }
    }

    internal fun syncPush(adb: VosAdb, src: File, remotePath: String) {
        adb.openStream("sync:").use { stream ->
            val input = stream.openInputStream()
            syncPushToStream(
                src = src,
                remotePath = remotePath,
                write = { buf, len -> stream.write(buf, 0, len) },
                flush = { stream.flush() },
                input = input,
            )
            runCatching {
                stream.write(syncHeader("QUIT", 0), 0, 8)
                stream.flush()
            }
        }
    }

    private fun syncPull(adb: VosAdb, remotePath: String, dst: File) {
        adb.openStream("sync:").use { stream ->
            val input = stream.openInputStream()
            syncPullFromStream(
                remotePath = remotePath,
                dst = dst,
                write = { buf, len -> stream.write(buf, 0, len) },
                flush = { stream.flush() },
                input = input,
            )
            runCatching {
                stream.write(syncHeader("QUIT", 0), 0, 8)
                stream.flush()
            }
        }
    }

    internal fun syncPushToStream(
        src: File,
        remotePath: String,
        write: (ByteArray, Int) -> Unit,
        flush: () -> Unit,
        input: InputStream,
    ) {
        val sendArg = "$remotePath,$SYNC_FILE_MODE".toByteArray(Charsets.UTF_8)
        val sendHdr = syncHeader("SEND", sendArg.size)
        val sendPacket = ByteArray(8 + sendArg.size)
        System.arraycopy(sendHdr, 0, sendPacket, 0, 8)
        System.arraycopy(sendArg, 0, sendPacket, 8, sendArg.size)
        write(sendPacket, sendPacket.size)

        val pkt = ByteArray(8 + SYNC_DATA_MAX)
        src.inputStream().use { fileIn ->
            while (true) {
                val n = fileIn.read(pkt, 8, SYNC_DATA_MAX)
                if (n <= 0) break
                val hdr = syncHeader("DATA", n)
                System.arraycopy(hdr, 0, pkt, 0, 8)
                write(pkt, 8 + n)
            }
        }

        val mtimeSec = (src.lastModified() / 1000L).toInt()
        write(syncHeader("DONE", mtimeSec), 8)
        flush()

        val resp = readFully(input, 8)
        val id = String(resp, 0, 4, Charsets.US_ASCII)
        val len = syncLe32(resp, 4)
        when (id) {
            "OKAY" -> Unit
            "FAIL" -> {
                val msg = if (len > 0) String(readFully(input, len), Charsets.UTF_8) else "unknown error"
                throw IOException("ADB push failed: $msg")
            }
            else -> throw IOException("ADB sync: unexpected $id")
        }
    }

    internal fun syncPullFromStream(
        remotePath: String,
        dst: File,
        write: (ByteArray, Int) -> Unit,
        flush: () -> Unit,
        input: InputStream,
    ) {
        val recvArg = remotePath.toByteArray(Charsets.UTF_8)
        val recvHdr = syncHeader("RECV", recvArg.size)
        val recvPacket = ByteArray(8 + recvArg.size)
        System.arraycopy(recvHdr, 0, recvPacket, 0, 8)
        System.arraycopy(recvArg, 0, recvPacket, 8, recvArg.size)
        write(recvPacket, recvPacket.size)
        flush()

        dst.parentFile?.mkdirs()
        val part = File(dst.parentFile, ".nb_part_${System.currentTimeMillis()}_${dst.name}")
        try {
            part.outputStream().use { os ->
                while (true) {
                    val hdr = readFully(input, 8)
                    val id = String(hdr, 0, 4, Charsets.US_ASCII)
                    val len = syncLe32(hdr, 4)
                    when (id) {
                        "DATA" -> if (len > 0) os.write(readFully(input, len))
                        "DONE" -> break
                        "FAIL" -> {
                            val msg = if (len > 0) String(readFully(input, len), Charsets.UTF_8) else "unknown error"
                            throw IOException("ADB pull failed: $msg")
                        }
                        else -> throw IOException("ADB sync: unexpected $id")
                    }
                }
            }
            if (!part.renameTo(dst)) {
                part.copyTo(dst, overwrite = true)
                part.delete()
            }
        } catch (t: Throwable) {
            runCatching { part.delete() }
            throw t
        }
    }

    internal fun syncHeader(id: String, arg: Int): ByteArray =
        byteArrayOf(
            id[0].code.toByte(),
            id[1].code.toByte(),
            id[2].code.toByte(),
            id[3].code.toByte(),
            arg.toByte(),
            (arg ushr 8).toByte(),
            (arg ushr 16).toByte(),
            (arg ushr 24).toByte(),
        )

    internal fun syncLe32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or
            ((b[at + 1].toInt() and 0xFF) shl 8) or
            ((b[at + 2].toInt() and 0xFF) shl 16) or
            ((b[at + 3].toInt() and 0xFF) shl 24)

    /** Fallback: lists installed packages inside the guest via ADB when VosBridge is not connected. */
    suspend fun listLauncherApps(
        context: Context,
        port: Int = PORT,
    ): Result<List<io.greycode.vos.vm.GuestApp>> = withConnection(context, port) { adb ->
        val userPkgs = shell(adb, "pm list packages -3")
            .lineSequence()
            .map { it.trim().removePrefix("package:") }
            .filter { it.isNotEmpty() && !it.startsWith("io.greycode.vos.") }
            .toSet()
        val launchable = shell(adb, "cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER")
            .lineSequence()
            .mapNotNull { line ->
                val t = line.trim()
                if ('/' !in t) null else t.substringBefore('/')
            }
            .filter { it.contains('.') && !it.startsWith("io.greycode.vos.") }
            .distinct()
            .toList()
        val pkgs = if (launchable.isNotEmpty()) launchable else userPkgs.toList()
        pkgs.map { pkg ->
            val shortLabel = pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
            io.greycode.vos.vm.GuestApp(
                pkg = pkg,
                label = shortLabel,
                isSystem = pkg !in userPkgs,
            )
        }.sortedBy { it.label.lowercase() }
    }

    /** Fallback: launches a guest package via ADB monkey when VosBridge is not connected. */
    suspend fun launchApp(
        context: Context,
        pkg: String,
        port: Int = PORT,
    ): Result<Unit> = withConnection(context, port) { adb ->
        val safePkg = quote(pkg)
        val out = shell(adb, "monkey -p $safePkg -c android.intent.category.LAUNCHER 1")
        if (out.contains("No activities found") || out.contains("aborted")) {
            throw IOException("Could not launch $pkg")
        }
    }

    internal fun readFully(input: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(b, off, n - off)
            if (r < 0) throw IOException("Guest ADB closed the stream")
            off += r
        }
        return b
    }
}
