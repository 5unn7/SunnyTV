package com.sunnytv.app.receiver

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import com.sunnytv.app.net.Protocol
import com.sunnytv.app.sender.ScreenCaptureService
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/**
 * Head unit side. Waits for a phone, checks the pairing code, then decodes
 * video onto [surface] and plays audio. Accepts the next phone when one leaves.
 */
class ReceiverServer(
    private val pairingCode: Int,
    private val surface: Surface,
    private val listener: Listener,
) {
    interface Listener {
        fun onConnected(width: Int, height: Int, senderIsPro: Boolean)
        fun onDisconnected()
    }

    @Volatile private var running = false
    private var server: ServerSocket? = null

    fun start() {
        running = true
        thread(name = "sunny-receiver") {
            try {
                ServerSocket(Protocol.PORT).use { ss ->
                    server = ss
                    while (running) {
                        val client = ss.accept()
                        client.tcpNoDelay = true
                        try { serve(client) } catch (e: Exception) {
                            Log.i(TAG, "Phone left: ${e.message}")
                        } finally {
                            runCatching { client.close() }
                            listener.onDisconnected()
                        }
                    }
                }
            } catch (e: Exception) {
                if (running) Log.w(TAG, "Server stopped: ${e.message}")
            }
        }
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
    }

    private fun serve(client: Socket) {
        val input = DataInputStream(BufferedInputStream(client.getInputStream(), 64 * 1024))
        val reply = DataOutputStream(client.getOutputStream())
        require(input.readInt() == Protocol.MAGIC) { "Not a SunnyTV phone" }
        val version = input.readInt()
        val code = input.readInt()
        val w = input.readInt()
        val h = input.readInt()
        val pro = input.readInt() == 1
        if (code != pairingCode || version != Protocol.VERSION) {
            reply.writeInt(0); reply.flush(); return
        }
        reply.writeInt(1); reply.flush()
        listener.onConnected(w, h, pro)

        val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            if (android.os.Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        decoder.configure(format, surface, null, 0)
        decoder.start()

        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(ScreenCaptureService.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(3_840 * 6)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track.play()

        // Render decoded frames as soon as they are ready (lowest latency).
        val drain = thread(name = "sunny-render") {
            val info = MediaCodec.BufferInfo()
            try {
                while (running && !client.isClosed) {
                    val idx = decoder.dequeueOutputBuffer(info, 10_000)
                    if (idx >= 0) decoder.releaseOutputBuffer(idx, true)
                }
            } catch (_: Exception) {}
        }

        try {
            while (running) {
                val p = Protocol.readPacket(input)
                when (p.type) {
                    Protocol.TYPE_VIDEO_CONFIG, Protocol.TYPE_VIDEO_FRAME -> {
                        val idx = decoder.dequeueInputBuffer(50_000)
                        if (idx >= 0) {
                            val buf: ByteBuffer = decoder.getInputBuffer(idx)!!
                            buf.clear(); buf.put(p.data)
                            val flags = if (p.type == Protocol.TYPE_VIDEO_CONFIG)
                                MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
                            decoder.queueInputBuffer(idx, 0, p.data.size, p.ptsUs, flags)
                        } // else: decoder is behind, drop this frame to stay live
                    }
                    Protocol.TYPE_AUDIO_FRAME ->
                        track.write(p.data, 0, p.data.size, AudioTrack.WRITE_NON_BLOCKING)
                    else -> Unit // ping
                }
            }
        } finally {
            client.close()
            drain.join(500)
            runCatching { decoder.stop(); decoder.release() }
            runCatching { track.stop(); track.release() }
        }
    }

    companion object { private const val TAG = "SunnyReceiver" }
}
