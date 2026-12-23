package io.github.leacoder0.localcast.share

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { ShareScreen() }
            }
        }
    }
}

private val requestedPermissions =
    if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()

@Composable
private fun ShareScreen() {
    val context = LocalContext.current
    val status by ShareState.status.collectAsStateWithLifecycle()
    var name by remember { mutableStateOf(Prefs.serverName(context)) }
    var folders by remember { mutableStateOf(Folders.list(context)) }
    var summary by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var batteryExempt by remember { mutableStateOf(isBatteryExempt(context)) }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching { Folders.add(context, uri) }
            refresh++
        }
    }
    LaunchedEffect(Unit) {
        if (requestedPermissions.any { !granted(context, it) }) permissions.launch(requestedPermissions)
    }
    LifecycleResumeEffect(Unit) {
        refresh++
        batteryExempt = isBatteryExempt(context)
        onPauseOrDispose { }
    }
    LaunchedEffect(refresh, status.running) {
        val (list, text) = withContext(Dispatchers.IO) {
            val list = Folders.list(context)
            val count = runCatching { SafLibrary(context).countVideos() }.getOrDefault(0 to false)
            list to Folders.summary(context, list.size, count)
        }
        folders = list
        summary = text
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
        OutlinedTextField(
            value = name,
            onValueChange = { name = it; Prefs.setServerName(context, it) },
            label = { Text(stringResource(R.string.server_name)) },
            singleLine = true,
            enabled = !status.running,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { if (status.running) ShareService.stop(context) else ShareService.start(context) },
            enabled = status.running || folders.isNotEmpty(),
            colors = if (status.running) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            else ButtonDefaults.buttonColors(),
            modifier = Modifier.fillMaxWidth().height(96.dp),
        ) {
            Text(
                stringResource(if (status.running) R.string.stop_sharing else R.string.start_sharing),
                style = MaterialTheme.typography.headlineSmall,
            )
        }
        if (status.running) {
            Text(stringResource(R.string.sharing_at), style = MaterialTheme.typography.titleMedium)
            Text(
                status.url ?: stringResource(R.string.no_wifi),
                style = MaterialTheme.typography.titleLarge,
                fontFamily = FontFamily.Monospace,
            )
        }
        if (folders.isNotEmpty()) Text(summary, style = MaterialTheme.typography.bodyLarge)
        // The TV streams from this phone's server, so remote play needs sharing on.
        OutlinedButton(
            onClick = { context.startActivity(Intent(context, RemoteActivity::class.java)) },
            enabled = status.running,
            modifier = Modifier.fillMaxWidth().height(56.dp),
        ) { Text(stringResource(R.string.play_on_tv), style = MaterialTheme.typography.titleMedium) }
        status.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (!batteryExempt) BatteryCard { requestBatteryExemption(context) }

        HorizontalDivider()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.shared_folders), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = { picker.launch(null) }) { Text(stringResource(R.string.add_folder)) }
        }
        if (folders.isEmpty()) Text(stringResource(R.string.no_folders), style = MaterialTheme.typography.bodyMedium)
        folders.forEach { f ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(f.name, style = MaterialTheme.typography.bodyLarge)
                    Text(f.path, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = { Folders.remove(context, f.treeUri); refresh++ }) { Text(stringResource(R.string.remove)) }
            }
        }
    }
}

private fun granted(context: Context, permission: String) =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

/**
 * OEM app freezers (OnePlus/ColorOS "Hans", and similar on Xiaomi/Samsung) freeze a battery-optimised app at
 * screen-off even while it runs a foreground service, and its server stops accepting connections. Exempt apps
 * are thawed as soon as a packet arrives, so the TV/laptop stay served. Nothing in-app can override the freezer.
 */
private fun isBatteryExempt(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) ?: true

@SuppressLint("BatteryLife") // sideloaded LAN tool; exemption is the documented fix for OEM freezers
private fun requestBatteryExemption(context: Context) {
    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
    val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    runCatching { context.startActivity(direct) }.recoverCatching { context.startActivity(fallback) }
}

@Composable
private fun BatteryCard(onFix: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.battery_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.battery_body), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onFix, modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.battery_fix)) }
        }
    }
}
