package com.scribblej.hides

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log

/**
 * Starts [HidesService] at device boot so the BT HID profile is registered before the user
 * needs it. Per HIDES design motivation #2: hosts paired while no app was running cache the
 * phone as a non-HID phone — keeping the profile alive from boot fixes that.
 *
 * Caveat: BLUETOOTH_CONNECT is a runtime-granted permission. If the user has not yet granted
 * it (i.e., they've never opened HIDES post-install), the service will come up but
 * HidRelayManager will fail to register the HID profile until the permission lands. First
 * launch through MainActivity is the only path that triggers the runtime grant flow today;
 * after that, boot autostart works.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            return
        }

        val granted = context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Log.w(TAG, "BOOT_COMPLETED: BLUETOOTH_CONNECT not granted yet; skipping service start. " +
                "User must open HIDES once to grant.")
            return
        }

        Log.d(TAG, "BOOT_COMPLETED: starting HidesService")
        HidesService.start(context)
    }

    private companion object {
        const val TAG = "HidesBootReceiver"
    }
}
