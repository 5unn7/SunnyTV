package com.sunnytv.app.auto

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.view.Surface

/**
 * Joins the two halves of Android Auto casting:
 * the phone grants screen capture ([setProjection]), and Android Auto hands us
 * the car's drawing surface ([attachSurface]). When both exist, the phone's
 * picture goes straight onto the car surface, letterboxed, with no encoding.
 *
 * [setPaused] cuts the picture and shows a privacy card instead (drawn by
 * [CarPlayer]), for example
 * while a chat app is open on the phone.
 */
object ProjectionHolder {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    private var dpi = 160
    private var paused = false

    /** The car screen refreshes its buttons when casting starts or stops. */
    val listeners = mutableSetOf<() -> Unit>()

    val isCapturing: Boolean @Synchronized get() = projection != null
    val isPaused: Boolean @Synchronized get() = paused

    @Synchronized fun setProjection(p: MediaProjection?) {
        // A new capture replaces the old one: drop the display tied to the old token.
        display?.release(); display = null
        projection = p
        paused = false
        update()
    }

    @Synchronized fun isCurrent(p: MediaProjection): Boolean = projection === p

    @Synchronized fun attachSurface(s: Surface?, w: Int, h: Int, densityDpi: Int) {
        surface = s; width = w; height = h; dpi = densityDpi
        update()
        CarPlayer.onCarSurface(s, w, h, densityDpi)
    }

    @Synchronized fun detachSurface() {
        surface = null
        display?.surface = null
        CarPlayer.onCarSurface(null, 0, 0, 0)
        notifyListeners()
    }

    /** True while the SunnyTV car player owns the car screen; mirroring steps aside. */
    private var playerActive = false

    @Synchronized fun setPlayerActive(value: Boolean) {
        if (playerActive == value) return
        playerActive = value
        if (value) display?.surface = null
        update()
    }

    @Synchronized fun setPaused(value: Boolean) {
        if (paused == value) return
        paused = value
        update()
    }

    private fun update() {
        if (playerActive) { notifyListeners(); return }
        val p = projection
        val s = surface
        if (p != null && s != null && width > 0 && height > 0) {
            if (paused) {
                display?.surface = null
                CarPlayer.showCard("Paused for privacy", "Chats stay on your phone")
            } else {
                CarPlayer.hideCard()
                val d = display
                if (d == null) {
                    // Android 14+: one VirtualDisplay per projection token, so we keep
                    // this one and only swap its surface or size afterwards.
                    display = p.createVirtualDisplay(
                        "SunnyTV-Auto", width, height, dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, s, null, null
                    )
                } else {
                    d.resize(width, height, dpi)
                    d.surface = s
                }
            }
        } else if (p == null) {
            display?.release(); display = null
            CarPlayer.hideCard()
        }
        notifyListeners()
    }

    private fun notifyListeners() = listeners.toList().forEach { it() }
}
