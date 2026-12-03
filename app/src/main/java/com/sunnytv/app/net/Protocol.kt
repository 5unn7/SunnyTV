package com.sunnytv.app.net

import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Wire format between phone (sender) and head unit (receiver), over one TCP socket.
 *
 * Handshake: sender writes MAGIC, VERSION, pairing code (4 digits as int), width, height, isPro (0/1).
 * Receiver answers 1 (accepted) or 0 (wrong code).
 *
 * Then a stream of packets: [type:1][ptsUs:8][flags:4][length:4][payload:length]
 */
object Protocol {
    const val MAGIC = 0x53_54_56_31 // "STV1"
    const val VERSION = 1
    const val PORT = 47_123
    const val SERVICE_TYPE = "_sunnytv._tcp."

    const val TYPE_VIDEO_CONFIG: Byte = 1 // SPS/PPS (codec config)
    const val TYPE_VIDEO_FRAME: Byte = 2
    const val TYPE_AUDIO_FRAME: Byte = 3  // raw PCM 16-bit stereo 48 kHz (v1; AAC later)
    const val TYPE_PING: Byte = 9

    data class Packet(val type: Byte, val ptsUs: Long, val flags: Int, val data: ByteArray)

    fun writePacket(out: DataOutputStream, type: Byte, ptsUs: Long, flags: Int, data: ByteArray, len: Int = data.size) {
        synchronized(out) {
            out.writeByte(type.toInt())
            out.writeLong(ptsUs)
            out.writeInt(flags)
            out.writeInt(len)
            out.write(data, 0, len)
            out.flush()
        }
    }

    fun readPacket(input: DataInputStream): Packet {
        val type = input.readByte()
        val pts = input.readLong()
        val flags = input.readInt()
        val len = input.readInt()
        require(len in 0..(8 * 1024 * 1024)) { "Bad packet length $len" }
        val buf = ByteArray(len)
        input.readFully(buf)
        return Packet(type, pts, flags, buf)
    }
}
