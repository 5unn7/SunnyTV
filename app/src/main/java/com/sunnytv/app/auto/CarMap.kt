package com.sunnytv.app.auto

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.widget.FrameLayout
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.GoogleMapOptions
import com.google.android.gms.maps.MapView
import com.google.android.gms.maps.StreetViewPanorama
import com.google.android.gms.maps.StreetViewPanoramaOptions
import com.google.android.gms.maps.StreetViewPanoramaView
import com.google.android.gms.maps.model.StreetViewPanoramaCamera
import com.google.android.gms.maps.model.StreetViewSource
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.MapColorScheme
import com.google.android.gms.maps.model.MapStyleOptions
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.JointType
import com.google.android.gms.maps.model.Marker
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.LatLngBounds
import com.google.android.gms.maps.model.Polyline
import com.google.android.gms.maps.model.PolylineOptions
import com.google.android.gms.maps.model.RoundCap
import com.sunnytv.app.BuildConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.tan

/**
 * The live map under the SunnyTV car home. Raster tiles (OpenStreetMap data in the
 * CARTO style) are drawn straight onto the car's private display, so it needs no map
 * SDK and no API key. Position comes from the phone and never leaves it, apart from
 * the tile requests themselves.
 */
@SuppressLint("StaticFieldLeak")
object CarMap {
    const val ATTRIBUTION = "© OpenStreetMap  © CARTO"
    private const val MIN_ZOOM = 3.0
    private const val MAX_ZOOM = 19.0
    private const val TILE_TTL_MS = 14L * 24 * 3600 * 1000

    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null

    // Camera. Follows the car until the driver pans.
    var lat = 0.0; private set
    var lon = 0.0; private set
    var zoom = 15.5; private set
    var follow = true; private set
    var fix: Location? = null; private set
    private var hasCamera = false

    private val views = mutableSetOf<View>()
    private fun redraw() = views.toList().forEach { it.postInvalidateOnAnimation() }

    fun init(ctx: Context) {
        if (app != null) return
        app = ctx.applicationContext
        val prefs = ctx.getSharedPreferences("car_map", Context.MODE_PRIVATE)
        if (prefs.contains("lat")) {
            lat = prefs.getFloat("lat", 0f).toDouble(); lon = prefs.getFloat("lon", 0f).toDouble()
        } else {
            // Never located yet: a wide view of the driver's part of the world, by time zone.
            lat = 40.0
            lon = (java.util.TimeZone.getDefault().rawOffset / 3_600_000.0 * 15.0).coerceIn(-170.0, 170.0)
            zoom = 3.5
        }
        hasCamera = true
    }

    // --- Location ----------------------------------------------------------------

    fun hasLocationAccess(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Approximate location (Android's "Approximate" choice) is off by up to 3 km: too coarse for a car map. */
    fun hasPreciseLocation(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private val listener = LocationListener { onFix(it) }
    private var listening = false

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        val ctx = app ?: return
        if (listening || !hasLocationAccess(ctx)) return
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return
        val precise = hasPreciseLocation(ctx)
        // GPS straight from the phone, every second; the fused and network fixes only
        // bridge the time until GPS locks on.
        val providers = buildList {
            if (precise) add(LocationManager.GPS_PROVIDER)
            if (Build.VERSION.SDK_INT >= 31 && lm.hasProvider(LocationManager.FUSED_PROVIDER)) add(LocationManager.FUSED_PROVIDER)
            else add(LocationManager.NETWORK_PROVIDER)
        }
        providers.forEach { p ->
            runCatching {
                lm.getLastKnownLocation(p)?.let { l ->
                    val age = (android.os.SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000_000L
                    if (age < 120 && (fix == null || l.accuracy < fix!!.accuracy)) onFix(l)
                }
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= 31) {
                    val req = android.location.LocationRequest.Builder(1000L)
                        .setQuality(android.location.LocationRequest.QUALITY_HIGH_ACCURACY)
                        .setMinUpdateDistanceMeters(0f).build()
                    lm.requestLocationUpdates(p, req, ctx.mainExecutor, listener)
                } else lm.requestLocationUpdates(p, 1000L, 0f, listener, Looper.getMainLooper())
                listening = true
            }
        }
    }

    private fun stopLocation() {
        if (!listening) return
        listening = false
        runCatching { app?.getSystemService(LocationManager::class.java)?.removeUpdates(listener) }
    }

    private fun onFix(l: Location) {
        // Network fixes are coarse: keep a recent GPS fix over them.
        val prev = fix
        // A coarse fix never replaces a good one that is still fresh.
        if (prev != null && l.accuracy > maxOf(prev.accuracy * 2, 25f) &&
            (l.elapsedRealtimeNanos - prev.elapsedRealtimeNanos) < 20_000_000_000L) return
        fix = l
        if (follow || prev == null) {
            if (prev == null && zoom < 10.0) zoom = 15.5
            lat = l.latitude; lon = l.longitude; hasCamera = true
            app?.getSharedPreferences("car_map", Context.MODE_PRIVATE)?.edit()
                ?.putFloat("lat", lat.toFloat())?.putFloat("lon", lon.toFloat())?.apply()
            google?.let { followCamera(it, l) }
        }
        movePuck(l)
        followStreet(l)
        Nav.update(l)
        redraw()
    }

    /** Called when the car home appears or the phone grants location. */
    fun refreshLocation() {
        if (views.isNotEmpty()) { stopLocation(); startLocation() }
        app?.let { ctx -> google?.let { showMyLocation(ctx, it) } }
    }

    // --- Google Maps -------------------------------------------------------------

    private var google: GoogleMap? = null

    /** Google Maps is used when this build has a Maps key and the phone has Play services. */
    fun usesGoogle(ctx: Context): Boolean = BuildConfig.GOOGLE_MAPS && runCatching {
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(ctx) == ConnectionResult.SUCCESS
    }.getOrDefault(false)

    /** Keeps the Google logo clear of the actions: the map's free area, in map pixels. */
    fun setInsets(left: Int, top: Int, right: Int, bottom: Int) { google?.setPadding(left, top, right, bottom) }

    /** Tilt for the 3D view: buildings stand up, the road ahead stretches out. */
    private const val TILT = 60f
    private const val FOLLOW_ZOOM = 17f

    /** 3D (tilted, buildings standing) or flat 2D. */
    var threeD = true; private set
    /** North up instead of the way the car drives. */
    var northUp = false; private set
    /** The camera's bearing, for the compass. */
    var bearing = 0f; private set
    var onBearing: ((Float) -> Unit)? = null
    private var driveZoom = 18.2f

    fun toggle3D() {
        threeD = !threeD
        CarHome.redraw()
        val map = google ?: return
        val f = fix
        if (follow && f != null) followCamera(map, f)
        else map.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder(map.cameraPosition)
            .tilt(if (threeD) TILT else 0f).build()), 600, null)
    }

    /** The compass: back to following the car if panned away, else north up or heading up. */
    fun compass() {
        val map = google ?: return
        if (!follow) { recenter(); return }
        northUp = !northUp
        CarHome.redraw()
        fix?.let { followCamera(map, it) } ?: map.animateCamera(CameraUpdateFactory.newCameraPosition(
            CameraPosition.Builder(map.cameraPosition).bearing(0f).build()), 600, null)
    }

    fun zoomStep(step: Int) {
        val map = google ?: return zoomBy(step.toDouble())
        if (Nav.mode == Nav.Mode.Driving) driveZoom = (driveZoom + step).coerceIn(14f, 20f)
        map.animateCamera(CameraUpdateFactory.zoomBy(step.toFloat()), 300, null)
    }

    /** Behind the car, looking the way it drives, like a car's own map. */
    private fun followCamera(map: GoogleMap, l: Location) {
        if (Nav.mode == Nav.Mode.Preview) return // The route overview stays put.
        val moving = l.hasBearing() && l.hasSpeed() && l.speed > 1.5f
        val driving = Nav.mode == Nav.Mode.Driving
        // Driving a route: a low chase camera close behind the car, road ahead up the screen.
        val z = if (driving) driveZoom else map.cameraPosition.zoom.let { if (it < 14f) FOLLOW_ZOOM else it }
        val bearing = when {
            northUp -> 0f
            moving -> l.bearing
            driving -> routeBearing(l) ?: map.cameraPosition.bearing
            else -> map.cameraPosition.bearing
        }
        map.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder()
            .target(LatLng(l.latitude, l.longitude)).zoom(z).tilt(if (!threeD) 0f else if (driving) 67.5f else TILT)
            .bearing(bearing).build()), 900, null)
    }

    /** Which way the route leads from here, for the camera when the car stands still. */
    private fun routeBearing(l: Location): Float? {
        val pts = Nav.route?.steps?.getOrNull(Nav.stepIndex)?.points ?: return null
        val ahead = pts.firstOrNull { Nav.dist(l.latitude, l.longitude, it.latitude, it.longitude) > 25 } ?: return null
        val a = Location("").apply { latitude = l.latitude; longitude = l.longitude }
        val b = Location("").apply { latitude = ahead.latitude; longitude = ahead.longitude }
        return a.bearingTo(b)
    }

    // --- Street View, the second view ------------------------------------------------

    /** Street View instead of the map, until switched back. */
    var streetView = false; private set
    private var panorama: StreetViewPanorama? = null
    private var panoAt: Location? = null

    fun toggleStreetView() {
        streetView = !streetView
        panoAt = null
        CarHome.changed()
        views.toList().forEach { v ->
            if (v is GoogleLayer) v.post { v.showStreet(streetView) }
        }
        fix?.let { followStreet(it) }
    }

    /** Moves Street View along with the car: a new panorama every 25 m, turned to the heading. */
    private fun followStreet(l: Location) {
        val p = panorama ?: return
        if (!streetView) return
        val moved = panoAt?.distanceTo(l) ?: Float.MAX_VALUE
        if (moved > 25f) {
            panoAt = l
            p.setPosition(LatLng(l.latitude, l.longitude), 60, StreetViewSource.OUTDOOR)
        }
        val heading = if (l.hasBearing() && l.hasSpeed() && l.speed > 1.5f) l.bearing
            else routeBearing(l) ?: p.panoramaCamera.bearing
        runCatching { p.animateTo(StreetViewPanoramaCamera(0f, 0f, heading), 600) }
    }

    // --- Route on the map ----------------------------------------------------------

    private var casing: Polyline? = null
    private var carDensity = 1.5f
    private var line: Polyline? = null

    /** Draws or clears the route and moves the camera for the navigation mode. */
    fun routeChanged() {
        val map = google ?: return
        val r = Nav.route
        casing?.remove(); line?.remove(); casing = null; line = null
        if (r == null) { fix?.let { followCamera(map, it) }; return }
        // The car display's own density, not the phone's: a crisp ribbon, not a marker stroke.
        val d = carDensity
        // A thin cyan line with a soft glow around it.
        casing = map.addPolyline(PolylineOptions().addAll(r.points).width(12 * d).color(0x3322D3EE)
            .jointType(JointType.ROUND).startCap(RoundCap()).endCap(RoundCap()).zIndex(1f))
        line = map.addPolyline(PolylineOptions().addAll(r.points).width(4 * d).color(0xFF3FE0FF.toInt())
            .jointType(JointType.ROUND).startCap(RoundCap()).endCap(RoundCap()).zIndex(2f))
        if (Nav.mode == Nav.Mode.Preview) {
            val b = LatLngBounds.builder()
            r.points.forEach { b.include(it) }
            fix?.let { b.include(LatLng(it.latitude, it.longitude)) }
            // The whole route, then tilted for depth.
            runCatching {
                map.moveCamera(CameraUpdateFactory.newLatLngBounds(b.build(), (40 * d).toInt()))
                val c = map.cameraPosition
                map.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder(c)
                    .zoom(c.zoom - 0.3f).tilt(if (threeD) 45f else 0f).build()), 900, null)
            }
        } else fix?.let { followCamera(map, it) }
    }

    /** Calm, deep navy styling at night: quiet roads, soft labels, buildings in relief. */
    private fun style(dark: Boolean): String {
        val land = if (dark) "#0c1220" else "#eef0f3"
        val road = if (dark) "#1b2638" else "#ffffff"
        val highway = if (dark) "#26344c" else "#dde2e8"
        val water = if (dark) "#060a13" else "#c8d5e2"
        val label = if (dark) "#7d8aa6" else "#5f6672"
        val halo = if (dark) "#0c1220" else "#eef0f3"
        val park = if (dark) "#0f1a1c" else "#e2ebe1"
        val building = if (dark) "#1a2438" else "#e2e5ea"
        val poi = if (dark) "#6f7c98" else "#6b7380"
        return """[
          {"elementType":"geometry","stylers":[{"color":"$land"}]},
          {"featureType":"road","elementType":"labels.icon","stylers":[{"visibility":"off"}]},
          {"elementType":"labels.text.fill","stylers":[{"color":"$label"}]},
          {"elementType":"labels.text.stroke","stylers":[{"color":"$halo"}]},
          {"featureType":"poi","elementType":"labels.text.fill","stylers":[{"color":"$poi"}]},
          {"featureType":"poi.business","elementType":"labels.icon","stylers":[{"visibility":"on"},{"saturation":-40},{"lightness":${if (dark) -10 else 10}}]},
          {"featureType":"poi.park","elementType":"geometry","stylers":[{"visibility":"on"},{"color":"$park"}]},
          {"featureType":"transit","stylers":[{"visibility":"off"}]},
          {"featureType":"administrative","elementType":"geometry","stylers":[{"visibility":"off"}]},
          {"featureType":"administrative.neighborhood","elementType":"labels","stylers":[{"visibility":"off"}]},
          {"featureType":"administrative.land_parcel","stylers":[{"visibility":"off"}]},
          {"featureType":"landscape.man_made","elementType":"geometry","stylers":[{"color":"$building"}]},
          {"featureType":"road","elementType":"geometry","stylers":[{"color":"$road"}]},
          {"featureType":"road.highway","elementType":"geometry","stylers":[{"color":"$highway"}]},
          {"featureType":"road","elementType":"geometry.stroke","stylers":[{"visibility":"off"}]},
          {"featureType":"water","elementType":"geometry","stylers":[{"color":"$water"}]},
          {"featureType":"water","elementType":"labels","stylers":[{"visibility":"off"}]}
        ]"""
    }

    /** Our own car marker, a glowing arrow, instead of Google's blue dot. */
    private var puck: Marker? = null
    private var puckBearing = 0f

    private fun showMyLocation(ctx: Context, map: GoogleMap) {
        if (hasLocationAccess(ctx)) fix?.let { movePuck(it) }
    }

    private fun movePuck(l: Location) {
        val map = google ?: return
        if (l.hasBearing() && l.hasSpeed() && l.speed > 1.5f) puckBearing = l.bearing
        else if (Nav.mode == Nav.Mode.Driving) routeBearing(l)?.let { puckBearing = it }
        val at = LatLng(l.latitude, l.longitude)
        val p = puck
        if (p == null) {
            puck = runCatching {
                map.addMarker(MarkerOptions().position(at).flat(true).anchor(0.5f, 0.5f).rotation(puckBearing)
                    .zIndex(10f).icon(BitmapDescriptorFactory.fromBitmap(puckBitmap(carDensity))))
            }.getOrNull()
        } else { p.position = at; p.rotation = puckBearing }
    }

    private fun puckBitmap(d: Float): Bitmap {
        val size = (44 * d).toInt()
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val mid = size / 2f
        val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = android.graphics.RadialGradient(mid, mid, mid, intArrayOf(0x6622D3EE, 0x2222D3EE, 0x0022D3EE),
                floatArrayOf(0f, 0.55f, 1f), android.graphics.Shader.TileMode.CLAMP)
        }
        c.drawCircle(mid, mid, mid, glow)
        val r = 9 * d
        val arrow = Path().apply {
            moveTo(mid, mid - r * 1.35f); lineTo(mid + r, mid + r * 1.05f)
            lineTo(mid, mid + r * 0.5f); lineTo(mid - r, mid + r * 1.05f); close()
        }
        c.drawPath(arrow, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3FE0FF.toInt() })
        c.drawPath(arrow, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 1.6f * d; strokeJoin = Paint.Join.ROUND
        })
        return b
    }

    /** Google's map on the car screen. Gestures come from Android Auto, not touch. */
    @SuppressLint("ViewConstructor")
    class GoogleLayer(context: Context, private val dark: Boolean) : FrameLayout(context) {
        private val view = MapView(context, GoogleMapOptions()
            .compassEnabled(false).mapToolbarEnabled(false).zoomControlsEnabled(false)
            .rotateGesturesEnabled(false).tiltGesturesEnabled(false)
            .camera(CameraPosition.Builder().target(LatLng(lat, lon))
                .zoom(if (zoom < 10.0) zoom.toFloat() else FOLLOW_ZOOM).tilt(if (zoom < 10.0) 0f else TILT).build()))
        private var live = false

        /** The second view: Street View at the car's spot, facing the way it drives. */
        private val street = StreetViewPanoramaView(context, StreetViewPanoramaOptions()
            .userNavigationEnabled(false).zoomGesturesEnabled(false).panningGesturesEnabled(false)
            .streetNamesEnabled(true).position(LatLng(lat, lon), 60, StreetViewSource.OUTDOOR))

        init {
            carDensity = resources.displayMetrics.density
            addView(street, LayoutParams(-1, -1))
            addView(view, LayoutParams(-1, -1))
            street.visibility = if (streetView) VISIBLE else GONE
            view.visibility = if (streetView) GONE else VISIBLE
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            views.add(this)
            live = true
            view.onCreate(null); view.onStart(); view.onResume()
            street.onCreate(null); street.onStart(); street.onResume()
            street.getStreetViewPanoramaAsync { p ->
                if (!live) return@getStreetViewPanoramaAsync
                panorama = p
                panoAt = null
                fix?.let { followStreet(it) }
            }
            view.getMapAsync { map ->
                if (!live) return@getMapAsync
                google = map
                // A JSON style only applies with the color scheme left on its default.
                val styled = runCatching { map.setMapStyle(MapStyleOptions(style(dark))) }.getOrDefault(false)
                if (!styled) map.mapColorScheme = if (dark) MapColorScheme.DARK else MapColorScheme.LIGHT
                map.isIndoorEnabled = false
                map.uiSettings.isMyLocationButtonEnabled = false
                map.uiSettings.isIndoorLevelPickerEnabled = false
                map.uiSettings.setAllGesturesEnabled(false)
                map.isBuildingsEnabled = true
                map.setOnCameraMoveListener {
                    bearing = map.cameraPosition.bearing
                    onBearing?.invoke(bearing)
                }
                map.setOnCameraIdleListener {
                    val c = map.cameraPosition
                    lat = c.target.latitude; lon = c.target.longitude; zoom = c.zoom.toDouble()
                }
                showMyLocation(context, map)
                fix?.let { if (follow) followCamera(map, it) }
                routeChanged()
                CarHome.changed() // Re-applies the insets now that the map exists.
            }
            startLocation()
        }

        fun showStreet(on: Boolean) {
            street.visibility = if (on) VISIBLE else GONE
            view.visibility = if (on) GONE else VISIBLE
        }

        override fun onDetachedFromWindow() {
            live = false
            google = null
            puck = null
            panorama = null
            casing = null; line = null
            runCatching { street.onPause(); street.onStop(); street.onDestroy() }
            views.remove(this)
            if (views.isEmpty()) stopLocation()
            runCatching { view.onPause(); view.onStop(); view.onDestroy() }
            super.onDetachedFromWindow()
        }
    }

    // --- Camera ------------------------------------------------------------------

    /** Px per tile of the tile map on the car screen, for panning by screen distance. */
    private var tilePx = 256f

    fun pan(dx: Float, dy: Float) {
        google?.let {
            if (follow) { follow = false; CarHome.redraw() }
            it.moveCamera(CameraUpdateFactory.scrollBy(dx, dy)); return
        }
        if (!hasCamera) return
        val n = 2.0.pow(zoom) * tilePx
        val x = lonToX(lon) * n + dx
        val y = (latToY(lat) * n + dy).coerceIn(0.0, n)
        lon = xToLon(((x / n) % 1.0 + 1.0) % 1.0)
        lat = yToLat(y / n)
        follow = false
        redraw()
    }

    fun scale(factor: Float) {
        if (factor <= 0f) return
        google?.let { it.moveCamera(CameraUpdateFactory.zoomBy(log2(factor))); return }
        zoom = (zoom + log2(factor.toDouble())).coerceIn(MIN_ZOOM, MAX_ZOOM)
        redraw()
    }

    fun zoomBy(steps: Double) { zoom = (zoom + steps).coerceIn(MIN_ZOOM, MAX_ZOOM); redraw() }

    fun recenter() {
        if (!follow) CarHome.redraw()
        follow = true
        fix?.let { lat = it.latitude; lon = it.longitude; hasCamera = true }
        if (zoom < 13.0) zoom = 15.5
        google?.let { g -> fix?.let { followCamera(g, it) } ?: g.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(lat, lon), zoom.toFloat())) }
        redraw()
    }

    // --- Tiles -------------------------------------------------------------------

    private val cache = object : LruCache<String, Bitmap>(36 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val loading = mutableSetOf<String>()
    private val pool = Executors.newFixedThreadPool(4) { Thread(it, "sunny-map-tiles").apply { isDaemon = true } }

    private val retry = Runnable { redraw() }

    private fun key(dark: Boolean, z: Int, x: Int, y: Int) = "${if (dark) "d" else "l"}/$z/$x/$y"

    private fun tile(dark: Boolean, z: Int, x: Int, y: Int): Bitmap? {
        val k = key(dark, z, x, y)
        cache.get(k)?.let { return it }
        synchronized(loading) { if (!loading.add(k)) return null }
        pool.execute {
            val bmp = runCatching { fetch(dark, z, x, y) }.getOrNull()
            synchronized(loading) { loading.remove(k) }
            if (bmp != null) { cache.put(k, bmp); main.post { redraw() } }
            // Offline or a server hiccup: try again shortly, so the map fills in once the network is back.
            else main.removeCallbacks(retry).also { main.postDelayed(retry, 5000) }
        }
        return null
    }

    private fun fetch(dark: Boolean, z: Int, x: Int, y: Int): Bitmap? {
        val ctx = app ?: return null
        val file = File(ctx.cacheDir, "map/${key(dark, z, x, y)}.png")
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
        if (file.exists() && System.currentTimeMillis() - file.lastModified() < TILE_TTL_MS) {
            BitmapFactory.decodeFile(file.path, opts)?.let { return it }
        }
        val style = if (dark) "dark_all" else "rastertiles/voyager"
        val sub = "abcd"[(x + y) and 3]
        val c = URL("https://$sub.basemaps.cartocdn.com/$style/$z/$x/$y@2x.png").openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        c.setRequestProperty("User-Agent", "SunnyTV Android")
        return try {
            if (c.responseCode != 200) return if (file.exists()) BitmapFactory.decodeFile(file.path, opts) else null
            val bytes = c.inputStream.use { it.readBytes() }
            file.parentFile?.mkdirs()
            runCatching { file.writeBytes(bytes) }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (t: Throwable) {
            // Offline: an older tile beats an empty map.
            if (file.exists()) BitmapFactory.decodeFile(file.path, opts) else null
        } finally { c.disconnect() }
    }

    private fun lonToX(lon: Double) = (lon + 180.0) / 360.0
    private fun latToY(lat: Double): Double {
        val r = Math.toRadians(lat.coerceIn(-85.0, 85.0))
        return (1.0 - ln(tan(r) + 1.0 / kotlin.math.cos(r)) / PI) / 2.0
    }
    private fun xToLon(x: Double) = x * 360.0 - 180.0
    private fun yToLat(y: Double) = Math.toDegrees(atan(sinh(PI * (1.0 - 2.0 * y))))

    /** The map surface. [dark] follows the car's day and night mode. */
    @SuppressLint("ViewConstructor")
    class MapView(context: Context, private val dark: Boolean) : View(context) {
        private val tilePx = 256f * resources.displayMetrics.density
        private val bg = if (dark) Color.rgb(14, 14, 14) else Color.rgb(242, 239, 233)
        private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dst = RectF()
        private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(60, 61, 139, 255) }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(61, 139, 255) }
        private val arrow = Path()

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            views.add(this)
            CarMap.tilePx = tilePx
            startLocation()
        }

        override fun onDetachedFromWindow() {
            views.remove(this)
            if (views.isEmpty()) stopLocation()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(bg)
            if (!hasCamera) return
            val z = floor(zoom).toInt()
            val s = 2.0.pow(zoom - z).toFloat()
            val n = 1 shl z
            val world = n * tilePx.toDouble()
            val cx = lonToX(lon) * world
            val cy = latToY(lat) * world
            val size = tilePx * s
            val x0 = floor((cx - width / 2.0 / s) / tilePx).toInt()
            val x1 = floor((cx + width / 2.0 / s) / tilePx).toInt()
            val y0 = floor((cy - height / 2.0 / s) / tilePx).toInt().coerceAtLeast(0)
            val y1 = floor((cy + height / 2.0 / s) / tilePx).toInt().coerceAtMost(n - 1)
            for (ty in y0..y1) for (tx in x0..x1) {
                val wx = ((tx % n) + n) % n
                val left = (width / 2.0 + (tx * tilePx - cx) * s).toFloat()
                val top = (height / 2.0 + (ty * tilePx - cy) * s).toFloat()
                dst.set(left, top, left + size, top + size)
                val b = tile(dark, z, wx, ty)
                if (b != null) { canvas.drawBitmap(b, null, dst, tilePaint); continue }
                // While a tile loads, stretch its parent if we have it.
                if (z > 0) cache.get(key(dark, z - 1, wx / 2, ty / 2))?.let { p ->
                    val hw = p.width / 2; val hh = p.height / 2
                    val src = android.graphics.Rect((wx % 2) * hw, (ty % 2) * hh, (wx % 2) * hw + hw, (ty % 2) * hh + hh)
                    canvas.drawBitmap(p, src, dst, tilePaint)
                }
            }
            fix?.let { drawPosition(canvas, it, world, cx, cy, s) }
        }

        private fun drawPosition(canvas: Canvas, l: Location, world: Double, cx: Double, cy: Double, s: Float) {
            val px = (width / 2.0 + (lonToX(l.longitude) * world - cx) * s).toFloat()
            val py = (height / 2.0 + (latToY(l.latitude) * world - cy) * s).toFloat()
            val r = 9f * resources.displayMetrics.density
            canvas.drawCircle(px, py, r * 2.6f, halo)
            if (l.hasBearing() && l.hasSpeed() && l.speed > 1.5f) {
                // Moving: an arrow pointing the way the car is heading.
                arrow.reset()
                arrow.moveTo(0f, -r * 1.7f); arrow.lineTo(r * 1.25f, r * 1.2f)
                arrow.lineTo(0f, r * 0.55f); arrow.lineTo(-r * 1.25f, r * 1.2f); arrow.close()
                canvas.save(); canvas.translate(px, py); canvas.rotate(l.bearing)
                ring.style = Paint.Style.STROKE; ring.strokeWidth = r * 0.35f; ring.strokeJoin = Paint.Join.ROUND
                canvas.drawPath(arrow, ring); canvas.drawPath(arrow, dot)
                ring.style = Paint.Style.FILL
                canvas.restore()
            } else {
                canvas.drawCircle(px, py, r * 1.25f, ring)
                canvas.drawCircle(px, py, r, dot)
            }
        }
    }
}
