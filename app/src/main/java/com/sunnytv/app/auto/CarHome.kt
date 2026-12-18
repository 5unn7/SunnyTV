package com.sunnytv.app.auto

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.sunnytv.app.R

/**
 * The SunnyTV car home: one big Mirror tile and the apps you can open, as large tiles
 * that fill whatever space Android Auto gives. It adapts to three shapes:
 *
 *  - Compact (a narrow pane, or a small car screen): Mirror across the top, apps below.
 *  - Wide (the big side of Android Auto's split screen): Mirror on the left, apps beside it.
 *  - Full (the whole car screen): the same, with more apps per row.
 *
 * It also carries the in-between moments (approve on the phone, opening an app,
 * something went wrong), so the car screen always says what is happening.
 */
@SuppressLint("StaticFieldLeak")
object CarHome {
    interface Actions {
        fun mirror()
        fun apps()
        fun open(entry: AppCatalog.Entry)
    }

    private val main = Handler(Looper.getMainLooper())

    var actions: Actions? = null

    /** Mirror was tapped; the phone is showing its share prompt. */
    @Volatile var waitingForPhone = false
        private set
    private var banner: String? = null
    var apps: List<AppCatalog.Entry> = emptyList()
        set(value) { field = value; changed() }

    private var shown: Home? = null

    /** The part of the car surface Android Auto's own buttons leave free, in surface pixels. */
    private var visible: android.graphics.Rect? = null
    fun setVisible(r: android.graphics.Rect?) { if (r != visible) { visible = r; redraw() } }

    /** The car screen's buttons follow the home's state too. */
    val listeners = mutableSetOf<() -> Unit>()

    fun redraw() = main.post { shown?.render() }

    fun changed() = main.post {
        shown?.render()
        listeners.toList().forEach { it() }
    }

    /** Whether the phone needs the driver (share prompt) or mirroring starts by itself. */
    private var needsPhone = true

    fun startWaiting(onPhone: Boolean) { waitingForPhone = true; needsPhone = onPhone; changed() }

    fun stopWaiting() { waitingForPhone = false; changed() }

    /** The phone said no to sharing its screen. */
    fun shareDeclined() {
        if (!waitingForPhone) return
        waitingForPhone = false
        show("Sharing was cancelled on your phone")
    }

    /** A short note that clears itself. */
    fun show(message: String) {
        main.post {
            banner = message
            shown?.render()
            listeners.toList().forEach { it() }
            main.removeCallbacks(clearBanner)
            main.postDelayed(clearBanner, 6000)
        }
    }
    private val clearBanner = Runnable { banner = null; shown?.render() }

    /** The home, sized to the area SunnyTV owns on the car screen. */
    fun homeView(ctx: Context, dark: Boolean): View = Home(ctx, dark).also { shown = it }

    /** A view shown while an app opens on the car, until its first frame arrives. */
    fun openingView(ctx: Context, label: String?): View = Opening(ctx, label)

    /** "Opening YouTube", with a second line while the car link is still connecting. */
    @SuppressLint("ViewConstructor")
    private class Opening(ctx: Context, label: String?) : LinearLayout(ctx) {
        private val u = ctx.resources.displayMetrics.density
        private val status = TextView(ctx).apply {
            setTextColor(Color.rgb(140, 140, 147))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 17 * u)
            setPadding(0, (8 * u).toInt(), 0, 0)
        }
        private val update: () -> Unit = { post { render() } }

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(10, 10, 11))
            addView(Spinner(ctx, Color.rgb(255, 138, 61)), LayoutParams((48 * u).toInt(), (48 * u).toInt()))
            addView(TextView(ctx).apply {
                text = if (label != null) "Opening $label" else "Opening"
                setTextColor(Color.rgb(244, 244, 242))
                setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * u)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(0, (20 * u).toInt(), 0, 0)
            })
            addView(status)
            render()
        }

        private fun render() {
            status.text = if (CarApps.ready) "" else "Connecting to your phone"
            status.visibility = if (CarApps.ready) GONE else VISIBLE
        }

        override fun onAttachedToWindow() { super.onAttachedToWindow(); CarApps.listeners.add(update) }
        override fun onDetachedFromWindow() { CarApps.listeners.remove(update); super.onDetachedFromWindow() }
    }

    /** How the home arranges itself in the space it has. */
    enum class Shape { Compact, Wide, Full }

    /**
     * Picks the shape from the free area in dp. Narrow or short panes get Compact;
     * a pane beside Android Auto's cards gets Wide; the whole screen gets Full.
     */
    fun shapeFor(widthDp: Float, heightDp: Float, wholeScreen: Boolean): Shape = when {
        widthDp < 560f || widthDp < heightDp * 1.15f -> Shape.Compact
        wholeScreen && widthDp >= 900f -> Shape.Full
        else -> Shape.Wide
    }

    @SuppressLint("ViewConstructor")
    private class Home(context: Context, private val dark: Boolean) : FrameLayout(context) {
        private val ground = if (dark) Color.rgb(10, 10, 11) else Color.rgb(242, 242, 240)
        private val tile = if (dark) Color.rgb(26, 26, 29) else Color.WHITE
        private val ink = if (dark) Color.rgb(244, 244, 242) else Color.rgb(20, 20, 22)
        private val muted = if (dark) Color.rgb(140, 140, 147) else Color.rgb(92, 92, 98)
        private val line = if (dark) Color.rgb(38, 38, 42) else Color.argb(28, 0, 0, 0)
        private val sun = Color.rgb(255, 138, 61)
        private val onSun = Color.rgb(10, 10, 11)
        private val dp = context.resources.displayMetrics.density

        init { setBackgroundColor(ground) }

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            super.onSizeChanged(w, h, ow, oh)
            if (w > 0 && h > 0 && (w != ow || h != oh)) post { render() }
        }

        override fun onDetachedFromWindow() {
            if (shown === this) shown = null
            super.onDetachedFromWindow()
        }

        private fun px(v: Float) = (v * dp).toInt()

        /** The part of this view Android Auto's buttons leave free, in this view's pixels. */
        private fun free(): android.graphics.Rect {
            val r = android.graphics.Rect(0, 0, width, height)
            val v = visible ?: return r
            val ox = CarPlayer.contentLeft; val oy = CarPlayer.contentTop
            val f = android.graphics.Rect(v.left - ox, v.top - oy, v.right - ox, v.bottom - oy)
            // Ignore odd reports: never give up more than half the width or height.
            if (!f.intersect(r) || f.width() < width * 0.5f || f.height() < height * 0.5f) return r
            return f
        }

        fun render() {
            if (width <= 0 || height <= 0) return
            removeAllViews()
            if (waitingForPhone) {
                addView(waitingCard(), LayoutParams(-2, -2, Gravity.CENTER))
                return
            }
            val f = free()
            val gap = maxOf(px(12f), (minOf(f.width(), f.height()) * 0.025f).toInt())
            val inner = android.graphics.Rect(f.left + gap, f.top + gap, f.right - gap, f.bottom - gap)
            val wDp = inner.width() / dp; val hDp = inner.height() / dp
            val whole = CarPlayer.contentLeft == 0 && width >= ((parent as? View)?.width ?: width)
            val shape = shapeFor(wDp, hDp, whole)

            when (shape) {
                Shape.Compact -> {
                    // Mirror across the top, then rows of apps underneath.
                    val mirrorH = (inner.height() * if (hDp < 340f) 0.5f else 0.42f).toInt()
                    place(mirrorTile(compact = true), inner.left, inner.top, inner.width(), mirrorH)
                    grid(inner.left, inner.top + mirrorH + gap, inner.width(), inner.bottom - (inner.top + mirrorH + gap), gap, minTileDp = 112f)
                }
                Shape.Wide, Shape.Full -> {
                    // Mirror on the left, apps beside it.
                    val share = if (shape == Shape.Full) 0.30f else 0.38f
                    val mirrorW = minOf((inner.width() * share).toInt(), (inner.height() * 1.1f).toInt())
                    place(mirrorTile(compact = false), inner.left, inner.top, mirrorW, inner.height())
                    val gx = inner.left + mirrorW + gap
                    grid(gx, inner.top, inner.right - gx, inner.height(), gap, minTileDp = if (shape == Shape.Full) 150f else 132f)
                }
            }

            banner?.let { msg ->
                addView(TextView(context).apply {
                    text = msg
                    setTextColor(ink)
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, px(18f).toFloat())
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    background = surface(tile, 28f)
                    elevation = px(6f).toFloat()
                    setPadding(px(24f), px(14f), px(24f), px(14f))
                    maxLines = 2
                }, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = height - f.bottom + gap * 2 })
            }
        }

        private fun place(v: View, x: Int, y: Int, w: Int, h: Int) {
            addView(v, LayoutParams(w, h).apply { leftMargin = x; topMargin = y })
        }

        /** Equal tiles that fill the box edge to edge. The last one opens the full list. */
        private fun grid(x: Int, y: Int, w: Int, h: Int, gap: Int, minTileDp: Float) {
            if (w <= 0 || h <= 0) return
            val cols = ((w + gap) / (px(minTileDp) + gap)).coerceIn(1, 6)
            val rows = ((h + gap) / (px(minTileDp * 0.9f) + gap)).coerceIn(1, 3)
            val cells = cols * rows
            val list = apps
            val showAll = list.size > cells - 1 || list.isEmpty()
            val appCells = if (showAll) cells - 1 else cells
            val tw = (w - gap * (cols - 1)) / cols
            val th = (h - gap * (rows - 1)) / rows
            for (i in 0 until cells) {
                val cx = x + (i % cols) * (tw + gap)
                val cy = y + (i / cols) * (th + gap)
                val v = when {
                    i < appCells && i < list.size -> appTile(list[i], th)
                    i == appCells && showAll -> allAppsTile(th)
                    else -> null
                } ?: continue
                place(v, cx, cy, tw, th)
            }
        }

        private fun mirrorTile(compact: Boolean): View = clickable(LinearLayout(context).apply {
            orientation = if (compact) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = surface(sun, 24f, stroke = false)
            contentDescription = "Mirror phone"
            addView(icon(R.drawable.ic_ms_cast, onSun, 44f))
            addView(text("Mirror phone", 22f, onSun, medium = true).apply {
                if (compact) setPadding(px(16f), 0, 0, 0) else setPadding(0, px(16f), 0, 0)
            })
        }) { actions?.mirror() }

        private fun appTile(e: AppCatalog.Entry, tileH: Int): View = clickable(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = surface(tile, 20f)
            contentDescription = e.label
            val size = (tileH * 0.42f / dp).coerceIn(36f, 64f)
            addView(ImageView(context).apply { setImageBitmap(e.icon) }, LinearLayout.LayoutParams(px(size), px(size)))
            addView(text(e.label, 16f, ink).apply { setPadding(px(10f), px(10f), px(10f), 0); gravity = Gravity.CENTER })
        }) { actions?.open(e) }

        private fun allAppsTile(tileH: Int): View = clickable(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = surface(tile, 20f)
            contentDescription = "All apps"
            val size = (tileH * 0.32f / dp).coerceIn(28f, 48f)
            addView(icon(R.drawable.ic_ms_apps, ink, size))
            addView(text("All apps", 16f, ink).apply { setPadding(0, px(10f), 0, 0) })
        }) { actions?.apps() }

        // --- Pieces --------------------------------------------------------------

        private fun text(s: String, sizeDp: Float, color: Int, medium: Boolean = false) = TextView(context).apply {
            text = s
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sizeDp * dp)
            if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }

        private fun icon(res: Int, tint: Int, sizeDp: Float) = ImageView(context).apply {
            setImageResource(res)
            imageTintList = ColorStateList.valueOf(tint)
            layoutParams = LinearLayout.LayoutParams(px(sizeDp), px(sizeDp))
        }

        private fun surface(fill: Int, radiusDp: Float, stroke: Boolean = true): RippleDrawable {
            val shape = GradientDrawable().apply {
                setColor(fill); cornerRadius = radiusDp * dp
                if (stroke) setStroke(maxOf(1, px(1f)), line)
            }
            val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = radiusDp * dp }
            val ripple = if (fill == sun) Color.argb(60, 0, 0, 0) else Color.argb(50, 128, 128, 128)
            return RippleDrawable(ColorStateList.valueOf(ripple), shape, mask)
        }

        private fun clickable(v: View, onClick: () -> Unit) = v.apply {
            isClickable = true
            setOnClickListener { onClick() }
        }

        /** Mirroring needs the phone's OK: say so, show it is waiting, offer a way out. */
        private fun waitingCard(): View = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(px(32f), px(24f), px(32f), px(16f))
            addView(FrameLayout(context).apply {
                addView(Spinner(context, sun), LayoutParams(-1, -1))
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_ms_smartphone)
                    imageTintList = ColorStateList.valueOf(ink)
                }, LayoutParams(px(32f), px(32f), Gravity.CENTER))
            }, LinearLayout.LayoutParams(px(72f), px(72f)))
            addView(text(if (needsPhone) "Approve on your phone" else "Starting mirror", 24f, ink, medium = true)
                .apply { setPadding(0, px(20f), 0, 0) })
            if (needsPhone) addView(text("Choose what to share, then tap Start", 16f, muted).apply { setPadding(0, px(8f), 0, 0) })
            addView(clickable(text("Cancel", 18f, ink, medium = true).apply {
                gravity = Gravity.CENTER
                background = surface(tile, 28f)
                setPadding(px(32f), 0, px(32f), 0)
            }) { stopWaiting() }, LinearLayout.LayoutParams(-2, px(56f)).apply { topMargin = px(20f) })
        }
    }

    /** A ring that spins at any size (the platform spinner stays small on the car display). */
    @SuppressLint("ViewConstructor")
    private class Spinner(ctx: Context, color: Int) : View(ctx) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color; style = android.graphics.Paint.Style.STROKE
            strokeCap = android.graphics.Paint.Cap.ROUND
        }
        private val arc = android.graphics.RectF()
        private val spin = android.animation.ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 1100; repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { invalidate() }
        }

        override fun onAttachedToWindow() { super.onAttachedToWindow(); spin.start() }
        override fun onDetachedFromWindow() { spin.cancel(); super.onDetachedFromWindow() }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val size = minOf(width, height).toFloat()
            paint.strokeWidth = size * 0.06f
            val inset = paint.strokeWidth
            arc.set((width - size) / 2 + inset, (height - size) / 2 + inset, (width + size) / 2 - inset, (height + size) / 2 - inset)
            canvas.drawArc(arc, spin.animatedValue as Float, 100f, false, paint)
        }
    }
}
