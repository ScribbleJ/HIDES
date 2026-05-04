package com.scribblej.hides

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothProfile
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HidesService.start(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    HidesScreen()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HidesScreen() {
    val context = LocalContext.current
    var permsGranted by remember { mutableStateOf(hasRequiredPerms(context)) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        permsGranted = results.values.all { it }
        if (permsGranted) HidesService.start(context)
    }

    LaunchedEffect(Unit) {
        if (!permsGranted) permLauncher.launch(requiredPerms())
    }

    val client = remember { HidesClient(context) }
    DisposableEffect(client, permsGranted) {
        if (permsGranted) client.bind()
        onDispose { client.unbind() }
    }
    val state by client.state.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("HIDES", fontWeight = FontWeight.SemiBold) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                )
            )
        }
    ) { inner ->
        if (!permsGranted) {
            PermissionGate(inner) { permLauncher.launch(requiredPerms()) }
            return@Scaffold
        }
        Column(
            modifier = Modifier
                .padding(inner)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            StatusCard(state)
            DebugSendCard(state, client)
            PairedDevicesCard(state, client, context)
        }
    }
}

@Composable
private fun PermissionGate(inner: PaddingValues, onGrant: () -> Unit) {
    Column(
        modifier = Modifier
            .padding(inner)
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Bluetooth + notification permissions are required for HIDES to register the HID profile and post its foreground notification.")
        Button(onClick = onGrant) { Text("Grant permissions") }
    }
}

@Composable
private fun StatusCard(state: HidesClient.State) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (state.activeDevice?.connectionState == BluetoothProfile.STATE_CONNECTED)
                MaterialTheme.colorScheme.secondaryContainer
            else MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionHeader("STATUS")
            StatusLine("Service", if (state.bound) "Bound (API v${state.apiVersion})" else "Connecting…")
            StatusLine("Active host", state.activeDevice?.name ?: "None")
            StatusLine("Connection", connectionStateLabel(state.activeDevice?.connectionState))
            Divider()
            Text(
                "HIDES owns the BT HID profile registration on this phone. Other apps bind to it instead of registering the HID profile themselves.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DebugSendCard(state: HidesClient.State, client: HidesClient) {
    val context = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var typeText by remember { mutableStateOf("") }
    var lastResult by remember { mutableStateOf<String?>(null) }

    val activeAddr = state.activeDevice?.address
    val canSend = state.bound &&
        state.activeDevice?.connectionState == BluetoothProfile.STATE_CONNECTED

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionHeader("DEBUG SEND")
            OutlinedTextField(
                value = typeText,
                onValueChange = { typeText = it },
                label = { Text("Text to type") },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = canSend && typeText.isNotEmpty(),
                    onClick = {
                        val addr = activeAddr ?: return@Button
                        val text = typeText
                        scope.launch(Dispatchers.IO) {
                            val ok = client.typeString(addr, text)
                            lastResult = if (ok) "Sent ${text.length} chars" else "Send failed"
                        }
                    },
                ) { Text("Send") }
                Button(
                    enabled = canSend,
                    onClick = {
                        val addr = activeAddr ?: return@Button
                        val clip = clipboardText(context) ?: return@Button
                        scope.launch(Dispatchers.IO) {
                            val ok = client.typeString(addr, clip)
                            lastResult = if (ok) "Sent ${clip.length} chars (clipboard)" else "Send failed"
                        }
                    },
                ) { Text("Send clipboard") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = canSend,
                    onClick = {
                        val addr = activeAddr ?: return@Button
                        scope.launch(Dispatchers.IO) {
                            // Move +20,+20, click+release left, wheel up then down.
                            val a = client.sendMouse(addr, 0, 20, 20, 0)
                            Thread.sleep(40)
                            val b = client.sendMouse(addr, 1, 0, 0, 0)
                            Thread.sleep(40)
                            val c = client.sendMouse(addr, 0, 0, 0, 0)
                            Thread.sleep(40)
                            val d = client.sendMouse(addr, 0, 0, 0, 1)
                            Thread.sleep(40)
                            val e = client.sendMouse(addr, 0, 0, 0, -1)
                            lastResult = "Mouse: ${listOf(a, b, c, d, e).count { it }}/5 ok"
                        }
                    },
                ) { Text("Test mouse") }
                Button(
                    enabled = canSend,
                    onClick = {
                        val addr = activeAddr ?: return@Button
                        scope.launch(Dispatchers.IO) {
                            val ok = client.typeString(addr, "Hello World! 1!2@3#")
                            lastResult = if (ok) "Modifier test sent" else "Modifier test failed"
                        }
                    },
                ) { Text("Test modifiers") }
            }
            lastResult?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!canSend) {
                Text(
                    "Select a host below and wait for it to connect before sending.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun PairedDevicesCard(state: HidesClient.State, client: HidesClient, context: Context) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SectionHeader("PAIRED HOSTS")
            if (state.pairedDevices.isEmpty()) {
                Text(
                    "No paired devices visible to HIDES. Pair a host from system Bluetooth settings; HIDES advertises HID continuously while running.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            } else {
                state.pairedDevices.forEach { device ->
                    DeviceRow(
                        device = device,
                        active = device.address == state.activeDevice?.address,
                        onSelect = { client.acquire(device.address) },
                        onClear = { client.release(device.address) },
                    )
                }
            }
            TextButton(
                onClick = {
                    context.startActivity(
                        Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                            .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            ) { Text("Make discoverable (2 min)") }
            TextButton(
                onClick = {
                    context.startActivity(
                        Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            ) { Text("Open Bluetooth settings") }
        }
    }
}

@Composable
private fun DeviceRow(
    device: HidesDevice,
    active: Boolean,
    onSelect: () -> Unit,
    onClear: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(
                if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
            )
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 4.dp)) {
            Text(
                device.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            )
            Text(
                "${device.address}  ·  ${connectionStateLabel(device.connectionState)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (active) {
            TextButton(onClick = onClear) { Text("Release") }
        } else {
            TextButton(onClick = onSelect) { Text("Acquire") }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.8.sp,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun StatusLine(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
    }
}

private fun connectionStateLabel(state: Int?): String = when (state) {
    BluetoothProfile.STATE_CONNECTED -> "Connected"
    BluetoothProfile.STATE_CONNECTING -> "Connecting…"
    BluetoothProfile.STATE_DISCONNECTING -> "Disconnecting…"
    BluetoothProfile.STATE_DISCONNECTED -> "Disconnected"
    else -> "—"
}

private fun clipboardText(context: Context): String? {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    val clip = cm.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).coerceToText(context).toString()
}

private fun requiredPerms(): Array<String> {
    val perms = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        perms += Manifest.permission.BLUETOOTH_CONNECT
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        perms += Manifest.permission.POST_NOTIFICATIONS
    }
    return perms.toTypedArray()
}

private fun hasRequiredPerms(context: Context): Boolean =
    requiredPerms().all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
