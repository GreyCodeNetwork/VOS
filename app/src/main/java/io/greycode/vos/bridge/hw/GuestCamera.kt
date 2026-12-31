package io.greycode.vos.bridge.hw

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import io.greycode.vos.ui.CameraPermissionActivity
import io.greycode.vos.vm.HardwareProfile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * The cameras of a machine, adapted from NestBox (GPL-3.0). Its camera driver
 * (custom-rom/hals/camera/vos_camera.cpp, which describes the messages) connects to a socket in the
 * machine's private /data for each camera an app in it opens; the phone's camera runs only while
 * such a connection does.
 *
 * What a camera shows follows [HardwareProfile.cameraMode], also while it is open: the phone's
 * lenses ("host_both", "host_back", "host_front"), a video ("stream"), a test pattern ("simulated")
 * or black ("off").
 */
class GuestCamera(private val context: Context, data: File, private val profile: () -> HardwareProfile) {
    private val path = File(data, "local/vos-cam")
    private var bound: LocalSocket? = null
    private var server: LocalServerSocket? = null
    private val open = HashSet<Client>()

    fun start() {
        path.parentFile?.mkdirs()
        path.delete()
        val s = LocalSocket()
        s.bind(LocalSocketAddress(path.path, LocalSocketAddress.Namespace.FILESYSTEM))
        runCatching { android.system.Os.chmod(path.path, 0b110_110_110) }
        bound = s
        val listening = LocalServerSocket(s.fileDescriptor)
        server = listening
        thread(name = "vos-guest-camera", isDaemon = true) {
            while (true) {
                val c = runCatching { listening.accept() }.getOrNull() ?: break
                val client = Client(c)
                synchronized(open) { open += client }
                thread(name = "vos-guest-camera-client", isDaemon = true) {
                    try {
                        client.serve()
                    } catch (e: Exception) {
                        android.util.Log.i(TAG, "camera connection ended: $e")
                    } finally {
                        client.close()
                        synchronized(open) { open -= client }
                    }
                }
            }
        }
    }

    fun stop() {
        // Closing does not wake an accept(); shutting the socket down does
        runCatching { bound?.let { android.system.Os.shutdown(it.fileDescriptor, android.system.OsConstants.SHUT_RDWR) } }
        runCatching { server?.close() }
        runCatching { bound?.close() }
        server = null
        bound = null
        synchronized(open) { open.toList() }.forEach { it.close() }
        path.delete()
    }

    private inner class Client(private val socket: LocalSocket) {
        private val manager = context.getSystemService(CameraManager::class.java)
        private val looper = HandlerThread("vos-guest-camera-phone").apply { start() }
        private val handler = Handler(looper.looper)
        private val lock = Object()

        private var front = false
        @Volatile
        private var id = ""                 // the phone's camera, "" when it has none
        private var source: Pair<String, String>? = null // mode and video the pictures now come from
        private var virtual: VirtualCamera? = null
        private var asked = false
        private var frameSize = Size(640, 480)
        private var stillSize: Size? = null
        private var fps = 30
        private var flash = 0
        private var zoom = 1000

        private var device: CameraDevice? = null
        private var session: CameraCaptureSession? = null
        private var frames: ImageReader? = null
        private var stills: ImageReader? = null
        private var opening = false
        private var retryAt = 0L
        private var closed = false
        private var photo: ByteArray? = null
        private var photoFailed = false
        private var frameReady = false

        private var buffer = ByteArray(0)
        private var crFirst = true
        private val head = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)

        fun serve() {
            val input = socket.inputStream.bufferedReader()
            val out = socket.outputStream
            while (true) {
                val a = (input.readLine() ?: return).split(' ')
                when (a[0]) {
                    "open" -> front = a[1] == FRONT
                    "config" -> {
                        synchronized(lock) {
                            frameSize = Size(a[1].toInt(), a[2].toInt())
                            stillSize = Size(a[3].toInt(), a[4].toInt()).takeIf { it.width > 0 }
                            fps = a[5].toInt()
                        }
                        source = null
                    }
                    "set" -> {
                        synchronized(lock) {
                            flash = a[1].toInt()
                            zoom = a[2].toInt()
                        }
                        handler.post(::repeat)
                    }
                    "frame" -> sendFrame(out)
                    "still" -> sendStill(out, a[1].toInt(), a[2].toInt())
                }
            }
        }

        /** Switches to what the machine's settings ask for now. */
        private fun follow() {
            val hw = profile()
            val now = hw.cameraMode to if (hw.cameraMode == "stream") hw.cameraStreamUri else ""
            if (now == source) return
            source = now
            virtual?.stop()
            virtual = null
            val lens = if (now.first.startsWith("host")) lens(manager, lensFacing(now.first, front)) else null
            if (now.first != "off" && lens == null) {
                virtual = VirtualCamera(context, now.second, frameSize.width, frameSize.height, fps, front)
            }
            handler.post {
                if (id != lens.orEmpty()) {
                    device?.close()
                    device = null
                    dropSession()
                }
                id = lens.orEmpty()
                asked = false
                if (id.isNotEmpty()) newSession()
            }
        }

        private fun answer(out: OutputStream, kind: Int, w: Int = 0, h: Int = 0, cr: Boolean = false, bytes: ByteArray? = null, n: Int = 0) {
            head.clear()
            head.putInt(kind).putInt(w).putInt(h).putInt(if (cr) 1 else 0).putInt(n)
            out.write(head.array())
            if (bytes != null) out.write(bytes, 0, n)
        }

        private fun sendFrame(out: OutputStream) {
            follow()
            virtual?.let { v ->
                val f = v.next(400) ?: return answer(out, 0)
                return answer(out, 1, f.width, f.height, true, f.nv21, f.nv21.size)
            }
            if (id.isEmpty()) return answer(out, 0)
            handler.post(::ensureOpen)
            val image = synchronized(lock) {
                val until = SystemClock.elapsedRealtime() + if (session != null) 400 else 30
                while (!frameReady && !closed) {
                    val left = until - SystemClock.elapsedRealtime()
                    if (left <= 0) break
                    lock.wait(left)
                }
                frameReady = false
                runCatching { frames?.acquireLatestImage() }.getOrNull()
            } ?: return answer(out, 0)
            var w = 0
            var h = 0
            try {
                w = image.width and 1.inv()
                h = image.height and 1.inv()
                pack(image, w, h)
            } finally {
                image.close()
            }
            answer(out, 1, w, h, crFirst, buffer, w * h * 3 / 2)
        }

        /** Y, then the colour samples as pairs, without padding. */
        private fun pack(image: Image, w: Int, h: Int) {
            val size = w * h * 3 / 2
            if (buffer.size < size) buffer = ByteArray(size)
            val (y, u, v) = image.planes
            rows(y.buffer, y.rowStride, w, h, 0)
            if (u.pixelStride == 2) {
                order(u.buffer, v.buffer)?.let { crFirst = it }
                val p = if (crFirst) v else u
                rows(p.buffer, p.rowStride, w, h / 2, w * h)
            } else {
                crFirst = false
                var o = w * h
                for (r in 0 until h / 2) for (c in 0 until w / 2) {
                    buffer[o++] = u.buffer.get(r * u.rowStride + c * u.pixelStride)
                    buffer[o++] = v.buffer.get(r * v.rowStride + c * v.pixelStride)
                }
            }
        }

        private fun rows(from: ByteBuffer, stride: Int, w: Int, h: Int, at: Int) {
            val limit = from.limit()
            if (stride == w) {
                from.position(0)
                // The interleaved plane's last byte belongs to the other one and may be missing
                val n = minOf(w * h, from.remaining(), (buffer.size - at).coerceAtLeast(0))
                if (n > 0) from.get(buffer, at, n)
                return
            }
            for (r in 0 until h) {
                val pos = r * stride
                if (pos >= limit) break
                val dst = at + r * w
                if (dst >= buffer.size) break
                from.position(pos)
                val n = minOf(w, from.remaining(), buffer.size - dst)
                if (n > 0) from.get(buffer, dst, n)
            }
        }

        /** The two planes overlap by one byte: true when Cr comes first, null when this picture can't tell. */
        private fun order(u: ByteBuffer, v: ByteBuffer): Boolean? {
            val n = minOf(u.limit(), v.limit()) - 2
            if (n <= 2) return null
            var cb = true
            var cr = true
            for (k in 0 until 200) {
                val i = (n.toLong() * k / 200).toInt() and 1.inv()
                if (i + 1 >= u.limit() || i + 1 >= v.limit()) continue
                if (u.get(i + 1) != v.get(i)) cb = false
                if (v.get(i + 1) != u.get(i)) cr = false
            }
            return if (cb == cr) null else cr
        }

        private fun sendStill(out: OutputStream, quality: Int, rotation: Int) {
            follow()
            virtual?.let { v ->
                val f = v.current() ?: v.next(400) ?: return answer(out, 0)
                val jpeg = ByteArrayOutputStream()
                val even = Rect(0, 0, f.width and 1.inv(), f.height and 1.inv())
                YuvImage(f.nv21, ImageFormat.NV21, f.width, f.height, null).compressToJpeg(even, quality.coerceIn(1, 100), jpeg)
                return answer(out, 2, f.width, f.height, bytes = jpeg.toByteArray(), n = jpeg.size())
            }
            synchronized(lock) {
                photo = null
                photoFailed = false
            }
            handler.post { takeStill(quality, rotation) }
            val jpeg = synchronized(lock) {
                val until = SystemClock.elapsedRealtime() + 6000
                while (photo == null && !photoFailed && !closed) {
                    val left = until - SystemClock.elapsedRealtime()
                    if (left <= 0) break
                    lock.wait(left)
                }
                photo
            }
            if (jpeg == null) answer(out, 0) else answer(out, 2, bytes = jpeg, n = jpeg.size)
        }

        // Below: on the handler's thread only

        @SuppressLint("MissingPermission")
        private fun ensureOpen() {
            if (closed || id.isEmpty() || device != null || opening || SystemClock.elapsedRealtime() < retryAt) return
            retryAt = SystemClock.elapsedRealtime() + 700
            if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                if (!asked) {
                    asked = true
                    CameraPermissionActivity.ask(context)
                }
                return
            }
            opening = true
            val wanted = id
            try {
                manager.openCamera(wanted, object : CameraDevice.StateCallback() {
                    override fun onOpened(c: CameraDevice) {
                        opening = false
                        if (closed || id != wanted) return c.close()
                        device = c
                        newSession()
                    }

                    // Another app took it: black until it is free again
                    override fun onDisconnected(c: CameraDevice) = lost(c)
                    override fun onError(c: CameraDevice, error: Int) = lost(c)
                }, handler)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "camera $id: $e")
                opening = false
            }
        }

        private fun lost(c: CameraDevice) {
            opening = false
            c.close()
            if (device == null || device === c) {
                device = null
                dropSession()
            }
        }

        private fun dropSession() {
            synchronized(lock) {
                runCatching { session?.close() }
                session = null
                frames?.close()
                frames = null
                stills?.close()
                stills = null
                frameReady = false
                photoFailed = true
                lock.notifyAll()
            }
        }

        private var sessionFallbackTried = false

        private fun newSession(previewOnlyFallback: Boolean = false) {
            val c = device ?: return ensureOpen()
            dropSession()
            if (!previewOnlyFallback) sessionFallbackTried = false
            val f: ImageReader
            val s: ImageReader?
            synchronized(lock) {
                // The sizes are those of the lens the machine started with, which may be another by now
                val map = runCatching {
                    manager.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                }.getOrNull()
                val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
                val wantFrame = if (previewOnlyFallback) Size(640, 480) else frameSize
                val fs = nearest(wantFrame, yuvSizes)
                f = ImageReader.newInstance(fs.width, fs.height, ImageFormat.YUV_420_888, 3)
                s = if (previewOnlyFallback) null else stillSize?.let {
                    nearest(it, map?.getOutputSizes(ImageFormat.JPEG).orEmpty())
                }?.let { ImageReader.newInstance(it.width, it.height, ImageFormat.JPEG, 2) }
                frames = f
                stills = s
            }
            f.setOnImageAvailableListener({
                synchronized(lock) {
                    frameReady = true
                    lock.notifyAll()
                }
            }, handler)
            s?.setOnImageAvailableListener({ r ->
                runCatching {
                    r.acquireNextImage()?.use { i ->
                        val b = i.planes[0].buffer
                        val bytes = ByteArray(b.remaining()).also { b.get(it) }
                        synchronized(lock) {
                            photo = bytes
                            lock.notifyAll()
                        }
                    }
                }
            }, handler)
            try {
                @Suppress("DEPRECATION")
                c.createCaptureSession(listOfNotNull(f.surface, s?.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(cs: CameraCaptureSession) {
                        synchronized(lock) {
                            if (closed || frames !== f) return
                            session = cs
                        }
                        repeat()
                    }

                    override fun onConfigureFailed(cs: CameraCaptureSession) {
                        android.util.Log.w(TAG, "camera $id refused $frameSize and $stillSize (fallback=$sessionFallbackTried)")
                        if (!closed && !sessionFallbackTried) {
                            sessionFallbackTried = true
                            handler.post { newSession(previewOnlyFallback = true) }
                        }
                    }
                }, handler)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "camera $id: $e")
            }
        }

        private fun request(template: Int): CaptureRequest.Builder? {
            val c = device ?: return null
            val info = manager.getCameraCharacteristics(id)
            return c.createCaptureRequest(template).apply {
                val af = info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
                if (CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in af) set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                if (info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
                    set(CaptureRequest.CONTROL_AE_MODE, when (flash) {
                        2 -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                        3 -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                        else -> CaptureRequest.CONTROL_AE_MODE_ON
                    })
                    set(CaptureRequest.FLASH_MODE, if (flash == 1) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
                }
                info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.takeIf { zoom > 1000 }?.let { a ->
                    val w = (a.width() * 1000L / zoom).toInt().coerceAtLeast(1)
                    val h = (a.height() * 1000L / zoom).toInt().coerceAtLeast(1)
                    val x = a.left + (a.width() - w) / 2
                    val y = a.top + (a.height() - h) / 2
                    set(CaptureRequest.SCALER_CROP_REGION, Rect(x, y, x + w, y + h))
                }
            }
        }

        private fun repeat() {
            val s = session ?: return
            val f = frames ?: return
            runCatching {
                s.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW)!!.apply { addTarget(f.surface) }.build(), null, handler)
            }.onFailure { android.util.Log.w(TAG, "camera $id: $it") }
        }

        private fun takeStill(quality: Int, rotation: Int) {
            val s = session
            val target = stills
            val ok = s != null && target != null && runCatching {
                val r = request(CameraDevice.TEMPLATE_STILL_CAPTURE)!!.apply {
                    addTarget(target.surface)
                    set(CaptureRequest.JPEG_QUALITY, quality.coerceIn(1, 100).toByte())
                    set(CaptureRequest.JPEG_ORIENTATION, rotation)
                }
                s.capture(r.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureFailed(cs: CameraCaptureSession, req: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) = failed()
                }, handler)
            }.onFailure { android.util.Log.w(TAG, "photo: $it") }.isSuccess
            if (!ok) failed()
        }

        private fun failed() = synchronized(lock) {
            photoFailed = true
            lock.notifyAll()
        }

        fun close() {
            synchronized(lock) {
                if (closed) return
                closed = true
                lock.notifyAll()
            }
            virtual?.stop()
            runCatching { socket.shutdownInput() }
            runCatching { socket.close() }
            handler.post {
                dropSession()
                device?.close()
                device = null
                looper.quitSafely()
            }
        }
    }

    companion object {
        private const val TAG = "VosCamera"
        private const val BACK = "back"
        private const val FRONT = "front"

        /** The phone's lens behind the machine's front or back camera. */
        fun lensFacing(mode: String, front: Boolean): Int = when (mode) {
            "host_front" -> CameraCharacteristics.LENS_FACING_FRONT
            "host_back" -> CameraCharacteristics.LENS_FACING_BACK
            else -> if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        }

        /** [want] itself if the lens has it, else its size closest in area, in the same shape if there is one. */
        internal fun nearest(want: Size, sizes: Array<out Size>): Size {
            if (sizes.isEmpty() || want in sizes) return want
            val area = want.width.toLong() * want.height
            fun off(s: Size) = kotlin.math.abs(s.width.toLong() * s.height - area)
            return (sizes.filter { it.width.toLong() * want.height == it.height.toLong() * want.width }.ifEmpty { sizes.toList() }).minBy(::off)
        }

        /**
         * Prefers a logical multi-camera matching [facing] that supports the richest YUV output
         * set (inspired by Droidmony), falling back to the first matching lens.
         */
        private fun lens(m: CameraManager, facing: Int): String? = runCatching {
            val matches = m.cameraIdList.filter { id ->
                runCatching { m.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == facing }
                    .getOrDefault(false)
            }
            if (matches.size <= 1) return@runCatching matches.firstOrNull()
            matches.maxByOrNull { id ->
                runCatching {
                    val c = m.getCameraCharacteristics(id)
                    val phys = if (android.os.Build.VERSION.SDK_INT >= 28) c.physicalCameraIds.size else 0
                    val yuv = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        ?.getOutputSizes(ImageFormat.YUV_420_888)?.size ?: 0
                    phys * 1000 + yuv
                }.getOrDefault(0)
            }
        }.getOrNull()

        /**
         * For the driver, one line for the back and one for the front camera: id, front, orientation,
         * flash, focal length, sensor size, picture sizes and photo sizes. Needs no permission.
         */
        fun describe(context: Context, hw: HardwareProfile): String {
            if (hw.cameraMode == "off") return ""
            val m = context.getSystemService(CameraManager::class.java)
            return listOf(false, true).joinToString("\n", postfix = "\n") { front ->
                val seen = if (hw.cameraMode.startsWith("host")) lens(m, lensFacing(hw.cameraMode, front))?.let { id -> runCatching { describe(m, id) }.getOrNull() } else null
                "${if (front) FRONT else BACK} ${if (front) 1 else 0} ${seen ?: VIRTUAL}"
            }
        }

        private const val VIRTUAL = "0 0 4.0 5.0 4.0 1920x1080,1280x720,640x480 1920x1080,1280x720,640x480"

        private fun describe(m: CameraManager, id: String): String? {
            val c = m.getCameraCharacteristics(id)
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val byArea = compareByDescending<Size> { it.width.toLong() * it.height }
            fun List<Size>.text() = sortedWith(byArea).distinct().joinToString(",") { "${it.width}x${it.height}" }
            // Copied and scaled by the CPU, so nothing above what 30 pictures a second allow
            val frames = map.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().filter {
                it.width <= 1920 && it.height <= 1440 && it.width % 2 == 0 && it.height % 2 == 0 && it.width >= it.height
            }
            val stills = map.getOutputSizes(ImageFormat.JPEG).orEmpty().filter { it.width >= it.height && it.width.toLong() * it.height <= 16_800_000 }
            if (frames.isEmpty() || stills.isEmpty()) return null
            val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            return listOf(
                c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                if (c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) 1 else 0,
                c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4f, size?.width ?: 5f, size?.height ?: 4f,
                frames.text(), stills.text(),
            ).joinToString(" ")
        }
    }
}
