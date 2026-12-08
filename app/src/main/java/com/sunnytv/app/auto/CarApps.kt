package com.sunnytv.app.auto

import android.content.Context
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.view.Surface
import com.sunnytv.app.CrashLog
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

    /** The helper is running and linked to SunnyTV: apps can open on the car. */
    val ready: Boolean get() = helper?.isBinderAlive == true
    @Volatile var preparing = false
        private set

    /**
     * Starts the helper ahead of time (after pairing, or when SunnyTV opens), so it is
     * already running in the car even if Wireless debugging is off there.
     */
    fun prepare(ctx: Context) {
        app = ctx.applicationContext
        if (ready || preparing) return
        preparing = true
        notifyListeners()
        work.execute {
            ensureHelper()
            preparing = false
            notifyListeners()
        }
    }

    /** The app has drawn on the car screen at least once since [start]. */
    @Volatile var shown = false
        private set

    /** Nothing on the car screen 30 s after a start: say why instead of loading forever. */
    private val watchdog = Runnable {
        if (!active || shown) return@Runnable
        val why = if (!ready) "Couldn't reach Wireless debugging. Open SunnyTV on your phone to fix it"
            else "${label ?: "The app"} didn't start on the car screen"
        work.execute { note("watchdog: ${if (ready) status() else "helper not ready"}") }
        fail(why)
    }

    /** [CarPlayer] saw the app's first frame. */
    fun onFirstFrame() {
        if (shown) return
        shown = true
        main.removeCallbacks(watchdog)
        note("first frame")
    }

    /** Opens [component] ("package/activity") on the car. */
    fun start(ctx: Context, component: String, label: String) {
        app = ctx.applicationContext
        failed = null
        shown = false
        main.removeCallbacks(watchdog)
        main.postDelayed(watchdog, 30_000)
        this.component = component
        this.label = label
        if (!active) {
            note("open $component")
            active = true
            AutoMirrorService.stop(ctx)
            CarPlayer.stop()
            CarPlayer.showApps()
        }
        notifyListeners()
        work.execute {
            if (!ensureHelper()) { fail("Turn on Wireless debugging, then try again"); return@execute }
            if (surface == null) note("waiting for the SunnyTV car screen")
            if (displayId < 0) createDisplay() else launch()
        }
    }

    fun stop() {
        main.removeCallbacks(watchdog)
        if (!active) return
        active = false
        label = null
        component = null
        work.execute {
            transact(CarDisplayServer.RELEASE)
            displayId = -1
            main.post { CarPlayer.hideApps() }
        }
        notifyListeners()
    }

    /**
     * [CarPlayer] hands over the area the app gets on the car screen. Its density makes
     * the short side exactly 600 dp, the tablet threshold: apps such as YouTube then allow
     * landscape and fill the car screen (a phone-sized screen makes them lock to portrait),
     * while text stays large enough to read from the driver's seat.
     */
    fun onAppSurface(s: Surface?, w: Int, h: Int, carDpi: Int) {
        val densityDpi = if (w > 0 && h > 0) (minOf(w, h) * 160 / 600).coerceIn(120, 640) else carDpi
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
        if (x < 0 || y < 0 || x > width || y > height) return@execute
        transact(CarDisplayServer.TAP) { it.writeFloat(x); it.writeFloat(y) }
    }

    fun scroll(dx: Float, dy: Float) = work.execute {
        transact(CarDisplayServer.SCROLL) {
            it.writeFloat(width / 2f); it.writeFloat(height / 2f); it.writeFloat(dx); it.writeFloat(dy)
        }
    }

    fun back() = work.execute { transact(CarDisplayServer.BACK) }

    /**
     * Starts mirroring with no prompt on the phone, through the car link. [done] gets false
     * when the link isn't running; a helper from an older SunnyTV is told to quit so the
     * next start uses this version.
     */
    fun startMirror(ctx: Context, done: (Boolean) -> Unit) {
        app = ctx.applicationContext
        if (!ready) { main.post { done(false) }; return }
        work.execute {
            val r = transactForReply(CarDisplayServer.START_MIRROR)
            if (r == null) transact(CarDisplayServer.QUIT)
            main.post { done(r == 1) }
        }
    }

    /** Called by [BridgeProvider] when the helper has started. */
    fun onHelper(b: IBinder) {
        helper = b
        notifyListeners()
        runCatching {
            b.linkToDeath({
                helper = null
                displayId = -1
                notifyListeners()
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
        val main = CarDisplayServer::class.java.name
        // Detached from the debugging session (setsid where available), so the helper
        // keeps running after Wireless debugging is turned off.
        val cmd = "S=\$(command -v setsid); CLASSPATH='$apk' nohup \$S app_process /system/bin $main " +
            ">>${CarDisplayServer.LOG} 2>&1 </dev/null & echo started"
        // A helper from earlier may still be running and check in by itself within 15 s.
        // Bounded: a stale Wireless debugging link can otherwise block here for good.
        val call = Executors.newSingleThreadExecutor().let { ex -> ex.submit<String?> { Adb.shell(ctx, cmd) }.also { ex.shutdown() } }
        val out = runCatching { call.get(20, TimeUnit.SECONDS) }.getOrElse { call.cancel(true); null }
        ready.await(if (out != null) 10 else 16, TimeUnit.SECONDS)
        if (helper?.isBinderAlive == true) { note("helper ready"); return true }
        val log = if (out != null) Adb.shell(ctx, "tail -n 40 ${CarDisplayServer.LOG}") else null
        note(if (out == null) "Wireless debugging not reachable" else "helper did not start: $out\n$log")
        return false
    }

    private fun createDisplay() {
        val s = surface ?: return // Waits for the car screen; onAppSurface creates it then.
        val reply = transactForReply(CarDisplayServer.CREATE) {
            s.writeToParcel(it, 0); it.writeInt(width); it.writeInt(height); it.writeInt(dpi)
        } ?: return fail("Couldn't open the car screen")
        displayId = reply
        note("car display $reply ${width}x$height@$dpi")
        launch()
    }

    private fun launch() {
        val c = component ?: return
        var err: String? = null
        val ok = transactForReply(CarDisplayServer.LAUNCH, read = { err = it.readString() }) { it.writeString(c) }
        if (ok != 1) {
            note("launch failed: $err")
            fail("Couldn't open ${label ?: "the app"} on the car")
        } else note("launched $c, ${status()}")
    }

    /** The helper's view of the car display, for error reports. */
    private fun status(): String {
        var s = ""
        transactForReply(CarDisplayServer.STATUS, read = { s = it.readString() ?: "" })
        return s
    }

    private fun note(message: String) {
        val ctx = app ?: return
        CrashLog.note(ctx, "Car app screen: $message")
    }

    private fun fail(message: String) {
        note("failed: $message")
        failed = message
        main.post {
            if (active) stop()
            notifyListeners()
        }
    }

    private fun transact(code: Int, write: (Parcel) -> Unit = {}) { transactForReply(code, write = write) }

    /** Sends one call to the helper; returns the int it answered with, if any. */
    private fun transactForReply(code: Int, read: (Parcel) -> Unit = {}, write: (Parcel) -> Unit = {}): Int? {
        val b = helper ?: return null
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        return try {
            write(data)
            b.transact(code, data, reply, 0)
            reply.readException()
            val v = if (reply.dataAvail() >= 4) reply.readInt() else 0
            if (reply.dataAvail() > 0) read(reply)
            v
        } catch (t: Throwable) {
            note("call $code failed: $t")
            null
        } finally {
            data.recycle(); reply.recycle()
        }
    }

    private fun notifyListeners() = main.post { listeners.toList().forEach { it() } }
}
