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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        setContent { App() }
    }
}

private data class Perms(
    val mic: Boolean = false,
    val overlay: Boolean = false,
    val accessibility: Boolean = false
)

private val PhoneWidth = 460.dp

@Composable
private fun App() {
    var themeMode by remember { mutableStateOf(Prefs.themeMode) }
    var screen by remember { mutableStateOf(0) }

    BubbleTheme(themeMode) {
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
            when (screen) {
                1 -> SettingsScreen(
                    themeMode = themeMode,
                    onTheme = {
                        themeMode = it
                        Prefs.themeMode = it
                    },
                    onDone = { screen = 0 }
                )
                else -> HomeScreen(onSettings = { screen = 1 })
            }
        }
    }
}

@Composable
private fun HomeScreen(onSettings: () -> Unit) {
    val context = LocalContext.current
    var perms by remember { mutableStateOf(Perms()) }
    var running by remember { mutableStateOf(OverlayService.alive) }
    var configured by remember {
        mutableStateOf(Prefs.relayBaseUrl.isNotBlank() && Prefs.relayToken.isNotBlank())
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    LaunchedEffect(Unit) {
        while (true) {
            perms = readPerms(context)
            running = OverlayService.alive
            configured = Prefs.relayBaseUrl.isNotBlank() && Prefs.relayToken.isNotBlank()
            delay(400)
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier
                .widthIn(max = PhoneWidth)
                .fillMaxWidth()
                .fillMaxSize()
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
            Text(
                text = when {
                    running && Prefs.trigger == Trigger.HOLD -> "on · hold · Studio Codex"
                    running -> "on · tap · Studio Codex"
                    else -> "off"
                },
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.secondary
            )

            Spacer(Modifier.height(36.dp))
            PermRow("Mikrofon", perms.mic) { requestAudio(permissionLauncher) }
            PermRow("Overlay", perms.overlay) { openOverlaySettings(context) }
            PermRow("Accessibility", perms.accessibility) { openAccessibilitySettings(context) }
            PermRow("Studio relay", configured) { onSettings() }

            Spacer(Modifier.height(28.dp))
            val ready = perms.mic && perms.overlay && perms.accessibility && configured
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
            TextButton(onClick = onSettings, modifier = Modifier.align(Alignment.End)) {
                Text("Ustawienia")
            }

            Spacer(Modifier.weight(1f))
            Text(
                text = "Audio idzie Tailscale → Studio → ChatGPT (sesja Codex). Token Codex zostaje na Macu.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.padding(bottom = 28.dp)
            )
        }
    }
}

@Composable
private fun SettingsScreen(
    themeMode: ThemeMode,
    onTheme: (ThemeMode) -> Unit,
    onDone: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(Prefs.relayBaseUrl) }
    var token by remember { mutableStateOf(Prefs.relayToken) }
    var trigger by remember { mutableStateOf(Prefs.trigger) }
    var codec by remember { mutableStateOf(Prefs.audioCodec) }
    var onlyFocused by remember { mutableStateOf(Prefs.onlyWhenFocused) }
    var pingMsg by remember { mutableStateOf<String?>(null) }
    var pingOk by remember { mutableStateOf(false) }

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
                    Prefs.relayBaseUrl = url
                    Prefs.relayToken = token
                    Prefs.trigger = trigger
                    Prefs.audioCodec = codec
                    Prefs.onlyWhenFocused = onlyFocused
                    onDone()
                }) { Text("Gotowe") }
            }

            Spacer(Modifier.height(20.dp))
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("Adres relay Studio") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                label = { Text("Token relay") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    Prefs.relayBaseUrl = url
                    Prefs.relayToken = token
                    scope.launch {
                        pingMsg = "Sprawdzam…"
                        pingOk = false
                        val outcome = RelayApi.ping()
                        pingOk = outcome.text != null
                        pingMsg = outcome.text?.let { "OK — Studio odpowiada" }
                            ?: outcome.error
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
