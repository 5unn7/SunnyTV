package com.sunnytv.app.auto

import android.os.Handler
import android.os.Looper
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.sunnytv.app.MainActivity
import com.sunnytv.app.R
import com.sunnytv.app.install.PairingService
import kotlin.concurrent.thread

/** Picks an app to open on the car screen, with Android Auto's own list template. */
class AppsScreen(carContext: CarContext) : Screen(carContext) {

    private val main = Handler(Looper.getMainLooper())
    private var entries: List<AppCatalog.Entry>? = null
    private val refresh: () -> Unit = { main.post { runCatching { invalidate() } } }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                CarApps.listeners.add(refresh)
                if (!CarApps.ready && PairingService.isPaired(carContext)) CarApps.prepare(carContext)
                thread(name = "sunny-car-apps-list") {
                    val list = runCatching { AppCatalog.load(carContext, 128) }.getOrDefault(emptyList())
                    main.post { entries = list; runCatching { invalidate() } }
                }
            }
            override fun onDestroy(owner: LifecycleOwner) { CarApps.listeners.remove(refresh) }
        })
    }

    override fun onGetTemplate(): Template = try { build() } catch (t: Throwable) {
        com.sunnytv.app.CrashLog.record(carContext, t)
        MessageTemplate.Builder("Something went wrong").setTitle("Apps").setHeaderAction(Action.BACK).build()
    }

    private fun build(): Template {
        // Apps can open once the one-time setup on the phone is done. The car link itself
        // starts in the background, and the car screen says "Opening" until the app shows.
        if (!PairingService.isPaired(carContext)) {
            return MessageTemplate.Builder("Set up once on your phone, then pick an app here")
                .setTitle("Apps")
                .setHeaderAction(Action.BACK)
                .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_ms_smartphone)).build())
                .addAction(Action.Builder().setTitle("Open on phone").setOnClickListener {
                    CarScreen.openPhoneApp(carContext) { putExtra(MainActivity.EXTRA_OPEN_SETUP, true) }
                }.build())
                .build()
        }
        val list = entries
            ?: return ListTemplate.Builder().setTitle("Apps").setHeaderAction(Action.BACK).setLoading(true).build()
        val limit = runCatching {
            carContext.getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        }.getOrDefault(6)
        val items = ItemList.Builder()
        list.take(limit).forEach { a ->
            items.addItem(Row.Builder()
                .setTitle(a.label)
                .setImage(CarIcon.Builder(IconCompat.createWithBitmap(a.icon)).build(), Row.IMAGE_TYPE_LARGE)
                .setOnClickListener {
                    CarApps.start(carContext, a.component, a.label)
                    screenManager.popToRoot()
                }
                .build())
        }
        if (list.isEmpty()) items.setNoItemsMessage("No apps")
        val search = Action.Builder()
            .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_ms_search)).build())
            .setOnClickListener { screenManager.push(AppSearchScreen(carContext, list)) }.build()
        return ListTemplate.Builder().setTitle("Apps").setHeaderAction(Action.BACK)
            .setActionStrip(androidx.car.app.model.ActionStrip.Builder().addAction(search).build())
            .setSingleList(items.build()).build()
    }
}

/** Finds an app by name, with Android Auto's search screen. */
class AppSearchScreen(carContext: CarContext, private val all: List<AppCatalog.Entry>) : Screen(carContext) {
    private var query = ""

    override fun onGetTemplate(): Template = try {
        val q = query.trim().lowercase()
        val matches = if (q.isEmpty()) all else all.filter { it.label.lowercase().contains(q) }
            .sortedBy { if (it.label.lowercase().startsWith(q)) 0 else 1 }
        val limit = runCatching {
            carContext.getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        }.getOrDefault(6)
        val items = ItemList.Builder()
        matches.take(limit).forEach { a ->
            items.addItem(Row.Builder()
                .setTitle(a.label)
                .setImage(CarIcon.Builder(IconCompat.createWithBitmap(a.icon)).build(), Row.IMAGE_TYPE_LARGE)
                .setOnClickListener {
                    CarApps.start(carContext, a.component, a.label)
                    screenManager.popToRoot()
                }
                .build())
        }
        if (matches.isEmpty()) items.setNoItemsMessage("No apps match")
        SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) { query = searchText; invalidate() }
            override fun onSearchSubmitted(searchText: String) { query = searchText; invalidate() }
        }).setHeaderAction(Action.BACK).setSearchHint("Search apps").setShowKeyboardByDefault(true)
            .setInitialSearchText(query).setItemList(items.build()).build()
    } catch (t: Throwable) {
        com.sunnytv.app.CrashLog.record(carContext, t)
        MessageTemplate.Builder("Something went wrong").setHeaderAction(Action.BACK).build()
    }
}
