package io.greycode.vos.bridge

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Ephemeral LAN HTTP server for browser drag-and-drop APK and file delivery with zero extra
 * Android permissions.
 *
 * Adapted from Droidmony's LanDrop.kt and styled for VOS.
 */
class LanDrop(
    private val context: Context,
    private val ttlMs: Long = 10 * 60_000L,
    private val onExpired: (() -> Unit)? = null,
) : Closeable {
    data class CandidateIp(val iface: String, val ip: String)
    data class Received(val file: File, val name: String, val size: Long) {
        val isApk: Boolean get() = name.endsWith(".apk", ignoreCase = true)
    }

    data class Snapshot(
        val open: Boolean = false,
        val port: Int = 0,
        val token: String = "",
        val ips: List<CandidateIp> = emptyList(),
        val activeFile: String? = null,
        val activeProgress: Float = 0f,
        val files: List<Received> = emptyList(),
    )

    val token: String = ByteArray(16)
        .also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    private val server = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(0))
    }
    val port: Int = server.localPort

    private val dir = dir(context).apply { mkdirs() }
    private val pool = Executors.newCachedThreadPool()
    private val uploading = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var activeSock: Socket? = null
    @Volatile private var deadline: Long = System.currentTimeMillis() + ttlMs

    private val _state = MutableStateFlow(
        Snapshot(open = true, port = port, token = token, ips = ipv4Candidates()),
    )
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    init {
        tidy(context)
        pool.execute {
            while (!closed.get()) {
                val sock = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                pool.execute { sock.use { handle(it) } }
            }
        }
        pool.execute {
            while (!closed.get()) {
                try {
                    Thread.sleep(1_000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!uploading.get() && System.currentTimeMillis() >= deadline) {
                    close()
                    main.post { onExpired?.invoke() }
                    break
                }
            }
        }
    }

    fun urlFor(ip: String): String = "http://$ip:$port/?token=$token"

    private fun touch() {
        deadline = System.currentTimeMillis() + ttlMs
    }

    private fun update(transform: (Snapshot) -> Snapshot) {
        val next = transform(_state.value)
        _state.value = next
    }

    private fun handle(sock: Socket) {
        sock.soTimeout = 30_000
        val inp = BufferedInputStream(sock.getInputStream(), 64 * 1024)
        val out = sock.getOutputStream()
        try {
            val route = LanHttp.parse(LanHttp.readHead(inp), token)
            touch()
            when (route) {
                LanHttp.Route.Page -> reply(out, 200, "OK", "text/html; charset=utf-8", html().toByteArray(Charsets.UTF_8))
                is LanHttp.Route.Upload -> receive(sock, inp, out, route)
            }
        } catch (e: LanHttp.HttpError) {
            runCatching { reply(out, e.status, e.reason, "text/plain; charset=utf-8", e.reason.toByteArray(Charsets.UTF_8)) }
        } catch (_: Exception) {
            runCatching { reply(out, 500, "Error", "text/plain; charset=utf-8", "Error".toByteArray(Charsets.UTF_8)) }
        }
    }

    private fun receive(sock: Socket, inp: InputStream, out: OutputStream, up: LanHttp.Route.Upload) {
        if (!uploading.compareAndSet(false, true)) throw LanHttp.HttpError(409, "Busy")
        var part: File? = null
        try {
            val stamp = System.currentTimeMillis().toString(36)
            val p = File(dir, "$stamp-${up.fileName}.part")
            val dest = File(dir, "$stamp-${up.fileName}")
            val root = dir.canonicalFile.path + File.separator
            if (!dest.canonicalFile.path.startsWith(root)) throw LanHttp.HttpError(400, "Bad Path")
            if (freeBytes(dir) < up.contentLength + (512L shl 20)) {
                throw LanHttp.HttpError(507, "Not Enough Storage")
            }
            part = p
            activeSock = sock
            update { it.copy(activeFile = up.fileName, activeProgress = 0f) }

            FileOutputStream(p).use { fos ->
                val buf = ByteArray(1 shl 17)
                var got = 0L
                var lastReportNs = 0L
                while (got < up.contentLength) {
                    if (closed.get()) throw IOException("Server closed")
                    val want = minOf(buf.size.toLong(), up.contentLength - got).toInt()
                    val n = inp.read(buf, 0, want)
                    if (n < 0) throw EOFException("Upload interrupted")
                    fos.write(buf, 0, n)
                    got += n
                    val nowNs = System.nanoTime()
                    if (nowNs - lastReportNs > 120_000_000L) {
                        lastReportNs = nowNs
                        val pct = got.toFloat() / up.contentLength
                        update { it.copy(activeProgress = pct) }
                    }
                }
                fos.flush()
                fos.fd.sync()
            }

            try {
                Files.move(p.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(p.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            touch()
            update { it.copy(files = it.files + Received(dest, up.fileName, up.contentLength)) }
            reply(out, 200, "OK", "application/json; charset=utf-8", """{"ok":true}""".toByteArray(Charsets.UTF_8))
        } finally {
            activeSock = null
            part?.delete()
            uploading.set(false)
            update { it.copy(activeFile = null, activeProgress = 0f) }
        }
    }

    private fun reply(out: OutputStream, code: Int, reason: String, type: String, body: ByteArray) {
        val header = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(type).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun html(): String = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>VOS — Send files over Wi-Fi</title>
<style>
:root{color-scheme:dark;font-family:system-ui,-apple-system,sans-serif}
body{background:#0b0e14;color:#eef1f6;max-width:520px;margin:48px auto;padding:0 20px}
h2{margin:0 0 6px;font-size:22px;letter-spacing:-.02em}
p{margin:0 0 22px;color:#93a0b8;font-size:14px}
#box{border:2px dashed #2e3a52;border-radius:20px;background:#121722;padding:44px 20px;text-align:center;cursor:pointer;transition:.15s}
#box.on{border-color:#4c8dff;background:#4c8dff18}
progress{width:100%;height:8px;margin-top:16px;accent-color:#4c8dff}
.r{margin-top:10px;padding:10px 12px;border-radius:12px;background:#121722;font-size:13px;word-break:break-all;color:#c9d4e8}
</style>
</head>
<body>
<h2>VOS Transfer</h2>
<p>Drop APKs or any files here to send them straight to your phone.</p>
<div id="box" onclick="f.click()">Click to choose files or drag &amp; drop</div>
<input id="f" type="file" multiple hidden>
<progress id="bar" value="0" max="100" hidden></progress>
<div id="list"></div>
<script>
const tok=new URLSearchParams(location.search).get('token')||'';
if(history.replaceState)history.replaceState(null,'','/');
const box=document.getElementById('box'),f=document.getElementById('f'),bar=document.getElementById('bar'),list=document.getElementById('list');
box.ondragover=e=>{e.preventDefault();box.classList.add('on')};
box.ondragleave=()=>box.classList.remove('on');
box.ondrop=e=>{e.preventDefault();box.classList.remove('on');send(Array.from(e.dataTransfer.files))};
f.onchange=()=>{const fs=Array.from(f.files);f.value='';send(fs)};
async function send(fs){
  for(const x of fs){
    const r=document.createElement('div');r.className='r';r.textContent=x.name+' …';list.prepend(r);
    bar.hidden=false;bar.value=0;
    await new Promise(done=>{
      const q=new XMLHttpRequest();
      q.open('POST','/upload?name='+encodeURIComponent(x.name));
      q.setRequestHeader('X-Token',tok);
      q.upload.onprogress=e=>{if(e.lengthComputable)bar.value=Math.round(e.loaded*100/e.total)};
      q.onload=()=>{r.textContent=x.name+(q.status===200?' ✓ Sent':' ✗ ('+q.responseText+')');done()};
      q.onerror=()=>{r.textContent=x.name+' ✗ Network error';done()};
      q.send(x);
    });
  }
  bar.hidden=true;
}
</script>
</body>
</html>"""

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        update { it.copy(open = false, activeFile = null, activeProgress = 0f) }
        runCatching { activeSock?.close() }
        runCatching { server.close() }
        pool.shutdownNow()
    }

    companion object {
        fun dir(context: Context): File = File(context.filesDir, "lan-drop")

        fun tidy(context: Context) {
            val d = dir(context)
            val cutoff = System.currentTimeMillis() - 3_600_000L
            d.listFiles()?.forEach { f ->
                if (f.name.endsWith(".part") || f.lastModified() < cutoff) f.delete()
            }
        }

        private fun freeBytes(path: File): Long = runCatching {
            val stat = StatFs(path.path)
            stat.availableBlocksLong * stat.blockSizeLong
        }.getOrDefault(Long.MAX_VALUE)

        fun ipv4Candidates(): List<CandidateIp> {
            val out = ArrayList<CandidateIp>()
            val ifaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
                .getOrDefault(emptyList())
            for (ni in ifaces) {
                val n = ni.name.orEmpty()
                if (!ni.isUp || ni.isLoopback || LanHttp.shouldSkipInterface(n)) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        out += CandidateIp(n, ip)
                    }
                }
            }
            return out.sortedWith(compareBy({ LanHttp.interfaceRank(it.iface) }, { it.iface }))
        }
    }
}
