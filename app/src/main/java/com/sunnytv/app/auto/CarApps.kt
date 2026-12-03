package com.sunnytv.app.auto

import android.content.Context
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.view.Surface
import com.sunnytv.app.install.Adb
import com.sunnytv.app.shell.CarDisplayServer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs a phone app on its own car-sized screen. The app draws at the car's full
 * resolution with nothing cropped, and keeps going while the phone is locked or
 * in use. Needs the Wireless debugging link that "Show in Android Auto" sets up.
 */
object CarApps {
    /** Handed to the helper so it can tell when SunnyTV goes away. */
    val token = Binder()

    private val work = Executors.newSingleThreadExecutor { Thread(it, "sunny-car-apps") }
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var helper: IBinder? = null
    private var helperReady: CountDownLatch? = null
    private var app: Context? = null

    /** A chosen app owns the car screen. */
    @Volatile var active = false
        private set
    @Volatile var label: String? = null
        private set
    @Volatile var failed: String? = null
        private set
    private var component: String? = null
    private var displayId = -1
    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    private var dpi = 160

    val listeners = mutableSetOf<() -> Unit>()

    /** Opens [component] ("package/activity") on the car. */
    fun start(ctx: Context, component: String, label: String) {
        app = ctx.applicationContext
        failed = null
        this.component = component
        this.label = label
        if (!active) {
            active = true
            AutoMirrorService.stop(ctx)
            CarPlayer.stop()
            CarPlayer.yieldCar()
        }
        notifyListeners()
        work.execute {
            if (!ensureHelper()) { fail("Turn on Wireless debugging, then try again"); return@execute }
            if (displayId < 0) createDisplay() else launch()
        }
    }

    fun stop() {
        if (!active) return
        active = false
        label = null
        component = null
        work.execute {
            transact(CarDisplayServer.RELEASE)
            displayId = -1
            main.post { CarPlayer.reclaimCar() }
        }
        notifyListeners()
    }

    /** The car surface came or went while an app owns the car. */
    fun onCarSurface(s: Surface?, w: Int, h: Int, densityDpi: Int) {
        surface = s; width = w; height = h; dpi = densityDpi
        if (!active) return
        work.execute {
            when {
                s == null -> transact(CarDisplayServer.SET_SURFACE) { it.writeInt(0) }
                displayId < 0 -> if (ensureHelper()) createDisplay()
                else -> {
                    transact(CarDisplayServer.RESIZE) { it.writeInt(w); it.writeInt(h); it.writeInt(densityDpi) }
                    transact(CarDisplayServer.SET_SURFACE) { it.writeInt(1); s.writeToParcel(it, 0) }
                }
            }
        }
    }

    fun tap(x: Float, y: Float) = work.execute {
        transact(CarDisplayServer.TAP) { it.writeFloat(x); it.writeFloat(y) }
    }

    fun scroll(dx: Float, dy: Float) = work.execute {
        transact(CarDisplayServer.SCROLL) {
            it.writeFloat(width / 2f); it.writeFloat(height / 2f); it.writeFloat(dx); it.writeFloat(dy)
        }
    }

    fun back() = work.execute { transact(CarDisplayServer.BACK) }

    /** Called by [BridgeProvider] when the helper has started. */
    fun onHelper(b: IBinder) {
        helper = b
        runCatching {
            b.linkToDeath({
                helper = null
                displayId = -1
                if (active) main.post { fail("The car screen link stopped") }
            }, 0)
        }
        helperReady?.countDown()
    }

    private fun ensureHelper(): Boolean {
        if (helper?.isBinderAlive == true) return true
        val ctx = app ?: return false
        val ready = CountDownLatch(1).also { helperReady = it }
        val apk = ctx.applicationInfo.sourceDir
        val cmd = "CLASSPATH='$apk' nohup app_process /system/bin ${CarDisplayServer::class.java.name} >/dev/null 2>&1 &"
        // A helper from earlier may still be running and check in by itself within 15 s.
        val started = Adb.shell(ctx, cmd) != null
        ready.await(if (started) 8 else 16, TimeUnit.SECONDS)
        return helper?.isBinderAlive == true
    }

    private fun createDisplay() {
        val s = surface ?: return // Waits for the car screen; onCarSurface creates it then.
        val reply = transactForReply(CarDisplayServer.CREATE) {
            s.writeToParcel(it, 0); it.writeInt(width); it.writeInt(height); it.writeInt(dpi)
        } ?: return fail("Couldn't open the car screen")
        displayId = reply
        launch()
    }

    private fun launch() {
        val c = component ?: return
        val ok = transactForReply(CarDisplayServer.LAUNCH) { it.writeString(c) }
        if (ok != 1) fail("Couldn't open ${label ?: "the app"} on the car")
    }

    private fun fail(message: String) {
        failed = message
        main.post {
            if (active) stop()
            notifyListeners()
        }
    }

    private fun transact(code: Int, write: (Parcel) -> Unit = {}) { transactForReply(code, write) }

    /** Sends one call to the helper; returns the int it answered with, if any. */
    private fun transactForReply(code: Int, write: (Parcel) -> Unit = {}): Int? {
        val b = helper ?: return null
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        return try {
            write(data)
            b.transact(code, data, reply, 0)
            reply.readException()
            if (reply.dataAvail() >= 4) reply.readInt() else 0
        } catch (t: Throwable) {
            null
        } finally {
            data.recycle(); reply.recycle()
        }
    }

    private fun notifyListeners() = main.post { listeners.toList().forEach { it() } }
}
