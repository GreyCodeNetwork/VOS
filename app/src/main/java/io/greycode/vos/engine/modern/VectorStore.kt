package io.greycode.vos.engine.modern

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Downloads and caches JingMatrix/Vector v2.2 on demand outside the host APK so VOS does not
 * bundle third-party Zygisk/Xposed APKs or libzygisk.so directly inside its own package.
 * Verified against the upstream release archive's SHA-256 before extraction.
 */
object VectorStore {
    private const val TAG = "VectorStore"
    private const val URL_RELEASE =
        "https://github.com/JingMatrix/Vector/releases/download/v2.2/Vector-v2.2-3080-Release.zip"
    private const val EXPECTED_SHA256 =
        "9ee8323575d615f7b3f1076ff60b2a63a49390ef11881b52632311a37f6f79cc"
    private const val MARKER = ".ready"

    private val REQUIRED_FILES = listOf(
        "daemon.apk",
        "manager.apk",
        "module.prop",
        "framework/vector.dex",
        "libvos_vector.so",
        "libvos_vector_daemon.so",
    )

    fun dir(context: Context): File = File(context.filesDir, "addons/vector")

    /** Returns the cached Vector directory when already downloaded and verified, or null. */
    fun cachedDir(context: Context): File? {
        val root = dir(context)
        val marker = File(root, MARKER)
        if (!marker.isFile || runCatching { marker.readText().trim() }.getOrNull() != EXPECTED_SHA256) {
            return null
        }
        return if (REQUIRED_FILES.all { File(root, it).isFile }) root else null
    }

    /** Ensures Vector v2.2 is downloaded, SHA-256 verified, and extracted for guest staging. */
    suspend fun ensureReady(context: Context, onStatus: (String) -> Unit = {}): File? =
        withContext(Dispatchers.IO) {
            cachedDir(context)?.let { return@withContext it }

            val root = dir(context)
            root.mkdirs()
            val zipFile = File(root, "vector.zip.part")
            try {
                onStatus("Downloading Vector v2.2…")
                val digest = downloadWithRedirects(URL_RELEASE, zipFile)
                if (!digest.equals(EXPECTED_SHA256, ignoreCase = true)) {
                    Log.w(TAG, "Vector SHA-256 mismatch: got $digest, expected $EXPECTED_SHA256")
                    zipFile.delete()
                    return@withContext null
                }

                onStatus("Preparing Vector v2.2…")
                extractArchive(zipFile, root)
                if (REQUIRED_FILES.any { !File(root, it).isFile }) {
                    Log.w(TAG, "Vector archive missing expected arm64 files")
                    return@withContext null
                }
                File(root, MARKER).writeText(EXPECTED_SHA256)
                root
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to fetch Vector v2.2: ${t.message}")
                null
            } finally {
                zipFile.delete()
            }
        }

    private fun downloadWithRedirects(initialUrl: String, dst: File): String {
        var url = initialUrl
        var redirects = 0
        while (redirects < 6) {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
            }
            val code = conn.responseCode
            if (code in 301..308) {
                val loc = conn.getHeaderField("Location") ?: error("Redirect missing Location")
                conn.disconnect()
                url = URL(URL(url), loc).toString()
                redirects++
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                error("HTTP $code downloading Vector")
            }
            val md = MessageDigest.getInstance("SHA-256")
            conn.inputStream.use { input ->
                FileOutputStream(dst).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }
            conn.disconnect()
            return md.digest().joinToString("") { "%02x".format(it) }
        }
        error("Too many redirects downloading Vector")
    }

    private fun extractArchive(zipPath: File, root: File) {
        val entries = mapOf(
            "daemon.apk" to "daemon.apk",
            "manager.apk" to "manager.apk",
            "module.prop" to "module.prop",
            "framework/vector.dex" to "framework/vector.dex",
            "lib/arm64-v8a/libzygisk.so" to "libvos_vector.so",
        )
        ZipFile(zipPath).use { zip ->
            for ((srcName, dstRel) in entries) {
                val entry = zip.getEntry(srcName) ?: error("Missing $srcName in Vector archive")
                val out = File(root, dstRel)
                out.parentFile?.mkdirs()
                zip.getInputStream(entry).use { i ->
                    FileOutputStream(out).use { o -> i.copyTo(o) }
                }
            }
        }
        // Extract libdaemon.so out of daemon.apk so vectord can load it from /system/lib64 on A14+.
        val daemonApk = File(root, "daemon.apk")
        ZipFile(daemonApk).use { apk ->
            val entry = apk.getEntry("lib/arm64-v8a/libdaemon.so")
                ?: error("Missing lib/arm64-v8a/libdaemon.so in daemon.apk")
            val out = File(root, "libvos_vector_daemon.so")
            apk.getInputStream(entry).use { i ->
                FileOutputStream(out).use { o -> i.copyTo(o) }
            }
        }
    }
}
