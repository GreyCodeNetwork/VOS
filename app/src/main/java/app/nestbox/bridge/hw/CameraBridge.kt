package app.nestbox.bridge.hw

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import app.nestbox.vm.HardwareProfile
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Provides virtual camera frames (NV21) for NB_CH_CAMERA.
 * Supports:
 * - "host_back" / "host_front": live Camera2 YUV_420_888 capture from phone lenses
 * - "stream": video file / RTSP / HTTP stream decoded via MediaExtractor + MediaCodec (with animated test-pattern fallback)
 * - "off": disabled
 */
class CameraBridge(private val context: Context) {

    data class FrameData(val width: Int, val height: Int, val timestampNs: Long, val nv21: ByteArray)

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    private val streamStop = AtomicBoolean(false)
    private var streamThread: Thread? = null

    private val latest = AtomicReference<FrameData?>(null)
    private var activeWidth = 1280
    private var activeHeight = 720
    private var patternTick = 0

    fun listJson(hw: HardwareProfile): String {
        if (hw.cameraMode == "off") return """{"cameras":[]}"""
        return buildJsonObject {
            put("mode", hw.cameraMode)
            put("cameras", buildJsonArray {
                add(buildJsonObject {
                    put("id", "0")
                    put("facing", "back")
                    put("width", hw.cameraWidth)
                    put("height", hw.cameraHeight)
                    put("fps", hw.cameraFps)
                })
                add(buildJsonObject {
                    put("id", "1")
                    put("facing", "front")
                    put("width", hw.cameraWidth)
                    put("height", hw.cameraHeight)
                    put("fps", hw.cameraFps)
                })
            })
        }.toString()
    }

    fun open(cameraId: String, reqW: Int, reqH: Int, reqFps: Int, hw: HardwareProfile) {
        close()
        if (hw.cameraMode == "off") return
        activeWidth = reqW.coerceIn(160, 1920)
        activeHeight = reqH.coerceIn(120, 1080)
        val fps = reqFps.coerceIn(5, 60)

        if (hw.cameraMode == "stream") {
            startStream(hw.cameraStreamUri, activeWidth, activeHeight, fps)
            return
        }

        val wantFront = cameraId == "1" || hw.cameraMode == "host_front"
        if (!openHostCamera(wantFront, activeWidth, activeHeight)) {
            startTestPattern(activeWidth, activeHeight, fps)
        }
    }

    fun nextFrame(cameraId: Int, hw: HardwareProfile): FrameData {
        latest.get()?.let { return it }
        val w = activeWidth
        val h = activeHeight
        return FrameData(w, h, System.nanoTime(), generateColorBarsNv21(w, h, patternTick++))
    }

    fun close() {
        streamStop.set(true)
        streamThread?.interrupt()
        streamThread = null

        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        thread?.quitSafely()
        thread = null
        handler = null
        latest.set(null)
    }

    @SuppressLint("MissingPermission")
    private fun openHostCamera(front: Boolean, width: Int, height: Int): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) return false

        val cm = context.getSystemService(CameraManager::class.java) ?: return false
        val facing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val targetId = cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == facing
        } ?: cm.cameraIdList.firstOrNull() ?: return false

        val t = HandlerThread("nestbox-camera").apply { start() }
        val h = Handler(t.looper)
        thread = t
        handler = h

        val reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 3)
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val nv21 = yuv420ToNv21(img)
                latest.set(FrameData(img.width, img.height, img.timestamp, nv21))
            } finally {
                img.close()
            }
        }, h)
        imageReader = reader

        return runCatching {
            cm.openCamera(targetId, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    cameraDevice = cam
                    runCatching {
                        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(reader.surface)
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        }
                        @Suppress("DEPRECATION")
                        cam.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                captureSession = session
                                runCatching { session.setRepeatingRequest(req.build(), null, h) }
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) = Unit
                        }, h)
                    }
                }

                override fun onDisconnected(cam: CameraDevice) {
                    cam.close()
                }

                override fun onError(cam: CameraDevice, error: Int) {
                    cam.close()
                }
            }, h)
            true
        }.getOrDefault(false)
    }

    private fun startStream(uriString: String, width: Int, height: Int, fps: Int) {
        if (uriString.isBlank()) {
            startTestPattern(width, height, fps)
            return
        }
        streamStop.set(false)
        streamThread = thread(name = "nestbox-cam-stream") {
            val frameDelayMs = (1000L / fps).coerceAtLeast(16L)
            while (!streamStop.get()) {
                val ok = runCatching { decodeVideoLoop(uriString, frameDelayMs) }.getOrDefault(false)
                if (!ok && !streamStop.get()) {
                    latest.set(FrameData(width, height, System.nanoTime(), generateColorBarsNv21(width, height, patternTick++)))
                    runCatching { Thread.sleep(frameDelayMs) }
                }
            }
        }
    }

    private fun startTestPattern(width: Int, height: Int, fps: Int) {
        streamStop.set(false)
        streamThread = thread(name = "nestbox-cam-pattern") {
            val delayMs = (1000L / fps).coerceAtLeast(16L)
            while (!streamStop.get()) {
                latest.set(FrameData(width, height, System.nanoTime(), generateColorBarsNv21(width, height, patternTick++)))
                runCatching { Thread.sleep(delayMs) }
            }
        }
    }

    private fun decodeVideoLoop(uriString: String, frameDelayMs: Long): Boolean {
        val extractor = MediaExtractor()
        try {
            if (uriString.startsWith("content://")) {
                extractor.setDataSource(context, Uri.parse(uriString), null)
            } else {
                extractor.setDataSource(uriString)
            }
            val trackIdx = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return false
            extractor.selectTrack(trackIdx)
            val format = extractor.getTrackFormat(trackIdx)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return false
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var eos = false
                while (!streamStop.get()) {
                    if (!eos) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val buf = codec.getInputBuffer(inIdx)
                            val size = if (buf != null) extractor.readSampleData(buf, 0) else -1
                            if (size < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                eos = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                    if (outIdx >= 0) {
                        val img = codec.getOutputImage(outIdx)
                        if (img != null) {
                            val nv21 = yuv420ToNv21(img)
                            latest.set(FrameData(img.width, img.height, System.nanoTime(), nv21))
                            img.close()
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        Thread.sleep(frameDelayMs)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
                return true
            } finally {
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }
        } finally {
            runCatching { extractor.release() }
        }
    }

    companion object {
        fun yuv420ToNv21(image: Image): ByteArray {
            val w = image.width
            val h = image.height
            val out = ByteArray(w * h * 3 / 2)
            copyPlane(image.planes[0], w, h, out, 0, 1)
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]
            val cw = w / 2
            val ch = h / 2
            val uBuf = uPlane.buffer
            val vBuf = vPlane.buffer
            val uStride = uPlane.rowStride
            val vStride = vPlane.rowStride
            val uPix = uPlane.pixelStride
            val vPix = vPlane.pixelStride
            var pos = w * h
            for (r in 0 until ch) {
                for (c in 0 until cw) {
                    out[pos++] = vBuf.get(r * vStride + c * vPix)
                    out[pos++] = uBuf.get(r * uStride + c * uPix)
                }
            }
            return out
        }

        private fun copyPlane(plane: Image.Plane, w: Int, h: Int, dst: ByteArray, dstOffset: Int, dstStep: Int) {
            val buf: ByteBuffer = plane.buffer
            val rowStride = plane.rowStride
            val pixStride = plane.pixelStride
            var outIdx = dstOffset
            for (r in 0 until h) {
                if (pixStride == 1 && dstStep == 1) {
                    buf.position(r * rowStride)
                    buf.get(dst, outIdx, w)
                    outIdx += w
                } else {
                    val base = r * rowStride
                    for (c in 0 until w) {
                        dst[outIdx] = buf.get(base + c * pixStride)
                        outIdx += dstStep
                    }
                }
            }
        }

        fun generateColorBarsNv21(w: Int, h: Int, tick: Int): ByteArray {
            val out = ByteArray(w * h * 3 / 2)
            val barsY = byteArrayOf(235.toByte(), 210.toByte(), 170.toByte(), 145.toByte(), 106.toByte(), 81.toByte(), 41.toByte(), 16.toByte())
            val barsU = byteArrayOf(128.toByte(), 16, 166.toByte(), 54, 202.toByte(), 90, 240.toByte(), 128.toByte())
            val barsV = byteArrayOf(128.toByte(), 146.toByte(), 16, 34, 222.toByte(), 240.toByte(), 110, 128.toByte())
            val shift = (tick * 4) % w.coerceAtLeast(1)
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    val bar = (((x + shift) % w) * 8 / w).coerceIn(0, 7)
                    out[row + x] = barsY[bar]
                }
            }
            var uv = w * h
            for (y in 0 until h / 2) {
                for (x in 0 until w / 2) {
                    val bar = ((((x * 2) + shift) % w) * 8 / w).coerceIn(0, 7)
                    out[uv++] = barsV[bar]
                    out[uv++] = barsU[bar]
                }
            }
            return out
        }
    }
}
