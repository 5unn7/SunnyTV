package com.sunnytv.app.auto

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.os.Handler
import android.os.Looper
import com.google.android.gms.maps.model.LatLng
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Search, routes and turn-by-turn on the car map. Places API (New) finds the place,
 * Routes API draws the way there, and guidance follows the phone's GPS along the
 * route's steps. Uses the same Maps key, which must also allow those two APIs.
 */
@SuppressLint("StaticFieldLeak")
object Nav {
    class Place(val id: String, val name: String, val address: String, val lat: Double, val lng: Double)
    class Step(val instruction: String, val maneuver: String, val meters: Int, val points: List<LatLng>)
    class Route(val place: Place, val meters: Int, val seconds: Int, val points: List<LatLng>, val steps: List<Step>)

    enum class Mode { Idle, Preview, Driving }

    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newSingleThreadExecutor { Thread(it, "sunny-nav").apply { isDaemon = true } }
    private var app: Context? = null

    @Volatile var mode = Mode.Idle; private set
    @Volatile var route: Route? = null; private set
    @Volatile var busy: String? = null; private set

    // Live guidance.
    var stepIndex = 0; private set
    var toManeuver = 0; private set
    var remainingMeters = 0; private set
    var remainingSeconds = 0; private set
    private var offRoute = 0

    val listeners = mutableSetOf<() -> Unit>()
    /** State changed (search, route, mode): everything refreshes, the map redraws the route. */
    private fun changed() = main.post {
        listeners.toList().forEach { it() }
        CarHome.changed()
        CarMap.routeChanged()
    }

    /** Progress along the route: only the cards on the map refresh. */
    private fun progressed() = main.post { CarHome.redraw() }

    fun init(ctx: Context) { if (app == null) app = ctx.applicationContext }

    // --- Search --------------------------------------------------------------------

    /** Places near the car for [query]. [nearby] ranks the closest first (fuel, parking, food). Blocking. */
    fun search(query: String, near: Location?, nearby: Boolean = false): Result<List<Place>> = runCatching {
        val body = JSONObject().put("textQuery", query).put("pageSize", if (nearby) 10 else 8)
        if (near != null) body.put("locationBias", JSONObject().put("circle", JSONObject()
            .put("center", JSONObject().put("latitude", near.latitude).put("longitude", near.longitude))
            .put("radius", if (nearby) 5000.0 else 30000.0)))
        if (nearby && near != null) body.put("rankPreference", "DISTANCE")
        val json = post("https://places.googleapis.com/v1/places:searchText",
            "places.id,places.displayName,places.formattedAddress,places.location", body)
        val arr = json.optJSONArray("places") ?: JSONArray()
        (0 until arr.length()).map { i ->
            val p = arr.getJSONObject(i)
            val loc = p.getJSONObject("location")
            Place(p.getString("id"), p.optJSONObject("displayName")?.optString("text") ?: "Place",
                p.optString("formattedAddress"), loc.getDouble("latitude"), loc.getDouble("longitude"))
        }
    }

    // --- Saved places: Home, Work, Favorites -----------------------------------------

    private fun prefs() = app?.getSharedPreferences("car_places", Context.MODE_PRIVATE)

    private fun Place.json() = JSONObject().put("id", id).put("name", name).put("address", address).put("lat", lat).put("lng", lng)
    private fun JSONObject.place() = Place(getString("id"), optString("name"), optString("address"), getDouble("lat"), getDouble("lng"))

    fun saved(kind: String): Place? = prefs()?.getString(kind, null)?.let { runCatching { JSONObject(it).place() }.getOrNull() }

    fun save(kind: String, place: Place) {
        prefs()?.edit()?.putString(kind, place.json().toString())?.apply()
        etas.remove(kind)
        CarHome.changed()
    }

    val favorites: List<Place> get() = prefs()?.getString("favorites", null)?.let { s ->
        runCatching { JSONArray(s).let { a -> (0 until a.length()).map { a.getJSONObject(it).place() } } }.getOrNull()
    } ?: emptyList()

    fun isFavorite(p: Place) = favorites.any { it.id == p.id }

    fun toggleFavorite(p: Place) {
        val list = favorites.toMutableList()
        if (!list.removeAll { it.id == p.id }) list.add(0, p)
        prefs()?.edit()?.putString("favorites", JSONArray(list.map { it.json() }).toString())?.apply()
        CarHome.redraw()
    }

    /** Drive time to Home and Work for their chips, refreshed every 10 minutes at most. */
    private val etas = mutableMapOf<String, Pair<Long, Int>>()
    private val etaLoading = mutableSetOf<String>()

    fun eta(kind: String): Int? {
        val place = saved(kind) ?: return null
        val cached = etas[kind]
        val from = CarMap.fix
        val stale = cached == null || System.currentTimeMillis() - cached.first > 10 * 60_000
        if (stale && from != null && etaLoading.add(kind)) net.execute {
            val r = runCatching { computeRoute(from, place, steps = false) }
            main.post {
                etaLoading.remove(kind)
                r.onSuccess { etas[kind] = System.currentTimeMillis() to it.seconds; CarHome.redraw() }
                    .onFailure { etas[kind] = System.currentTimeMillis() to (cached?.second ?: -1) }
            }
        }
        return cached?.second?.takeIf { it >= 0 }
    }

    // --- Routes --------------------------------------------------------------------

    /** Plans a route to [place] and shows it on the map for a look before driving. */
    fun preview(place: Place) {
        val from = CarMap.fix ?: return fail("Waiting for your location")
        busy = "Finding the way"; changed()
        net.execute {
            val r = runCatching { computeRoute(from, place) }
            main.post {
                busy = null
                r.onSuccess { route = it; mode = Mode.Preview; changed() }
                    .onFailure { fail(it.message ?: "Couldn't find a route") }
            }
        }
    }

    fun go() {
        val r = route ?: return
        mode = Mode.Driving
        stepIndex = 0; offRoute = 0
        remainingMeters = r.meters; remainingSeconds = r.seconds; toManeuver = r.steps.firstOrNull()?.meters ?: 0
        CarMap.fix?.let { update(it) }
        changed()
    }

    fun end() {
        mode = Mode.Idle; route = null; busy = null
        changed()
    }

    private fun fail(message: String) {
        busy = null
        CarHome.show(message)
        changed()
    }

    private fun computeRoute(from: Location, place: Place, steps: Boolean = true): Route {
        val body = JSONObject()
            .put("origin", JSONObject().put("location", JSONObject().put("latLng",
                JSONObject().put("latitude", from.latitude).put("longitude", from.longitude))
                .apply { if (from.hasBearing()) put("heading", from.bearing.toInt()) }))
            .put("destination", JSONObject().put("placeId", place.id))
            .put("travelMode", "DRIVE")
            .put("routingPreference", "TRAFFIC_AWARE")
            .put("polylineQuality", "HIGH_QUALITY")
        val json = post("https://routes.googleapis.com/directions/v2:computeRoutes",
            if (!steps) "routes.duration,routes.distanceMeters,routes.polyline.encodedPolyline"
            else "routes.duration,routes.distanceMeters,routes.polyline.encodedPolyline," +
                "routes.legs.steps.distanceMeters,routes.legs.steps.polyline.encodedPolyline," +
                "routes.legs.steps.navigationInstruction", body)
        val r = json.optJSONArray("routes")?.optJSONObject(0) ?: error("No route to ${place.name}")
        val list = mutableListOf<Step>()
        val legs = r.optJSONArray("legs") ?: JSONArray()
        for (i in 0 until legs.length()) {
            val ss = legs.getJSONObject(i).optJSONArray("steps") ?: continue
            for (j in 0 until ss.length()) {
                val s = ss.getJSONObject(j)
                val ni = s.optJSONObject("navigationInstruction")
                list += Step(ni?.optString("instructions") ?: "", ni?.optString("maneuver") ?: "",
                    s.optInt("distanceMeters"), decode(s.getJSONObject("polyline").getString("encodedPolyline")))
            }
        }
        return Route(place, r.optInt("distanceMeters"), r.optString("duration", "0s").removeSuffix("s").toDoubleOrNull()?.toInt() ?: 0,
            decode(r.getJSONObject("polyline").getString("encodedPolyline")), list)
    }

    // --- Guidance ------------------------------------------------------------------

    /** Called for every GPS fix while driving a route. */
    fun update(l: Location) {
        val r = route ?: return
        if (mode != Mode.Driving || r.steps.isEmpty()) return
        // The step the car is on: the nearest point among this step and the next two.
        var best = Double.MAX_VALUE; var bestStep = stepIndex; var bestPoint = 0
        for (s in stepIndex until minOf(stepIndex + 3, r.steps.size)) {
            val pts = r.steps[s].points
            for (k in pts.indices) {
                val d = dist(l.latitude, l.longitude, pts[k].latitude, pts[k].longitude)
                if (d < best) { best = d; bestStep = s; bestPoint = k }
            }
        }
        val dest = r.points.last()
        if (dist(l.latitude, l.longitude, dest.latitude, dest.longitude) < 30) {
            CarHome.show("You've arrived at ${r.place.name}")
            end(); return
        }
        if (best > 60) {
            if (++offRoute >= 3) { offRoute = 0; reroute(l, r.place); return }
        } else offRoute = 0
        stepIndex = bestStep
        val pts = r.steps[stepIndex].points
        var along = 0.0
        for (k in bestPoint until pts.size - 1) along += dist(pts[k].latitude, pts[k].longitude, pts[k + 1].latitude, pts[k + 1].longitude)
        toManeuver = along.toInt()
        remainingMeters = toManeuver + r.steps.drop(stepIndex + 1).sumOf { it.meters }
        remainingSeconds = if (r.meters > 0) (r.seconds.toLong() * remainingMeters / r.meters).toInt() else 0
        progressed()
    }

    /** How far along the route the car is, 0 to 1. */
    val progress: Float get() = route?.meters?.takeIf { it > 0 }?.let { (1f - remainingMeters.toFloat() / it).coerceIn(0f, 1f) } ?: 0f

    /** The instruction drivers act on: the turn at the end of the current step. */
    val nextStep: Step? get() = route?.steps?.getOrNull(stepIndex + 1) ?: route?.steps?.lastOrNull()

    private fun reroute(l: Location, place: Place) {
        busy = "Rerouting"; changed()
        net.execute {
            val r = runCatching { computeRoute(l, place) }
            main.post {
                busy = null
                r.onSuccess { route = it; stepIndex = 0; changed() }
            }
        }
    }

    // --- Helpers -------------------------------------------------------------------

    private fun key(ctx: Context): String = runCatching {
        @Suppress("DEPRECATION")
        ctx.packageManager.getApplicationInfo(ctx.packageName, PackageManager.GET_META_DATA)
            .metaData.getString("com.google.android.geo.API_KEY") ?: ""
    }.getOrDefault("")

    /** SHA-1 of this app's signature, which the key's Android restriction checks. */
    private fun cert(ctx: Context): String = runCatching {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val sig = info.signingInfo!!.apkContentsSigners[0].toByteArray()
        MessageDigest.getInstance("SHA-1").digest(sig).joinToString("") { "%02X".format(it) }
    }.getOrDefault("")

    private fun post(url: String, fields: String, body: JSONObject): JSONObject {
        val ctx = app ?: error("Not ready")
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 15_000
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("X-Goog-Api-Key", key(ctx))
        c.setRequestProperty("X-Goog-FieldMask", fields)
        c.setRequestProperty("X-Android-Package", ctx.packageName)
        c.setRequestProperty("X-Android-Cert", cert(ctx))
        try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) {
                com.sunnytv.app.CrashLog.note(ctx, "Maps $url: $code $text")
                error(if (code == 403) "Turn on Places API and Routes API for your Maps key" else "Maps error $code")
            }
            return JSONObject(text)
        } finally { c.disconnect() }
    }

    fun dist(aLat: Double, aLng: Double, bLat: Double, bLng: Double): Double {
        val out = FloatArray(1)
        Location.distanceBetween(aLat, aLng, bLat, bLng, out)
        return out[0].toDouble()
    }

    private fun decode(s: String): List<LatLng> {
        val out = ArrayList<LatLng>()
        var i = 0; var lat = 0; var lng = 0
        while (i < s.length) {
            for (axis in 0..1) {
                var shift = 0; var result = 0; var b: Int
                do { b = s[i++].code - 63; result = result or ((b and 0x1f) shl shift); shift += 5 } while (b >= 0x20)
                val d = if ((result and 1) != 0) (result shr 1).inv() else result shr 1
                if (axis == 0) lat += d else lng += d
            }
            out += LatLng(lat / 1e5, lng / 1e5)
        }
        return out
    }

    fun distanceText(m: Int): String = when {
        m >= 1000 -> String.format(java.util.Locale.US, "%.1f km", m / 1000.0)
        m >= 100 -> "${(m / 50) * 50} m"
        else -> "${(m / 10) * 10} m"
    }

    fun durationText(s: Int): String {
        val min = (s + 59) / 60
        return if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
    }

    fun arrivalText(s: Int): String =
        java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(System.currentTimeMillis() + s * 1000L))

    /** Material Symbols icon for a Routes API maneuver. */
    fun icon(maneuver: String): Int = when (maneuver) {
        "TURN_LEFT" -> com.sunnytv.app.R.drawable.ic_ms_turn_left
        "TURN_RIGHT" -> com.sunnytv.app.R.drawable.ic_ms_turn_right
        "TURN_SLIGHT_LEFT" -> com.sunnytv.app.R.drawable.ic_ms_turn_slight_left
        "TURN_SLIGHT_RIGHT" -> com.sunnytv.app.R.drawable.ic_ms_turn_slight_right
        "TURN_SHARP_LEFT" -> com.sunnytv.app.R.drawable.ic_ms_turn_sharp_left
        "TURN_SHARP_RIGHT" -> com.sunnytv.app.R.drawable.ic_ms_turn_sharp_right
        "UTURN_LEFT" -> com.sunnytv.app.R.drawable.ic_ms_u_turn_left
        "UTURN_RIGHT" -> com.sunnytv.app.R.drawable.ic_ms_u_turn_right
        "ROUNDABOUT_LEFT" -> com.sunnytv.app.R.drawable.ic_ms_roundabout_left
        "ROUNDABOUT_RIGHT" -> com.sunnytv.app.R.drawable.ic_ms_roundabout_right
        "MERGE" -> com.sunnytv.app.R.drawable.ic_ms_merge
        "FORK_LEFT" -> com.sunnytv.app.R.drawable.ic_ms_fork_left
        "FORK_RIGHT" -> com.sunnytv.app.R.drawable.ic_ms_fork_right
        "RAMP_LEFT" -> com.sunnytv.app.R.drawable.ic_ms_ramp_left
        "RAMP_RIGHT" -> com.sunnytv.app.R.drawable.ic_ms_ramp_right
        "" -> com.sunnytv.app.R.drawable.ic_ms_flag
        else -> com.sunnytv.app.R.drawable.ic_ms_straight
    }

    /** Short street-level text from an instruction like "Turn left onto Grant Ave". */
    fun street(instruction: String): String =
        Regex("(?:onto|on|toward|towards)\\s+(.+)", RegexOption.IGNORE_CASE).find(instruction)?.groupValues?.get(1)
            ?.substringBefore("\n")?.trim() ?: instruction.substringBefore("\n")
}
