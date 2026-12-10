package com.sunnytv.app.auto

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.annotation.OptIn
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * SunnyTV's own player on the car screen. It draws onto a private display
 * backed by the car surface, so the phone stays free for other apps and
 * nothing but the chosen video or page ever reaches the car.
 */
@SuppressLint("StaticFieldLeak")
@OptIn(UnstableApi::class) // PlayerView resize modes are marked unstable in Media3
object CarPlayer {
    private val main = Handler(Looper.getMainLooper())

    private var app: Context? = null
    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    private var dpi = 160

    private var display: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var player: ExoPlayer? = null
    private var web: WebView? = null
    private var pending: Uri? = null
    private var card: Pair<String, String?>? = null

    /** What is playing, for the phone and car buttons. Null when idle. */
    @Volatile var nowPlaying: String? = null
        private set
    @Volatile var isPaused = false
        private set

    /** Fill crops the edges to use the whole car screen; Fit shows the full frame. Video and mirroring share it. */
    @Volatile var fill = true
        private set
    private var videoView: PlayerView? = null

    // Mirroring: the phone picture lands in a TextureView, scaled to fit or fill the car.
    private var mirrorWanted = false
    private var mirrorSink: ((Surface?, Int, Int, Int) -> Unit)? = null
    private var mirrorView: TextureView? = null
    private var mirrorSurface: Surface? = null
    private var srcW = 0
    private var srcH = 0
    private var srcDpi = 160
    private var rotationWatch: DisplayManager.DisplayListener? = null
    val isVideo: Boolean get() = player != null

    val listeners = mutableSetOf<() -> Unit>()

    /** Runs now on the main thread, or posts to it. Keeps producer hand-offs in order. */
    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    fun init(context: Context) { if (app == null) app = context.applicationContext }

    /** Called by [ProjectionHolder] when Android Auto gives or takes the car surface. */
    fun onCarSurface(s: Surface?, w: Int, h: Int, densityDpi: Int) = onMain {
        surface = s; width = w; height = h; dpi = densityDpi
        if (s == null) { tearDownDisplay(); return@onMain }
        val d = display
        if (d != null) { d.resize(w, h, densityDpi); d.surface = s }
        else if (appsWanted) showApps()
        else if (nowPlaying != null) pending?.let { show(it) }
        else if (card != null) card?.let { showCard(it.first, it.second) }
        else if (mirrorWanted) mirrorSink?.let { showMirror(it) }
        else if (homeWanted) showHomeNow()
    }

    // --- Home: the live map with SunnyTV's actions on top ----------------------

    private var homeWanted = false
    private var homeDark = true
    private var map: View? = null

    /** The map home is on the car screen right now. */
    val isHome: Boolean get() = map != null

    /** Shows the map home whenever nothing else is on the car screen. */
    fun showHome(dark: Boolean) = onMain {
        val changed = dark != homeDark
        homeWanted = true
        homeDark = dark
        if (map == null || changed) { if (idle) showHomeNow() }
    }

    private val idle: Boolean get() = !appsWanted && nowPlaying == null && card == null && !mirrorWanted

    /** Nothing left to show: back to the home, or let go of the car screen. */
    private fun goIdle() {
        if (!idle) return // Something else owns the car screen and shows itself.
        if (homeWanted && surface != null) { if (map == null) showHomeNow() } else tearDownDisplay()
    }

    private fun showHomeNow() {
        val p = presentationOnCar() ?: return
        val ctx = p.context
        val root = FrameLayout(ctx).apply { setBackgroundColor(Color.BLACK) }
        // The map runs under Android Auto's own cards; the actions stay in the free area.
        val m = CarHome.mapView(ctx, homeDark)
        root.addView(m, FrameLayout.LayoutParams(-1, -1))
        val o = CarHome.overlayView(ctx, homeDark)
        root.addView(o, placement())
        content = o
        map = m
        p.setContentView(root)
        p.show()
        edgeToEdge(p)
    }

    // --- Where content goes ------------------------------------------------------
    //
    // Android Auto can lay its own cards (media, rail) over part of the car surface.
    // Content sits in the area it guarantees to keep free, so nothing is hidden or
    // off-center; outside that area stays black.

    private var area: Rect? = null
    private var content: View? = null

    /** The free area of the car surface, from Android Auto. Null means all of it. */
    fun setArea(r: Rect?) = onMain {
        val clean = r?.takeIf { !it.isEmpty && it.width() > 100 && it.height() > 100 }?.let { Rect(it) }
        if (clean == area) return@onMain
        area = clean
        content?.let { it.layoutParams = placement() }
    }

    /** Car-surface offset of the content, for mapping taps. */
    val contentLeft: Int get() = area?.left ?: 0
    val contentTop: Int get() = area?.top ?: 0

    private fun placement(): FrameLayout.LayoutParams {
        val r = area ?: return FrameLayout.LayoutParams(-1, -1)
        return FrameLayout.LayoutParams(r.width(), r.height()).apply { leftMargin = r.left; topMargin = r.top }
    }

    /** A black full-surface root with [view] placed in the free area. */
    private fun rooted(p: Presentation, view: View): FrameLayout {
        val root = FrameLayout(p.context).apply { setBackgroundColor(Color.BLACK) }
        root.addView(view, placement())
        content = view
        return root
    }

    // --- Apps on their own car screen -------------------------------------------

    private var appsWanted = false
    private var appView: TextureView? = null

    /** Gives the free area to an app running on its own display (see [CarApps]). */
    fun showApps() = onMain {
        appsWanted = true
        if (appView != null) return@onMain
        val p = presentationOnCar() ?: return@onMain
        val tv = TextureView(p.context)
        // Says what is happening until the app draws its first frame.
        val opening = CarHome.openingView(p.context, CarApps.label)
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            private var own: Surface? = null
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (appView !== tv) return
                st.setDefaultBufferSize(w, h)
                val s = Surface(st).also { own = it }
                CarApps.onAppSurface(s, w, h, dpi)
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                st.setDefaultBufferSize(w, h)
                own?.let { CarApps.onAppSurface(it, w, h, dpi) }
            }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                if (appView === tv || appView == null) CarApps.onAppSurface(null, 0, 0, 0)
                own?.release(); own = null
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                if (opening.parent != null) (opening.parent as ViewGroup).removeView(opening)
                CarApps.onFirstFrame()
            }
        }
        appView = tv
        val box = FrameLayout(p.context).apply {
            addView(tv, FrameLayout.LayoutParams(-1, -1))
            addView(opening, FrameLayout.LayoutParams(-1, -1))
        }
        p.setContentView(rooted(p, box))
        p.show()
        edgeToEdge(p)
    }

    /** The app screen ended: show whatever SunnyTV has to show again. */
    fun hideApps() = onMain {
        if (!appsWanted) return@onMain
        appsWanted = false
        tearDownDisplay()
        surface?.let { onCarSurface(it, width, height, dpi) }
    }

    /**
     * Shows the phone's picture on the car. [sink] receives the surface to capture
     * into, with the phone's current size, and again whenever the phone rotates.
     */
    fun showMirror(sink: (Surface?, Int, Int, Int) -> Unit) = onMain {
        mirrorSink = sink
        mirrorWanted = true
        card = null
        if (appsWanted || nowPlaying != null || mirrorView != null) return@onMain
        val p = presentationOnCar() ?: return@onMain
        val tv = TextureView(p.context)
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            private var own: Surface? = null
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (mirrorView !== tv) return
                readSource()
                st.setDefaultBufferSize(srcW, srcH)
                val s = Surface(st).also { own = it; mirrorSurface = it }
                layoutMirror()
                sink(s, srcW, srcH, srcDpi)
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = layoutMirror()
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                // A newer mirror view may already own the capture; only let go of our own.
                if (mirrorView === tv || mirrorView == null) sink(null, 0, 0, 0)
                if (mirrorSurface === own) mirrorSurface = null
                own?.release(); own = null
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        mirrorView = tv
        resetPicture()
        p.setContentView(rooted(p, tv))
        p.show()
        edgeToEdge(p)
        watchRotation()
        startMeasuring()
    }

    /** Mirroring ended. */
    fun hideMirror() = onMain {
        mirrorWanted = false
        mirrorSink = null
        card = null
        if (nowPlaying == null) goIdle()
    }

    /** The phone's screen size right now, in its current orientation. */
    private fun readSource() {
        val ctx = app ?: return
        val d = ctx.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val m = DisplayMetrics()
        @Suppress("DEPRECATION") d.getRealMetrics(m)
        srcW = m.widthPixels; srcH = m.heightPixels; srcDpi = m.densityDpi
    }

    /** Follows the phone turning sideways so the car picture turns with it. */
    private fun watchRotation() {
        if (rotationWatch != null) return
        val dm = app?.getSystemService(DisplayManager::class.java) ?: return
        val l = object : DisplayManager.DisplayListener {
            override fun onDisplayChanged(id: Int) {
                if (id != Display.DEFAULT_DISPLAY) return
                val ow = srcW; val oh = srcH
                readSource()
                if (ow == srcW && oh == srcH) return
                resetPicture()
                val tv = mirrorView ?: return
                val s = mirrorSurface ?: return
                tv.surfaceTexture?.setDefaultBufferSize(srcW, srcH)
                layoutMirror()
                mirrorSink?.invoke(s, srcW, srcH, srcDpi)
            }
            override fun onDisplayAdded(id: Int) {}
            override fun onDisplayRemoved(id: Int) {}
        }
        dm.registerDisplayListener(l, main)
        rotationWatch = l
    }

    private fun unwatchRotation() {
        rotationWatch?.let { app?.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(it) }
        rotationWatch = null
    }

    /**
     * Scales the phone picture onto the car. Fill zooms a sideways phone a little to
     * shrink the black bars; an upright phone always fits.
     */
    private fun layoutMirror() {
        val tv = mirrorView ?: return
        val vw = tv.width.toFloat(); val vh = tv.height.toFloat()
        if (vw <= 0f || vh <= 0f || srcW <= 0 || srcH <= 0) return
        val cw = srcW.toFloat(); val ch = srcH.toFloat()
        // The phone's own black bars (a 16:9 video on a taller phone screen) are not
        // content: size the picture by what is inside them, so video reaches the car's edges.
        val c = picture
        val ccw = cw * c.width(); val cch = ch * c.height()
        val crop = fill && ccw > cch
        val fit = minOf(vw / ccw, vh / cch)
        // Fill trims at most a sliver of the edges; beyond that, black bars are better than lost content.
        val scale = if (crop) minOf(maxOf(vw / ccw, vh / cch), fit * 1.12f) else fit
        tv.setTransform(Matrix().apply {
            setScale(cw * scale / vw, ch * scale / vh, vw / 2f, vh / 2f)
            postTranslate((0.5f - c.centerX()) * cw * scale, (0.5f - c.centerY()) * ch * scale)
        })
    }

    // --- Finding the picture inside the phone's own bars -------------------------
    //
    // A 16:9 or 2.39:1 video on a 20:9 phone has bars around it, black or the gray of
    // Android's letterbox. They are not content, so the car scales by what is inside.
    // Bars are always centered, so the picture never moves up or down, only scales.
    // It grows at once (subtitles in the bar stay visible) and only shrinks once the
    // last several looks all agree, so dark scenes and fades never make it jump.

    /** The part of the phone picture that is not bars, as fractions of it. Always centered. */
    private var picture = RectF(0f, 0f, 1f, 1f)
    private val looks = ArrayDeque<RectF>()
    private var settle: android.animation.ValueAnimator? = null

    private val measure = object : Runnable {
        override fun run() {
            val tv = mirrorView ?: return
            if (tv.isAvailable && srcW > 0 && srcH > 0) detectContent(tv)
            main.postDelayed(this, LOOK_MS)
        }
    }

    private fun startMeasuring() { main.removeCallbacks(measure); main.postDelayed(measure, 800) }

    /** Forget what was measured: a new source or a rotated phone. */
    private fun resetPicture() {
        settle?.cancel(); settle = null
        looks.clear()
        picture = RectF(0f, 0f, 1f, 1f)
    }

    private fun detectContent(tv: TextureView) {
        val found = measureContent(tv) ?: return
        looks.addLast(found)
        while (looks.size > LOOKS) looks.removeFirst()
        // The biggest picture seen lately: a dark scene or a fade can only hide content, never add it.
        val target = RectF(found).apply { looks.forEach { union(it) } }
        if (close(target, picture)) return
        animateTo(target)
    }

    /** One look at the phone picture: the centered box inside uniform bars, or null if it says nothing. */
    private fun measureContent(tv: TextureView): RectF? {
        val bw = 72
        val bh = (bw * srcH / srcW).coerceIn(16, 160)
        val bmp = runCatching { tv.getBitmap(bw, bh) }.getOrNull() ?: return null
        val px = IntArray(bw * bh)
        bmp.getPixels(px, 0, bw, 0, 0, bw, bh)
        bmp.recycle()
        val luma = IntArray(px.size) { val p = px[it]; ((p shr 16 and 255) * 3 + (p shr 8 and 255) * 6 + (p and 255)) / 10 }
        // A bar line is one flat color (black, or a letterbox gray). Picture lines have detail.
        fun flat(get: (Int) -> Int, n: Int): Boolean {
            var lo = 255; var hi = 0
            for (i in 0 until n) { val v = get(i); if (v < lo) lo = v; if (v > hi) hi = v }
            return hi - lo <= FLAT
        }
        val rowFlat = BooleanArray(bh) { y -> flat({ luma[y * bw + it] }, bw) }
        val colFlat = BooleanArray(bw) { x -> flat({ luma[it * bw + x] }, bh) }
        if (rowFlat.all { it } || colFlat.all { it }) return null // A dark or blank frame says nothing.
        val top = rowFlat.indexOfFirst { !it }; val bottom = bh - 1 - rowFlat.indexOfLast { !it }
        val left = colFlat.indexOfFirst { !it }; val right = bw - 1 - colFlat.indexOfLast { !it }
        // Centered bars: the thinner side wins, so subtitles in one bar or a dark sky never shift it.
        val my = minOf(top, bottom).toFloat() / bh
        val mx = minOf(left, right).toFloat() / bw
        val r = RectF(mx, my, 1f - mx, 1f - my)
        return r.takeIf { it.width() * it.height() >= 0.3f }
    }

    private fun close(a: RectF, b: RectF) =
        kotlin.math.abs(a.width() - b.width()) < 0.03f && kotlin.math.abs(a.height() - b.height()) < 0.03f

    /** Eases to a new size so a real change reads as one smooth zoom, never a jump. */
    private fun animateTo(target: RectF) {
        settle?.cancel()
        val from = RectF(picture)
        settle = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 350
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                picture = RectF(
                    from.left + (target.left - from.left) * f, from.top + (target.top - from.top) * f,
                    from.right + (target.right - from.right) * f, from.bottom + (target.bottom - from.bottom) * f)
                layoutMirror()
            }
            start()
        }
    }

    /** A calm full-screen card, for example while a chat app is open on the phone. */
    fun showCard(title: String, note: String?) = onMain {
        card = title to note
        if (appsWanted || nowPlaying != null) return@onMain
        val p = presentationOnCar() ?: return@onMain
        val col = android.widget.LinearLayout(p.context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(Color.rgb(14, 14, 16))
        }
        fun line(text: String, size: Float, color: Int, bold: Boolean) = android.widget.TextView(p.context).apply {
            this.text = text; textSize = size; setTextColor(color); gravity = android.view.Gravity.CENTER
            if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        col.addView(line(title, 30f, Color.rgb(244, 244, 242), true))
        note?.let { col.addView(line(it, 18f, Color.rgb(140, 140, 147), false)) }
        p.setContentView(rooted(p, col))
        p.show()
        edgeToEdge(p)
    }

    fun hideCard() = onMain {
        if (card == null) return@onMain
        card = null
        if (nowPlaying == null) goIdle()
    }

    /** A fresh presentation on our private display over the car surface. */
    private fun presentationOnCar(): Presentation? {
        val ctx = app ?: return null
        val s = surface ?: return null
        val dm = ctx.getSystemService(DisplayManager::class.java)
        val d = display ?: dm.createVirtualDisplay("SunnyTV-Car", width, height, dpi, s, 0).also { display = it }
        presentation?.dismiss()
        releaseContent()
        return Presentation(ctx, d.display).also { presentation = it }
    }

    val hasCar: Boolean get() = surface != null

    /** Plays a link, a phone video (content:// uri) or a web page on the car. */
    fun play(context: Context, uri: Uri) = onMain {
        init(context)
        pending = uri
        nowPlaying = label(uri)
        isPaused = false
        ProjectionHolder.setPlayerActive(true)
        // An app on the car screen steps aside first; the video shows once it has.
        if (CarApps.active) CarApps.stop() else if (surface != null && !appsWanted) show(uri)
        notifyListeners()
    }

    fun togglePause() = onMain {
        val p = player
        if (p != null) { if (p.isPlaying) p.pause() else p.play(); isPaused = !p.isPlaying }
        else web?.let { w ->
            isPaused = !isPaused
            w.evaluateJavascript(
                "document.querySelectorAll('video').forEach(v=>v.${if (isPaused) "pause" else "play"}())", null)
        }
        notifyListeners()
    }

    fun toggleFill() = onMain {
        fill = !fill
        videoView?.resizeMode = if (fill) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
        layoutMirror()
        notifyListeners()
    }

    fun stop() = onMain {
        pending = null
        nowPlaying = null
        isPaused = false
        card = null
        goIdle()
        ProjectionHolder.setPlayerActive(false)
        notifyListeners()
    }

    /** Taps on the car screen go to the page or player. */
    fun tap(x: Float, y: Float) = onMain {
        val root = presentation?.window?.decorView ?: return@onMain
        val t = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y, 0)
        root.dispatchTouchEvent(down); root.dispatchTouchEvent(up)
        down.recycle(); up.recycle()
    }

    /** Drags pan the map on the home, or scroll a web page. */
    fun scroll(dx: Float, dy: Float) = onMain {
        if (map != null) CarMap.pan(dx, dy) else web?.scrollBy(dx.toInt(), dy.toInt())
    }

    /** Pinch zooms the map on the home. */
    fun scale(factor: Float) = onMain { if (map != null) CarMap.scale(factor) }

    private fun show(uri: Uri) {
        val ctx = app ?: return
        val p = presentationOnCar() ?: return
        val view: View
        if (isVideo(uri)) {
            val exo = ExoPlayer.Builder(ctx).build().also { player = it }
            val pv = PlayerView(p.context).apply {
                useController = false
                resizeMode = if (fill) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
                this.player = exo
            }
            videoView = pv
            view = pv
            exo.setMediaItem(MediaItem.fromUri(uri))
            exo.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) { isPaused = !playing; notifyListeners() }
            })
            exo.prepare(); exo.playWhenReady = true
        } else {
            val w = buildWebView(p.context)
            web = w
            view = w
            w.loadUrl(webUrl(uri))
        }
        p.setContentView(rooted(p, view))
        p.show()
        edgeToEdge(p)
    }

    /** Use every pixel of the car surface. */
    private fun edgeToEdge(p: Presentation) {
        p.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            // Android's automatic dark mode would recolor SunnyTV's own colors at night.
            decorView.isForceDarkAllowed = false
            @Suppress("DEPRECATION")
            decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            decorView.setPadding(0, 0, 0, 0)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWebView(ctx: Context) = WebView(ctx).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        webViewClient = WebViewClient()
        webChromeClient = WebChromeClient()
        setBackgroundColor(Color.BLACK)
        overScrollMode = View.OVER_SCROLL_NEVER
    }

    private fun releaseContent() {
        player?.release(); player = null
        videoView = null
        mirrorView = null
        settle?.cancel(); settle = null
        appView = null
        map = null
        content = null
        unwatchRotation()
        web?.destroy(); web = null
    }

    private fun tearDownDisplay() {
        presentation?.dismiss(); presentation = null
        releaseContent()
        display?.release(); display = null
    }

    private fun isVideo(uri: Uri): Boolean {
        if (uri.scheme == "content" || uri.scheme == "file") return true
        val path = uri.path?.lowercase() ?: return false
        return listOf(".mp4", ".m3u8", ".webm", ".mkv", ".mov", ".mpd", ".ts", ".mp3", ".aac", ".m4a")
            .any { path.endsWith(it) }
    }

    /** YouTube watch links open as a full-screen, autoplaying embed. */
    private fun webUrl(uri: Uri): String {
        val host = uri.host ?: ""
        val id = when {
            host.endsWith("youtu.be") -> uri.lastPathSegment
            host.contains("youtube.com") && uri.path == "/watch" -> uri.getQueryParameter("v")
            host.contains("youtube.com") && uri.path?.startsWith("/shorts/") == true -> uri.lastPathSegment
            else -> null
        }
        return if (id != null) "https://www.youtube.com/embed/$id?autoplay=1&playsinline=1" else uri.toString()
    }

    private fun label(uri: Uri): String = when {
        uri.scheme == "content" -> "Video from your phone"
        else -> uri.host?.removePrefix("www.") ?: "Video"
    }

    private fun notifyListeners() = listeners.toList().forEach { it() }

    private const val LOOK_MS = 1000L
    /** Looks that must all agree before the picture shrinks: about 8 seconds. */
    private const val LOOKS = 8
    /** Brightness spread (0 to 255) a line may have and still count as a bar. */
    private const val FLAT = 14
}
