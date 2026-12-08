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
        fun saved(kind: String)
        fun favorites()
        fun nearby(query: String)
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

    /** The part of the car surface Android Auto's own buttons leave free, in surface pixels. */
    private var visible: android.graphics.Rect? = null
    fun setVisible(r: android.graphics.Rect?) { if (r != visible) { visible = r; redraw() } }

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
        private val ink = if (dark) Color.rgb(236, 240, 247) else Color.rgb(20, 20, 22)
        private val muted = if (dark) Color.rgb(140, 152, 176) else Color.rgb(92, 92, 98)
        private val glass = if (dark) Color.argb(232, 15, 21, 34) else Color.argb(240, 255, 255, 255)
        private val line = if (dark) Color.argb(34, 160, 200, 255) else Color.argb(28, 0, 0, 0)
        private val sun = Color.rgb(255, 138, 61)
        /** The route's cyan: Go, progress and active controls. */
        private val cyan = if (dark) Color.rgb(63, 224, 255) else Color.rgb(0, 150, 199)
        private val onCyan = Color.rgb(4, 20, 28)

        /** One layout unit: 1% of the shorter side, so every car screen gets the same proportions. */
        private var u = 1f
        /** Room on the right that Android Auto's own buttons use. */
        private var reserveRight = 0

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            super.onSizeChanged(w, h, ow, oh)
            if (w > 0 && h > 0 && (w != ow || h != oh)) post { render() }
        }

        override fun onDetachedFromWindow() {
            if (shown === this) shown = null
            CarMap.onBearing = null
            super.onDetachedFromWindow()
        }

        fun render() {
            if (width <= 0 || height <= 0) return
            u = minOf(height.toFloat(), width * 0.6f) / 100f
            removeAllViews()
            CarMap.onBearing = null
            if (waitingForPhone) {
                addView(View(context).apply { setBackgroundColor(Color.argb(170, 0, 0, 0)) }, LayoutParams(-1, -1))
                addView(waitingCard(), LayoutParams(-2, -2, Gravity.CENTER))
                return
            }
            val m = (3.2f * u).toInt()
            reserveRight = visible?.let { v -> (CarPlayer.contentLeft + width - v.right).coerceIn(0, width / 3) } ?: 0
            val google = CarMap.usesGoogle(context)

            // Top left: search, then any note.
            val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            if (google && Nav.mode == Nav.Mode.Idle) column.addView(searchBar(),
                LinearLayout.LayoutParams(minOf((width * 0.5f).toInt(), px(92f)), px(10.5f)))
            topLeft()?.let { column.addView(it, LinearLayout.LayoutParams(-2, -2).apply { topMargin = if (column.childCount > 0) px(2f) else 0 }) }
            if (column.childCount > 0) addView(column, LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(m, m, m, m) })

            // Right: the map controls.
            addView(controls(google), LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = reserveRight + m })

            // Bottom left: what to do next.
            val bottom: View = when (Nav.mode) {
                Nav.Mode.Driving -> navCard()
                Nav.Mode.Preview -> previewCard()
                Nav.Mode.Idle -> chips(google)
            }
            addView(bottom, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(m, m, m, m) })

            if (google) {
                // Google's logo and the map's center sit in the free area. Driving, the car
                // sits low on the screen so more of the road ahead shows.
                post {
                    val root = parent as? View ?: return@post
                    val driving = Nav.mode == Nav.Mode.Driving
                    val topInset = top + if (driving) (height * 0.42f).toInt() else 0
                    val bottomInset = if (Nav.mode == Nav.Mode.Idle) root.height - (top + bottom.top) else m
                    CarMap.setInsets(left, topInset, root.width - right + reserveRight, bottomInset)
                }
            } else addView(text(CarMap.ATTRIBUTION, 1.7f, muted).apply { alpha = 0.7f },
                LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, m, reserveRight + m, 0) })
        }

        // --- Top -----------------------------------------------------------------

        private fun searchBar(): View = clickable(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = surface(glass, 5.25f)
            setPadding(px(3.5f), 0, px(4f), 0)
            addView(icon(R.drawable.ic_ms_search, muted, 4.8f))
            addView(text(Nav.busy ?: "Search or Navigate", 3.3f, if (Nav.busy != null) ink else muted).apply { setPadding(px(2.4f), 0, 0, 0) })
        }) { actions?.search() }

        /** A banner when something needs saying, or the location prompt. */
        private fun topLeft(): View? {
            banner?.let { msg ->
                return LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    background = surface(glass, 3.5f)
                    elevation = u * 1.2f
                    setPadding(px(4f), px(2.6f), px(4.5f), px(2.6f))
                    addView(text(msg, 3.1f, ink, medium = true))
                }
            }
            if (CarMap.hasPreciseLocation(context)) return null
            val approximate = CarMap.hasLocationAccess(context)
            return clickable(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = surface(glass, 3.5f)
                setPadding(px(3.2f), px(2.4f), px(4.5f), px(2.4f))
                addView(icon(R.drawable.ic_ms_my_location, if (locationAsked) muted else sun, 4.6f))
                addView(text(when {
                    locationAsked -> "Allow precise location on your phone"
                    approximate -> "Use precise location"
                    else -> "Show my location"
                }, 3.1f, ink, medium = true).apply { setPadding(px(2.2f), 0, 0, 0) })
            }) { actions?.askLocation() }
        }

        // --- Right: map controls ---------------------------------------------------

        private fun controls(google: Boolean): View {
            val stack = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
            val size = px(10f)
            fun add(v: View, gapBefore: Float) = stack.addView(v, LinearLayout.LayoutParams(size, size).apply {
                if (stack.childCount > 0) topMargin = px(gapBefore)
            })
            if (google) {
                if (CarMap.follow) {
                    val c = Compass(context, ink, cyan).apply { rotation = -CarMap.bearing; northUp = CarMap.northUp }
                    CarMap.onBearing = { b -> c.rotation = -b }
                    add(clickable(FrameLayout(context).apply {
                        background = surface(glass, 5f)
                        addView(c, LayoutParams(-1, -1))
                        contentDescription = "Compass"
                    }) { CarMap.compass() }, 0f)
                } else add(square(R.drawable.ic_ms_my_location, ink) { CarMap.recenter() }, 0f)
                if (Nav.mode != Nav.Mode.Driving) add(square(R.drawable.ic_ms_layers, if (CarMap.streetView) cyan else ink) { CarMap.toggleStreetView() }, 1.6f)
                add(clickable(text(if (CarMap.threeD) "3D" else "2D", 3.2f, if (CarMap.threeD) cyan else ink, medium = true).apply {
                    gravity = Gravity.CENTER; background = surface(glass, 3.2f)
                }) { CarMap.toggle3D() }, 1.6f)
            }
            if (!CarMap.streetView) {
                add(square(R.drawable.ic_ms_add, ink) { CarMap.zoomStep(1) }, 1.6f)
                add(square(R.drawable.ic_ms_remove, ink) { CarMap.zoomStep(-1) }, 0.8f)
            }
            return stack
        }

        private fun square(res: Int, tint: Int, onClick: () -> Unit): View = clickable(FrameLayout(context).apply {
            background = surface(glass, 3.2f)
            addView(icon(res, tint, 5f), LayoutParams(px(5f), px(5f), Gravity.CENTER))
        }, onClick)

        // --- Bottom: quick chips ----------------------------------------------------

        private fun chip(res: Int?, label: String?, tint: Int, onClick: () -> Unit): View = clickable(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = surface(glass, 4.75f)
            val end = if (label == null) px(2.6f) else px(3.6f)
            setPadding(if (res != null) px(2.6f) else px(3.6f), 0, end, 0)
            res?.let { addView(icon(it, tint, 4.4f)) }
            label?.let { addView(text(it, 3.1f, ink, medium = true).apply { if (res != null) setPadding(px(1.6f), 0, 0, 0) }) }
        }, onClick)

        private fun placeChip(kind: String, title: String, res: Int): View {
            val eta = if (Nav.saved(kind) != null) Nav.eta(kind) else null
            return chip(res, if (eta != null) "$title  ${Nav.durationText(eta)}" else title, muted) { actions?.saved(kind) }
        }

        private fun chips(google: Boolean): View {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val h = px(9.5f)
            val gap = px(1.6f)
            val all = mutableListOf(
                chip(R.drawable.ic_ms_cast, "Mirror", sun) { actions?.mirror() },
                chip(R.drawable.ic_ms_apps, "Apps", ink) { actions?.apps() },
            )
            if (google) all += listOf(
                placeChip("home", "Home", R.drawable.ic_ms_home),
                placeChip("work", "Work", R.drawable.ic_ms_work),
                chip(R.drawable.ic_ms_star, "Favorites", muted) { actions?.favorites() },
                chip(R.drawable.ic_ms_local_gas_station, "Fuel", muted) { actions?.nearby("gas station") },
                chip(R.drawable.ic_ms_local_parking, "Parking", muted) { actions?.nearby("parking") },
                chip(R.drawable.ic_ms_restaurant, "Food", muted) { actions?.nearby("restaurant") },
            )
            val more = if (google) chip(R.drawable.ic_ms_more_horiz, null, ink) { actions?.search() } else null
            // As many as fit beside Android Auto's buttons; More opens search for the rest.
            val room = width - reserveRight - px(6.4f) - px(14f)
            val spec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            val moreW = more?.let { it.measure(spec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)); it.measuredWidth + gap } ?: 0
            var used = 0
            for (c in all) {
                c.measure(spec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
                val w = c.measuredWidth + if (row.childCount > 0) gap else 0
                if (row.childCount >= 2 && used + w + moreW > room) break
                row.addView(c, LinearLayout.LayoutParams(-2, h).apply { if (row.childCount > 0) leftMargin = gap })
                used += w
            }
            more?.let { row.addView(it, LinearLayout.LayoutParams(-2, h).apply { leftMargin = gap }) }
            return row
        }

        // --- Bottom: navigation cards ----------------------------------------------

        private fun card() = LinearLayout(context).apply {
            background = surface(glass, 4f)
            elevation = u * 1.2f
        }

        private fun button(label: String, primary: Boolean, onClick: () -> Unit): View = clickable(
            text(label, 3.3f, if (primary) onCyan else ink, medium = true).apply {
                gravity = Gravity.CENTER
                background = surface(if (primary) cyan else Color.TRANSPARENT, 5f, stroke = !primary)
                setPadding(px(5.5f), 0, px(5.5f), 0)
            }, onClick).also { it.elevation = 0f }

        /** Turn, distance and street on top; time, distance and arrival; how far along. */
        private fun navCard(): View {
            val step = Nav.nextStep
            val w = minOf((width * 0.46f).toInt(), px(82f)).coerceAtLeast(px(58f))
            return card().apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(4f), px(3.2f), px(3f), px(3.2f))
                minimumWidth = w
                addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(icon(step?.let { Nav.icon(it.maneuver) } ?: R.drawable.ic_ms_straight, ink, 9f))
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(px(3f), 0, px(2f), 0)
                        addView(text(Nav.distanceText(Nav.toManeuver), 5.2f, ink, medium = true))
                        addView(text(step?.let { Nav.street(it.instruction) } ?: Nav.route?.place?.name ?: "", 3.1f, muted)
                            .apply { setPadding(0, px(0.8f), 0, 0) })
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(clickable(FrameLayout(context).apply {
                        background = surface(Color.TRANSPARENT, 4f)
                        addView(icon(R.drawable.ic_ms_close, muted, 4.6f), LayoutParams(px(4.6f), px(4.6f), Gravity.CENTER))
                        contentDescription = "End"
                    }) { Nav.end() }.also { it.elevation = 0f }, LinearLayout.LayoutParams(px(8.5f), px(8.5f)))
                }, LinearLayout.LayoutParams(w - px(7f), -2))
                addView(text("${Nav.durationText(Nav.remainingSeconds)}  ·  ${Nav.distanceText(Nav.remainingMeters)}  ·  ${Nav.arrivalText(Nav.remainingSeconds)}",
                    3.1f, ink).apply { setPadding(0, px(2.4f), 0, 0) })
                addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(Progress(context, Nav.progress, cyan, line), LinearLayout.LayoutParams(0, px(1.1f), 1f))
                    addView(icon(R.drawable.ic_ms_flag, cyan, 3.6f).apply {
                        layoutParams = LinearLayout.LayoutParams(px(3.6f), px(3.6f)).apply { leftMargin = px(1.6f) }
                    })
                }, LinearLayout.LayoutParams(w - px(7f), -2).apply { topMargin = px(2.2f) })
            }
        }

        private fun previewCard(): View {
            val r = Nav.route ?: return View(context)
            val fav = Nav.isFavorite(r.place)
            return card().apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(5f), px(4f), px(4f), px(4f))
                addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(text(r.place.name, 4.2f, ink, medium = true).apply { maxWidth = px(62f) })
                    addView(clickable(FrameLayout(context).apply {
                        background = surface(Color.TRANSPARENT, 4f)
                        addView(icon(R.drawable.ic_ms_star, if (fav) sun else muted, 4.6f), LayoutParams(px(4.6f), px(4.6f), Gravity.CENTER))
                        contentDescription = if (fav) "Remove from favorites" else "Add to favorites"
                    }) { Nav.toggleFavorite(r.place) }.also { it.elevation = 0f },
                        LinearLayout.LayoutParams(px(8.5f), px(8.5f)).apply { leftMargin = px(1.5f) })
                })
                addView(text("Arrive ${Nav.arrivalText(r.seconds)}", 3.4f, ink).apply { setPadding(0, px(0.6f), 0, 0) })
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
            val ripple = if (fill == sun || fill == cyan) Color.argb(60, 0, 0, 0) else Color.argb(50, 128, 128, 128)
            return RippleDrawable(ColorStateList.valueOf(ripple), shape, mask)
        }

        private fun clickable(v: View, onClick: () -> Unit) = v.apply {
            isClickable = true
            setOnClickListener { onClick() }
            elevation = u * 1.2f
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

    /** A compass needle: points north as the map turns. North up shows it filled. */
    @SuppressLint("ViewConstructor")
    private class Compass(ctx: Context, private val ink: Int, private val accent: Int) : View(ctx) {
        var northUp = false
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val path = android.graphics.Path()

        override fun onDraw(canvas: android.graphics.Canvas) {
            val cx = width / 2f; val cy = height / 2f
            val r = minOf(width, height) * 0.3f
            path.reset(); path.moveTo(cx, cy - r); path.lineTo(cx + r * 0.42f, cy); path.lineTo(cx - r * 0.42f, cy); path.close()
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = accent
            canvas.drawPath(path, paint)
            path.reset(); path.moveTo(cx, cy + r); path.lineTo(cx + r * 0.42f, cy); path.lineTo(cx - r * 0.42f, cy); path.close()
            paint.color = ink; paint.alpha = if (northUp) 255 else 110
            canvas.drawPath(path, paint)
            paint.alpha = 255
        }
    }

    /** A thin progress line along the route. */
    @SuppressLint("ViewConstructor")
    private class Progress(ctx: Context, private val value: Float, private val fill: Int, private val track: Int) : View(ctx) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val rect = android.graphics.RectF()

        override fun onDraw(canvas: android.graphics.Canvas) {
            val h = height.toFloat()
            rect.set(0f, 0f, width.toFloat(), h)
            paint.color = track; canvas.drawRoundRect(rect, h / 2, h / 2, paint)
            rect.right = maxOf(h, width * value)
            paint.color = fill; canvas.drawRoundRect(rect, h / 2, h / 2, paint)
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
