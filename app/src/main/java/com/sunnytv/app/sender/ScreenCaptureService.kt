package com.sunnytv.app.sender

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.sunnytv.app.ProStatus
import com.sunnytv.app.net.Protocol
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Phone side. Captures the screen (and app audio) and streams it to the head unit.
 * Start with [start] after the user accepts the system screen-capture prompt.
 */
class ScreenCaptureService : Service() {

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var audio: AudioRecord? = null
    private var socket: Socket? = null
    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }

        startForegroundNotice()

        val resultCode = intent!!.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data: Intent = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)!!
        else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)!!
        val host = intent.getStringExtra(EXTRA_HOST)!!
        val code = intent.getIntExtra(EXTRA_CODE, 0)

        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(resultCode, data).also {
            it.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, null)
        }

        running = true
        thread(name = "sunny-sender") { runSession(host, code) }
        return START_NOT_STICKY
    }

    private fun runSession(host: String, code: Int) {
        try {
            val (w, h) = videoSize()
            val s = Socket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress(host, Protocol.PORT), 5_000)
            }
            socket = s
            val out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 64 * 1024))
            out.writeInt(Protocol.MAGIC); out.writeInt(Protocol.VERSION)
            out.writeInt(code); out.writeInt(w); out.writeInt(h)
            out.writeInt(if (ProStatus.isPro) 1 else 0); out.flush()
            if (DataInputStream(s.getInputStream()).readInt() != 1) {
                Log.w(TAG, "Pairing code rejected"); stopSelf(); return
            }

            startVideo(w, h, out)
            startAudio(out)

            val endAt = if (ProStatus.isPro) Long.MAX_VALUE
                else System.currentTimeMillis() + ProStatus.FREE_SESSION_MINUTES * 60_000
            while (running && System.currentTimeMillis() < endAt) {
                Thread.sleep(1_000)
                Protocol.writePacket(out, Protocol.TYPE_PING, 0, 0, ByteArray(0))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Session ended: ${e.message}")
        } finally {
            stopSelf()
        }
    }

    /** Keep the phone's aspect ratio, cap the longest side, round to multiples of 16. */
    private fun videoSize(): Pair<Int, Int> {
        val m = resources.displayMetrics
        val scale = ProStatus.maxVideoSide.toFloat() / maxOf(m.widthPixels, m.heightPixels)
        fun r16(v: Float) = (v.toInt() / 16) * 16
        return r16(m.widthPixels * minOf(scale, 1f)) to r16(m.heightPixels * minOf(scale, 1f))
    }

    private fun startVideo(w: Int, h: Int, out: DataOutputStream) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, if (ProStatus.isPro) 8_000_000 else 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            // Repeat the last frame when the screen is static so the receiver never stalls
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val input = codec.createInputSurface()
        codec.start()
        encoder = codec

        virtualDisplay = projection!!.createVirtualDisplay(
            "SunnyTV", w, h, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, input, null, null
        )

        thread(name = "sunny-encoder") {
            val info = MediaCodec.BufferInfo()
            var buf = ByteArray(256 * 1024)
            try {
                while (running) {
                    val idx = codec.dequeueOutputBuffer(info, 10_000)
                    if (idx < 0) continue
                    val bb = codec.getOutputBuffer(idx)!!
                    if (info.size > buf.size) buf = ByteArray(info.size)
                    bb.position(info.offset); bb.get(buf, 0, info.size)
                    val type = if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0)
                        Protocol.TYPE_VIDEO_CONFIG else Protocol.TYPE_VIDEO_FRAME
                    Protocol.writePacket(out, type, info.presentationTimeUs, info.flags, buf, info.size)
                    codec.releaseOutputBuffer(idx, false)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Encoder stopped: ${e.message}"); running = false
            }
        }
    }

    /** Captures audio from media and games (not calls). Needs RECORD_AUDIO granted. */
    private fun startAudio(out: DataOutputStream) {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "No RECORD_AUDIO, streaming video only"); return
        }
        val config = AudioPlaybackCaptureConfiguration.Builder(projection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord.Builder()
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(minBuf * 2)
            .setAudioPlaybackCaptureConfig(config)
            .build()
        rec.startRecording()
        audio = rec
        thread(name = "sunny-audio") {
            val chunk = ByteArray(3_840) // 20 ms of 48 kHz stereo 16-bit
            try {
                while (running) {
                    val n = rec.read(chunk, 0, chunk.size)
                    if (n > 0) Protocol.writePacket(out, Protocol.TYPE_AUDIO_FRAME,
                        System.nanoTime() / 1_000, 0, chunk, n)
                }
            } catch (e: Exception) { Log.w(TAG, "Audio stopped: ${e.message}") }
        }
    }

    private fun startForegroundNotice() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Casting", NotificationManager.IMPORTANCE_LOW))
        val stop = android.app.PendingIntent.getService(
            this, 0, Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("SunnyTV is casting to your car")
            .setContentText("Use only when parked. Tap Stop to end.")
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(NOTIF_ID, n)
    }

    override fun onDestroy() {
        running = false
        runCatching { audio?.stop(); audio?.release() }
        runCatching { virtualDisplay?.release() }
        runCatching { encoder?.stop(); encoder?.release() }
        runCatching { projection?.stop() }
        runCatching { socket?.close() }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SunnySender"
        private const val CHANNEL = "casting"
        private const val NOTIF_ID = 1
        const val SAMPLE_RATE = 48_000
        const val ACTION_STOP = "com.sunnytv.app.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val EXTRA_HOST = "host"
        const val EXTRA_CODE = "code"

        fun start(ctx: Context, resultCode: Int, data: Intent, host: String, code: Int) {
            val i = Intent(ctx, ScreenCaptureService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_DATA, data)
                .putExtra(EXTRA_HOST, host)
                .putExtra(EXTRA_CODE, code)
            ctx.startForegroundService(i)
        }
    }
}
