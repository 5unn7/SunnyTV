package com.sunnytv.app.auto

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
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
 * [setPaused] cuts the picture and shows a privacy card instead, for example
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
    }

    @Synchronized fun detachSurface() {
        surface = null
        display?.surface = null
        notifyListeners()
    }

    @Synchronized fun setPaused(value: Boolean) {
        if (paused == value) return
        paused = value
        update()
    }

    private fun update() {
        val p = projection
        val s = surface
        if (p != null && s != null && width > 0 && height > 0) {
            if (paused) {
                display?.surface = null
                drawCard(s, "Paused for privacy", "Chats stay on your phone")
            } else {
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
        } else if (s != null && p == null) {
            display?.release(); display = null
            drawCard(s, "Start on your phone", null)
        }
        notifyListeners()
    }

    /** Draws a calm full-screen card on the car surface. */
    private fun drawCard(s: Surface, title: String, note: String?) {
        runCatching {
            val c = s.lockCanvas(null)
            try {
                c.drawColor(Color.rgb(14, 14, 16))
                val cx = c.width / 2f
                val cy = c.height / 2f
                val big = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(244, 244, 242); textAlign = Paint.Align.CENTER
                    textSize = c.height * 0.06f; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                }
                val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(140, 140, 147); textAlign = Paint.Align.CENTER
                    textSize = c.height * 0.035f
                }
                val sun = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 138, 61) }
                val r = c.height * 0.05f
                c.drawArc(cx - r, cy - r * 3.2f, cx + r, cy - r * 1.2f, 180f, 180f, true, sun)
                c.drawText(title, cx, cy + big.textSize * 0.4f, big)
                if (note != null) c.drawText(note, cx, cy + big.textSize * 0.4f + small.textSize * 1.8f, small)
            } finally {
                s.unlockCanvasAndPost(c)
            }
        }
    }

    private fun notifyListeners() = listeners.toList().forEach { it() }
}
