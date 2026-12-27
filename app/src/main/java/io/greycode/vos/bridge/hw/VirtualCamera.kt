package io.greycode.vos.bridge.hw

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/**
 * Camera pictures that don't come from the phone's cameras, for [GuestCamera]: a video file or
 * RTSP/HTTP stream decoded with MediaCodec, or a moving test pattern (also shown while the video
 * can't be played).
 */
class VirtualCamera(
    private val context: Context,
    private val videoUri: String,
    private val width: Int,
    private val height: Int,
    fps: Int,
    private val front: Boolean,
) {
    /** NV21 */
    class Frame(val width: Int, val height: Int, val nv21: ByteArray)

    private val frameDelayMs = (1000L / fps.coerceIn(1, 60)).coerceAtLeast(16L)
    private val lock = Object()
    private var latest: Frame? = null
    private var fresh = false
    private var tick = 0

    @Volatile
    private var stopped = false

    private val worker = thread(name = "vos-virtual-camera", isDaemon = true) {
        while (!stopped) {
            val played = videoUri.isNotBlank() && runCatching { decodeVideoLoop(videoUri, frameDelayMs) }.getOrDefault(false)
            if (played || stopped) continue
            show(Frame(width, height, generateColorBarsNv21(width, height, tick++, front)))
            runCatching { Thread.sleep(frameDelayMs) }
        }
    }

    private fun show(f: Frame) = synchronized(lock) {
        latest = f
        fresh = true
        lock.notifyAll()
    }

    /** The next picture, or the last one again when no new one comes within [timeoutMs]. */
    fun next(timeoutMs: Long): Frame? = synchronized(lock) {
        if (!fresh && !stopped) lock.wait(timeoutMs)
        fresh = false
        latest
    }

    fun current(): Frame? = synchronized(lock) { latest }

    fun stop() {
        stopped = true
        worker.interrupt()
        synchronized(lock) { lock.notifyAll() }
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
                while (!stopped) {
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
                            show(Frame(img.width, img.height, nv21))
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

        fun generateColorBarsNv21(w: Int, h: Int, tick: Int, isFront: Boolean = false): ByteArray {
            val out = ByteArray(w * h * 3 / 2)
            val barsY = byteArrayOf(235.toByte(), 210.toByte(), 170.toByte(), 145.toByte(), 106.toByte(), 81.toByte(), 41.toByte(), 16.toByte())
            val barsU = byteArrayOf(128.toByte(), 16, 166.toByte(), 54, 202.toByte(), 90, 240.toByte(), 128.toByte())
            val barsV = byteArrayOf(128.toByte(), 146.toByte(), 16, 34, 222.toByte(), 240.toByte(), 110, 128.toByte())
            val shift = (tick * 6) % w.coerceAtLeast(1)
            val bandH = (h / 10).coerceAtLeast(8)
            for (y in 0 until h) {
                val row = y * w
                val inHeader = y < bandH
                for (x in 0 until w) {
                    val bIdx = (((x + shift) % w) * 8 / w).coerceIn(0, 7)
                    val bar = if (isFront) 7 - bIdx else bIdx
                    out[row + x] = if (inHeader) 220.toByte() else barsY[bar]
                }
            }
            var uv = w * h
            for (y in 0 until h / 2) {
                val inHeader = y * 2 < bandH
                for (x in 0 until w / 2) {
                    val bIdx = ((((x * 2) + shift) % w) * 8 / w).coerceIn(0, 7)
                    val bar = if (isFront) 7 - bIdx else bIdx
                    if (inHeader) {
                        // Distinct header stripe: cool cyan for simulated Front (1), warm amber for Back (0)
                        out[uv++] = if (isFront) 40 else 190.toByte()
                        out[uv++] = if (isFront) 190.toByte() else 50
                    } else {
                        out[uv++] = barsV[bar]
                        out[uv++] = barsU[bar]
                    }
                }
            }
            return out
        }
    }
}
