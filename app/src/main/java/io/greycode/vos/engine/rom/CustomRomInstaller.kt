package io.greycode.vos.engine.rom

import io.greycode.vos.engine.modern.GuestProps
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Unpacks and validates user-supplied custom ROM sources into a VM's guest directory:
 * - `.vrom` archives (`manifest.json` + `system.img` + optional `vendor.img`)
 * - `.zip` archives containing `system.img` (and optionally `vendor.img`)
 * - Raw ext4 or Android sparse `system.img` and `vendor.img` files
 */
object CustomRomInstaller {
    fun install(
        sysFile: File,
        venFile: File?,
        destDir: File,
        displayName: String,
        sdkHint: Int? = null,
        progress: (Float, String) -> Unit = { _, _ -> },
    ) {
        destDir.mkdirs()
        val sysDst = File(destDir, "system.img")
        val venDst = File(destDir, "vendor.img")
        val manifestDst = File(destDir, "manifest.json")

        var wroteManifest = false
        var vendorInstalled = false

        when {
            SparseImage.isZip(sysFile) -> {
                ZipFile(sysFile).use { zip ->
                    val manifestEntry = zip.getEntry("manifest.json")
                    val sysEntry = findImgEntry(zip, "system.img")
                        ?: throw IOException("The selected system archive has no system.img")
                    val venEntry = if (venFile == null) findImgEntry(zip, "vendor.img") else null

                    val sums = if (manifestEntry != null) {
                        val manifestText = zip.getInputStream(manifestEntry).bufferedReader().use { it.readText() }
                        manifestDst.writeText(manifestText)
                        wroteManifest = true
                        runCatching {
                            Json.parseToJsonElement(manifestText).jsonObject["sha256"]?.jsonObject
                                ?.mapValues { it.value.jsonPrimitive.content }
                        }.getOrNull().orEmpty()
                    } else {
                        emptyMap()
                    }

                    val entries = buildList {
                        if (venEntry != null) add(Triple("vendor.img", venEntry, venDst))
                        add(Triple("system.img", sysEntry, sysDst))
                    }
                    val totalNeed = entries.sumOf { it.second.size.coerceAtLeast(0L) }
                    checkSpace(destDir, totalNeed)

                    var done = 0L
                    for ((name, entry, dst) in entries) {
                        extractZipEntry(zip, entry, dst, sums[name]) { n ->
                            done += n
                            val pct = if (totalNeed > 0L) (done.toFloat() / totalNeed).coerceIn(0f, 0.9f) else 0.5f
                            progress(pct, "Unpacking $name · ${RomStore.mb(done)}")
                        }
                        SparseImage.unsparseInPlaceIfNeeded(dst) { p, t -> progress(0.7f + p * 0.15f, t) }
                        if (name == "vendor.img") vendorInstalled = true
                    }
                }
            }
            SparseImage.isSparse(sysFile) -> {
                checkSpace(destDir, sysFile.length())
                val part = File(sysDst.path + ".part")
                try {
                    SparseImage.unsparse(sysFile, part) { p, t -> progress(p * 0.7f, t) }
                    if (!part.renameTo(sysDst)) throw IOException("Could not save system.img")
                } finally {
                    part.delete()
                }
            }
            SparseImage.isExt4(sysFile) -> {
                installRawImage(sysFile, sysDst, "Staging system.img") { p, t -> progress(p * 0.7f, t) }
            }
            else -> throw IOException("System file is not a valid .vrom, .zip with system.img, or ext4/sparse .img")
        }

        if (venFile != null) {
            when {
                SparseImage.isZip(venFile) -> {
                    ZipFile(venFile).use { zip ->
                        val venEntry = findImgEntry(zip, "vendor.img")
                            ?: throw IOException("The selected vendor archive has no vendor.img")
                        val need = venEntry.size.coerceAtLeast(0L)
                        checkSpace(destDir, need)
                        var done = 0L
                        extractZipEntry(zip, venEntry, venDst, null) { n ->
                            done += n
                            val pct = if (need > 0L) 0.7f + (done.toFloat() / need).coerceIn(0f, 1f) * 0.25f else 0.85f
                            progress(pct, "Unpacking vendor.img · ${RomStore.mb(done)}")
                        }
                        SparseImage.unsparseInPlaceIfNeeded(venDst) { p, t -> progress(0.9f + p * 0.1f, t) }
                        vendorInstalled = true
                    }
                }
                SparseImage.isSparse(venFile) -> {
                    checkSpace(destDir, venFile.length())
                    val part = File(venDst.path + ".part")
                    try {
                        SparseImage.unsparse(venFile, part) { p, t -> progress(0.7f + p * 0.25f, t) }
                        if (!part.renameTo(venDst)) throw IOException("Could not save vendor.img")
                    } finally {
                        part.delete()
                    }
                    vendorInstalled = true
                }
                SparseImage.isExt4(venFile) -> {
                    installRawImage(venFile, venDst, "Staging vendor.img") { p, t -> progress(0.7f + p * 0.25f, t) }
                    vendorInstalled = true
                }
                else -> throw IOException("Vendor file is not a valid .zip with vendor.img or ext4/sparse .img")
            }
        } else if (!vendorInstalled && venDst.isFile) {
            // Leave any existing vendor.img untouched only if installed above
        }

        if (!wroteManifest) {
            val sdk = sdkHint ?: 33
            manifestDst.writeText(
                """{"kind":"waydroid","name":"${escapeJson(displayName)}","androidVersion":"${GuestProps.release(sdk)}","apiLevel":$sdk}""" + "\n",
            )
        }
        progress(1f, "ROM ready")
    }

    fun readManifestApiLevel(guestDir: File): Int? {
        val f = File(guestDir, "manifest.json")
        if (!f.isFile) return null
        return runCatching {
            Json.parseToJsonElement(f.readText()).jsonObject["apiLevel"]?.jsonPrimitive?.intOrNull
        }.getOrNull()
    }

    internal fun findImgEntry(zip: ZipFile, imgName: String): ZipEntry? {
        zip.getEntry(imgName)?.takeIf { !it.isDirectory }?.let { return it }
        val suffix = "/$imgName"
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val e = entries.nextElement()
            if (!e.isDirectory && e.name.replace('\\', '/').endsWith(suffix)) return e
        }
        return null
    }

    private fun installRawImage(src: File, dst: File, label: String, progress: (Float, String) -> Unit) {
        if (dst.exists() && !dst.delete()) throw IOException("Could not replace ${dst.name}")
        if (src.renameTo(dst)) {
            progress(1f, label)
            return
        }
        checkSpace(dst.parentFile ?: dst, src.length())
        val part = File(dst.path + ".part")
        try {
            val total = src.length()
            src.inputStream().use { input ->
                part.outputStream().buffered(1 shl 18).use { os ->
                    val buf = ByteArray(1 shl 18)
                    var done = 0L
                    var reported = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        os.write(buf, 0, n)
                        done += n
                        if (done - reported > 16_000_000L) {
                            reported = done
                            val pct = if (total > 0L) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
                            progress(pct, "$label · ${RomStore.mb(done)}")
                        }
                    }
                }
            }
            if (!part.renameTo(dst)) throw IOException("Could not save ${dst.name}")
        } finally {
            part.delete()
        }
    }

    private fun extractZipEntry(
        zip: ZipFile,
        entry: ZipEntry,
        out: File,
        expectedSha256: String?,
        onBytes: (Long) -> Unit,
    ) {
        val part = File(out.path + ".part")
        val md = if (expectedSha256 != null) MessageDigest.getInstance("SHA-256") else null
        try {
            zip.getInputStream(entry).use { input ->
                part.outputStream().buffered(1 shl 18).use { os ->
                    val buf = ByteArray(1 shl 18)
                    var pending = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        md?.update(buf, 0, n)
                        os.write(buf, 0, n)
                        pending += n
                        if (pending > 20_000_000L) {
                            onBytes(pending)
                            pending = 0L
                        }
                    }
                    if (pending > 0L) onBytes(pending)
                }
            }
            if (expectedSha256 != null && md != null) {
                val actual = md.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(expectedSha256, ignoreCase = true)) {
                    throw IOException("${out.name} is damaged (checksum mismatch)")
                }
            }
            if (out.exists() && !out.delete()) throw IOException("Could not replace ${out.name}")
            if (!part.renameTo(out)) throw IOException("Could not save ${out.name}")
        } finally {
            part.delete()
        }
    }

    private fun checkSpace(dir: File, need: Long) {
        if (need <= 0L) return
        val free = dir.usableSpace
        if (free > 0L && free < need + 1_000_000_000L) {
            throw IOException("Not enough free storage: needs ${RomStore.mb(need + 1_000_000_000L)}, ${RomStore.mb(free)} free")
        }
    }

    private fun escapeJson(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"")
}
