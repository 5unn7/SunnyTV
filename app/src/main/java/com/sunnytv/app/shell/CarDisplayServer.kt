@file:SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi", "NewApi")

package com.sunnytv.app.shell

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * A tiny helper that runs with shell rights (started over Wireless debugging with
 * app_process). It owns a display sized to the car screen, so a chosen app runs
 * there natively: full car resolution, no cropping, and it keeps playing while the
 * phone is locked or busy with other apps.
 *
 * It talks to the SunnyTV app through a binder handed over once at start, and exits
 * when the app goes away.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi", "NewApi")
object CarDisplayServer {
    const val AUTHORITY = "com.sunnytv.app.bridge"
    const val SHELL = "com.android.shell"

    const val CREATE = 1
    const val RESIZE = 2
    const val SET_SURFACE = 3
    const val LAUNCH = 4
    const val TAP = 5
    const val SCROLL = 6
    const val BACK = 7
    const val RELEASE = 8
    const val QUIT = 9

    // DisplayManager flags, some of them hidden.
    private const val PUBLIC = 1
    private const val OWN_CONTENT_ONLY = 1 shl 3
    private const val SUPPORTS_TOUCH = 1 shl 6
    private const val TRUSTED = 1 shl 10
    private const val OWN_DISPLAY_GROUP = 1 shl 11
    private const val ALWAYS_UNLOCKED = 1 shl 12
    private const val TOUCH_FEEDBACK_DISABLED = 1 shl 13

    private lateinit var main: Handler
    private lateinit var dm: DisplayManager
    private var display: VirtualDisplay? = null

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            Looper.prepareMainLooper()
            main = Handler(Looper.getMainLooper())
            dm = displayManager(shellContext())
            val server = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    return try { handle(code, data, reply); true } catch (t: Throwable) {
                        reply?.writeException(if (t is Exception) t else RuntimeException(t)); true
                    }
                }
            }
            // One helper at a time.
            lock = runCatching { android.net.LocalServerSocket("sunnytv_car_helper") }.getOrNull() ?: exitProcess(0)
            connect(server)
            Looper.loop()
        } catch (t: Throwable) {
            System.err.println("SunnyTV car display: $t")
            exitProcess(1)
        }
    }

    private var lock: android.net.LocalServerSocket? = null

    /**
     * Hands our binder to SunnyTV. The helper outlives the app: if SunnyTV closes, the
     * car display is let go and the helper offers itself again a little later, so
     * Wireless debugging is only needed once per phone restart.
     */
    private fun connect(server: Binder) {
        val app = runCatching { handOver(server) }.getOrNull()
        if (app == null) { main.postDelayed({ connect(server) }, 15_000); return }
        app.linkToDeath({
            main.post {
                display?.release(); display = null
                main.postDelayed({ connect(server) }, 15_000)
            }
        }, 0)
    }

    private fun handle(code: Int, data: Parcel, reply: Parcel?) {
        when (code) {
            CREATE -> {
                val s = Surface.CREATOR.createFromParcel(data)
                val w = data.readInt(); val h = data.readInt(); val dpi = data.readInt()
                val id = onMain {
                    display?.release()
                    display = createDisplay(s, w, h, dpi)
                    display!!.display.displayId
                }
                reply?.writeNoException(); reply?.writeInt(id)
            }
            RESIZE -> {
                val w = data.readInt(); val h = data.readInt(); val dpi = data.readInt()
                onMain { display?.resize(w, h, dpi) }
                reply?.writeNoException()
            }
            SET_SURFACE -> {
                val s = if (data.readInt() != 0) Surface.CREATOR.createFromParcel(data) else null
                onMain { display?.surface = s }
                reply?.writeNoException()
            }
            LAUNCH -> {
                val component = data.readString() ?: ""
                val id = display?.display?.displayId ?: -1
                val ok = id >= 0 && component.matches(Regex("[\\w.]+/[\\w.$]+")) && run {
                    val p = ProcessBuilder("am", "start", "--display", id.toString(),
                        "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER",
                        "-f", "0x10200000", "-n", component).redirectErrorStream(true).start()
                    val out = p.inputStream.bufferedReader().readText()
                    p.waitFor(10, TimeUnit.SECONDS)
                    !out.contains("Error")
                }
                reply?.writeNoException(); reply?.writeInt(if (ok) 1 else 0)
            }
            TAP -> {
                val x = data.readFloat(); val y = data.readFloat()
                val id = display?.display?.displayId ?: return reply?.writeNoException() ?: Unit
                val t = SystemClock.uptimeMillis()
                inject(touch(t, t, MotionEvent.ACTION_DOWN, x, y), id)
                inject(touch(t, t + 50, MotionEvent.ACTION_UP, x, y), id)
                reply?.writeNoException()
            }
            SCROLL -> {
                val x = data.readFloat(); val y = data.readFloat()
                val dx = data.readFloat(); val dy = data.readFloat()
                val id = display?.display?.displayId ?: return reply?.writeNoException() ?: Unit
                val t = SystemClock.uptimeMillis()
                inject(touch(t, t, MotionEvent.ACTION_DOWN, x, y), id)
                for (i in 1..5) inject(touch(t, t + i * 8L, MotionEvent.ACTION_MOVE, x - dx * i / 5, y - dy * i / 5), id)
                inject(touch(t, t + 48, MotionEvent.ACTION_UP, x - dx, y - dy), id)
                reply?.writeNoException()
            }
            BACK -> {
                val id = display?.display?.displayId ?: return reply?.writeNoException() ?: Unit
                val t = SystemClock.uptimeMillis()
                inject(KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), id)
                inject(KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), id)
                reply?.writeNoException()
            }
            RELEASE -> {
                onMain { display?.release(); display = null }
                reply?.writeNoException()
            }
            QUIT -> {
                onMain { display?.release(); display = null }
                reply?.writeNoException()
                main.postDelayed({ exitProcess(0) }, 100)
            }
        }
    }

    /** Runs [block] on the main looper and waits for its result. */
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var result: Result<T>? = null
        val done = CountDownLatch(1)
        main.post { result = runCatching(block); done.countDown() }
        done.await(5, TimeUnit.SECONDS)
        return (result ?: Result.failure(IllegalStateException("timeout"))).getOrThrow()
    }

    private fun createDisplay(s: Surface, w: Int, h: Int, dpi: Int): VirtualDisplay {
        val base = PUBLIC or OWN_CONTENT_ONLY or SUPPORTS_TOUCH
        // Android 13+: its own display group that never locks, so the phone's lock
        // screen and sleep don't stop what plays on the car.
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                return dm.createVirtualDisplay("SunnyTV-Car", w, h, dpi, s,
                    base or TRUSTED or OWN_DISPLAY_GROUP or ALWAYS_UNLOCKED or TOUCH_FEEDBACK_DISABLED)!!
            }
        }
        runCatching { return dm.createVirtualDisplay("SunnyTV-Car", w, h, dpi, s, base or TRUSTED)!! }
        return dm.createVirtualDisplay("SunnyTV-Car", w, h, dpi, s, base)!!
    }

    private fun touch(down: Long, t: Long, action: Int, x: Float, y: Float): MotionEvent =
        MotionEvent.obtain(down, t, action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }

    private val injector: Pair<Any, java.lang.reflect.Method> by lazy {
        val im = runCatching {
            Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)
        }.getOrNull() ?: Class.forName("android.hardware.input.InputManager").getDeclaredMethod("getInstance").invoke(null)
        im!! to im.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
    }

    private fun inject(e: InputEvent, displayId: Int) {
        InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(e, displayId)
        val (im, m) = injector
        m.invoke(im, e, 0)
    }

    // --- Running outside an app -------------------------------------------------

    @SuppressLint("NewApi")
    private class ShellContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName() = SHELL
        override fun getOpPackageName() = SHELL
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(2000).setPackageName(SHELL).build()
        override fun getApplicationContext(): Context = this
    }

    private fun shellContext(): Context {
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        at.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
        at.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(thread, true)
        val system = at.getDeclaredMethod("getSystemContext").invoke(thread) as Context
        return ShellContext(system)
    }

    private fun displayManager(ctx: Context): DisplayManager =
        DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(ctx)

    /** Gives our binder to the SunnyTV app through its bridge provider, and gets the app's back. */
    private fun handOver(server: IBinder): IBinder? {
        val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!
        val iam = Class.forName("android.app.IActivityManager")
        val token = Binder()
        val holder = iam.getMethod("getContentProviderExternal",
            String::class.java, Int::class.javaPrimitiveType, IBinder::class.java, String::class.java)
            .invoke(am, AUTHORITY, 0, token, "sunnytv") ?: return null
        val provider = holder.javaClass.getField("provider").get(holder)!!
        val extras = Bundle().apply { putBinder("b", server) }
        val icp = Class.forName("android.content.IContentProvider")
        val result: Bundle? = try {
            when {
                Build.VERSION.SDK_INT >= 31 -> icp.getMethod("call", AttributionSource::class.java,
                    String::class.java, String::class.java, String::class.java, Bundle::class.java)
                    .invoke(provider, AttributionSource.Builder(2000).setPackageName(SHELL).build(),
                        AUTHORITY, "hello", null, extras)
                Build.VERSION.SDK_INT == 30 -> icp.getMethod("call", String::class.java, String::class.java,
                    String::class.java, String::class.java, String::class.java, Bundle::class.java)
                    .invoke(provider, SHELL, null, AUTHORITY, "hello", null, extras)
                else -> icp.getMethod("call", String::class.java, String::class.java,
                    String::class.java, String::class.java, Bundle::class.java)
                    .invoke(provider, SHELL, AUTHORITY, "hello", null, extras)
            } as Bundle?
        } finally {
            runCatching {
                iam.getMethod("removeContentProviderExternalAsUser", String::class.java, IBinder::class.java,
                    Int::class.javaPrimitiveType).invoke(am, AUTHORITY, token, 0)
            }
        }
        return result?.getBinder("b")
    }
}
