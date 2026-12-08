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
import com.sunnytv.app.install.PairingService

/**
 * The SunnyTV car home: a live map as the base layer, with what you can do on top.
 * It also carries the in-between moments (approve on the phone, opening an app,
 * something went wrong), so the car screen always says what is happening.
 */
@SuppressLint("StaticFieldLeak")
object CarHome {
    interface Actions {
        fun mirror()
        fun apps()
        fun open(entry: AppCatalog.Entry)
        fun askLocation()
    }

    private val main = Handler(Looper.getMainLooper())

    var actions: Actions? = null

    /** Mirror was tapped; the phone is showing its share prompt. */
    @Volatile var waitingForPhone = false
        private set
    private var banner: String? = null
    private var locationAsked = false
    var apps: List<AppCatalog.Entry> = emptyList()
        set(value) { field = value; changed() }

    private var shown: Overlay? = null

    /** The car screen's buttons follow the home's state too. */
    val listeners = mutableSetOf<() -> Unit>()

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

    fun locationPrompted() { locationAsked = true; changed() }

    /** A short note over the map that clears itself. */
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

    /** The base layer: the map, edge to edge. */
    fun mapView(ctx: Context, dark: Boolean): View {
        CarMap.init(ctx)
        return if (CarMap.usesGoogle(ctx)) CarMap.GoogleLayer(ctx, dark) else CarMap.MapView(ctx, dark)
    }

    /** Everything on top of the map, placed in the area Android Auto keeps free. */
    fun overlayView(ctx: Context, dark: Boolean): View = Overlay(ctx, dark).also { shown = it }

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

    @SuppressLint("ViewConstructor")
    private class Overlay(context: Context, private val dark: Boolean) : FrameLayout(context) {
        private val ink = if (dark) Color.rgb(244, 244, 242) else Color.rgb(20, 20, 22)
        private val muted = if (dark) Color.rgb(160, 160, 166) else Color.rgb(92, 92, 98)
        private val glass = if (dark) Color.argb(235, 24, 24, 27) else Color.argb(240, 255, 255, 255)
        private val line = if (dark) Color.argb(40, 255, 255, 255) else Color.argb(28, 0, 0, 0)
        private val sun = Color.rgb(255, 138, 61)
        private val onSun = Color.rgb(20, 12, 6)

        /** One layout unit: 1% of the shorter side, so every car screen gets the same proportions. */
        private var u = 1f

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            super.onSizeChanged(w, h, ow, oh)
            if (w > 0 && h > 0 && (w != ow || h != oh)) post { render() }
        }

        override fun onDetachedFromWindow() {
            if (shown === this) shown = null
            super.onDetachedFromWindow()
        }

        fun render() {
            if (width <= 0 || height <= 0) return
            u = minOf(height.toFloat(), width * 0.6f) / 100f
            removeAllViews()
            val waiting = waitingForPhone
            if (waiting) {
                addView(View(context).apply { setBackgroundColor(Color.argb(170, 0, 0, 0)) }, LayoutParams(-1, -1))
                addView(waitingCard(), LayoutParams(-2, -2, Gravity.CENTER))
                return
            }
            val m = (4 * u).toInt()
            topLeft()?.let { addView(it, LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(m, m, m, m) }) }
            val dock = dock()
            addView(dock, LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(m, m, m, m) })
            if (CarMap.usesGoogle(context)) {
                // Google's logo and the map's center sit in the free area, above the actions.
                post {
                    val root = parent as? View ?: return@post
                    CarMap.setInsets(left, top, root.width - right, root.height - (top + dock.top))
                }
            } else addView(text(CarMap.ATTRIBUTION, 1.7f, muted).apply { alpha = 0.7f },
                LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, m, (u * 1.2f).toInt()) })
        }

        // --- Pieces --------------------------------------------------------------

        private fun px(v: Float) = (v * u).toInt()

        private fun text(s: String, size: Float, color: Int, medium: Boolean = false) = TextView(context).apply {
            text = s
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, size * u)
            if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }

        private fun icon(res: Int, tint: Int, size: Float) = ImageView(context).apply {
            setImageResource(res)
            imageTintList = ColorStateList.valueOf(tint)
            layoutParams = LinearLayout.LayoutParams(px(size), px(size))
        }

        private fun surface(fill: Int, radius: Float, stroke: Boolean = true): RippleDrawable {
            val shape = GradientDrawable().apply {
                setColor(fill); cornerRadius = radius * u
                if (stroke) setStroke(maxOf(1, (u * 0.15f).toInt()), line)
            }
            val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = radius * u }
            val ripple = if (fill == sun) Color.argb(60, 0, 0, 0) else Color.argb(50, 128, 128, 128)
            return RippleDrawable(ColorStateList.valueOf(ripple), shape, mask)
        }

        private fun clickable(v: View, onClick: () -> Unit) = v.apply {
            isClickable = true
            setOnClickListener { onClick() }
            elevation = u * 1.2f
        }

        /** A main action: icon, a name, and one short line on what it does. */
        private fun tile(res: Int, title: String, hint: String, primary: Boolean, onClick: () -> Unit): View {
            val fg = if (primary) onSun else ink
            val sub = if (primary) Color.argb(190, 20, 12, 6) else muted
            return clickable(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = surface(if (primary) sun else glass, 4.5f, stroke = !primary)
                setPadding(px(4f), 0, px(5f), 0)
                addView(icon(res, fg, 8f))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(px(3f), 0, 0, 0)
                    addView(text(title, 4.4f, fg, medium = true))
                    addView(text(hint, 2.7f, sub).apply { setPadding(0, px(1.2f), 0, 0) })
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }, onClick)
        }

        private fun appButton(e: AppCatalog.Entry): View = clickable(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = surface(glass, 4.5f)
            addView(ImageView(context).apply { setImageBitmap(e.icon) }, LinearLayout.LayoutParams(px(9.5f), px(9.5f)))
            addView(text(e.label, 2.5f, muted).apply {
                gravity = Gravity.CENTER
                setPadding(px(1f), px(1.4f), px(1f), 0)
            }, LinearLayout.LayoutParams(-1, -2))
        }) { actions?.open(e) }

        private fun dock(): View {
            val paired = PairingService.isPaired(context)
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            val h = px(22f)
            val gap = px(2.5f)
            val avail = width - px(8f)
            // Two main actions share the row; quick app shortcuts fill what is left.
            val mainW = minOf(px(56f), (avail - gap) / 2)
            val appW = px(17f)
            val room = avail - mainW * 2 - gap
            val count = if (paired) (room / (appW + gap)).coerceIn(0, 4).coerceAtMost(apps.size) else 0
            row.addView(tile(R.drawable.ic_ms_cast, "Mirror phone", "Show your phone screen", true) { actions?.mirror() },
                LinearLayout.LayoutParams(mainW, h))
            row.addView(tile(R.drawable.ic_ms_apps, "Apps",
                if (paired) "Run an app on this screen" else "One-time setup on your phone", false) { actions?.apps() },
                LinearLayout.LayoutParams(mainW, h).apply { leftMargin = gap })
            apps.take(count).forEach { e ->
                row.addView(appButton(e), LinearLayout.LayoutParams(appW, h).apply { leftMargin = gap })
            }
            return row
        }

        /** A banner when something needs saying, or the location prompt. */
        private fun topLeft(): View? {
            banner?.let { msg ->
                return LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    background = surface(glass, 3.5f)
                    elevation = u * 1.2f
                    setPadding(px(4f), px(2.6f), px(4.5f), px(2.6f))
                    addView(text(msg, 3.2f, ink, medium = true))
                }
            }
            if (CarMap.hasPreciseLocation(context)) return null
            val approximate = CarMap.hasLocationAccess(context)
            return clickable(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = surface(glass, 3.5f)
                setPadding(px(3.2f), px(2.4f), px(4.5f), px(2.4f))
                addView(icon(R.drawable.ic_ms_my_location, if (locationAsked) muted else sun, 4.8f))
                addView(text(when {
                    locationAsked -> "Allow precise location on your phone"
                    approximate -> "Use precise location"
                    else -> "Show my location"
                }, 3.2f, ink, medium = true)
                    .apply { setPadding(px(2.2f), 0, 0, 0) })
            }) { actions?.askLocation() }
        }

        /** Mirroring needs the phone's OK: say so, show it is waiting, offer a way out. */
        private fun waitingCard(): View = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = surface(glass, 5f)
            elevation = u * 2f
            setPadding(px(9f), px(7f), px(9f), px(5f))
            minimumWidth = px(78f)
            addView(FrameLayout(context).apply {
                addView(Spinner(context, sun), LayoutParams(-1, -1))
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_ms_smartphone)
                    imageTintList = ColorStateList.valueOf(ink)
                }, LayoutParams(px(8f), px(8f), Gravity.CENTER))
            }, LinearLayout.LayoutParams(px(18f), px(18f)))
            addView(text(if (needsPhone) "Approve on your phone" else "Starting mirror", 5f, ink, medium = true)
                .apply { setPadding(0, px(5f), 0, 0) })
            if (needsPhone) addView(text("Choose what to share, then tap Start", 3.2f, muted).apply { setPadding(0, px(2f), 0, 0) })
            addView(clickable(text("Cancel", 3.4f, ink, medium = true).apply {
                gravity = Gravity.CENTER
                background = surface(Color.TRANSPARENT, 3f)
                elevation = 0f
                setPadding(px(7f), 0, px(7f), 0)
            }) { stopWaiting() }.also { it.elevation = 0f },
                LinearLayout.LayoutParams(-2, px(12f)).apply { topMargin = px(4f) })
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
