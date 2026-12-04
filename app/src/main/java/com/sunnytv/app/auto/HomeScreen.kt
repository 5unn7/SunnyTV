package com.sunnytv.app.auto

import android.os.Handler
import android.os.Looper
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.ItemList
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.sunnytv.app.R
import com.sunnytv.app.install.PairingService
import kotlin.concurrent.thread

/**
 * SunnyTV's home on the car screen, built on Android Auto's grid template:
 * your top video apps one tap away, all apps, and phone mirroring.
 */
class HomeScreen(carContext: CarContext) : Screen(carContext) {

    private val main = Handler(Looper.getMainLooper())
    private var apps: List<AppCatalog.Entry>? = null
    private val refresh: () -> Unit = { main.post { runCatching { invalidate() } } }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                CarPlayer.init(carContext)
                CarApps.listeners.add(refresh)
                if (!CarApps.ready && PairingService.isPaired(carContext)) CarApps.prepare(carContext)
                thread(name = "sunny-car-home") {
                    val list = runCatching { AppCatalog.load(carContext, 128) }.getOrDefault(emptyList())
                    main.post { apps = list; runCatching { invalidate() } }
                }
            }
            override fun onDestroy(owner: LifecycleOwner) { CarApps.listeners.remove(refresh) }
        })
    }

    private fun icon(res: Int) = CarIcon.Builder(IconCompat.createWithResource(carContext, res)).build()

    override fun onGetTemplate(): Template = try { build() } catch (t: Throwable) {
        com.sunnytv.app.CrashLog.record(carContext, t)
        GridTemplate.Builder().setTitle("SunnyTV").setHeaderAction(Action.APP_ICON).setLoading(true).build()
    }

    private fun build(): Template {
        val list = apps ?: return GridTemplate.Builder().setTitle("SunnyTV")
            .setHeaderAction(Action.APP_ICON).setLoading(true).build()
        val items = ItemList.Builder()
        if (CarApps.ready) {
            list.take(5).forEach { a ->
                items.addItem(GridItem.Builder()
                    .setTitle(a.label)
                    .setImage(CarIcon.Builder(IconCompat.createWithBitmap(a.icon)).build(), GridItem.IMAGE_TYPE_LARGE)
                    .setOnClickListener {
                        CarApps.start(carContext, a.component, a.label)
                        screenManager.push(MirrorScreen(carContext))
                    }
                    .build())
            }
        }
        items.addItem(GridItem.Builder()
            .setTitle("All apps")
            .setImage(icon(R.drawable.ic_ms_apps), GridItem.IMAGE_TYPE_LARGE)
            .setOnClickListener { screenManager.push(AppsScreen(carContext)) }
            .build())
        items.addItem(GridItem.Builder()
            .setTitle("Mirror phone")
            .setImage(icon(R.drawable.ic_ms_cast), GridItem.IMAGE_TYPE_LARGE)
            .setOnClickListener {
                MirrorScreen.openPhoneApp(carContext)
                screenManager.push(MirrorScreen(carContext))
            }
            .build())
        return GridTemplate.Builder()
            .setTitle("SunnyTV")
            .setHeaderAction(Action.APP_ICON)
            .setSingleList(items.build())
            .build()
    }
}
