package com.sunnytv.app.auto

import android.content.Intent
import androidx.car.app.AppManager
import androidx.car.app.versioning.CarAppApiLevels
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.core.graphics.drawable.IconCompat
import com.sunnytv.app.R
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.MessageInfo
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.sunnytv.app.MainActivity

/**
 * The SunnyTV screen inside Android Auto. Uses the navigation template because
 * it is the only Car App template that gives an app a full drawing surface.
 * The phone's screen is mirrored onto that surface by [ProjectionHolder].
 */
class MirrorScreen(carContext: CarContext) : Screen(carContext) {

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val refresh: () -> Unit = { main.post { safe { checkEnded(); invalidate() } } }

    /** Car callbacks must never throw: Android Auto ends the app with "unexpected error". */
    private fun safe(block: () -> Unit) {
        try { block() } catch (t: Throwable) { com.sunnytv.app.CrashLog.record(carContext, t) }
    }

    private var stable: android.graphics.Rect? = null
    private var visible: android.graphics.Rect? = null

    private var surfaceW = 0
    private var surfaceH = 0
    private val applyNow = Runnable { CarPlayer.setArea(contentArea()) }

    /** Waits for Android Auto's layout to settle, so buttons fading in and out don't resize video. */
    private fun applyArea() {
        main.removeCallbacks(applyNow)
        main.postDelayed(applyNow, 400)
    }

    /**
     * Single pane: the whole car screen. Dual pane (a media card beside SunnyTV): the full
     * height, but only the width beside the card. Android Auto's small floating buttons
     * are ignored, so content never shrinks just because a button is showing.
     */
    private fun contentArea(): android.graphics.Rect? {
        if (surfaceW <= 0 || surfaceH <= 0) return null
        val free = listOfNotNull(visible, stable).filter { !it.isEmpty }
            .minByOrNull { it.width() } ?: return null
        val covered = surfaceW - free.width()
        if (covered < surfaceW * 0.18f) return null
        return android.graphics.Rect(free.left, 0, free.right, surfaceH)
    }

    private val surfaceCallback = object : SurfaceCallback {
        override fun onSurfaceAvailable(container: SurfaceContainer) = safe {
            surfaceW = container.width; surfaceH = container.height
            ProjectionHolder.attachSurface(container.surface, container.width, container.height, container.dpi)
        }
        override fun onSurfaceDestroyed(container: SurfaceContainer) = safe { ProjectionHolder.detachSurface() }
        override fun onClick(x: Float, y: Float) = safe {
            if (CarApps.active) CarApps.tap(x - CarPlayer.contentLeft, y - CarPlayer.contentTop) else CarPlayer.tap(x, y)
        }
        // Content stays inside the area Android Auto keeps free (beside the media card).
        override fun onStableAreaChanged(stableArea: android.graphics.Rect) = safe { stable = stableArea; applyArea() }
        override fun onVisibleAreaChanged(visibleArea: android.graphics.Rect) = safe { visible = visibleArea; applyArea() }
        override fun onScroll(distanceX: Float, distanceY: Float) = safe {
            if (CarApps.active) CarApps.scroll(distanceX, distanceY) else CarPlayer.scroll(distanceX, distanceY)
        }
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) = safe {
                CarPlayer.init(carContext)
                ProjectionHolder.listeners.add(refresh)
                CarPlayer.listeners.add(refresh)
                CarApps.listeners.add(refresh)
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(surfaceCallback)
            }
            override fun onDestroy(owner: LifecycleOwner) {
                ProjectionHolder.listeners.remove(refresh)
                CarPlayer.listeners.remove(refresh)
                CarApps.listeners.remove(refresh)
                ProjectionHolder.detachSurface()
            }
        })
    }

    override fun onGetTemplate(): Template = try {
        buildTemplate()
    } catch (t: Throwable) {
        // Never let a template error take down the car screen: log it and show the basics.
        com.sunnytv.app.CrashLog.record(carContext, t)
        NavigationTemplate.Builder()
            .setActionStrip(ActionStrip.Builder().addAction(
                Action.Builder().setTitle("Start").setOnClickListener { openPhoneApp() }.build()).build())
            .build()
    }

    private fun icon(res: Int) = CarIcon.Builder(IconCompat.createWithResource(carContext, res)).build()

    private fun iconAction(res: Int, onClick: () -> Unit) =
        Action.Builder().setIcon(icon(res)).setOnClickListener(onClick).build()

    /*
     * Navigation template rules: at most 4 actions in the strip, at most one of them with
     * a title, and no background colors. Breaking one makes Android Auto show
     * "unexpected error", so the strip uses icons with a single titled action at most.
     */
    private fun buildTemplate(): Template {
        val strip = ActionStrip.Builder()
        if (CarApps.active) {
            // An app runs on its own car screen: taps reach it, the pan button scrolls it.
            strip.addAction(iconAction(R.drawable.ic_ms_arrow_back) { CarApps.back() })
            strip.addAction(iconAction(R.drawable.ic_ms_stop) { CarApps.stop() })
            val b = NavigationTemplate.Builder().setActionStrip(strip.build())
            if (carContext.carAppApiLevel >= CarAppApiLevels.LEVEL_2) {
                b.setMapActionStrip(ActionStrip.Builder().addAction(Action.PAN).build())
            }
            return b.build()
        }
        val playing = CarPlayer.nowPlaying != null
        if (playing) {
            strip.addAction(iconAction(if (CarPlayer.isPaused) R.drawable.ic_ms_play_arrow else R.drawable.ic_ms_pause) {
                CarPlayer.togglePause()
            })
            if (CarPlayer.isVideo) strip.addAction(iconAction(if (CarPlayer.fill) R.drawable.ic_ms_fit_screen else R.drawable.ic_ms_fullscreen) {
                CarPlayer.toggleFill()
            })
            strip.addAction(iconAction(R.drawable.ic_ms_stop) { CarPlayer.stop() })
        } else if (ProjectionHolder.isCapturing) {
            strip.addAction(iconAction(if (CarPlayer.fill) R.drawable.ic_ms_fit_screen else R.drawable.ic_ms_fullscreen) {
                CarPlayer.toggleFill()
            })
            strip.addAction(iconAction(R.drawable.ic_ms_stop) { AutoMirrorService.stop(carContext) })
        } else {
            strip.addAction(iconAction(R.drawable.ic_ms_arrow_back) { leave() })
        }

        val builder = NavigationTemplate.Builder().setActionStrip(strip.build())
        // The pan button lets the driver scroll a web page on the car screen.
        if (playing && !CarPlayer.isVideo && carContext.carAppApiLevel >= CarAppApiLevels.LEVEL_2) {
            builder.setMapActionStrip(ActionStrip.Builder().addAction(Action.PAN).build())
        }
        if (!playing && !ProjectionHolder.isCapturing) {
            // Shown over the empty surface until the phone starts sharing.
            builder.setNavigationInfo(MessageInfo.Builder("Allow on your phone").build())
        }
        return builder.build()
    }

    /** Something was on the car screen and has ended: back to the SunnyTV home. */
    private var hadContent = false

    private fun checkEnded() {
        val now = CarApps.active || CarPlayer.nowPlaying != null || ProjectionHolder.isCapturing
        if (now) hadContent = true else if (hadContent) leave()
    }

    private fun leave() {
        if (screenManager.stackSize > 1 && screenManager.top === this) screenManager.pop()
    }

    private fun openPhoneApp() = openPhoneApp(carContext)

    companion object {
        /** Asks the phone to open SunnyTV so the user can grant screen capture. */
        fun openPhoneApp(ctx: android.content.Context) {
            val i = Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(MainActivity.EXTRA_START_AUTO, true)
            runCatching { ctx.startActivity(i) }
        }
    }
}
