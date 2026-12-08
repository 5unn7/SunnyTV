package com.sunnytv.app.auto

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template

/** Home, Work and the starred places, one tap from a route. */
class FavoritesScreen(carContext: CarContext) : Screen(carContext) {
    private fun go(p: Nav.Place) { Nav.preview(p); screenManager.popToRoot() }

    private fun pick(kind: String) = screenManager.push(PlaceSearchScreen(carContext, saveAs = kind))

    private fun savedRow(kind: String, title: String): Row {
        val p = Nav.saved(kind)
        return Row.Builder().setTitle(title)
            .addText(p?.let { listOf(it.name, it.address).filter { s -> s.isNotBlank() }.distinct().joinToString("  ·  ") } ?: "Tap to set")
            .setOnClickListener { if (p != null) go(p) else pick(kind) }
            .build()
    }

    override fun onGetTemplate(): Template = try {
        val items = ItemList.Builder()
            .addItem(savedRow("home", "Home"))
            .addItem(savedRow("work", "Work"))
        Nav.favorites.take(10).forEach { p ->
            items.addItem(Row.Builder().setTitle(p.name).apply { if (p.address.isNotBlank()) addText(p.address) }
                .setOnClickListener { go(p) }.build())
        }
        if (Nav.saved("home") != null) items.addItem(Row.Builder().setTitle("Change Home").setOnClickListener { pick("home") }.build())
        if (Nav.saved("work") != null) items.addItem(Row.Builder().setTitle("Change Work").setOnClickListener { pick("work") }.build())
        ListTemplate.Builder().setTitle("Favorites").setHeaderAction(Action.BACK)
            .setSingleList(items.build())
            .build()
    } catch (t: Throwable) {
        com.sunnytv.app.CrashLog.record(carContext, t)
        ListTemplate.Builder().setTitle("Favorites").setHeaderAction(Action.BACK)
            .setSingleList(ItemList.Builder().build()).build()
    }
}
