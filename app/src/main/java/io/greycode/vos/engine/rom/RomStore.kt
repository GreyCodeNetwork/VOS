package io.greycode.vos.engine.rom

import android.content.Context
import android.net.Uri
import io.greycode.vos.vm.Catalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * Downloaded system images, shared by every machine that uses them: filesDir/roms/<romId>.
 * Runs in the machine's process, where the foreground service keeps long downloads alive.
 */
class RomStore(private val context: Context) {
    private val dir = File(context.filesDir, "roms").apply { mkdirs() }

    fun fileFor(rom: Catalog.Rom, vmId: String): File = when (rom.source) {
        // Imports belong to one machine.
        Catalog.Source.Import -> File(dir, "import-$vmId.vrom")
        else -> File(dir, rom.id + ".vrom")
    }

    fun customStageFile(vmId: String, role: String): File = File(dir, "custom-$vmId-$role.dl")

    fun deleteCustomStage(vmId: String) {
        customStageFile(vmId, "system").delete()
        File(customStageFile(vmId, "system").path + ".part").delete()
        customStageFile(vmId, "vendor").delete()
        File(customStageFile(vmId, "vendor").path + ".part").delete()
    }

    /**
     * Acquires a custom ROM source (http/https URL or local content:// URI / file path) into
     * [customStageFile] for [vmId] and [role] (`system` or `vendor`).
     */
    suspend fun acquireCustomSource(
        vmId: String,
        role: String,
        source: String,
        label: String,
        progress: (Float, String) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val out = customStageFile(vmId, role)
        if (out.isFile && out.length() > 0) return@withContext out
        val trimmed = source.trim()
        if (isHttpUrl(trimmed)) {
            downloadCustom(trimmed, out, label, progress)
        } else if (trimmed.startsWith("/")) {
            val local = File(trimmed)
            if (!local.isFile) throw IOException("File not found: $trimmed")
            val part = File(out.path + ".part")
            local.inputStream().use { input ->
                part.outputStream().use { os -> copy(input, os, 0, local.length(), label, progress) }
            }
            if (!part.renameTo(out)) throw IOException("Could not stage ${local.name}")
        } else {
            copyImport(trimmed, out, label, progress)
        }
        out
    }

    /** Makes sure the ROM file is on disk and returns it. [progress] gets 0..1 and a status line. */
    suspend fun ensure(rom: Catalog.Rom, vmId: String, importUri: String?, progress: (Float, String) -> Unit): File =
        withContext(Dispatchers.IO) {
            val out = fileFor(rom, vmId)
            if (out.isFile && out.length() > 0) return@withContext out
            when (val src = rom.source) {
                is Catalog.Source.File -> {
                    // Copied to the phone by USB: read it where it is instead of downloading
                    findLocal(src.bytes, src.sha256, progress)?.let { return@withContext it }
                    download(src, out, "Downloading system", progress)
                }
                is Catalog.Source.Waydroid -> throw IOException("This system is two files (ensureWaydroid)")
                Catalog.Source.Import -> copyImport(importUri ?: throw IOException("No ROM file was chosen"), out, "Copying ROM file", progress)
            }
            out
        }

    /** Both zips of a Waydroid system (system, vendor), kept for every machine that uses them. */
    suspend fun ensureWaydroid(src: Catalog.Source.Waydroid, progress: (Float, String) -> Unit): Pair<File, File> =
        withContext(Dispatchers.IO) {
            val share = src.system.bytes.toFloat() / src.bytes
            val system = ensureZip(src.system, "Downloading system") { p, t -> progress(p * share, t) }
            val vendor = ensureZip(src.vendor, "Downloading vendor") { p, t -> progress(share + p * (1 - share), t) }
            system to vendor
        }

    /** Downloads a single file source under [fileName] (used for single-file backup mirrors). */
    suspend fun ensureFile(src: Catalog.Source.File, fileName: String, progress: (Float, String) -> Unit): File =
        withContext(Dispatchers.IO) {
            val out = File(dir, fileName)
            if (out.isFile && out.length() == src.bytes) return@withContext out
            findLocal(src.bytes, src.sha256, progress)?.let { return@withContext it }
            download(src, out, "Downloading backup system", progress)
            out
        }

    private suspend fun ensureZip(src: Catalog.Source.File, label: String, progress: (Float, String) -> Unit): File {
        val out = File(dir, zipName(src.url))
        if (out.isFile && out.length() == src.bytes) return out
        findLocal(src.bytes, src.sha256, progress)?.let { return it }
        download(src, out, label, progress)
        return out
    }

    /**
     * A download the user already copied to the phone (by USB): any file of the exact size in
     * /sdcard/VOS/roms or /sdcard/Download whose SHA-256 matches. Read in place, not copied.
     */
    private fun findLocal(bytes: Long, sha256: String, progress: (Float, String) -> Unit): File? {
        @Suppress("DEPRECATION")
        val sd = android.os.Environment.getExternalStorageDirectory()
        val dirs = listOf(File(sd, "VOS/roms"), File(sd, "Download"), File(sd, "VOS"))
        for (d in dirs) {
            val files = runCatching { d.listFiles() }.getOrNull() ?: continue
            for (f in files) {
                if (!f.isFile || f.length() != bytes) continue
                progress(0f, "Checking ${f.name}")
                if (runCatching { sha256(f) }.getOrNull().equals(sha256, ignoreCase = true)) return f
            }
        }
        return null
    }

    fun delete(rom: Catalog.Rom, vmId: String) {
        if (rom.source == Catalog.Source.Import) fileFor(rom, vmId).delete()
    }

    private suspend fun download(src: Catalog.Source.File, out: File, label: String, progress: (Float, String) -> Unit) {
        val part = File(out.path + ".part")
        val need = src.bytes - RangeDownload.bytesOnDisk(part, src.bytes) + 200_000_000L
        if (dir.usableSpace < need) {
            throw IOException("Not enough free storage: the download needs ${mb(need)}, ${mb(dir.usableSpace)} free")
        }
        // A download that an older version left as one unfinished stream is finished that way.
        val oneStream = part.length() in 1 until src.bytes && !RangeDownload.segFile(part).exists()
        val inRanges = src.bytes >= PARALLEL_MIN && !oneStream &&
            RangeDownload(part, src.bytes) { from, to -> open(src.url, from, to) }.run { done ->
                progress((done.toFloat() / src.bytes).coerceAtMost(0.99f), "$label · ${mb(done)} / ${mb(src.bytes)}")
            }
        if (!inRanges) downloadOneStream(src, part, label, progress)
        progress(1f, "Checking download")
        val sha = sha256(part)
        if (!sha.equals(src.sha256, ignoreCase = true)) {
            part.delete()
            throw IOException("The download is damaged (checksum mismatch). Start the machine again to retry.")
        }
        if (!part.renameTo(out)) throw IOException("Could not save the system file")
    }

    private suspend fun downloadOneStream(src: Catalog.Source.File, part: File, label: String, progress: (Float, String) -> Unit) {
        val conn = open(src.url, part.length())
        val resumed = conn.responseCode == HttpURLConnection.HTTP_PARTIAL
        if (!resumed) part.delete()
        conn.inputStream.use { input ->
            java.io.FileOutputStream(part, resumed).use { os ->
                copy(input, os, part.length(), src.bytes, label, progress)
            }
        }
    }

    private suspend fun downloadCustom(url: String, out: File, label: String, progress: (Float, String) -> Unit) {
        val part = File(out.path + ".part")
        val existing = part.length()
        val conn = connect(url, existing, -1)
        try {
            val resumed = existing > 0L && conn.responseCode == HttpURLConnection.HTTP_PARTIAL
            if (!resumed && existing > 0L) part.delete()
            val bodyLen = conn.contentLengthLong
            val total = if (bodyLen > 0L) (if (resumed) existing + bodyLen else bodyLen) else -1L
            if (bodyLen > 0L && dir.usableSpace < bodyLen + 200_000_000L) {
                throw IOException("Not enough free storage: the download needs ${mb(bodyLen + 200_000_000L)}, ${mb(dir.usableSpace)} free")
            }
            conn.inputStream.use { input ->
                java.io.FileOutputStream(part, resumed).use { os ->
                    copy(input, os, if (resumed) existing else 0L, total, label, progress)
                }
            }
        } finally {
            conn.disconnect()
        }
        if (part.length() <= 0L) {
            part.delete()
            throw IOException("Downloaded file from link is empty")
        }
        if (!part.renameTo(out)) throw IOException("Could not save the downloaded ROM file")
    }

    private suspend fun copyImport(uri: String, out: File, label: String = "Copying ROM file", progress: (Float, String) -> Unit) {
        val part = File(out.path + ".part")
        val cr = context.contentResolver
        val size = runCatching { cr.openFileDescriptor(Uri.parse(uri), "r")?.use { it.statSize } }.getOrNull() ?: -1L
        if (size > 0L && dir.usableSpace < size + 200_000_000L) {
            throw IOException("Not enough free storage: needs ${mb(size + 200_000_000L)}, ${mb(dir.usableSpace)} free")
        }
        (cr.openInputStream(Uri.parse(uri)) ?: throw IOException("The chosen file can no longer be read")).use { input ->
            part.outputStream().use { os -> copy(input, os, 0, size, label, progress) }
        }
        if (!part.renameTo(out)) throw IOException("Could not save the ROM file")
    }

    private suspend fun copy(input: java.io.InputStream, os: java.io.OutputStream, start: Long, total: Long, label: String, progress: (Float, String) -> Unit) {
        val buf = ByteArray(1 shl 16)
        var done = start
        var last = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            os.write(buf, 0, n)
            done += n
            if (done - last > 4_000_000) {
                last = done
                coroutineContext.ensureActive()
                val f = if (total > 0) (done.toFloat() / total).coerceAtMost(0.99f) else 0f
                progress(f, if (total > 0) "$label · ${mb(done)} / ${mb(total)}" else "$label · ${mb(done)}")
            }
        }
    }

    /** The original host first, then VOS's GitHub copy (roms release) if there is one. */
    private fun open(url: String, from: Long, to: Long = -1): HttpURLConnection = try {
        connect(url, from, to)
    } catch (e: IOException) {
        val mirror = Catalog.mirrorOf(url) ?: throw e
        try {
            connect(mirror, from, to)
        } catch (_: IOException) {
            throw e
        }
    }

    private fun connect(url: String, from: Long, to: Long): HttpURLConnection {
        var current = url
        repeat(6) {
            val c = URL(current).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            // SourceForge serves an HTML page instead of the file to browser-like clients.
            c.setRequestProperty("User-Agent", "curl/8.5.0")
            c.connectTimeout = 20_000
            c.readTimeout = 60_000
            if (to >= 0) c.setRequestProperty("Range", "bytes=$from-$to")
            else if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
            val code = c.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) throw IOException("Redirect without Location header (HTTP $code)")
                current = URL(URL(current), loc).toString()
                return@repeat
            }
            if (code !in 200..299) {
                c.disconnect()
                throw IOException("Download failed (HTTP $code)")
            }
            return c
        }
        throw IOException("Too many redirects while downloading")
    }

    companion object {
        /** Smaller files are not worth splitting. */
        private const val PARALLEL_MIN = 32_000_000L

        fun isHttpUrl(raw: String): Boolean {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
                return false
            }
            val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return false
            return !parsed.host.isNullOrBlank()
        }

        /** "…/x-vendor.zip/download" -> "x-vendor.zip": systems with the same vendor share its download. */
        fun zipName(url: String) = url.removeSuffix("/download").substringAfterLast('/')

        fun mb(b: Long) = if (b >= 1_000_000_000) String.format(java.util.Locale.US, "%.2f GB", b / 1e9) else "${b / 1_000_000} MB"

        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { i ->
                val buf = ByteArray(1 shl 20)
                while (true) {
                    val n = i.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
