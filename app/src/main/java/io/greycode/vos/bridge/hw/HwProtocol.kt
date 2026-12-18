package io.greycode.vos.bridge.hw

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Binary framing codec matching `custom-rom/protocol/vos_hw_proto.h`.
 * Header is 20 bytes little-endian: magic(4), version(2), channel(2), op(2), flags(2), seq(4), len(4).
 */
object HwProtocol {
    const val MAGIC = 0x4E424857 // "NBHW"
    const val VERSION = 1
    const val HEADER_BYTES = 20
    const val MAX_FRAME = 16 * 1024 * 1024

    const val FLAG_REPLY = 1 shl 0
    const val FLAG_ERROR = 1 shl 1
    const val FLAG_PUSH = 1 shl 2
    const val FLAG_HAS_FD = 1 shl 3

    const val CH_SYSTEM = 0
    const val CH_SIM = 1
    const val CH_CAMERA = 2
    const val CH_WIFI = 3
    const val CH_GNSS = 4
    const val CH_SENSORS = 5
    const val CH_BT = 6

    const val OP_SYS_HELLO = 1
    const val OP_SYS_CONFIG = 2
    const val OP_SYS_PING = 3
    const val OP_SYS_CLIPBOARD = 4
    const val OP_SYS_NOTIF = 5
    const val OP_SYS_APPS = 6

    const val OP_SIM_GET_STATE = 1
    const val OP_SIM_EVENT = 2
    const val OP_SIM_SEND_SMS = 3
    const val OP_SIM_SET_DATA = 4
    const val OP_SIM_UICC_APDU = 5

    const val OP_CAM_LIST = 1
    const val OP_CAM_OPEN = 2
    const val OP_CAM_CLOSE = 3
    const val OP_CAM_REQ_FRAME = 4
    const val OP_CAM_FRAME = 5
    const val OP_CAM_EVENT = 6

    const val OP_WIFI_GET_STATE = 1
    const val OP_WIFI_SCAN = 2
    const val OP_WIFI_CONNECT = 3
    const val OP_WIFI_DISCONNECT = 4
    const val OP_WIFI_EVENT = 5

    const val OP_GNSS_START = 1
    const val OP_GNSS_STOP = 2
    const val OP_GNSS_FIX = 3
    const val OP_GNSS_GET_FIX = 4

    const val OP_SENS_ENABLE = 1
    const val OP_SENS_BATCH = 2

    const val OP_BT_GET_STATE = 1
    const val OP_BT_HCI_PACKET = 2

    const val CAM_FMT_NV21 = 1
    const val CAM_FMT_I420 = 2
    const val CAM_FMT_RGBA8888 = 3

    data class Frame(
        val channel: Int,
        val op: Int,
        val flags: Int,
        val seq: Int,
        val payload: ByteArray,
    ) {
        fun text(): String = payload.decodeToString()
    }

    fun readFrame(input: InputStream): Frame? {
        val hdr = ByteArray(HEADER_BYTES)
        if (!readExact(input, hdr)) return null
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bb.int
        val version = bb.short.toInt() and 0xFFFF
        val channel = bb.short.toInt() and 0xFFFF
        val op = bb.short.toInt() and 0xFFFF
        val flags = bb.short.toInt() and 0xFFFF
        val seq = bb.int
        val len = bb.int
        if (magic != MAGIC || version != VERSION || len < 0 || len > MAX_FRAME) return null
        val payload = ByteArray(len)
        if (len > 0 && !readExact(input, payload)) return null
        return Frame(channel, op, flags, seq, payload)
    }

    fun writeFrame(output: OutputStream, channel: Int, op: Int, flags: Int, seq: Int, payload: ByteArray) {
        val bb = ByteBuffer.allocate(HEADER_BYTES + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(MAGIC)
        bb.putShort(VERSION.toShort())
        bb.putShort(channel.toShort())
        bb.putShort(op.toShort())
        bb.putShort(flags.toShort())
        bb.putInt(seq)
        bb.putInt(payload.size)
        bb.put(payload)
        output.write(bb.array())
        output.flush()
    }

    fun cameraFramePayload(
        cameraId: Int,
        width: Int,
        height: Int,
        stride: Int,
        format: Int,
        timestampNs: Long,
        pixels: ByteArray,
    ): ByteArray {
        // Matches NbCamFrameHeader (6 * uint32 + int64 = 32 bytes)
        val bb = ByteBuffer.allocate(32 + pixels.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(cameraId)
        bb.putInt(width)
        bb.putInt(height)
        bb.putInt(stride)
        bb.putInt(format)
        bb.putInt(pixels.size)
        bb.putLong(timestampNs)
        bb.put(pixels)
        return bb.array()
    }

    private fun readExact(input: InputStream, dst: ByteArray): Boolean {
        var off = 0
        while (off < dst.size) {
            val n = try {
                input.read(dst, off, dst.size - off)
            } catch (_: EOFException) {
                return false
            }
            if (n < 0) return false
            off += n
        }
        return true
    }
}
