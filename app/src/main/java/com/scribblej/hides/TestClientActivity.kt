package com.scribblej.hides

import android.bluetooth.BluetoothProfile
import android.os.Bundle
import android.os.Process
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Lives in a dedicated `:testclient` process (see Manifest). Same source code as
 * MainActivity's HidesClient, but reaches HidesService across a binder boundary
 * — so this is what proves the AIDL surface, parcelable marshaling, and the
 * per-PID listener / refcount bookkeeping all behave for real cross-process
 * clients (TSA being the motivating consumer).
 */
class TestClientActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d("TestClient", "onCreate pid=${Process.myPid()} (separate from HidesService pid)")
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Screen()
                }
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun Screen() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val client = remember { HidesClient(context) }
    val state by client.state.collectAsState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var lastResult by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        client.bind()
        onDispose { client.unbind() }
    }

    val activeAddr = state.activeDevice?.address
    val canSend = state.bound &&
        state.activeDevice?.connectionState == BluetoothProfile.STATE_CONNECTED

    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("HIDES test client (pid ${Process.myPid()})",
            style = MaterialTheme.typography.titleMedium)
        Text("Bound: ${state.bound}  ·  Active: ${state.activeDevice?.name ?: "none"}  ·  " +
                "Connected: ${state.activeDevice?.connectionState == BluetoothProfile.STATE_CONNECTED}",
            style = MaterialTheme.typography.bodySmall)
        Text(lastResult, color = Color(0xFF80FF80))
        Button(
            enabled = canSend,
            onClick = {
                val addr = activeAddr ?: return@Button
                scope.launch(Dispatchers.IO) {
                    val ok = client.typeString(addr, "from testclient")
                    lastResult = if (ok) "typeString ok (cross-process)" else "typeString failed"
                }
            },
        ) { Text("typeString") }
        Button(
            enabled = canSend,
            onClick = {
                val addr = activeAddr ?: return@Button
                scope.launch(Dispatchers.IO) {
                    // Press 'X' (HID Usage 0x1B = 27): no modifier, single key, then release.
                    val a = client.sendKeyboard(addr, 0, byteArrayOf(0x1B, 0, 0, 0, 0, 0))
                    Thread.sleep(20)
                    val b = client.sendKeyboard(addr, 0, byteArrayOf(0, 0, 0, 0, 0, 0))
                    lastResult = "sendKeyboard: $a/$b (cross-process)"
                }
            },
        ) { Text("sendKeyboard X") }
        Button(
            enabled = canSend,
            onClick = {
                val addr = activeAddr ?: return@Button
                scope.launch(Dispatchers.IO) {
                    val a = client.sendMouse(addr, 0, -30, 0, 0)
                    Thread.sleep(40)
                    val b = client.sendMouse(addr, 1, 0, 0, 0)
                    Thread.sleep(40)
                    val c = client.sendMouse(addr, 0, 0, 0, 0)
                    lastResult = "sendMouse: ${listOf(a, b, c).count { it }}/3 (cross-process)"
                }
            },
        ) { Text("sendMouse") }
    }
}
