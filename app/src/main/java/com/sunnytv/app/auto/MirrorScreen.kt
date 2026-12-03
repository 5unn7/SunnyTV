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
import androidx.car.app.model.CarColor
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

    private val refresh: () -> Unit = { invalidate() }

    private val surfaceCallback = object : SurfaceCallback {
        override fun onSurfaceAvailable(container: SurfaceContainer) {
            ProjectionHolder.attachSurface(container.surface, container.width, container.height, container.dpi)
        }
        override fun onSurfaceDestroyed(container: SurfaceContainer) {
            ProjectionHolder.detachSurface()
        }
        override fun onClick(x: Float, y: Float) { CarPlayer.tap(x, y) }
        override fun onScroll(distanceX: Float, distanceY: Float) { CarPlayer.scroll(distanceX, distanceY) }
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                CarPlayer.init(carContext)
                ProjectionHolder.listeners.add(refresh)
                CarPlayer.listeners.add(refresh)
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(surfaceCallback)
            }
            override fun onDestroy(owner: LifecycleOwner) {
                ProjectionHolder.listeners.remove(refresh)
                CarPlayer.listeners.remove(refresh)
                ProjectionHolder.detachSurface()
            }
        })
    }

    override fun onGetTemplate(): Template {
        val strip = ActionStrip.Builder()
        val playing = CarPlayer.nowPlaying != null
        if (playing) {
            strip.addAction(Action.Builder().setTitle(if (CarPlayer.isPaused) "Play" else "Pause")
                .setOnClickListener { CarPlayer.togglePause() }.build())
            if (CarPlayer.isVideo) strip.addAction(Action.Builder().setTitle(if (CarPlayer.fill) "Fit" else "Fill")
                .setOnClickListener { CarPlayer.toggleFill() }.build())
            strip.addAction(Action.Builder().setTitle("Stop")
                .setOnClickListener { CarPlayer.stop() }.build())
        } else if (ProjectionHolder.isCapturing) {
            strip.addAction(Action.Builder().setTitle("Stop")
                .setOnClickListener { AutoMirrorService.stop(carContext) }.build())
        } else {
            strip.addAction(Action.Builder().setTitle("Start")
                .setBackgroundColor(CarColor.PRIMARY)
                .setOnClickListener { openPhoneApp() }.build())
        }

        val builder = NavigationTemplate.Builder().setActionStrip(strip.build())
        // The pan button lets the driver scroll a web page on the car screen.
        if (playing && !CarPlayer.isVideo && carContext.carAppApiLevel >= CarAppApiLevels.LEVEL_2) {
            builder.setMapActionStrip(ActionStrip.Builder().addAction(Action.PAN).build())
        }
        if (!playing && !ProjectionHolder.isCapturing) {
            // Shown over the empty surface until the phone starts sharing.
            builder.setNavigationInfo(
                MessageInfo.Builder("Start on your phone").build()
            )
        }
        return builder.build()
    }

    /** Asks the phone to open SunnyTV so the user can grant screen capture. */
    private fun openPhoneApp() {
        val i = Intent(carContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(MainActivity.EXTRA_START_AUTO, true)
        runCatching { carContext.startActivity(i) }
    }
}
