package io.greycode.vos.adb

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/**
 * Talks to this host phone's own `adbd` over Wireless debugging (or local ADB TCP when enabled)
 * using VOS's saved keypair (`filesDir/adb`) for silent installation and removal of stub APKs.
 */
object HostAdb {
    private const val TAG = "VosHostAdb"
    private const val OP_TIMEOUT_MS = 25_000L
    private const val SHELL_DONE_MARKER = "__VOS_HOST_DONE__"

    fun hasPairedIdentity(context: Context): Boolean =
        File(context.filesDir, "adb/cert.pem").isFile && File(context.filesDir, "adb/private.key").isFile

    suspend fun <T> withConnection(
        context: Context,
        connectTimeoutMs: Long = 3_500L,
        block: (VosAdb) -> T,
    ): Result<T> = withContext(Dispatchers.IO) {
        runCatching {
            if (!hasPairedIdentity(context)) {
                throw IOException("Wireless debugging is not paired")
            }
            val result = withTimeoutOrNull(OP_TIMEOUT_MS) {
                val adb = VosAdb.newConnection(context).apply {
                    setThrowOnUnauthorised(true)
                }
                try {
                    val tcpPort = readAdbTcpPort()
                    val tcpOk = tcpPort > 0 && runCatching { adb.connect("127.0.0.1", tcpPort) }.getOrElse { e ->
                        Log.w(TAG, "connect(127.0.0.1:$tcpPort) failed: ${e.message}")
                        false
                    }
                    val tlsOk = if (tcpOk) true else runCatching { adb.connectTls(context, connectTimeoutMs) }.getOrElse { e ->
                        Log.w(TAG, "connectTls failed: ${e.message}")
                        false
                    }
                    if (!tlsOk) {
                        throw IOException("Host ADB is unavailable (TLS not ready, tcpPort=$tcpPort)")
                    }
                    block(adb)
                } finally {
                    // Disconnect with a short guard so libadb socket teardown cannot block callers.
                    withTimeoutOrNull(2_000L) { runCatching { adb.disconnect() } }
                }
            } ?: throw IOException("Host ADB timed out")
            result
        }.onFailure { err ->
            Log.w(TAG, "HostAdb operation failed: ${err.message}")
        }
    }

    private fun readAdbTcpPort(): Int = runCatching {
        val sp = Class.forName("android.os.SystemProperties")
        val get = sp.getMethod("get", String::class.java, String::class.java)
        for (prop in arrayOf("service.adb.tcp.port", "persist.adb.tcp.port")) {
            val v = (get.invoke(null, prop, "") as? String)?.trim()?.toIntOrNull() ?: 0
            if (v in 1..65535) return@runCatching v
        }
        0
    }.getOrDefault(0)

    /**
     * Runs a non-interactive shell command and returns as soon as [SHELL_DONE_MARKER] or EOF arrives,
     * avoiding hangs if `adbd` leaves the shell stream open after the child exits.
     */
    private fun shellWithMarker(adb: VosAdb, command: String): String {
        val full = "($command); printf '\\n$SHELL_DONE_MARKER=%d\\n' \$?"
        return adb.openStream("shell:$full").use { stream ->
            val out = ByteArrayOutputStream()
            val input = stream.openInputStream()
            val buf = ByteArray(4096)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    val cur = out.toString(Charsets.UTF_8.name())
                    if (cur.contains("$SHELL_DONE_MARKER=")) {
                        val after = cur.substringAfter("$SHELL_DONE_MARKER=")
                        if (after.contains('\n') || after.contains('\r')) break
                    }
                }
            } catch (e: IOException) {
                if (!stream.isClosed && out.size() == 0) throw e
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    fun installApk(adb: VosAdb, apkFile: File) {
        val remotePath = "/data/local/tmp/.nb_stub_${System.currentTimeMillis()}_${apkFile.name.replace(Regex("[^A-Za-z0-9._-]"), "_")}"
        GuestAdb.syncPush(adb, apkFile, remotePath)
        val out = shellWithMarker(
            adb,
            "pm install -r -d ${GuestAdb.quote(remotePath)}; rc=\$?; rm -f ${GuestAdb.quote(remotePath)}; exit \$rc",
        )
        if (!out.contains("Success")) {
            throw IOException(out.trim().ifBlank { "ADB pm install failed" })
        }
        Log.i(TAG, "ADB pm install succeeded for ${apkFile.name}")
    }

    fun uninstallPackage(adb: VosAdb, packageName: String) {
        val out = shellWithMarker(adb, "pm uninstall ${GuestAdb.quote(packageName)}")
        if (!out.contains("Success") && !out.contains("Unknown package", ignoreCase = true)) {
            throw IOException(out.trim().ifBlank { "ADB pm uninstall failed" })
        }
        Log.i(TAG, "ADB pm uninstall succeeded for $packageName")
    }
}
