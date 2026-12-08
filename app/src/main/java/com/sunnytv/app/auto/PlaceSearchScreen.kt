package com.sunnytv.app.auto

import android.os.Handler
import android.os.Looper
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template
import kotlin.concurrent.thread

/**
 * "Where to?": Android Auto's own search screen, with places from Google near the car.
 * [initial] starts a search right away (Fuel, Parking, Food: closest first when [nearby]).
 * [saveAs] makes the picked place Home or Work.
 */
class PlaceSearchScreen(
    carContext: CarContext,
    private val initial: String = "",
    private val nearby: Boolean = false,
    private val saveAs: String? = null,
) : Screen(carContext) {
    private val main = Handler(Looper.getMainLooper())
    private var results: List<Nav.Place> = emptyList()
    private var loading = false
    private var message: String? = null
    private var query = ""
    private var asked = ""

    private val typing = Runnable { run(query) }

    private fun run(q: String) {
        if (q.isBlank() || q == asked) return
        asked = q
        loading = true; message = null; invalidate()
        thread(name = "sunny-place-search") {
            val r = Nav.search(q, CarMap.fix, nearby && q == initial)
            main.post {
                if (asked != q) return@post
                loading = false
                r.onSuccess { results = it; message = if (it.isEmpty()) "No places found" else null }
                    .onFailure { results = emptyList(); message = it.message ?: "Search failed" }
                runCatching { invalidate() }
            }
        }
    }

    init { if (initial.isNotBlank()) { query = initial; run(initial) } }

    private val hint = when (saveAs) { "home" -> "Set Home"; "work" -> "Set Work"; else -> "Search or Navigate" }

    override fun onGetTemplate(): Template = try {
        val b = SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) {
                query = searchText
                // Searches as you pause typing, not on every letter.
                main.removeCallbacks(typing)
                if (searchText.length >= 3) main.postDelayed(typing, 700)
            }
            override fun onSearchSubmitted(searchText: String) {
                query = searchText; main.removeCallbacks(typing); run(searchText)
            }
        }).setHeaderAction(Action.BACK).setSearchHint(hint)
            .setShowKeyboardByDefault(initial.isBlank())
        if (initial.isNotBlank()) b.setInitialSearchText(initial)
        if (loading) b.setLoading(true) else {
            val items = ItemList.Builder()
            val here = CarMap.fix
            results.forEach { p ->
                val row = Row.Builder().setTitle(p.name)
                val away = here?.let { Nav.distanceText(Nav.dist(it.latitude, it.longitude, p.lat, p.lng).toInt()) }
                listOfNotNull(away, p.address.takeIf { it.isNotBlank() }).joinToString("  ·  ")
                    .takeIf { it.isNotBlank() }?.let { row.addText(it) }
                row.setOnClickListener {
                    saveAs?.let { Nav.save(it, p) }
                    Nav.preview(p)
                    screenManager.popToRoot()
                }
                items.addItem(row.build())
            }
            message?.let { items.setNoItemsMessage(it) }
            b.setItemList(items.build())
        }
        b.build()
    } catch (t: Throwable) {
        com.sunnytv.app.CrashLog.record(carContext, t)
        SearchTemplate.Builder(object : SearchTemplate.SearchCallback {}).setHeaderAction(Action.BACK).build()
    }
}
