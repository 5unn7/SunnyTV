package com.sunnytv.app.auto

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.versioning.CarAppApiLevels
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.sunnytv.app.MainActivity
import com.sunnytv.app.R
import com.sunnytv.app.install.PairingService
import kotlin.concurrent.thread

/**
 * SunnyTV's one screen inside Android Auto. It uses the navigation template, the only
 * Car App template that gives an app the full drawing surface. Idle, the surface is the
 * home: a live map with Mirror, Apps and quick app shortcuts on top ([CarHome]). Mirroring,
 * an app on the car or a video replace it, and the home comes back when they end.
 */
class CarScreen(carContext: CarContext) : Screen(carContext) {

    private val main = Handler(Looper.getMainLooper())
    private var lastFailure: String? = null
    private val refresh: () -> Unit = {
        main.post {
            safe {
                CarApps.failed?.let { if (it != lastFailure) CarHome.show(it) }
                lastFailure = CarApps.failed
                invalidate()
            }
        }
    }

    /** Car callbacks must never throw: Android Auto ends the app with "unexpected error". */
    private fun safe(block: () -> Unit) {
        try { block() } catch (t: Throwable) { com.sunnytv.app.CrashLog.record(carContext, t) }
    }

    private var stable: android.graphics.Rect? = null
    private var visible: android.graphics.Rect? = null

    private var surfaceW = 0
    private var surfaceH = 0
    private val applyNow = Runnable {
        CarPlayer.setArea(contentArea())
        CarHome.setVisible(visible?.let { android.graphics.Rect(it) })
    }

    /** Waits for Android Auto's layout to settle, so buttons fading in and out don't resize content. */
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
        override fun onStableAreaChanged(stableArea: android.graphics.Rect) = safe { stable = stableArea; applyArea() }
        override fun onVisibleAreaChanged(visibleArea: android.graphics.Rect) = safe { visible = visibleArea; applyArea() }
        override fun onScroll(distanceX: Float, distanceY: Float) = safe {
            if (CarApps.active) CarApps.scroll(distanceX, distanceY) else CarPlayer.scroll(distanceX, distanceY)
        }
        override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) = safe {
            // Android Auto sends a negative factor for a double tap: zoom in one step.
            if (!CarApps.active) CarPlayer.scale(if (scaleFactor < 0f) 2f else scaleFactor)
        }
    }

    private val homeActions = object : CarHome.Actions {
        override fun mirror() = safe {
            if (ProjectionHolder.isCapturing) return@safe
            // One tap when the car link runs: no prompt on the phone. Otherwise approve there.
            CarHome.startWaiting(onPhone = false)
            CarApps.startMirror(carContext) { ok ->
                if (ok) return@startMirror
                if (PairingService.isPaired(carContext)) CarApps.prepare(carContext)
                CarHome.startWaiting(onPhone = true)
                openPhoneApp(carContext)
            }
        }
        override fun apps() = safe { screenManager.push(AppsScreen(carContext)) }
        override fun open(entry: AppCatalog.Entry) = safe { CarApps.start(carContext, entry.component, entry.label) }
        override fun search() = safe { screenManager.push(PlaceSearchScreen(carContext)) }
        override fun saved(kind: String) = safe {
            val p = Nav.saved(kind)
            if (p != null) Nav.preview(p) else screenManager.push(PlaceSearchScreen(carContext, saveAs = kind))
        }
        override fun favorites() = safe { screenManager.push(FavoritesScreen(carContext)) }
        override fun nearby(query: String) = safe { screenManager.push(PlaceSearchScreen(carContext, query, nearby = true)) }
        override fun askLocation() = safe {
            CarHome.locationPrompted()
            openPhoneApp(carContext) { putExtra(MainActivity.EXTRA_ASK_LOCATION, true) }
        }
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) = safe {
                CarPlayer.init(carContext)
                CarMap.init(carContext)
                Nav.init(carContext)
                ProjectionHolder.listeners.add(refresh)
                CarPlayer.listeners.add(refresh)
                CarApps.listeners.add(refresh)
                CarHome.listeners.add(refresh)
                CarHome.actions = homeActions
                lastFailure = CarApps.failed
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(surfaceCallback)
                if (!CarApps.ready && PairingService.isPaired(carContext)) CarApps.prepare(carContext)
                thread(name = "sunny-car-home") {
                    val list = runCatching { AppCatalog.load(carContext, 128) }.getOrDefault(emptyList())
                    main.post { CarHome.apps = list }
                }
            }
            override fun onStart(owner: LifecycleOwner) = safe {
                // Day or night may have changed, or location was allowed on the phone.
                CarPlayer.showHome(carContext.isDarkMode)
                CarMap.refreshLocation()
                CarHome.changed()
            }
            override fun onDestroy(owner: LifecycleOwner) {
                ProjectionHolder.listeners.remove(refresh)
                CarPlayer.listeners.remove(refresh)
                CarApps.listeners.remove(refresh)
                CarHome.listeners.remove(refresh)
                if (CarHome.actions === homeActions) CarHome.actions = null
                ProjectionHolder.detachSurface()
            }
        })
    }

    /** Android Auto switched between day and night. */
    fun onDarkModeChanged() = safe { CarPlayer.showHome(carContext.isDarkMode) }

    override fun onGetTemplate(): Template = try {
        buildTemplate()
    } catch (t: Throwable) {
        // Never let a template error take down the car screen: log it and show the basics.
        com.sunnytv.app.CrashLog.record(carContext, t)
        NavigationTemplate.Builder()
            .setActionStrip(ActionStrip.Builder().addAction(
                Action.Builder().setTitle("Mirror").setOnClickListener { homeActions.mirror() }.build()).build())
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
        val canPan = carContext.carAppApiLevel >= CarAppApiLevels.LEVEL_2
        if (CarApps.active) {
            // An app runs on its own car screen: taps reach it, the pan button scrolls it.
            strip.addAction(iconAction(R.drawable.ic_ms_arrow_back) { CarApps.back() })
            strip.addAction(iconAction(R.drawable.ic_ms_stop) { CarApps.stop() })
            val b = NavigationTemplate.Builder().setActionStrip(strip.build())
            if (canPan) b.setMapActionStrip(ActionStrip.Builder().addAction(Action.PAN).build())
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
            val b = NavigationTemplate.Builder().setActionStrip(strip.build())
            // The pan button lets the driver scroll a web page on the car screen.
            if (!CarPlayer.isVideo && canPan) b.setMapActionStrip(ActionStrip.Builder().addAction(Action.PAN).build())
            return b.build()
        }
        if (ProjectionHolder.isCapturing) {
            strip.addAction(iconAction(if (CarPlayer.fill) R.drawable.ic_ms_fit_screen else R.drawable.ic_ms_fullscreen) {
                CarPlayer.toggleFill()
            })
            strip.addAction(iconAction(R.drawable.ic_ms_stop) { AutoMirrorService.stop(carContext) })
            return NavigationTemplate.Builder().setActionStrip(strip.build()).build()
        }
        // Home. The same actions as on the map, for cars driven by a knob or touchpad.
        if (CarHome.waitingForPhone) {
            strip.addAction(iconAction(R.drawable.ic_ms_close) { CarHome.stopWaiting() })
        } else {
            strip.addAction(iconAction(R.drawable.ic_ms_cast) { homeActions.mirror() })
            strip.addAction(iconAction(R.drawable.ic_ms_apps) { homeActions.apps() })
        }
        val b = NavigationTemplate.Builder().setActionStrip(strip.build())
        if (canPan) {
            val map = ActionStrip.Builder().addAction(Action.PAN)
            if (CarMap.hasLocationAccess(carContext)) map.addAction(iconAction(R.drawable.ic_ms_my_location) { CarMap.recenter() })
            b.setMapActionStrip(map.build())
        }
        return b.build()
    }

    companion object {
        /** Opens SunnyTV on the phone: to grant screen sharing, or with [extras] for another ask. */
        fun openPhoneApp(ctx: android.content.Context, extras: Intent.() -> Unit = { putExtra(MainActivity.EXTRA_START_AUTO, true) }) {
            val i = Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .apply(extras)
            runCatching { ctx.startActivity(i) }
        }
    }
}
