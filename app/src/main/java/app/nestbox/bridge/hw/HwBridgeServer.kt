package app.nestbox.bridge.hw

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Handler
import android.os.Looper
import app.nestbox.host.HostInfo
import app.nestbox.vm.VmConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Per-VM host hardware bridge server listening on abstract Unix socket `nestbox-hw-<vmId>`.
 * Dispatches guest HAL requests (SIM, Camera, Wi-Fi, GNSS, Sensors, Bluetooth, System) to
 * the corresponding host bridge providers and pushes live profile updates.
 */
class HwBridgeServer(
    private val context: Context,
    private val host: HostInfo,
    private val scope: CoroutineScope,
    initialVm: VmConfig,
    private val tawcrootDir: java.io.File? = null,
    private val onHostWifiChanged: ((WifiBridge.WifiStateSnapshot) -> Unit)? = null,
    private val onGuestClipboardChanged: ((String) -> Unit)? = null,
) {
    @Volatile
    private var vm: VmConfig = initialVm
    private val sim = SimBridge(context, host)
    private val camera = CameraBridge(context)
    private val wifi = WifiBridge(context)
    private val gnss = GnssBridge(context)
    private val sensors = SensorBridge(context)

    private var serverSocket: LocalServerSocket? = null
    private var acceptJob: Job? = null
    private var gnssPushJob: Job? = null
    private var wifiSyncJob: Job? = null
    @Volatile
    private var lastWifiKey: Triple<String, Boolean, String?>? = null
    @Volatile
    private var lastClipboardText: String? = null
    private val clients = CopyOnWriteArrayList<ClientSession>()
    private val json = Json { ignoreUnknownKeys = true }

    private class ClientSession(
        val socket: LocalSocket,
        val out: OutputStream,
        @Volatile var role: String = "unknown",
        @Volatile var gnssActive: Boolean = false,
        @Volatile var gnssIntervalMs: Int = 1000,
    )

    fun socketName(): String = "nestbox-hw-${vm.id}"

    fun currentLocationCoords(): Pair<Double, Double>? {
        val cur = vm
        val hw = cur.hardware
        val spoof = cur.spoof
        if (hw.locationMode == "off") return null
        if (hw.locationMode == "spoof" || (hw.locationMode == "auto" && spoof.lat != null && spoof.lng != null)) {
            val lat = spoof.lat ?: return null
            val lng = spoof.lng ?: return null
            return lat to lng
        }
        return gnss.hostCoordinates()
    }

    fun syncWifiNow(): WifiBridge.WifiStateSnapshot {
        val s = wifi.writeNetemuState(tawcrootDir, vm.hardware, refreshScans = false)
        lastWifiKey = Triple(s.mode, s.connected, s.activeSsid)
        return s
    }

    private fun syncGnssHostPolling() {
        val wantHost = serverSocket != null && shouldPollHostLocation(vm, clients.any { it.gnssActive })
        if (wantHost) gnss.startHostUpdates() else gnss.stop()
    }

    fun start() {
        if (serverSocket != null) return
        wifi.startMonitor()
        syncWifiNow()
        val srv = LocalServerSocket(socketName())
        serverSocket = srv
        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val sock = runCatching { srv.accept() }.getOrNull() ?: break
                launch { handleClient(sock) }
            }
        }
        wifiSyncJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(4_000)
                val cur = vm
                val s = wifi.writeNetemuState(tawcrootDir, cur.hardware, refreshScans = false)
                val key = Triple(s.mode, s.connected, s.activeSsid)
                if (key != lastWifiKey) {
                    lastWifiKey = key
                    val payload = wifi.stateJson(s).encodeToByteArray()
                    for (c in clients) {
                        runCatching {
                            synchronized(c.out) {
                                HwProtocol.writeFrame(c.out, HwProtocol.CH_WIFI, HwProtocol.OP_WIFI_EVENT, HwProtocol.FLAG_PUSH, 0, payload)
                            }
                        }
                    }
                    onHostWifiChanged?.invoke(s)
                }
            }
        }
    }

    fun updateConfig(updated: VmConfig) {
        vm = updated
        camera.updateProfile(updated.hardware)
        syncGnssHostPolling()
        val wifiSnap = wifi.writeNetemuState(tawcrootDir, updated.hardware, refreshScans = false)
        lastWifiKey = Triple(wifiSnap.mode, wifiSnap.connected, wifiSnap.activeSsid)
        val simPayload = sim.stateJson(updated.spoof, updated.hardware).encodeToByteArray()
        val wifiPayload = wifi.stateJson(wifiSnap).encodeToByteArray()
        val cfgPayload = configSnapshotJson(updated).encodeToByteArray()
        val fixPayload = gnss.fixJson(updated.spoof, updated.hardware).encodeToByteArray()
        for (c in clients) {
            runCatching {
                synchronized(c.out) {
                    HwProtocol.writeFrame(c.out, HwProtocol.CH_SYSTEM, HwProtocol.OP_SYS_CONFIG, HwProtocol.FLAG_PUSH, 0, cfgPayload)
                    HwProtocol.writeFrame(c.out, HwProtocol.CH_SIM, HwProtocol.OP_SIM_EVENT, HwProtocol.FLAG_PUSH, 0, simPayload)
                    HwProtocol.writeFrame(c.out, HwProtocol.CH_WIFI, HwProtocol.OP_WIFI_EVENT, HwProtocol.FLAG_PUSH, 0, wifiPayload)
                    if (c.gnssActive) {
                        HwProtocol.writeFrame(c.out, HwProtocol.CH_GNSS, HwProtocol.OP_GNSS_FIX, HwProtocol.FLAG_PUSH, 0, fixPayload)
                    }
                }
            }
        }
    }

    fun stop() {
        acceptJob?.cancel()
        gnssPushJob?.cancel()
        wifiSyncJob?.cancel()
        acceptJob = null
        gnssPushJob = null
        wifiSyncJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        for (c in clients) runCatching { c.socket.close() }
        clients.clear()
        camera.close()
        wifi.stopMonitor()
        gnss.stop()
        sensors.stop()
    }

    private suspend fun handleClient(socket: LocalSocket) {
        val session = ClientSession(socket, socket.outputStream)
        clients.add(session)
        try {
            val input = socket.inputStream
            while (true) {
                val f = HwProtocol.readFrame(input) ?: break
                dispatch(session, f)
            }
        } catch (_: Exception) {
        } finally {
            session.gnssActive = false
            clients.remove(session)
            syncGnssHostPolling()
            runCatching { socket.close() }
        }
    }

    private fun dispatch(session: ClientSession, f: HwProtocol.Frame) {
        val cur = vm
        val body = if (f.payload.isNotEmpty()) f.text() else "{}"
        val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()

        when (f.channel) {
            HwProtocol.CH_SYSTEM -> when (f.op) {
                HwProtocol.OP_SYS_HELLO -> {
                    session.role = obj?.get("role")?.jsonPrimitive?.content ?: "unknown"
                    replyJson(session, f, configSnapshotJson(cur))
                    if (session.role == "clipboard" && cur.hardware.clipboardSync) {
                        val initialClip = lastClipboardText
                        if (!initialClip.isNullOrEmpty()) {
                            val payload = clipboardPayload(initialClip)
                            runCatching {
                                synchronized(session.out) {
                                    HwProtocol.writeFrame(session.out, HwProtocol.CH_SYSTEM, HwProtocol.OP_SYS_CLIPBOARD, HwProtocol.FLAG_PUSH, 0, payload)
                                }
                            }
                        }
                    }
                }
                HwProtocol.OP_SYS_CONFIG -> replyJson(session, f, configSnapshotJson(cur))
                HwProtocol.OP_SYS_PING -> replyJson(session, f, """{"pong":true}""")
                HwProtocol.OP_SYS_CLIPBOARD -> replyJson(session, f, handleClipboard(cur, obj))
                else -> replyJson(session, f, "{}")
            }

            HwProtocol.CH_SIM -> when (f.op) {
                HwProtocol.OP_SIM_GET_STATE -> replyJson(session, f, sim.stateJson(cur.spoof, cur.hardware))
                HwProtocol.OP_SIM_UICC_APDU -> replyJson(session, f, """{"sw1":144,"sw2":0,"data":""}""")
                else -> replyJson(session, f, """{"ok":true}""")
            }

            HwProtocol.CH_CAMERA -> when (f.op) {
                HwProtocol.OP_CAM_LIST -> replyJson(session, f, camera.listJson(cur.hardware))
                HwProtocol.OP_CAM_OPEN -> {
                    val camId = obj?.get("id")?.jsonPrimitive?.content ?: "0"
                    val w = obj?.get("width")?.jsonPrimitive?.intOrNull ?: cur.hardware.cameraWidth
                    val h = obj?.get("height")?.jsonPrimitive?.intOrNull ?: cur.hardware.cameraHeight
                    val fps = obj?.get("fps")?.jsonPrimitive?.intOrNull ?: cur.hardware.cameraFps
                    camera.open(camId, w, h, fps, cur.hardware)
                    replyJson(session, f, """{"ok":true}""")
                }
                HwProtocol.OP_CAM_CLOSE -> {
                    camera.close()
                    replyJson(session, f, """{"ok":true}""")
                }
                HwProtocol.OP_CAM_REQ_FRAME -> {
                    val camId = obj?.get("id")?.jsonPrimitive?.content?.toIntOrNull() ?: 0
                    val fd = camera.nextFrame(camId, cur.hardware)
                    val payload = HwProtocol.cameraFramePayload(
                        cameraId = camId,
                        width = fd.width,
                        height = fd.height,
                        stride = fd.width,
                        format = HwProtocol.CAM_FMT_NV21,
                        timestampNs = fd.timestampNs,
                        pixels = fd.nv21,
                    )
                    synchronized(session.out) {
                        HwProtocol.writeFrame(session.out, HwProtocol.CH_CAMERA, HwProtocol.OP_CAM_FRAME, HwProtocol.FLAG_REPLY, f.seq, payload)
                    }
                }
                else -> replyJson(session, f, "{}")
            }

            HwProtocol.CH_WIFI -> {
                val refreshScans = f.op == HwProtocol.OP_WIFI_SCAN
                val snap = wifi.writeNetemuState(tawcrootDir, cur.hardware, refreshScans = refreshScans)
                when (f.op) {
                    HwProtocol.OP_WIFI_GET_STATE -> replyJson(session, f, wifi.stateJson(snap))
                    HwProtocol.OP_WIFI_SCAN -> replyJson(session, f, wifi.scanJson(cur.hardware, refreshScans = true))
                    else -> replyJson(session, f, wifi.stateJson(snap))
                }
            }

            HwProtocol.CH_GNSS -> when (f.op) {
                HwProtocol.OP_GNSS_START -> {
                    session.gnssActive = true
                    session.gnssIntervalMs = (obj?.get("intervalMs")?.jsonPrimitive?.intOrNull ?: 1000).coerceIn(250, 10_000)
                    syncGnssHostPolling()
                    ensureGnssPushLoop()
                    replyJson(session, f, """{"ok":true}""")
                }
                HwProtocol.OP_GNSS_STOP -> {
                    session.gnssActive = false
                    syncGnssHostPolling()
                    replyJson(session, f, """{"ok":true}""")
                }
                HwProtocol.OP_GNSS_GET_FIX -> replyJson(session, f, gnss.fixJson(cur.spoof, cur.hardware))
                else -> replyJson(session, f, "{}")
            }

            HwProtocol.CH_SENSORS -> when (f.op) {
                HwProtocol.OP_SENS_ENABLE -> {
                    val type = obj?.get("type")?.jsonPrimitive?.intOrNull
                        ?: obj?.get("handle")?.jsonPrimitive?.intOrNull ?: 1
                    val enabled = obj?.get("enabled")?.jsonPrimitive?.booleanOrNull ?: true
                    val rate = obj?.get("rateHz")?.jsonPrimitive?.intOrNull ?: 50
                    sensors.setEnabled(type, enabled, rate, cur.hardware)
                    replyJson(session, f, sensors.batchJson(cur.hardware))
                }
                else -> replyJson(session, f, sensors.batchJson(cur.hardware))
            }

            HwProtocol.CH_BT -> replyJson(
                session, f,
                buildJsonObject {
                    put("enabled", cur.hardware.bluetoothEnabled)
                    put("name", cur.hardware.bluetoothName)
                }.toString(),
            )
        }
    }

    private fun ensureGnssPushLoop() {
        if (gnssPushJob?.isActive == true) return
        gnssPushJob = scope.launch(Dispatchers.IO) {
            while (isActive && clients.any { it.gnssActive }) {
                val cur = vm
                val fix = gnss.fixJson(cur.spoof, cur.hardware).encodeToByteArray()
                for (c in clients) {
                    if (!c.gnssActive) continue
                    runCatching {
                        synchronized(c.out) {
                            HwProtocol.writeFrame(c.out, HwProtocol.CH_GNSS, HwProtocol.OP_GNSS_FIX, HwProtocol.FLAG_PUSH, 0, fix)
                        }
                    }
                }
                delay(1000)
            }
        }
    }

    private fun replyJson(session: ClientSession, req: HwProtocol.Frame, jsonText: String) {
        synchronized(session.out) {
            HwProtocol.writeFrame(
                session.out,
                req.channel,
                req.op,
                HwProtocol.FLAG_REPLY,
                req.seq,
                jsonText.encodeToByteArray(),
            )
        }
    }

    fun pushClipboardToGuest(text: String) {
        if (!vm.hardware.clipboardSync || text.isEmpty() || text == lastClipboardText) return
        lastClipboardText = text
        val payload = clipboardPayload(text)
        for (c in clients) {
            if (c.role != "clipboard") continue
            runCatching {
                synchronized(c.out) {
                    HwProtocol.writeFrame(c.out, HwProtocol.CH_SYSTEM, HwProtocol.OP_SYS_CLIPBOARD, HwProtocol.FLAG_PUSH, 0, payload)
                }
            }
        }
    }

    private fun clipboardPayload(text: String): ByteArray = buildJsonObject {
        put("enabled", true)
        put("text", text)
    }.toString().encodeToByteArray()

    private fun handleClipboard(vm: VmConfig, obj: kotlinx.serialization.json.JsonObject?): String {
        if (!vm.hardware.clipboardSync) return """{"enabled":false,"text":""}"""
        val setText = runCatching { obj?.get("text")?.jsonPrimitive?.takeIf { it.isString }?.content }.getOrNull()
        var result = ""
        val done = java.util.concurrent.CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val cm = context.getSystemService(ClipboardManager::class.java)
                if (setText != null) {
                    lastClipboardText = setText
                    cm?.setPrimaryClip(ClipData.newPlainText("nestbox", setText))
                    result = setText
                } else {
                    result = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                }
            }
            done.countDown()
        }
        runCatching { done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS) }
        if (setText != null && setText.isNotEmpty()) {
            onGuestClipboardChanged?.invoke(setText)
        }
        return buildJsonObject {
            put("enabled", true)
            put("text", result)
        }.toString()
    }

    private fun configSnapshotJson(vm: VmConfig): String = buildJsonObject {
        put("vmId", vm.id)
        put("simMode", vm.hardware.simMode)
        put("cameraMode", vm.hardware.cameraMode)
        put("wifiMode", vm.hardware.wifiMode)
        put("ethernetEnabled", vm.hardware.ethernetEnabled)
        put("locationMode", vm.hardware.locationMode)
        put("sensorMode", vm.hardware.sensorMode)
        put("bluetoothEnabled", vm.hardware.bluetoothEnabled)
        put("clipboardSync", vm.hardware.clipboardSync)
    }.toString()

    companion object {
        fun usesHostLocation(v: VmConfig): Boolean = when (v.hardware.locationMode) {
            "host_gps" -> true
            "auto" -> v.spoof.lat == null || v.spoof.lng == null
            else -> false
        }

        fun shouldPollHostLocation(v: VmConfig, hasActiveGnssClient: Boolean): Boolean =
            hasActiveGnssClient && usesHostLocation(v)
    }
}
