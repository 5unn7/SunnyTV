package com.sunnytv.app

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sunnytv.app.auto.AutoMirrorService
import com.sunnytv.app.install.Adb
import com.sunnytv.app.install.PairingService
import com.sunnytv.app.install.PlayInstall
import com.sunnytv.app.auto.CarApps
import com.sunnytv.app.auto.CarPlayer
import com.sunnytv.app.privacy.MessagingApps
import androidx.compose.foundation.Image
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import com.sunnytv.app.auto.Landscape
import com.sunnytv.app.auto.ProjectionHolder
import com.sunnytv.app.auto.CarHome
import com.sunnytv.app.auto.CarMap
import com.sunnytv.app.privacy.ForegroundWatcher
import com.sunnytv.app.ui.Brand
import com.sunnytv.app.ui.SunnyTheme
import com.sunnytv.app.update.Updater
import kotlin.concurrent.thread

/** Phone app: cast to Android Auto, with privacy on by default. */
class MainActivity : ComponentActivity() {

    private val prefs by lazy { getSharedPreferences("sunnytv", MODE_PRIVATE) }

    private var casting by mutableStateOf(false)
    private var usageAccess by mutableStateOf(false)
    /** Optional: mute notifications with Do Not Disturb during whole-screen casting. */
    private var muteWanted by mutableStateOf(false)
    private var dndAccess by mutableStateOf(false)
    private val muting get() = muteWanted && dndAccess
    private var muteBannerDismissed by mutableStateOf(false)
    private var wholeScreen by mutableStateOf(false)
    private var update by mutableStateOf<Updater.Release?>(null)
    private var updating by mutableStateOf(false)
    private var nowPlaying by mutableStateOf<String?>(null)
    private var playerPaused by mutableStateOf(false)
    private var carConnected by mutableStateOf(false)
    private var fill by mutableStateOf(true)
    private var isVideoPlaying by mutableStateOf(false)
    /** Turn the phone sideways while mirroring so the car screen is filled. */
    private var landscapeWanted by mutableStateOf(true)
    private var rotateAccess by mutableStateOf(false)
    private var rotateBannerDismissed by mutableStateOf(false)

    /** The app open on its own car screen, if any. */
    private var appOnCar by mutableStateOf<String?>(null)
    private var appError by mutableStateOf<String?>(null)
    private var carAppsReady by mutableStateOf(false)
    private var carAppsPreparing by mutableStateOf(false)

    /** Which phone page is open; the car can ask for one (setup) too. */
    private var page by mutableStateOf("home")
    private var showSetup by mutableStateOf(false)

    private val playerChanged: () -> Unit = {
        runOnUiThread {
            appOnCar = if (CarApps.active) CarApps.label else null
            carAppsReady = CarApps.ready
            carAppsPreparing = CarApps.preparing
            hasCrashLog = CrashLog.has(this)
            appError = CarApps.failed
            nowPlaying = CarPlayer.nowPlaying
            playerPaused = CarPlayer.isPaused
            carConnected = CarPlayer.hasCar
            fill = CarPlayer.fill
            isVideoPlaying = CarPlayer.isVideo
        }
    }

    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            CarPlayer.play(this, uri)
        }
    }

    /** Android 14+ can share a single app; older phones share the whole screen. */
    private val canShareOneApp = Build.VERSION.SDK_INT >= 34

    private val consent = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            val whole = wholeScreen || !canShareOneApp || oneTap
            AutoMirrorService.start(this, res.resultCode, res.data!!, whole, whole && muting)
            casting = true
            // Started from the car with one tap: get out of the way on the phone.
            if (oneTap) { oneTap = false; moveTaskToBack(true) }
        } else {
            oneTap = false
            // The car is showing "Approve on your phone": tell it the answer was no.
            CarHome.shareDeclined()
        }
    }

    /** Mirroring started by one tap on the car: the shell allowed capture, so no prompt shows. */
    private var oneTap = false

    /** Requests from the car screen that need the phone: location for the map, or setup. */
    private fun handleCarAsk(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_ASK_LOCATION, false) == true && !CarMap.hasPreciseLocation(this)) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 3)
        }
        if (i?.getBooleanExtra(EXTRA_OPEN_SETUP, false) == true) { page = "settings"; showSetup = true }
        oneTap = i?.getBooleanExtra(EXTRA_ONE_TAP, false) == true
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 3) {
            // Android stops asking after two refusals: open SunnyTV's settings instead.
            if (!CarMap.hasPreciseLocation(this) && !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)) {
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
            }
            CarMap.init(this); CarMap.refreshLocation(); CarHome.changed()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wholeScreen = prefs.getBoolean("whole_screen", false)
        muteWanted = prefs.getBoolean("mute_notifications", false)
        landscapeWanted = Landscape.wanted(this)
        CarPlayer.init(this)
        CarPlayer.listeners.add(playerChanged)
        CarApps.listeners.add(playerChanged)
        PairingService.listeners.add(pairingChanged)
        handleShare(intent)
        handleCarAsk(intent)
        val fromCar = intent?.getBooleanExtra(EXTRA_START_AUTO, false) == true

        setContent {
            SunnyTheme {
                var accepted by remember { mutableStateOf(prefs.getBoolean("notice_ok", false)) }
                BackHandler(enabled = page != "home") { page = if (page == "help-from-settings") "settings" else "home" }
                Surface(Modifier.fillMaxSize()) {
                    when {
                        !accepted -> Notice { prefs.edit().putBoolean("notice_ok", true).apply(); accepted = true }
                        page == "help" -> Help(onBack = { page = "home" })
                        page == "help-from-settings" -> Help(onBack = { page = "settings" })
                        page == "settings" -> SettingsScreen(onBack = { page = "home" }, onHelp = { page = "help-from-settings" })
                        else -> Home(onHelp = { page = "help" }, onSettings = { page = "settings" })
                    }
                }
            }
        }
        if (fromCar && prefs.getBoolean("notice_ok", false)) startCasting()

        thread(name = "sunny-update") {
            val r = Updater.check(BuildConfig.VERSION_NAME)
            runOnUiThread { update = r }
        }
    }

    /** Why the last update attempt stopped, shown under the Update button. */
    private var updateError by mutableStateOf<String?>(null)

    private fun installUpdate(r: Updater.Release, viaShell: Boolean = adbPaired && PlayInstall.shellSupported) {
        if (!viaShell && Updater.needsInstallPermission(this)) { Updater.openInstallPermission(this); return }
        updating = true
        updateError = null
        thread(name = "sunny-update-download") {
            runCatching { Updater.download(this, r) }
                .onSuccess { file -> runOnUiThread { installForAuto(file, viaShell) } }
                .onFailure { e ->
                    CrashLog.note(this, "Update download: $e")
                    runOnUiThread { updating = false; updateError = "Download failed. Check your connection and try again" }
                }
        }
    }

    // --- Show in Android Auto -------------------------------------------------

    private var autoMarked by mutableStateOf(false)
    private var hasCrashLog by mutableStateOf(false)
    private var autoTried by mutableStateOf(false)
    private var adbPaired by mutableStateOf(false)
    private var autoBusy by mutableStateOf<String?>(null)
    private var autoError by mutableStateOf<String?>(null)
    private val pairingChanged: () -> Unit = { runOnUiThread {
        adbPaired = PairingService.isPaired(this)
        pairingState = PairingService.state
    } }
    private var pairingState by mutableStateOf(PairingService.State.Idle)

    /**
     * Installs [apk] (or SunnyTV itself) so Android records it as from Play: over
     * Wireless debugging when paired (Android 15+), else through the app path.
     */
    private fun installForAuto(apk: java.io.File? = null, viaShell: Boolean = adbPaired && PlayInstall.shellSupported) {
        if (!viaShell && Updater.needsInstallPermission(this)) { Updater.openInstallPermission(this); return }
        autoError = null
        autoBusy = "Preparing"
        thread(name = "sunny-install") {
            runCatching { if (apk != null) PlayInstall.stage(this, apk) else PlayInstall.stageSelf(this) }
                .onFailure { runOnUiThread {
                    autoBusy = null; autoError = "Couldn't prepare the install"
                    if (updating) updateError = autoError
                    updating = false
                } }
                .onSuccess {
                    if (viaShell) {
                        val cmd = PlayInstall.shellCommand(this)
                        val out = cmd?.let { Adb.shell(this, it) }
                        if (out != null && out.contains("Error")) CrashLog.note(this, "Install for Android Auto: $out")
                        runOnUiThread {
                            autoBusy = null
                            when {
                                cmd == null -> autoError = "No system installer found"
                                out == null -> autoError = "Couldn't reach Wireless debugging (${Adb.lastError ?: "no answer"}). Turn it off and on, then try again"
                                out.contains("Error") -> autoError = out.lineSequence().firstOrNull { "Error" in it }?.trim()
                            }
                            if (autoError != null && updating) updateError = autoError
                            updating = false
                        }
                    } else runOnUiThread {
                        autoBusy = null
                        autoTried = true
                        prefs.edit().putBoolean("auto_tried", true).apply()
                        runCatching { startActivity(PlayInstall.appIntent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                            .onFailure { autoError = "No installer found"; if (updating) updateError = autoError }
                        updating = false
                    }
                }
        }
    }

    private fun startPairing() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        PairingService.start(this)
        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                .putExtra(":settings:fragment_args_key", "toggle_adb_wireless"))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
        handleCarAsk(intent)
        if (intent.getBooleanExtra(EXTRA_START_AUTO, false) && prefs.getBoolean("notice_ok", false)) startCasting()
    }

    override fun onDestroy() {
        CarPlayer.listeners.remove(playerChanged)
        CarApps.listeners.remove(playerChanged)
        super.onDestroy()
    }

    /** Share a link or video to SunnyTV from any app to play it on the car. */
    private fun handleShare(i: Intent?) {
        if (i?.action != Intent.ACTION_SEND) return
        val stream: Uri? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_STREAM)
        val link = i.getStringExtra(Intent.EXTRA_TEXT)?.let { Regex("https?://\\S+").find(it)?.value }
        val uri = stream ?: link?.let(Uri::parse) ?: return
        CarPlayer.play(this, uri)
    }

    override fun onResume() {
        super.onResume()
        playerChanged()
        casting = AutoMirrorService.running && ProjectionHolder.isCapturing
        usageAccess = ForegroundWatcher.hasAccess(this)
        dndAccess = getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted
        autoMarked = PlayInstall.isMarked(this)
        hasCrashLog = CrashLog.has(this)
        autoTried = prefs.getBoolean("auto_tried", false)
        adbPaired = PairingService.isPaired(this)
        if (adbPaired && Build.VERSION.SDK_INT >= 30) CarApps.prepare(this)
        // Came back from granting access mid-cast: apply the mute now.
        if (casting && muting) AutoMirrorService.setMute(this, true)
        rotateAccess = Landscape.canApply(this)
        if (casting) Landscape.apply(this) else if (!AutoMirrorService.running) Landscape.restore(this)
    }

    private fun setMute(on: Boolean) {
        muteWanted = on
        prefs.edit().putBoolean("mute_notifications", on).apply()
        if (on && !dndAccess) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        } else if (casting) {
            AutoMirrorService.setMute(this, on)
        }
    }

    private fun setLandscape(on: Boolean) {
        landscapeWanted = on
        Landscape.setWanted(this, on)
        when {
            on && !rotateAccess -> runCatching { startActivity(Landscape.grantIntent(this)) }
            on && casting -> Landscape.apply(this)
            !on -> Landscape.restore(this)
        }
    }

    private fun startCasting() {
        if (ProjectionHolder.isCapturing) return
        CarApps.stop()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        val whole = wholeScreen || !canShareOneApp || oneTap
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val i = if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(
            if (whole) MediaProjectionConfig.createConfigForDefaultDisplay()
            else MediaProjectionConfig.createConfigForUserChoice()
        ) else mpm.createScreenCaptureIntent()
        runCatching { consent.launch(i) }
    }

    private fun stopCasting() {
        AutoMirrorService.stop(this)
        casting = false
    }

    private fun openAndroidAutoSettings() {
        val gearhead = "com.google.android.projection.gearhead"
        val launch = packageManager.getLaunchIntentForPackage(gearhead)
            ?: Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$gearhead"))
        runCatching { startActivity(launch) }
    }

    @Composable
    private fun Notice(onOk: () -> Unit) {
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp).padding(top = 48.dp, bottom = 28.dp)) {
            Wordmark()
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Hero() }
            Text("Your phone,\non the big screen.", style = MaterialTheme.typography.headlineLarge)
            Spacer(Modifier.height(10.dp))
            Text("Watch only when parked.", color = Brand.Muted, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(28.dp))
            PrimaryButton("Get started", onOk)
        }
    }

    /** Intro showcase: the car screen lights up with a sunrise while the phone casts. */
    @Composable
    private fun Hero() {
        val rise = remember { Animatable(0f) }
        LaunchedEffect(Unit) { rise.animateTo(1f, tween(1400, easing = FastOutSlowInEasing)) }
        val t = rise.value
        Box(Modifier.fillMaxWidth().aspectRatio(1f), contentAlignment = Alignment.Center) {
            // Ambient glow
            Box(Modifier.fillMaxSize().alpha(t).background(
                Brush.radialGradient(listOf(Brand.Sun.copy(alpha = 0.30f), Color.Transparent))))
            // Car screen
            Box(
                Modifier.fillMaxWidth().aspectRatio(16f / 9.5f)
                    .background(Color.Black, RoundedCornerShape(22.dp))
                    .border(1.dp, Brand.Line, RoundedCornerShape(22.dp))
                    .padding(6.dp)
                    .background(Brush.verticalGradient(listOf(Color(0xFF141113), Color(0xFF2E1B0F))),
                        RoundedCornerShape(16.dp)),
            ) {
                // Sun rising from the horizon
                Box(Modifier.fillMaxSize().clip(RoundedCornerShape(16.dp)).drawBehind {
                    val c = Offset(size.width / 2, size.height * 1.02f)
                    drawRect(Brush.radialGradient(
                        0f to Brand.Sun, 0.30f to Brand.Sun.copy(alpha = 0.6f), 1f to Color.Transparent,
                        center = c, radius = size.height * 0.95f * t + 1f,
                    ))
                })
                Text("Now playing", color = Brand.Sun, style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.align(Alignment.TopStart).padding(12.dp)
                        .background(Brand.Sun.copy(alpha = 0.16f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp))
                Box(
                    Modifier.align(Alignment.Center).size(56.dp)
                        .background(Color.Black.copy(alpha = 0.35f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) { Icon(painterResource(R.drawable.ic_ms_play_arrow), null, tint = Brand.Ink, modifier = Modifier.size(32.dp)) }
            }
            // Phone
            Box(
                Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 8.dp)
                    .size(width = 64.dp, height = 116.dp)
                    .background(Brand.Surface, RoundedCornerShape(16.dp))
                    .border(1.5.dp, Brand.Line, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center,
            ) { Icon(painterResource(R.drawable.ic_ms_cast_connected), null, tint = Brand.Sun, modifier = Modifier.size(28.dp)) }
        }
    }

    @Composable
    private fun Home(onHelp: () -> Unit, onSettings: () -> Unit) {
        Column(Modifier.fillMaxSize().padding(horizontal = 20.dp).padding(top = 40.dp, bottom = 24.dp)) {
            update?.let { r ->
                UpdateBanner(r)
                Spacer(Modifier.height(16.dp))
            }
            if (update == null && !autoMarked) {
                HiddenBanner()
                Spacer(Modifier.height(16.dp))
            }
            Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Wordmark()
                Spacer(Modifier.weight(1f))
                OutlinedButton(
                    onClick = onSettings, shape = CircleShape, modifier = Modifier.size(40.dp),
                    contentPadding = PaddingValues(0.dp), border = BorderStroke(1.dp, Brand.Line),
                ) {
                    Box {
                        Icon(painterResource(R.drawable.ic_ms_settings), "Settings", tint = Brand.Ink, modifier = Modifier.size(22.dp))
                        if (update != null) Box(Modifier.align(Alignment.TopEnd).size(8.dp).background(Brand.Sun, CircleShape))
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            when {
                appOnCar != null -> AppLive(appOnCar!!)
                casting -> Live(mirroring = true)
                nowPlaying != null -> Live(mirroring = false)
                else -> Idle(onHelp)
            }
        }
    }

    /** Lit car screen: sunrise when connected, dim when not. */
    @Composable
    private fun CarScreen(lit: Boolean, icon: Int, modifier: Modifier = Modifier) {
        val glow = remember { Animatable(0f) }
        LaunchedEffect(lit) { glow.animateTo(if (lit) 1f else 0f, tween(1200, easing = FastOutSlowInEasing)) }
        val t = glow.value
        Box(
            modifier.fillMaxWidth().aspectRatio(16f / 9f)
                .background(Color.Black, RoundedCornerShape(20.dp))
                .border(1.dp, Brand.Line, RoundedCornerShape(20.dp))
                .padding(5.dp)
                .clip(RoundedCornerShape(15.dp))
                .background(Brush.verticalGradient(listOf(Color(0xFF141113), Color(0xFF2E1B0F)))),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.fillMaxSize().drawBehind {
                if (t <= 0f) return@drawBehind
                drawRect(Brush.radialGradient(
                    0f to Brand.Sun, 0.30f to Brand.Sun.copy(alpha = 0.6f), 1f to Color.Transparent,
                    center = Offset(size.width / 2, size.height * 1.02f), radius = size.height * 0.95f * t + 1f,
                ))
            })
            Icon(painterResource(icon), null, modifier = Modifier.size(34.dp),
                tint = if (lit) Brand.Ink.copy(alpha = 0.9f) else Brand.Muted)
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun ColumnScope.Idle(onHelp: () -> Unit) {
        var showPlay by remember { mutableStateOf(false) }
        var showApps by remember { mutableStateOf(false) }
        // Car status: the hero of the screen.
        Column(
            Modifier.weight(1f).fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(Brand.Surface)
                .drawBehind {
                    if (carConnected) drawRect(Brush.radialGradient(
                        listOf(Brand.Sun.copy(alpha = 0.22f), Color.Transparent),
                        center = Offset(size.width / 2, 0f), radius = size.width))
                }
                .border(1.dp, Brand.Line, RoundedCornerShape(28.dp))
                .padding(20.dp),
        ) {
            CarScreen(lit = carConnected, icon = if (carConnected) R.drawable.ic_ms_cast else R.drawable.ic_ms_link_off)
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(if (carConnected) Brand.Go else Brand.Line, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(if (carConnected) "Car connected" else "No car connected",
                    color = Brand.Muted, style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.height(6.dp))
            Text(if (carConnected) "Ready to cast" else "Connect your phone to the car",
                style = MaterialTheme.typography.headlineSmall)
            if (!carConnected) {
                TextButton(onClick = onHelp, contentPadding = PaddingValues(0.dp)) {
                    Text("Show in Android Auto", color = Brand.Sun)
                    Spacer(Modifier.width(4.dp))
                    Icon(painterResource(R.drawable.ic_ms_arrow_forward), null, tint = Brand.Sun, modifier = Modifier.size(18.dp))
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = { startCasting() }, modifier = Modifier.fillMaxWidth().height(60.dp),
            shape = RoundedCornerShape(30.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Brand.Sun, contentColor = Brand.Ground),
        ) {
            Icon(painterResource(R.drawable.ic_ms_cast), null, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(10.dp))
            Text("Mirror to car", style = MaterialTheme.typography.labelLarge.copy(fontSize = 17.sp))
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = { showPlay = true }, modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(28.dp), border = BorderStroke(1.dp, Brand.Line),
        ) {
            Icon(painterResource(R.drawable.ic_ms_play_circle), null, tint = Brand.Ink, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
            Text("Play a video or link", color = Brand.Ink, style = MaterialTheme.typography.labelLarge)
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = { showApps = true }, modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(28.dp), border = BorderStroke(1.dp, Brand.Line),
        ) {
            Icon(painterResource(R.drawable.ic_ms_apps), null, tint = Brand.Ink, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
            Text("Open an app on the car", color = Brand.Ink, style = MaterialTheme.typography.labelLarge)
        }
        appError?.let {
            Text(it, color = Brand.Sun, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        }
        if (canShareOneApp) {
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_ms_lock), null, tint = Brand.Muted, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text("Share one app only", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Switch(
                    checked = !wholeScreen,
                    onCheckedChange = { one ->
                        wholeScreen = !one
                        prefs.edit().putBoolean("whole_screen", !one).apply()
                    },
                    colors = switchColors(),
                )
            }
        }
        if (!usageAccess) {
            TextButton(
                onClick = { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Allow Usage access to keep chats private", color = Brand.Sun) }
        }

        if (showPlay) {
            ModalBottomSheet(onDismissRequest = { showPlay = false }, containerColor = Brand.Raised) {
                PlaySheet(onDone = { showPlay = false })
            }
        }
        if (showApps) {
            ModalBottomSheet(onDismissRequest = { showApps = false }, containerColor = Brand.Raised) {
                AppsSheet(onDone = { showApps = false })
            }
        }
    }

    private class CarApp(val label: String, val component: String, val icon: ImageBitmap)

    /** Launchable apps, chat apps left out so they can never reach the car. */
    private fun loadApps(): List<CarApp> {
        val px = (40 * resources.displayMetrics.density).toInt()
        return com.sunnytv.app.auto.AppCatalog.load(this, px).map { CarApp(it.label, it.component, it.icon.asImageBitmap()) }
    }

    @Composable
    private fun AppsSheet(onDone: () -> Unit) {
        val linked = carAppsReady
        var apps by remember { mutableStateOf<List<CarApp>?>(null) }
        LaunchedEffect(linked) {
            if (linked) thread(name = "sunny-apps") { val a = loadApps(); runOnUiThread { apps = a } }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Text("Open on car", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(16.dp))
            if (!linked) {
                CarAppsSetup()
                return@Column
            }
            val list = apps
            if (list == null) {
                Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp), color = Brand.Sun, strokeWidth = 2.dp)
                }
                return@Column
            }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                items(list, key = { it.component }) { a ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                            .clickable { CarApps.start(this@MainActivity, a.component, a.label); onDone() }
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Image(a.icon, null, Modifier.size(40.dp))
                        Spacer(Modifier.width(14.dp))
                        Text(a.label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }

    /**
     * One-time setup for apps on the car screen, as two clear steps with their status:
     * pair Wireless debugging, then start the car screen helper.
     */
    @Composable
    private fun CarAppsSetup() {
        if (Build.VERSION.SDK_INT < 30) {
            Text("Needs Android 11 or newer", color = Brand.Muted, style = MaterialTheme.typography.bodyMedium)
            return
        }
        SetupStep(1, "Pair Wireless debugging", done = adbPaired,
            note = when {
                adbPaired -> "Paired"
                pairingState == PairingService.State.Waiting -> "Tap Pair device with pairing code, then type the code in the SunnyTV notification"
                pairingState == PairingService.State.Failed -> "That code didn't work. Try again"
                else -> "Opens Wireless debugging. Turn it on, tap Pair device with pairing code, then type the code in the SunnyTV notification"
            },
            action = if (adbPaired) null else ("Pair" to { startPairing() }))
        Spacer(Modifier.height(12.dp))
        SetupStep(2, "Start the car screen", done = carAppsReady,
            note = when {
                carAppsReady -> "Ready"
                carAppsPreparing -> "Starting"
                !adbPaired -> null
                else -> "Wireless debugging must be on for this step. After that it stays ready until the phone restarts"
            },
            action = if (!adbPaired || carAppsReady || carAppsPreparing) null else ("Start" to { CarApps.prepare(this@MainActivity) }),
            busy = carAppsPreparing)
        appError?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, color = Brand.Sun, style = MaterialTheme.typography.bodyMedium)
        }
    }

    @Composable
    private fun SetupStep(n: Int, title: String, done: Boolean, note: String?, action: Pair<String, () -> Unit>?, busy: Boolean = false) {
        Row(
            Modifier.fillMaxWidth().background(Brand.Surface, RoundedCornerShape(16.dp))
                .border(1.dp, Brand.Line, RoundedCornerShape(16.dp)).padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(28.dp).background(if (done) Brand.Go else Brand.Raised, CircleShape)
                    .border(1.dp, if (done) Brand.Go else Brand.Line, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (done) Icon(painterResource(R.drawable.ic_ms_check), null, tint = Brand.Ground, modifier = Modifier.size(18.dp))
                else Text("$n", color = Brand.Ink, style = MaterialTheme.typography.labelMedium)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                note?.let { Text(it, color = Brand.Muted, style = MaterialTheme.typography.bodySmall) }
            }
            if (busy) CircularProgressIndicator(Modifier.size(22.dp), color = Brand.Sun, strokeWidth = 2.dp)
            action?.let { (label, onClick) ->
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = onClick, shape = RoundedCornerShape(12.dp), modifier = Modifier.height(40.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Brand.Sun, contentColor = Brand.Ground),
                ) { Text(label) }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun SetupSheet(onDone: () -> Unit) {
        ModalBottomSheet(onDismissRequest = onDone, containerColor = Brand.Raised) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
                Text("Apps on the car screen", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(16.dp))
                CarAppsSetup()
            }
        }
    }

    /** An app is running on its own car screen. */
    @Composable
    private fun ColumnScope.AppLive(label: String) {
        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).background(Brand.Sun, CircleShape))
            Spacer(Modifier.width(8.dp))
            Text(if (carConnected) "On the car" else "Open SunnyTV on the car screen",
                color = Brand.Muted, style = MaterialTheme.typography.bodyMedium)
        }
        Column(
            Modifier.weight(1f).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(painterResource(R.drawable.ic_ms_apps), null, tint = Brand.Sun, modifier = Modifier.size(56.dp))
            Spacer(Modifier.height(14.dp))
            Text(label, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            Spacer(Modifier.height(6.dp))
            Text("Runs on the car. Your phone is free.", color = Brand.Muted, style = MaterialTheme.typography.bodyMedium)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            OutlinedButton(
                onClick = { CarApps.back() }, modifier = Modifier.size(56.dp),
                shape = CircleShape, contentPadding = PaddingValues(0.dp), border = BorderStroke(1.dp, Brand.Line),
            ) { Icon(painterResource(R.drawable.ic_ms_arrow_back), "Back", tint = Brand.Ink, modifier = Modifier.size(24.dp)) }
        }
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = { CarApps.stop() },
            modifier = Modifier.fillMaxWidth().height(56.dp), shape = RoundedCornerShape(28.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Brand.Ink, contentColor = Brand.Ground),
        ) {
            Icon(painterResource(R.drawable.ic_ms_stop), null, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(8.dp))
            Text("Stop", style = MaterialTheme.typography.labelLarge)
        }
    }

    @Composable
    private fun PlaySheet(onDone: () -> Unit) {
        var link by remember { mutableStateOf("") }
        val play = {
            if (link.isNotEmpty()) {
                val url = if (link.startsWith("http")) link else "https://$link"
                CarPlayer.play(this@MainActivity, Uri.parse(url))
                onDone()
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Text("Play on car", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = link, onValueChange = { link = it.trim() }, singleLine = true,
                placeholder = { Text("Paste a link") }, shape = RoundedCornerShape(16.dp),
                leadingIcon = { Icon(painterResource(R.drawable.ic_ms_link), null, tint = Brand.Muted) },
                trailingIcon = {
                    IconButton(onClick = play, enabled = link.isNotEmpty()) {
                        Icon(painterResource(R.drawable.ic_ms_play_arrow), "Play", tint = if (link.isNotEmpty()) Brand.Sun else Brand.Muted)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { onDone(); pickVideo.launch(arrayOf("video/*")) },
                modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Brand.Line, contentColor = Brand.Ink),
            ) {
                Icon(painterResource(R.drawable.ic_ms_video_library), null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text("Choose from phone", modifier = Modifier.weight(1f))
                Icon(painterResource(R.drawable.ic_ms_chevron_right), null, tint = Brand.Muted, modifier = Modifier.size(20.dp))
            }
        }
    }

    /** One live view for mirroring and for the built-in player. */
    @Composable
    private fun ColumnScope.Live(mirroring: Boolean) {
        val whole = wholeScreen || !canShareOneApp
        val pulse = remember { Animatable(0.35f) }
        LaunchedEffect(Unit) {
            while (true) { pulse.animateTo(1f, tween(800)); pulse.animateTo(0.35f, tween(800)) }
        }
        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).alpha(pulse.value).background(Brand.Sun, CircleShape))
            Spacer(Modifier.width(8.dp))
            Text(if (mirroring) "Mirroring" else if (carConnected) "Playing on car" else "Open SunnyTV on the car screen",
                color = Brand.Muted, style = MaterialTheme.typography.bodyMedium)
        }
        Column(
            Modifier.weight(1f).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(painterResource(if (mirroring) R.drawable.ic_ms_cast_connected else R.drawable.ic_ms_smart_display),
                null, tint = Brand.Sun, modifier = Modifier.size(56.dp))
            Spacer(Modifier.height(14.dp))
            Text(if (mirroring) "Mirroring your phone" else nowPlaying.orEmpty(),
                style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            Spacer(Modifier.height(6.dp))
            Text(when {
                    !mirroring -> "Use any app. It keeps playing."
                    !whole -> "Notifications stay on your phone"
                    muting -> "Notifications are muted"
                    else -> "Notifications can show on the car"
                }, color = Brand.Muted, style = MaterialTheme.typography.bodyMedium)
            if (mirroring && landscapeWanted && !rotateAccess && !rotateBannerDismissed) {
                Spacer(Modifier.height(24.dp))
                RotateBanner()
            } else if (mirroring && whole && !muting && !muteBannerDismissed) {
                Spacer(Modifier.height(24.dp))
                MuteBanner()
            }
        }
        if (mirroring) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) { FillButton() }
            Spacer(Modifier.height(16.dp))
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                OutlinedButton(
                    onClick = { CarPlayer.togglePause() }, modifier = Modifier.size(56.dp),
                    shape = CircleShape, contentPadding = PaddingValues(0.dp), border = BorderStroke(1.dp, Brand.Line),
                ) {
                    Icon(painterResource(if (playerPaused) R.drawable.ic_ms_play_arrow else R.drawable.ic_ms_pause),
                        if (playerPaused) "Play" else "Pause", tint = Brand.Ink, modifier = Modifier.size(26.dp))
                }
                if (isVideoPlaying) {
                    Spacer(Modifier.width(12.dp))
                    FillButton()
                }
            }
            Spacer(Modifier.height(16.dp))
        }
        Button(
            onClick = { if (mirroring) stopCasting() else CarPlayer.stop() },
            modifier = Modifier.fillMaxWidth().height(56.dp), shape = RoundedCornerShape(28.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Brand.Ink, contentColor = Brand.Ground),
        ) {
            Icon(painterResource(R.drawable.ic_ms_stop), null, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(8.dp))
            Text("Stop", style = MaterialTheme.typography.labelLarge)
        }
    }

    @Composable
    private fun switchColors() = SwitchDefaults.colors(
        checkedThumbColor = Brand.Ground, checkedTrackColor = Brand.Sun,
        uncheckedThumbColor = Brand.Muted, uncheckedTrackColor = Brand.Raised,
        uncheckedBorderColor = Brand.Line,
    )

    @Composable
    private fun FillButton() {
        OutlinedButton(
            onClick = { CarPlayer.toggleFill() }, modifier = Modifier.height(56.dp),
            shape = RoundedCornerShape(28.dp), border = BorderStroke(1.dp, Brand.Line),
        ) {
            Icon(painterResource(if (fill) R.drawable.ic_ms_fit_screen else R.drawable.ic_ms_fullscreen),
                null, tint = Brand.Ink, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(8.dp))
            Text(if (fill) "Fit" else "Fill", color = Brand.Ink)
        }
    }

    @Composable
    private fun RotateBanner() {
        Row(
            Modifier.fillMaxWidth().background(Brand.Raised, RoundedCornerShape(16.dp))
                .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Fill the car screen", style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f))
            Button(
                onClick = { runCatching { startActivity(Landscape.grantIntent(this@MainActivity)) } },
                shape = RoundedCornerShape(12.dp), modifier = Modifier.height(40.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Brand.Sun, contentColor = Brand.Ground),
            ) { Text("Allow") }
            IconButton(onClick = { rotateBannerDismissed = true }) {
                Icon(painterResource(R.drawable.ic_ms_close), "Dismiss", tint = Brand.Muted, modifier = Modifier.size(20.dp))
            }
        }
    }

    @Composable
    private fun MuteBanner() {
        Row(
            Modifier.fillMaxWidth().background(Brand.Raised, RoundedCornerShape(16.dp))
                .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Keep notifications off the car", style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f))
            Button(
                onClick = { setMute(true) },
                shape = RoundedCornerShape(12.dp), modifier = Modifier.height(40.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Brand.Sun, contentColor = Brand.Ground),
            ) { Text("Mute") }
            IconButton(onClick = { muteBannerDismissed = true }) {
                Icon(painterResource(R.drawable.ic_ms_close), "Dismiss", tint = Brand.Muted, modifier = Modifier.size(20.dp))
            }
        }
    }

    /** SunnyTV lost its place in Android Auto (usually after installing an APK by hand). */
    @Composable
    private fun HiddenBanner() {
        Row(
            Modifier.fillMaxWidth().background(Brand.Raised, RoundedCornerShape(16.dp))
                .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Hidden in Android Auto", style = MaterialTheme.typography.bodyMedium)
                autoError?.let { Text(it, color = Brand.Muted, style = MaterialTheme.typography.bodySmall) }
            }
            if (autoError != null && autoBusy == null) {
                TextButton(onClick = { installForAuto(viaShell = false) }) { Text("Other way", color = Brand.Muted) }
            }
            Button(
                onClick = { installForAuto() }, enabled = autoBusy == null,
                shape = RoundedCornerShape(12.dp), modifier = Modifier.height(40.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Brand.Sun, contentColor = Brand.Ground),
            ) { Text(autoBusy ?: "Fix") }
        }
    }

    @Composable
    private fun UpdateBanner(r: Updater.Release) {
        Row(
            Modifier.fillMaxWidth().background(Brand.Raised, RoundedCornerShape(16.dp))
                .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Version ${r.version} is ready", style = MaterialTheme.typography.bodyMedium)
                updateError?.let { Text(it, color = Brand.Muted, style = MaterialTheme.typography.bodySmall) }
            }
            if (updateError != null && !updating && adbPaired && PlayInstall.shellSupported) {
                TextButton(onClick = { installUpdate(r, viaShell = false) }) { Text("Other way", color = Brand.Muted) }
            }
            Button(
                onClick = { installUpdate(r) }, enabled = !updating,
                shape = RoundedCornerShape(12.dp), modifier = Modifier.height(40.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Brand.Sun, contentColor = Brand.Ground),
            ) { Text(when { updating -> "Downloading"; updateError != null -> "Try again"; else -> "Update" }) }
        }
    }

    private sealed interface UpdateState {
        data object Idle : UpdateState
        data object Checking : UpdateState
        data object UpToDate : UpdateState
        data object Failed : UpdateState
    }
    private var updateState by mutableStateOf<UpdateState>(UpdateState.Idle)

    private fun checkForUpdate() {
        updateState = UpdateState.Checking
        thread(name = "sunny-update-check") {
            val res = Updater.latest(BuildConfig.VERSION_NAME)
            runOnUiThread {
                res.onSuccess { r -> update = r; updateState = if (r == null) UpdateState.UpToDate else UpdateState.Idle }
                    .onFailure { updateState = UpdateState.Failed }
            }
        }
    }

    @Composable
    private fun SettingsScreen(onBack: () -> Unit, onHelp: () -> Unit) {
        if (showSetup) SetupSheet { showSetup = false }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp).padding(top = 36.dp, bottom = 28.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.offset(x = (-12).dp)) {
                    Icon(painterResource(R.drawable.ic_ms_arrow_back), "Back", tint = Brand.Ink)
                }
            }
            Text("Settings", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(horizontal = 4.dp))
            Spacer(Modifier.height(20.dp))

            SettingsGroup("Android Auto") {
                SettingsRow(R.drawable.ic_ms_apps, "Apps on the car screen",
                    sub = when {
                        carAppsReady -> "Ready"
                        carAppsPreparing -> "Starting"
                        adbPaired -> "Paired, not started"
                        else -> "Not set up"
                    }, onClick = { showSetup = true }) {
                    if (carAppsReady) Icon(painterResource(R.drawable.ic_ms_check), null, tint = Brand.Go,
                        modifier = Modifier.padding(end = 8.dp))
                    else Icon(painterResource(R.drawable.ic_ms_chevron_right), null, tint = Brand.Muted,
                        modifier = Modifier.padding(end = 8.dp))
                }
                SettingsRow(R.drawable.ic_ms_cast, "Show in Android Auto",
                    sub = if (autoMarked) "Ready" else "Not visible yet", onClick = onHelp) {
                    if (autoMarked) Icon(painterResource(R.drawable.ic_ms_check), null, tint = Brand.Go,
                        modifier = Modifier.padding(end = 8.dp))
                    else Icon(painterResource(R.drawable.ic_ms_chevron_right), null, tint = Brand.Muted,
                        modifier = Modifier.padding(end = 8.dp))
                }
            }

            SettingsGroup("Car screen") {
                SettingsRow(R.drawable.ic_ms_screen_rotation, "Landscape while mirroring",
                    sub = if (landscapeWanted && !rotateAccess) "Needs permission" else null,
                    onClick = if (landscapeWanted && !rotateAccess) ({ setLandscape(true) }) else null) {
                    Switch(checked = landscapeWanted && rotateAccess, onCheckedChange = ::setLandscape, colors = switchColors())
                }
            }

            SettingsGroup("App") {
                val r = update
                SettingsRow(R.drawable.ic_ms_system_update, "Version ${BuildConfig.VERSION_NAME}",
                    sub = when {
                        r != null -> updateError ?: "Version ${r.version} is ready"
                        updateState == UpdateState.UpToDate -> "Up to date"
                        updateState == UpdateState.Failed -> "Couldn't check"
                        else -> null
                    }) {
                    when {
                        r != null -> Button(
                            onClick = { installUpdate(r) }, enabled = !updating,
                            shape = RoundedCornerShape(12.dp), modifier = Modifier.height(40.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Brand.Sun, contentColor = Brand.Ground),
                        ) { Text(when { updating -> "Downloading"; updateError != null -> "Try again"; else -> "Update" }) }
                        updateState == UpdateState.Checking ->
                            CircularProgressIndicator(Modifier.size(22.dp), color = Brand.Sun, strokeWidth = 2.dp)
                        else -> TextButton(onClick = ::checkForUpdate) {
                            Text(if (updateState == UpdateState.Failed) "Try again" else "Check", color = Brand.Sun)
                        }
                    }
                }
            }

            SettingsGroup("Privacy") {
                if (canShareOneApp) {
                    SettingsRow(R.drawable.ic_ms_lock, "Share one app only") {
                        Switch(checked = !wholeScreen, colors = switchColors(), onCheckedChange = { one ->
                            wholeScreen = !one
                            prefs.edit().putBoolean("whole_screen", !one).apply()
                        })
                    }
                }
                SettingsRow(R.drawable.ic_ms_notifications_off, "Mute notifications", sub = "Whole screen only") {
                    Switch(checked = muting, onCheckedChange = ::setMute, colors = switchColors())
                }
                SettingsRow(R.drawable.ic_ms_chat, "Pause for chat apps", sub = if (usageAccess) null else "Needs Usage access") {
                    if (usageAccess) Text("On", color = Brand.Muted, style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(end = 8.dp))
                    else TextButton(onClick = { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }) {
                        Text("Allow", color = Brand.Sun)
                    }
                }
            }

            SettingsGroup("Help") {
                if (hasCrashLog) {
                    SettingsRow(R.drawable.ic_ms_bug_report, "Send error report", onClick = { CrashLog.share(this@MainActivity) }) {
                        TextButton(onClick = { CrashLog.clear(this@MainActivity); hasCrashLog = false }) {
                            Text("Clear", color = Brand.Muted)
                        }
                    }
                }
                SettingsRow(R.drawable.ic_ms_open_in_new, "Open Android Auto settings", onClick = ::openAndroidAutoSettings) {
                    Icon(painterResource(R.drawable.ic_ms_chevron_right), null, tint = Brand.Muted, modifier = Modifier.padding(end = 8.dp))
                }
            }
        }
    }

    @Composable
    private fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
        Text(title, color = Brand.Muted, style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Brand.Surface)
                .border(1.dp, Brand.Line, RoundedCornerShape(20.dp)),
            content = content,
        )
        Spacer(Modifier.height(24.dp))
    }

    @Composable
    private fun SettingsRow(
        icon: Int, title: String, sub: String? = null, onClick: (() -> Unit)? = null,
        trailing: @Composable RowScope.() -> Unit,
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp)
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(icon), null, tint = Brand.Muted, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                if (sub != null) Text(sub, color = Brand.Muted, style = MaterialTheme.typography.bodySmall)
            }
            trailing()
        }
    }

    @Composable
    private fun Help(onBack: () -> Unit) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp).padding(top = 36.dp, bottom = 28.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.offset(x = (-12).dp)) {
                    Icon(painterResource(R.drawable.ic_ms_arrow_back), "Back", tint = Brand.Ink)
                }
            }
            Text("Show in Android Auto", style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.padding(horizontal = 4.dp))
            Spacer(Modifier.height(20.dp))

            val needsPairing = !autoMarked && autoTried
            Step(1, "Install for Android Auto", done = autoMarked) {
                if (!autoMarked) {
                    StepButton(if (autoTried) "Try again" else "Install", primary = !needsPairing,
                        enabled = autoBusy == null) { installForAuto(viaShell = false) }
                }
            }
            if (needsPairing) {
                if (PlayInstall.shellSupported) {
                    Step(2, "Pair once with Wireless debugging", done = adbPaired) {
                        if (!adbPaired) {
                            Text(buildAnnotatedString {
                                append("Turn on "); bold("Wireless debugging"); append(", tap ")
                                bold("Pair device with pairing code"); append(", then type the code in the SunnyTV notification.")
                            }, color = Brand.Muted, style = MaterialTheme.typography.bodyMedium)
                            Spacer(Modifier.height(12.dp))
                            StepButton("Start pairing", primary = true) { startPairing() }
                        } else {
                            StepButton(if (autoBusy != null) "Installing" else "Install for Android Auto", primary = true,
                                enabled = autoBusy == null) { installForAuto(viaShell = true) }
                        }
                    }
                } else {
                    Step(2, "This phone needs another way", done = false) {
                        Text("The built-in fix needs Android 15. Install SunnyTV with UnknownAuto instead.",
                            color = Brand.Muted, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(12.dp))
                        StepButton("Get UnknownAuto", primary = false) {
                            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/GitMag/UnknownAuto/releases"))) }
                        }
                    }
                }
            }
            Step(if (needsPairing) 3 else 2, "Turn on SunnyTV in Android Auto", done = false) {
                Text(buildAnnotatedString {
                    append("Android Auto settings > "); bold("Customize launcher"); append(". Then reconnect your car.")
                }, color = Brand.Muted, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(12.dp))
                StepButton("Open Android Auto settings", primary = autoMarked) { openAndroidAutoSettings() }
            }
            autoError?.let {
                Text(it, color = Brand.Sun, style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 4.dp))
            }
            Spacer(Modifier.height(16.dp))
            Text("Version ${BuildConfig.VERSION_NAME}", color = Brand.Muted,
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.align(Alignment.CenterHorizontally))
        }
    }

    @Composable
    private fun Step(n: Int, title: String, done: Boolean, body: @Composable ColumnScope.() -> Unit) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 12.dp).clip(RoundedCornerShape(20.dp))
                .background(Brand.Surface).border(1.dp, Brand.Line, RoundedCornerShape(20.dp)).padding(16.dp),
        ) {
            Box(Modifier.size(28.dp).background(if (done) Brand.Go else Brand.Raised, CircleShape),
                contentAlignment = Alignment.Center) {
                if (done) Icon(painterResource(R.drawable.ic_ms_check), null, tint = Brand.Ground, modifier = Modifier.size(18.dp))
                else Text("$n", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 3.dp))
                Spacer(Modifier.height(8.dp))
                body()
            }
        }
    }

    @Composable
    private fun StepButton(label: String, primary: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
        if (primary) Button(
            onClick = onClick, enabled = enabled, shape = RoundedCornerShape(14.dp), modifier = Modifier.height(44.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Brand.Sun, contentColor = Brand.Ground),
        ) { Text(label) }
        else OutlinedButton(
            onClick = onClick, enabled = enabled, shape = RoundedCornerShape(14.dp), modifier = Modifier.height(44.dp),
            border = BorderStroke(1.dp, Brand.Line),
        ) { Text(label, color = Brand.Ink) }
    }

    private fun androidx.compose.ui.text.AnnotatedString.Builder.bold(s: String) =
        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(s) }

    @Composable
    private fun Wordmark() {
        Text(buildAnnotatedString {
            append("sunny")
            withStyle(SpanStyle(color = Brand.Sun)) { append("tv") }
        }, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp)
    }

    @Composable
    private fun PrimaryButton(label: String, onClick: () -> Unit, light: Boolean = false) {
        Button(
            onClick = onClick, modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(28.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (light) Brand.Ink else Brand.Sun, contentColor = Brand.Ground),
        ) { Text(label, style = MaterialTheme.typography.labelLarge) }
    }

    @Composable
    private fun Segmented(left: String, right: String, rightSelected: Boolean, onChange: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth().background(Brand.Raised, RoundedCornerShape(16.dp)).padding(4.dp)) {
            listOf(false to left, true to right).forEach { (isRight, label) ->
                val on = isRight == rightSelected
                Button(
                    onClick = { onChange(isRight) },
                    modifier = Modifier.weight(1f).height(44.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (on) Brand.Ink else Brand.Raised,
                        contentColor = if (on) Brand.Ground else Brand.Muted),
                    elevation = null,
                ) { Text(label, style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp)) }
            }
        }
    }

    companion object {
        const val EXTRA_START_AUTO = "start_auto"
        const val EXTRA_ASK_LOCATION = "ask_location"
        const val EXTRA_OPEN_SETUP = "open_setup"
        const val EXTRA_ONE_TAP = "one_tap"
    }
}
