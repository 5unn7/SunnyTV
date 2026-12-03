package com.sunnytv.app.auto

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.view.Surface

/**
 * Joins the two halves of Android Auto mirroring:
 * the phone grants screen capture ([projection]), and Android Auto hands us
 * the car's drawing surface ([attachSurface]). When both exist, the phone's
 * screen is mirrored straight onto the car surface, letterboxed, no encoding.
 */
object ProjectionHolder {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    private var dpi = 160

    /** Listeners (the car screen) refresh their text when mirroring starts or stops. */
    val listeners = mutableSetOf<() -> Unit>()

    val isCapturing: Boolean @Synchronized get() = projection != null
    val isMirroring: Boolean @Synchronized get() = display != null && surface != null

    @Synchronized fun setProjection(p: MediaProjection?) {
        if (p == null) {
            display?.release(); display = null
            projection = null
        } else {
            // A new capture replaces the old one: drop the display tied to the old token.
            display?.release(); display = null
            projection = p
        }
        update()
    }

    @Synchronized fun isCurrent(p: MediaProjection): Boolean = projection === p

    @Synchronized fun attachSurface(s: Surface?, w: Int, h: Int, densityDpi: Int) {
        surface = s; width = w; height = h; dpi = densityDpi
        update()
    }

    @Synchronized fun detachSurface() {
        surface = null
        display?.surface = null
        notifyListeners()
    }

    private fun update() {
        val p = projection
        val s = surface
        if (p != null && s != null && width > 0 && height > 0) {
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
        notifyListeners()
    }

    private fun notifyListeners() = listeners.toList().forEach { it() }
}
