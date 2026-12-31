package io.greycode.vos.host

import android.content.Context
import io.greycode.vos.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * ETag-cached GitHub Releases checker for VOS.
 * Sends no device identifiers or user data (only standard Accept/User-Agent headers).
 */
object AppUpdates {
    private const val MAX_BYTES = 2 * 1024 * 1024

    private fun cacheFile(context: Context) = File(context.cacheDir, "vos-releases.json")
    private fun etagFile(context: Context) = File(context.cacheDir, "vos-releases.etag")

    /** Returns the newest release newer than this APK, or null if up to date. */
    fun check(context: Context): ReleaseCheck.Release? {
        val conn = URL(ReleaseCheck.API_URL).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 8_000
            conn.readTimeout = 12_000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "VOS/${BuildConfig.VERSION_NAME}")
            val cached = cacheFile(context)
            val etag = etagFile(context)
            if (cached.isFile && etag.isFile) {
                etag.readText().trim().takeIf { it.isNotEmpty() }?.let {
                    conn.setRequestProperty("If-None-Match", it)
                }
            }
            val body = when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> cached.readText()
                HttpURLConnection.HTTP_OK -> {
                    val out = ByteArrayOutputStream(8192)
                    conn.inputStream.use { inp ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            if (out.size() > MAX_BYTES) throw IOException("Response too large")
                        }
                    }
                    val text = out.toString("UTF-8")
                    // Validate JSON before replacing cache.
                    ReleaseCheck.parseReleases(text)
                    cached.writeText(text)
                    etag.writeText(conn.getHeaderField("ETag").orEmpty())
                    text
                }
                else -> throw IOException("GitHub returned HTTP $code")
            }
            return ReleaseCheck.newerThan(body, BuildConfig.VERSION_NAME).firstOrNull()
        } finally {
            conn.disconnect()
        }
    }

    /** Returns the latest cached update without making a network request. */
    fun cachedLatest(context: Context): ReleaseCheck.Release? = runCatching {
        val f = cacheFile(context)
        if (!f.isFile) null else ReleaseCheck.newerThan(f.readText(), BuildConfig.VERSION_NAME).firstOrNull()
    }.getOrNull()
}
