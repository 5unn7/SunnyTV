package com.sunnytv.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.sunnytv.app.net.Discovery
import com.sunnytv.app.receiver.ReceiverActivity
import com.sunnytv.app.sender.ScreenCaptureService

/** Same app on phone and head unit: the user picks Send or Receive. */
class MainActivity : ComponentActivity() {

    private lateinit var discovery: Discovery
    private val cars = mutableStateListOf<Car>()
    private var pending: Car? = null
    private var pendingCode = 0

    data class Car(val name: String, val host: String)

    private val captureConsent = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val car = pending ?: return@registerForActivityResult
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            prefs.edit().putString("last_host", car.host).putInt("last_code", pendingCode).apply()
            ScreenCaptureService.start(this, res.resultCode, res.data!!, car.host, pendingCode)
        }
    }

    private val permissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { askCaptureConsent() }

    private val prefs by lazy { getSharedPreferences("sunnytv", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        discovery = Discovery(this)

        // A device set up as a receiver opens straight into receive mode (auto-start in the car).
        if (prefs.getString("mode", null) == "receive") {
            startActivity(Intent(this, ReceiverActivity::class.java)); finish(); return
        }

        setContent {
            MaterialTheme {
                var acceptedNotice by remember { mutableStateOf(prefs.getBoolean("notice_ok", false)) }
                var mode by remember { mutableStateOf(prefs.getString("mode", null)) }
                Surface(Modifier.fillMaxSize()) {
                    when {
                        !acceptedNotice -> SafetyNotice {
                            prefs.edit().putBoolean("notice_ok", true).apply(); acceptedNotice = true
                        }
                        mode == null -> ModePicker(
                            onSend = { prefs.edit().putString("mode", "send").apply(); mode = "send" },
                            onReceive = {
                                prefs.edit().putString("mode", "receive").apply()
                                startActivity(Intent(this, ReceiverActivity::class.java)); finish()
                            })
                        else -> SendScreen()
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        cars.clear()
        discovery.browse { name, host, _ ->
            runOnUiThread { if (cars.none { it.host == host }) cars.add(Car(name, host)) }
        }
    }

    override fun onStop() { discovery.stop(); super.onStop() }

    private fun connect(car: Car, code: Int) {
        pending = car; pendingCode = code
        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO) // for car audio; video still works if denied
            if (android.os.Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissions.launch(perms.toTypedArray())
    }

    private fun askCaptureConsent() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        captureConsent.launch(mpm.createScreenCaptureIntent())
    }

    @Composable
    private fun SafetyNotice(onOk: () -> Unit) {
        Column(Modifier.padding(32.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Before you start", style = MaterialTheme.typography.headlineMedium)
            Text("SunnyTV shows your phone on the car screen. Watch only when the car is parked, " +
                "or let passengers use it. Never watch while driving.")
            Button(onClick = onOk) { Text("I understand") }
        }
    }

    @Composable
    private fun ModePicker(onSend: () -> Unit, onReceive: () -> Unit) {
        Column(Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Where is SunnyTV installed?", style = MaterialTheme.typography.headlineSmall)
            Button(onClick = onSend, Modifier.fillMaxWidth()) { Text("On my phone (send)") }
            OutlinedButton(onClick = onReceive, Modifier.fillMaxWidth()) { Text("On the car screen (receive)") }
        }
    }

    @Composable
    private fun SendScreen() {
        var code by remember { mutableStateOf(prefs.getInt("last_code", 0).takeIf { it != 0 }?.toString() ?: "") }
        val lastHost = prefs.getString("last_host", null)
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Cast to your car", style = MaterialTheme.typography.headlineSmall)
            OutlinedTextField(value = code, onValueChange = { code = it.filter(Char::isDigit).take(4) },
                label = { Text("Pairing code on the car screen") })
            Text(if (cars.isEmpty()) "Looking for SunnyTV car screens on this Wi-Fi..." else "Tap your car:")
            LazyColumn {
                items(cars) { car ->
                    val last = car.host == lastHost
                    ListItem(
                        headlineContent = { Text(car.name) },
                        supportingContent = { Text(if (last) "${car.host} · last used" else car.host) },
                        modifier = Modifier.clickable(enabled = code.length == 4) { connect(car, code.toInt()) })
                }
            }
            if (!ProStatus.isPro) Text("Free: ${ProStatus.FREE_SESSION_MINUTES}-minute sessions with a watermark. " +
                "Pro removes both and unlocks 1080p.", style = MaterialTheme.typography.bodySmall)
        }
    }
}
