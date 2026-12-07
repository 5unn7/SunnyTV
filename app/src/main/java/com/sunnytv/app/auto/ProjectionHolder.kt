package com.sunnytv.app.auto

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.view.Surface

/**
 * Joins the two halves of Android Auto casting:
 * the phone grants screen capture ([setProjection]), and Android Auto hands us
 * the car's drawing surface ([attachSurface]). The phone's picture is captured at
 * the phone's own size and [CarPlayer] scales it to fit or fill the car screen.
 *
 * [setPaused] cuts the picture and shows a privacy card instead, for example
 * while a chat app is open on the phone.
 */
object ProjectionHolder {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var paused = false

    /** True while the SunnyTV car player owns the car screen; mirroring steps aside. */
    private var playerActive = false

    /** The car screen refreshes its buttons when casting starts or stops. */
    val listeners = mutableSetOf<() -> Unit>()

    val isCapturing: Boolean @Synchronized get() = projection != null
    val isPaused: Boolean @Synchronized get() = paused

    private val sink: (Surface?, Int, Int, Int) -> Unit = { s, w, h, dpi -> onMirrorSurface(s, w, h, dpi) }

    @Synchronized fun setProjection(p: MediaProjection?) {
        // A new capture replaces the old one: drop the display tied to the old token.
        display?.release(); display = null
        projection = p
        paused = false
        if (p != null) CarHome.stopWaiting()
        update()
    }

    @Synchronized fun isCurrent(p: MediaProjection): Boolean = projection === p

    @Synchronized fun attachSurface(s: Surface?, w: Int, h: Int, densityDpi: Int) {
        CarPlayer.onCarSurface(s, w, h, densityDpi)
        update()
    }

    @Synchronized fun detachSurface() {
        display?.surface = null
        CarPlayer.onCarSurface(null, 0, 0, 0)
        notifyListeners()
    }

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

    /** [CarPlayer] hands over the surface to capture into, sized like the phone. */
    @Synchronized private fun onMirrorSurface(s: Surface?, w: Int, h: Int, dpi: Int) {
        val p = projection ?: return
        if (s == null || paused || playerActive || w <= 0 || h <= 0) { display?.surface = null; return }
        val d = display
        if (d == null) {
            // Android 14+: one VirtualDisplay per projection token, so we keep
            // this one and only swap its surface or size afterwards.
            display = p.createVirtualDisplay(
                "SunnyTV-Auto", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, s, null, null
            )
        } else {
            d.resize(w, h, dpi)
            d.surface = s
        }
    }

    private fun update() {
        if (playerActive) { notifyListeners(); return }
        when {
            projection == null -> {
                display?.release(); display = null
                CarPlayer.hideMirror()
            }
            paused -> {
                display?.surface = null
                CarPlayer.showCard("Paused for privacy", "Chats stay on your phone")
            }
            else -> CarPlayer.showMirror(sink)
        }
        notifyListeners()
    }

    private fun notifyListeners() = listeners.toList().forEach { it() }
}
