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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sunnytv.app.auto.AutoMirrorService
import com.sunnytv.app.auto.CarPlayer
import com.sunnytv.app.auto.ProjectionHolder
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
    private var tab by mutableStateOf("play")

    private val playerChanged: () -> Unit = {
        runOnUiThread {
            nowPlaying = CarPlayer.nowPlaying
            playerPaused = CarPlayer.isPaused
            carConnected = CarPlayer.hasCar
            fill = CarPlayer.fill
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
            val whole = wholeScreen || !canShareOneApp
            AutoMirrorService.start(this, res.resultCode, res.data!!, whole, whole && muting)
            casting = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wholeScreen = prefs.getBoolean("whole_screen", false)
        muteWanted = prefs.getBoolean("mute_notifications", false)
        CarPlayer.init(this)
        CarPlayer.listeners.add(playerChanged)
        handleShare(intent)
        val fromCar = intent?.getBooleanExtra(EXTRA_START_AUTO, false) == true

        setContent {
            SunnyTheme {
                var accepted by remember { mutableStateOf(prefs.getBoolean("notice_ok", false)) }
                var page by remember { mutableStateOf("home") }
                BackHandler(enabled = page == "help") { page = "home" }
                Surface(Modifier.fillMaxSize()) {
                    when {
                        !accepted -> Notice { prefs.edit().putBoolean("notice_ok", true).apply(); accepted = true }
                        page == "help" -> Help(onBack = { page = "home" })
                        else -> Home(onHelp = { page = "help" })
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

    private fun installUpdate(r: Updater.Release) {
        if (Updater.needsInstallPermission(this)) { Updater.openInstallPermission(this); return }
        updating = true
        Updater.downloadAndInstall(this, r)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
        if (intent.getBooleanExtra(EXTRA_START_AUTO, false) && prefs.getBoolean("notice_ok", false)) startCasting()
    }

    override fun onDestroy() {
        CarPlayer.listeners.remove(playerChanged)
        super.onDestroy()
    }

    /** Share a link or video to SunnyTV from any app to play it on the car. */
    private fun handleShare(i: Intent?) {
        if (i?.action != Intent.ACTION_SEND) return
        val stream: Uri? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_STREAM)
        val link = i.getStringExtra(Intent.EXTRA_TEXT)?.let { Regex("https?://\\S+").find(it)?.value }
        val uri = stream ?: link?.let(Uri::parse) ?: return
        tab = "play"
        CarPlayer.play(this, uri)
    }

    override fun onResume() {
        super.onResume()
        playerChanged()
        casting = AutoMirrorService.running && ProjectionHolder.isCapturing
        usageAccess = ForegroundWatcher.hasAccess(this)
        dndAccess = getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted
        // Came back from granting access mid-cast: apply the mute now.
        if (casting && muting) AutoMirrorService.setMute(this, true)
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

    private fun startCasting() {
        if (ProjectionHolder.isCapturing) return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        val whole = wholeScreen || !canShareOneApp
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
    private fun Home(onHelp: () -> Unit) {
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp).padding(top = 40.dp, bottom = 28.dp)) {
            update?.let { r ->
                UpdateBanner(r)
                Spacer(Modifier.height(20.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Wordmark()
                Spacer(Modifier.weight(1f))
                OutlinedButton(
                    onClick = onHelp, shape = CircleShape, modifier = Modifier.size(44.dp),
                    contentPadding = PaddingValues(0.dp), border = BorderStroke(1.dp, Brand.Line),
                ) { Icon(painterResource(R.drawable.ic_ms_help), "Help", tint = Brand.Ink, modifier = Modifier.size(22.dp)) }
            }

            Spacer(Modifier.height(24.dp))
            Segmented(left = "Play", right = "Mirror", rightSelected = tab == "mirror") { m ->
                tab = if (m) "mirror" else "play"
            }
            if (tab == "play") PlayTab() else MirrorTab()
        }
    }

    @Composable
    private fun ColumnScope.PlayTab() {
        var link by remember { mutableStateOf("") }
        val playing = nowPlaying
        Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.Center) {
            if (playing != null) {
                Text(playing, style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(6.dp))
                Text(if (carConnected) "Playing on your car" else "Open SunnyTV on the car screen",
                    color = Brand.Muted, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(28.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(
                        onClick = { CarPlayer.togglePause() }, modifier = Modifier.weight(1f).height(56.dp),
                        shape = RoundedCornerShape(28.dp), border = BorderStroke(1.dp, Brand.Line),
                    ) { Text(if (playerPaused) "Play" else "Pause", color = Brand.Ink) }
                    Button(
                        onClick = { CarPlayer.stop() }, modifier = Modifier.weight(1f).height(56.dp),
                        shape = RoundedCornerShape(28.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Brand.Ink, contentColor = Brand.Ground),
                    ) { Text("Stop", style = MaterialTheme.typography.labelLarge) }
                }
                Spacer(Modifier.height(12.dp))
                Segmented(left = "Fill screen", right = "Fit video", rightSelected = !fill) { fit ->
                    if (fit == fill) CarPlayer.toggleFill()
                }
            } else {
                Text("Play on car", style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(6.dp))
                Text("Keeps playing while you use your phone", color = Brand.Muted,
                    style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(24.dp))
                OutlinedTextField(
                    value = link, onValueChange = { link = it.trim() }, singleLine = true,
                    placeholder = { Text("Paste a link") }, shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                PrimaryButton("Play", onClick = {
                    val url = if (link.startsWith("http")) link else "https://$link"
                    if (link.isNotEmpty()) CarPlayer.play(this@MainActivity, Uri.parse(url))
                })
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = { pickVideo.launch(arrayOf("video/*")) },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    shape = RoundedCornerShape(28.dp), border = BorderStroke(1.dp, Brand.Line),
                ) { Text("Choose a video", color = Brand.Ink, style = MaterialTheme.typography.labelLarge) }
            }
        }
    }

    @Composable
    private fun ColumnScope.MirrorTab() {
        Column(
            Modifier.weight(1f).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (casting) {
                Box(Modifier.size(72.dp).background(Brand.Sun.copy(alpha = 0.14f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    Box(Modifier.size(14.dp).background(Brand.Sun, CircleShape))
                }
                Spacer(Modifier.height(16.dp))
                Text("Casting", style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(6.dp))
                Text(when {
                        !(wholeScreen || !canShareOneApp) -> "Notifications stay on your phone"
                        muting -> "Notifications are muted"
                        else -> "Notifications can show on the car"
                    },
                    color = Brand.Muted, style = MaterialTheme.typography.bodyMedium)
                if ((wholeScreen || !canShareOneApp) && !muting && !muteBannerDismissed) {
                    Spacer(Modifier.height(24.dp))
                    MuteBanner()
                }
            } else {
                Button(
                    onClick = { startCasting() }, shape = CircleShape,
                    modifier = Modifier.size(152.dp).semantics { contentDescription = "Cast to car" },
                    colors = ButtonDefaults.buttonColors(containerColor = Brand.Sun, contentColor = Brand.Ground),
                ) { Icon(painterResource(R.drawable.ic_ms_cast), null, modifier = Modifier.size(56.dp)) }
                Spacer(Modifier.height(20.dp))
                Text("Cast to car", style = MaterialTheme.typography.headlineSmall)
            }
        }

        if (casting) {
            PrimaryButton("Stop", ::stopCasting, light = true)
        } else {
            if (canShareOneApp) {
                Segmented(
                    left = "One app", right = "Whole screen", rightSelected = wholeScreen,
                ) { whole ->
                    wholeScreen = whole
                    prefs.edit().putBoolean("whole_screen", whole).apply()
                }
                Spacer(Modifier.height(12.dp))
            }
            if (wholeScreen || !canShareOneApp) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Mute notifications", style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f))
                    Switch(
                        checked = muting,
                        onCheckedChange = ::setMute,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Brand.Ground, checkedTrackColor = Brand.Sun,
                            uncheckedThumbColor = Brand.Muted, uncheckedTrackColor = Brand.Raised,
                            uncheckedBorderColor = Brand.Line,
                        ),
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
            if (!usageAccess) {
                TextButton(
                    onClick = { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Allow Usage access to keep chats private", color = Brand.Sun) }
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

    @Composable
    private fun UpdateBanner(r: Updater.Release) {
        Row(
            Modifier.fillMaxWidth().background(Brand.Raised, RoundedCornerShape(16.dp))
                .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Version ${r.version} is ready", style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f))
            Button(
                onClick = { installUpdate(r) }, enabled = !updating,
                shape = RoundedCornerShape(12.dp), modifier = Modifier.height(40.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Brand.Sun, contentColor = Brand.Ground),
            ) { Text(if (updating) "Downloading" else "Update") }
        }
    }

    @Composable
    private fun Help(onBack: () -> Unit) {
        val steps = listOf(
            buildAnnotatedString { append("Open Android Auto settings") },
            buildAnnotatedString { append("Tap "); bold("Version"); append(" 10 times, then "); bold("OK") },
            buildAnnotatedString { append("Menu > "); bold("Developer settings") },
            buildAnnotatedString { append("Turn on "); bold("Unknown sources") },
            buildAnnotatedString { append("Reconnect your car. SunnyTV appears in the app bar.") },
        )
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp).padding(top = 36.dp, bottom = 28.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.offset(x = (-12).dp)) {
                    Icon(painterResource(R.drawable.ic_ms_arrow_back), "Back", tint = Brand.Ink)
                }
            }
            Text("Set up Android Auto", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(24.dp))
            steps.forEachIndexed { i, step ->
                Row(Modifier.padding(bottom = 18.dp), verticalAlignment = Alignment.Top) {
                    Box(Modifier.size(28.dp).background(Brand.Raised, CircleShape), contentAlignment = Alignment.Center) {
                        Text("${i + 1}", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(Modifier.width(14.dp))
                    Text(step, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 3.dp))
                }
            }
            Spacer(Modifier.weight(1f))
            PrimaryButton("Open Android Auto settings", ::openAndroidAutoSettings)
            Spacer(Modifier.height(16.dp))
            Text("Version ${BuildConfig.VERSION_NAME}", color = Brand.Muted,
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.align(Alignment.CenterHorizontally))
        }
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

    companion object { const val EXTRA_START_AUTO = "start_auto" }
}
