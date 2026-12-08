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
        fun search()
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

    /** Redraws the cards on the map only (cheap, for live progress). */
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
        /** The route's blue, for Go: the same color as the line it starts. */
        private val go = Color.rgb(62, 139, 255)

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
            val m = (3.5f * u).toInt()
            val google = CarMap.usesGoogle(context)
            val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val bottom: View
            when (Nav.mode) {
                Nav.Mode.Driving -> {
                    maneuverCard()?.let { column.addView(it) }
                    bottom = tripCard()
                    addView(bottom, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(m, m, m, m) })
                }
                Nav.Mode.Preview -> {
                    bottom = previewCard()
                    addView(bottom, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(m, m, m, m) })
                }
                Nav.Mode.Idle -> {
                    if (google) column.addView(searchPill())
                    bottom = dock()
                    addView(bottom, LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(m, m, m, m) })
                }
            }
            // Two views, like a car's own: the minimal 3D map, or Street View where you are.
            if (google) column.addView(clickable(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = surface(glass, 5.5f)
                setPadding(px(3.5f), 0, px(5f), 0)
                minimumHeight = px(11f)
                addView(icon(if (CarMap.streetView) R.drawable.ic_ms_map else R.drawable.ic_ms_streetview, ink, 5f))
                addView(text(if (CarMap.streetView) "Map" else "Street view", 3.4f, ink, medium = true).apply { setPadding(px(2.2f), 0, 0, 0) })
            }) { CarMap.toggleStreetView() }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = if (column.childCount > 0) px(2f) else 0 })
            topLeft()?.let { column.addView(it, LinearLayout.LayoutParams(-2, -2).apply { topMargin = if (column.childCount > 0) px(2f) else 0 }) }
            if (column.childCount > 0) addView(column, LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(m, m, m, m) })
            if (google) {
                // Google's logo and the map's center sit in the free area. Driving, the car
                // sits low on the screen so more of the road ahead shows.
                post {
                    val root = parent as? View ?: return@post
                    val driving = Nav.mode == Nav.Mode.Driving
                    val topInset = top + if (driving) (height * 0.42f).toInt() else 0
                    val bottomInset = if (Nav.mode == Nav.Mode.Idle) root.height - (top + bottom.top) else m
                    CarMap.setInsets(left, topInset, root.width - right, bottomInset)
                }
            } else addView(text(CarMap.ATTRIBUTION, 1.7f, muted).apply { alpha = 0.7f },
                LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, m, (u * 1.2f).toInt()) })
        }

        // --- Navigation cards ------------------------------------------------------

        private fun card() = LinearLayout(context).apply {
            background = surface(glass, 4f)
            elevation = u * 1.2f
        }

        private fun button(label: String, primary: Boolean, onClick: () -> Unit): View = clickable(
            text(label, 3.3f, if (primary) Color.WHITE else ink, medium = true).apply {
                gravity = Gravity.CENTER
                background = surface(if (primary) go else Color.TRANSPARENT, 5f, stroke = !primary)
                setPadding(px(5.5f), 0, px(5.5f), 0)
            }, onClick).also { it.elevation = 0f }

        private fun searchPill(): View = clickable(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = surface(glass, 5.5f)
            setPadding(px(3.5f), 0, px(6f), 0)
            minimumHeight = px(11f)
            addView(icon(R.drawable.ic_ms_search, muted, 5f))
            addView(text(Nav.busy ?: "Where to?", 3.4f, ink, medium = true).apply { setPadding(px(2.2f), 0, 0, 0) })
        }) { actions?.search() }

        private fun maneuverCard(): View? {
            val step = Nav.nextStep ?: return null
            return card().apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(4f), px(3f), px(6f), px(3f))
                addView(icon(Nav.icon(step.maneuver), ink, 10f))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(px(3.5f), 0, 0, 0)
                    addView(text(Nav.distanceText(Nav.toManeuver), 5.4f, ink, medium = true))
                    addView(text(Nav.street(step.instruction), 3.2f, muted).apply {
                        setPadding(0, px(0.8f), 0, 0); maxWidth = px(60f)
                    })
                })
            }
        }

        private fun tripCard(): View = card().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(5f), px(3f), px(3f), px(3f))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(Nav.arrivalText(Nav.remainingSeconds), 4.6f, ink, medium = true))
                addView(text("${Nav.durationText(Nav.remainingSeconds)}  ·  ${Nav.distanceText(Nav.remainingMeters)}", 3f, muted)
                    .apply { setPadding(0, px(0.8f), 0, 0) })
            })
            addView(button("End", false) { Nav.end() },
                LinearLayout.LayoutParams(-2, px(10f)).apply { leftMargin = px(5f) })
        }

        private fun previewCard(): View {
            val r = Nav.route ?: return View(context)
            return card().apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(5f), px(4f), px(5f), px(4f))
                addView(text(r.place.name, 4.2f, ink, medium = true).apply { maxWidth = px(70f) })
                addView(text("Arrive ${Nav.arrivalText(r.seconds)}", 3.4f, ink).apply { setPadding(0, px(1.2f), 0, 0) })
                addView(text("${Nav.durationText(r.seconds)}  ·  ${Nav.distanceText(r.meters)}", 3f, muted)
                    .apply { setPadding(0, px(0.6f), 0, 0) })
                addView(LinearLayout(context).apply {
                    addView(button("Go", true) { Nav.go() }, LinearLayout.LayoutParams(-2, px(10f)))
                    addView(button("Cancel", false) { Nav.end() }, LinearLayout.LayoutParams(-2, px(10f)).apply { leftMargin = px(2f) })
                }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(3f) })
            }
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

        /** A compact action pill: icon and a short name. */
        private fun pill(res: Int, title: String, tint: Int, onClick: () -> Unit): View = clickable(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = surface(glass, 5.5f)
            setPadding(px(3.5f), 0, px(5f), 0)
            addView(icon(res, tint, 5.2f))
            addView(text(title, 3.4f, ink, medium = true).apply { setPadding(px(2.2f), 0, 0, 0) })
        }, onClick)

        private fun appButton(e: AppCatalog.Entry): View = clickable(FrameLayout(context).apply {
            background = surface(glass, 5.5f)
            addView(ImageView(context).apply { setImageBitmap(e.icon) }, LayoutParams(px(6.5f), px(6.5f), Gravity.CENTER))
            contentDescription = e.label
        }) { actions?.open(e) }

        private fun dock(): View {
            val paired = PairingService.isPaired(context)
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val h = px(11f)
            val gap = px(2f)
            row.addView(pill(R.drawable.ic_ms_cast, "Mirror", sun) { actions?.mirror() }, LinearLayout.LayoutParams(-2, h))
            row.addView(pill(R.drawable.ic_ms_apps, "Apps", ink) { actions?.apps() },
                LinearLayout.LayoutParams(-2, h).apply { leftMargin = gap })
            // Quick shortcuts to the top video apps fill the room that is left.
            val used = px(58f)
            val count = if (paired) ((width - used) / (h + gap)).coerceIn(0, 5).coerceAtMost(apps.size) else 0
            apps.take(count).forEach { e ->
                row.addView(appButton(e), LinearLayout.LayoutParams(h, h).apply { leftMargin = gap })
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
