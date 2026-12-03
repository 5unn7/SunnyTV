package com.sunnytv.app.receiver

import android.app.Activity
import android.graphics.Color
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.sunnytv.app.net.Discovery
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.random.Random

/** Full-screen receiver for the head unit. Shows the pairing code until a phone connects. */
class ReceiverActivity : Activity(), ReceiverServer.Listener {

    private lateinit var surfaceView: SurfaceView
    private lateinit var info: TextView
    private lateinit var watermark: TextView
    private var server: ReceiverServer? = null
    private lateinit var discovery: Discovery
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY

        val code = pairingCode()
        surfaceView = SurfaceView(this)
        info = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 28f; gravity = Gravity.CENTER
            text = "SunnyTV is ready\n\nOn your phone, open SunnyTV and pick this car\nPairing code: $code\n${localIp() ?: ""}"
        }
        watermark = TextView(this).apply {
            setTextColor(0x88FFFFFF.toInt()); textSize = 16f; text = "SunnyTV Free"
            visibility = View.GONE
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(surfaceView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            addView(info, FrameLayout.LayoutParams(-1, -1))
            addView(watermark, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END)
                .apply { setMargins(0, 0, 32, 24) })
        }
        setContentView(root)

        multicastLock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
            .createMulticastLock("sunnytv").apply { setReferenceCounted(false); acquire() }
        discovery = Discovery(this).also { it.advertise("SunnyTV ${Build.MODEL}") }

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {
                server = ReceiverServer(code, h.surface, this@ReceiverActivity).also { it.start() }
            }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {}
            override fun surfaceDestroyed(h: SurfaceHolder) { server?.stop(); server = null }
        })
    }

    /** Letterbox the phone's picture to fit the wide car screen. */
    override fun onConnected(width: Int, height: Int, senderIsPro: Boolean) = runOnUiThread {
        info.visibility = View.GONE
        watermark.visibility = if (senderIsPro) View.GONE else View.VISIBLE
        val root = surfaceView.parent as View
        val scale = minOf(root.width / width.toFloat(), root.height / height.toFloat())
        surfaceView.layoutParams = FrameLayout.LayoutParams(
            (width * scale).toInt(), (height * scale).toInt(), Gravity.CENTER)
    }

    override fun onDisconnected() = runOnUiThread {
        info.visibility = View.VISIBLE
        watermark.visibility = View.GONE
    }

    /** One fixed code per head unit, so the phone can auto-reconnect next drive. */
    private fun pairingCode(): Int {
        val prefs = getSharedPreferences("sunnytv", MODE_PRIVATE)
        return prefs.getInt("pairing_code", 0).takeIf { it != 0 }
            ?: Random.nextInt(1000, 10000).also { prefs.edit().putInt("pairing_code", it).apply() }
    }

    private fun localIp(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }?.hostAddress
    }.getOrNull()

    override fun onDestroy() {
        server?.stop()
        discovery.stop()
        multicastLock?.release()
        super.onDestroy()
    }
}
