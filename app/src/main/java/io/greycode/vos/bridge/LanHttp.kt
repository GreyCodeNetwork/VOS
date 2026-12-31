package io.greycode.vos.bridge

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.URLDecoder
import java.security.MessageDigest

/**
 * Minimal, strict HTTP/1.1 request parser for [LanDrop] (no Android classes so it can be unit tested).
 *
 * Adapted from Droidmony's LanHttp design: validates the ephemeral token in constant time,
 * rejects path traversal, control characters, chunked transfers, and oversized uploads.
 */
object LanHttp {
    const val MAX_HEADER_BYTES = 16 * 1024
    const val MAX_UPLOAD_BYTES = 4L * 1024 * 1024 * 1024 // 4 GiB

    class HttpError(val status: Int, val reason: String) : Exception("$status $reason")

    data class RequestHead(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
    )

    sealed interface Route {
        data object Page : Route
        data class Upload(val fileName: String, val contentLength: Long) : Route
    }

    /** Reads bytes up to `\r\n\r\n` without consuming the body. */
    fun readHead(input: InputStream): RequestHead {
        val buf = ByteArrayOutputStream(512)
        var state = 0
        while (state < 4) {
            val b = input.read()
            if (b < 0) throw EOFException("Connection closed before request header completed")
            buf.write(b)
            if (buf.size() > MAX_HEADER_BYTES) throw HttpError(431, "Header Too Large")
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
        }
        return parseHead(buf.toByteArray().toString(Charsets.ISO_8859_1))
    }

    fun parseHead(raw: String): RequestHead {
        val lines = raw.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) throw HttpError(400, "Bad Request")
        val reqParts = lines.first().split(' ')
        if (reqParts.size < 2) throw HttpError(400, "Bad Request")
        val method = reqParts[0].uppercase()
        val target = reqParts[1]
        val qIdx = target.indexOf('?')
        val path = if (qIdx >= 0) target.substring(0, qIdx) else target
        val query = if (qIdx >= 0) parseQuery(target.substring(qIdx + 1)) else emptyMap()
        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val colon = lines[i].indexOf(':')
            if (colon <= 0) continue
            val k = lines[i].substring(0, colon).trim().lowercase()
            val v = lines[i].substring(colon + 1).trim()
            headers[k] = v
        }
        return RequestHead(method, path, query, headers)
    }

    fun parse(head: RequestHead, expectedToken: String): Route {
        return when (head.method) {
            "GET" -> {
                if (head.path != "/" && head.path != "/index.html") {
                    throw HttpError(404, "Not Found")
                }
                val token = head.query["token"] ?: head.headers["x-token"].orEmpty()
                if (!tokenEquals(token, expectedToken)) {
                    throw HttpError(403, "Forbidden")
                }
                Route.Page
            }
            "POST" -> {
                if (head.path != "/upload") throw HttpError(404, "Not Found")
                val token = head.headers["x-token"] ?: head.query["token"].orEmpty()
                if (!tokenEquals(token, expectedToken)) {
                    throw HttpError(403, "Forbidden")
                }
                val te = head.headers["transfer-encoding"]
                if (!te.isNullOrBlank()) throw HttpError(411, "Length Required")
                val len = head.headers["content-length"]?.toLongOrNull()
                    ?: throw HttpError(411, "Length Required")
                if (len <= 0L) throw HttpError(400, "Empty Upload")
                if (len > MAX_UPLOAD_BYTES) throw HttpError(413, "File Too Large")
                val name = sanitizeFileName(head.query["name"].orEmpty())
                    ?: throw HttpError(400, "Bad File Name")
                Route.Upload(name, len)
            }
            else -> throw HttpError(405, "Method Not Allowed")
        }
    }

    /** Strips paths/control chars and rejects empty or traversal names. */
    fun sanitizeFileName(raw: String): String? {
        if (raw.isBlank()) return null
        val cleaned = raw
            .replace('\\', '/')
            .substringAfterLast('/')
            .filter { ch -> ch >= ' ' && ch != '\u007f' }
            .trim()
            .trim('.')
        if (cleaned.isEmpty() || cleaned.length > 180) return null
        if (cleaned.contains("..")) return null
        if (cleaned == "." || cleaned.startsWith('/')) return null
        val safe = cleaned.replace(Regex("""[<>:"|?*]"""), "_")
        return safe.takeIf { it.isNotBlank() }
    }

    /** Ranks network interface names so Wi-Fi appears before hotspot and USB/Ethernet. */
    fun interfaceRank(name: String): Int {
        val n = name.lowercase()
        return when {
            n.startsWith("wlan") -> 0
            n.startsWith("swlan") || n.startsWith("ap") || n.startsWith("softap") -> 1
            n.startsWith("rndis") || n.startsWith("ncm") || n.startsWith("usb") || n.startsWith("eth") -> 2
            else -> 3
        }
    }

    private val SKIP_PREFIXES = listOf("tun", "ppp", "rmnet", "ccmni", "clat", "dummy", "lo", "p2p")

    fun shouldSkipInterface(name: String): Boolean {
        val n = name.lowercase()
        return SKIP_PREFIXES.any { n.startsWith(it) }
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq) else pair
            val v = if (eq >= 0) pair.substring(eq + 1) else ""
            val dk = decodeParam(k)
            val dv = decodeParam(v)
            if (dk.isNotEmpty()) out[dk] = dv
        }
        return out
    }

    private fun decodeParam(s: String): String =
        runCatching { URLDecoder.decode(s, Charsets.UTF_8.name()) }.getOrDefault("")

    private fun tokenEquals(actual: String, expected: String): Boolean {
        if (actual.isEmpty() || expected.isEmpty()) return false
        return MessageDigest.isEqual(
            actual.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8),
        )
    }
}
