package dev.voicecraft.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val homeTest by viewModels<HomeTestResult>()
    private var settingsOpen by mutableStateOf(false)
    private var resumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        settingsOpen = savedInstanceState?.getBoolean("settings_open") ?: false
        setContent {
            App(homeTest, settingsOpen) { open ->
                settingsOpen = open
                updateHomeTarget()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        updateHomeTarget()
    }

    override fun onPause() {
        resumed = false
        updateHomeTarget()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        updateHomeTarget(hasFocus)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("settings_open", settingsOpen)
        super.onSaveInstanceState(outState)
    }

    private fun updateHomeTarget(focused: Boolean = window.decorView.hasWindowFocus()) {
        if (resumed && focused && !settingsOpen) {
            VoiceBridge.visibleHome.value = homeTest
        } else {
            VoiceBridge.visibleHome.compareAndSet(homeTest, null)
        }
    }
}

class HomeTestResult : ViewModel(), VoiceBridge.HomeTest {
    var transcript by mutableStateOf("")
        private set

    override fun showTranscript(text: String) {
        transcript = text
    }
}

private data class Perms(
    val mic: Boolean = false,
    val overlay: Boolean = false,
    val accessibility: Boolean = false
)

private val PhoneWidth = 460.dp

@Composable
private fun App(homeTest: HomeTestResult, settingsOpen: Boolean, showSettings: (Boolean) -> Unit) {
    var themeMode by remember { mutableStateOf(Prefs.themeMode) }

    BubbleTheme(themeMode) {
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
            if (settingsOpen) {
                SettingsScreen(
                    themeMode = themeMode,
                    onTheme = {
                        themeMode = it
                        Prefs.themeMode = it
                    },
                    onDone = { showSettings(false) }
                )
            } else {
                HomeScreen(homeTest, onSettings = { showSettings(true) })
            }
        }
    }
}

@Composable
private fun HomeScreen(homeTest: HomeTestResult, onSettings: () -> Unit) {
    val context = LocalContext.current
    val versionName = remember(context) {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }
    var perms by remember { mutableStateOf(Perms()) }
    var running by remember { mutableStateOf(OverlayService.alive) }
    var configured by remember { mutableStateOf(Prefs.relayBaseUrl.isNotBlank()) }
    var relayHost by remember { mutableStateOf(Prefs.relayHost) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    LaunchedEffect(Unit) {
        while (true) {
            perms = readPerms(context)
            running = OverlayService.alive
            configured = Prefs.relayBaseUrl.isNotBlank()
            relayHost = Prefs.relayHost
            delay(400)
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier
                .widthIn(max = PhoneWidth)
                .fillMaxWidth()
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 26.dp)
        ) {
            Spacer(Modifier.height(56.dp))
            Text(
                text = "VoiceCraft",
                fontSize = 34.sp,
                fontWeight = FontWeight.Black,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(Modifier.height(6.dp))
            versionName?.let {
                Text(
                    text = "Wersja $it",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }
            val hostLabel = relayHost.ifBlank { "relay" }
            Text(
                text = when {
                    running && Prefs.trigger == Trigger.HOLD -> "on · hold · $hostLabel Codex"
                    running -> "on · tap · $hostLabel Codex"
                    else -> "off"
                },
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.secondary
            )

            Spacer(Modifier.height(36.dp))
            PermRow("Mikrofon", perms.mic) { requestAudio(permissionLauncher) }
            PermRow("Overlay", perms.overlay) { openOverlaySettings(context) }
            PermRow("Accessibility", perms.accessibility) { openAccessibilitySettings(context) }
            PermRow("Relay Tailscale (${relayHost.ifBlank { "brak" }})", configured) { onSettings() }

            Spacer(Modifier.height(28.dp))
            val ready = perms.mic && perms.overlay && configured
            Button(
                onClick = {
                    if (running) stopOverlay(context) else startOverlay(context)
                },
                enabled = ready || running,
                modifier = Modifier.fillMaxWidth().height(52.dp)
            ) {
                Text(if (running) "Stop" else "Start chmurki")
            }

            Spacer(Modifier.height(12.dp))
            Text("Test dyktowania", style = MaterialTheme.typography.titleMedium)
            Text(
                when {
                    !running -> "Uruchom chmurkę, aby przetestować dyktowanie."
                    Prefs.trigger == Trigger.HOLD -> "Przytrzymaj chmurkę, powiedz kilka słów i puść."
                    else -> "Stuknij chmurkę, powiedz kilka słów i stuknij ją ponownie."
                },
                style = MaterialTheme.typography.bodyMedium
            )
            if (homeTest.transcript.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(homeTest.transcript, style = MaterialTheme.typography.bodyLarge)
            }
            if (!perms.accessibility) {
                Text(
                    "Aby wstawiać tekst w innych aplikacjach, włącz Accessibility.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            TextButton(onClick = onSettings, modifier = Modifier.align(Alignment.End)) {
                Text("Ustawienia")
            }

            Spacer(Modifier.height(16.dp))
            Text(
                text = "Audio idzie Tailscale → relay → ChatGPT (sesja Codex). Token w Tailscale jest opcjonalny.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.padding(bottom = 28.dp)
            )
        }
    }
}

private fun parsePort(raw: String): Int =
    raw.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: Prefs.DEFAULT_RELAY_PORT

@Composable
private fun SettingsScreen(
    themeMode: ThemeMode,
    onTheme: (ThemeMode) -> Unit,
    onDone: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var primaryHost by remember { mutableStateOf(Prefs.relayHost) }
    var fallbackHost by remember { mutableStateOf(Prefs.fallbackHost) }
    var portText by remember { mutableStateOf(Prefs.relayPort.toString()) }
    var token by remember { mutableStateOf(Prefs.relayToken) }
    var trigger by remember { mutableStateOf(Prefs.trigger) }
    var codec by remember { mutableStateOf(Prefs.audioCodec) }
    var onlyFocused by remember { mutableStateOf(Prefs.onlyWhenFocused) }
    var pingMsg by remember { mutableStateOf<String?>(null) }
    var pingOk by remember { mutableStateOf(false) }

    var discovery by remember { mutableStateOf<DiscoveryResult?>(null) }
    var scanning by remember { mutableStateOf(false) }
    var pickerTarget by remember { mutableStateOf<Int?>(null) }

    fun persistRelaySettings() {
        val port = parsePort(portText)
        portText = port.toString()
        Prefs.relayPort = port
        Prefs.relayHost = primaryHost
        Prefs.fallbackHost = fallbackHost
        Prefs.relayToken = token
    }

    fun runScan() {
        val port = parsePort(portText)
        scope.launch {
            scanning = true
            discovery = TailscaleDiscovery.discover(context, port)
            scanning = false
        }
    }

    LaunchedEffect(Unit) {
        runScan()
    }

    val peers = discovery?.peers.orEmpty()
    val readyPeers = peers.filter {
        it.probe == RelayProbe.READY || it.probe == RelayProbe.AUTH_REQUIRED
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier
                .widthIn(max = PhoneWidth)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 26.dp)
        ) {
            Spacer(Modifier.height(48.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Ustawienia", fontSize = 28.sp, fontWeight = FontWeight.Black)
                TextButton(onClick = {
                    persistRelaySettings()
                    Prefs.trigger = trigger
                    Prefs.audioCodec = codec
                    Prefs.onlyWhenFocused = onlyFocused
                    onDone()
                }) { Text("Gotowe") }
            }

            Spacer(Modifier.height(16.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Urządzenia Tailscale", fontWeight = FontWeight.SemiBold)
                TextButton(
                    onClick = { runScan() },
                    enabled = !scanning
                ) {
                    Text(if (scanning) "Szukam…" else "Odśwież listę")
                }
            }

            val scanSummary = when {
                scanning && discovery == null -> "Skanuję sieć Tailscale…"
                discovery?.vpnActive == false -> "Tailscale VPN nieaktywny — wpisz nazwę lub włącz Tailscale"
                discovery != null -> {
                    val readyCount = peers.count { it.probe == RelayProbe.READY }
                    "Znaleziono ${peers.size} urządzeń w Tailscale ($readyCount z aktywnym relay)"
                }
                else -> ""
            }
            if (scanSummary.isNotBlank()) {
                Text(
                    scanSummary,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
            }

            if (readyPeers.isNotEmpty()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    readyPeers.forEach { peer ->
                        val badge = if (peer.probe == RelayProbe.READY) "OK" else "401"
                        FilterChip(
                            selected = primaryHost.equals(peer.name, ignoreCase = true) ||
                                primaryHost == peer.ip,
                            onClick = { primaryHost = peer.name },
                            label = { Text("${peer.name} · $badge") }
                        )
                    }
                }
            }

            OutlinedTextField(
                value = primaryHost,
                onValueChange = { primaryHost = it },
                label = { Text("Urządzenie Tailscale (główne)") },
                singleLine = true,
                trailingIcon = {
                    TextButton(onClick = { pickerTarget = 0 }) { Text("Lista") }
                },
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = fallbackHost,
                onValueChange = { fallbackHost = it },
                label = { Text("Backup relay (opcjonalnie)") },
                singleLine = true,
                trailingIcon = {
                    TextButton(onClick = { pickerTarget = 1 }) { Text("Lista") }
                },
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = portText,
                onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                label = { Text("Port relay") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                label = { Text("Token relay (opcjonalny w Tailscale)") },
                supportingText = {
                    Text("W Tailscale zostaw puste — relay weryfikuje urządzenie przez Tailscale.")
                },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth()
            )
            if (token.isNotBlank()) {
                TextButton(
                    onClick = { token = "" },
                    modifier = Modifier.align(Alignment.End)
                ) {
                    Text("Wyczyść token")
                }
            }

            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    persistRelaySettings()
                    scope.launch {
                        pingMsg = "Sprawdzam…"
                        pingOk = false
                        val outcome = RelayApi.ping()
                        pingOk = outcome.text != null
                        pingMsg = outcome.text ?: outcome.error
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Test połączenia") }
            if (pingMsg != null) {
                Text(
                    pingMsg!!,
                    color = if (pingOk) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.error,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }

            Spacer(Modifier.height(22.dp))
            Text("Trigger", fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = trigger == Trigger.HOLD,
                    onClick = { trigger = Trigger.HOLD },
                    label = { Text("Hold") }
                )
                FilterChip(
                    selected = trigger == Trigger.TAP,
                    onClick = { trigger = Trigger.TAP },
                    label = { Text("Tap") }
                )
            }

            Spacer(Modifier.height(16.dp))
            Text("Kodek", fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = codec == AudioCodec.OPUS_WEBM,
                    onClick = { codec = AudioCodec.OPUS_WEBM },
                    label = { Text("Opus/WebM") }
                )
                FilterChip(
                    selected = codec == AudioCodec.WAV,
                    onClick = { codec = AudioCodec.WAV },
                    label = { Text("WAV") }
                )
            }

            Spacer(Modifier.height(16.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Tylko przy fokusie pola")
                Switch(checked = onlyFocused, onCheckedChange = { onlyFocused = it })
            }

            Spacer(Modifier.height(16.dp))
            Text("Motyw", fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ThemeMode.entries.forEach { mode ->
                    FilterChip(
                        selected = themeMode == mode,
                        onClick = { onTheme(mode) },
                        label = { Text(mode.name.lowercase()) }
                    )
                }
            }
            Spacer(Modifier.height(40.dp))
        }

        val target = pickerTarget
        if (target != null) {
            AlertDialog(
                onDismissRequest = { pickerTarget = null },
                title = {
                    Text(
                        if (target == 1) "Backup relay (Tailscale)"
                        else "Wybierz urządzenie Tailscale"
                    )
                },
                text = {
                    LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        if (target == 1) {
                            item {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            fallbackHost = ""
                                            pickerTarget = null
                                        }
                                        .padding(vertical = 10.dp)
                                ) {
                                    Text("Brak (wyłącz backup)", fontWeight = FontWeight.SemiBold)
                                }
                                HorizontalDivider()
                            }
                        }
                        if (peers.isEmpty()) {
                            item {
                                Text(
                                    "Brak wykrytych urządzeń Tailscale",
                                    color = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.padding(vertical = 10.dp)
                                )
                            }
                        } else {
                            items(peers) { peer ->
                                val status = when (peer.probe) {
                                    RelayProbe.READY -> " · Relay OK"
                                    RelayProbe.AUTH_REQUIRED -> " · wymaga tokenu (401)"
                                    else -> ""
                                }
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            if (target == 1) {
                                                fallbackHost = peer.name
                                            } else {
                                                primaryHost = peer.name
                                            }
                                            pickerTarget = null
                                        }
                                        .padding(vertical = 10.dp)
                                ) {
                                    Text(peer.name, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "${peer.ip}$status",
                                        fontSize = 12.sp,
                                        color = if (peer.probe == RelayProbe.READY) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.secondary
                                        }
                                    )
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { pickerTarget = null }) { Text("Zamknij") }
                }
            )
        }
    }
}

@Composable
private fun PermRow(label: String, ok: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 16.sp)
        Text(
            if (ok) "OK" else "Ustaw",
            color = if (ok) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.error,
            fontWeight = FontWeight.SemiBold
        )
    }
}

private fun readPerms(context: Context): Perms {
    val mic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    val overlay = Settings.canDrawOverlays(context)
    val accessibility = isAccessibilityEnabled(context)
    return Perms(mic, overlay, accessibility)
}

private fun isAccessibilityEnabled(context: Context): Boolean {
    val expected = ComponentName(context, InputWatchService::class.java).flattenToString()
    val enabled = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ).orEmpty()
    return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
}

private fun requestAudio(launcher: androidx.activity.result.ActivityResultLauncher<Array<String>>) {
    val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
    if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
    launcher.launch(perms.toTypedArray())
}

private fun openOverlaySettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        Uri.parse("package:${context.packageName}")
    )
    context.startActivity(intent)
}

private fun openAccessibilitySettings(context: Context) {
    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
}

private fun startOverlay(context: Context) {
    Prefs.running = true
    ContextCompat.startForegroundService(context, Intent(context, OverlayService::class.java))
}

private fun stopOverlay(context: Context) {
    Prefs.running = false
    context.startService(Intent(context, OverlayService::class.java).setAction("stop"))
}
