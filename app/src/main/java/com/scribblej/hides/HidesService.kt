package com.scribblej.hides

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.os.RemoteException
import android.util.Log
import com.scribblej.hides.hid.HidDataSender
import com.scribblej.hides.hid.HidRelayManager
import com.scribblej.hides.typing.StringTyper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Persistent foreground service. Owns the BT HID profile registration via [HidRelayManager]
 * and exposes [IHidesService] over AIDL to client apps.
 *
 * v1 limitations (see migration plan & memory/project_hides_migration.md):
 *  - Single-host: only one device may be active at a time. Holds for additional devices are
 *    accepted but the additional device stays disconnected until the active device's holds
 *    drop to zero. Active priority = first-acquired wins.
 *  - No reconnection backoff yet — uses HidRelayManager's immediate-retry behavior.
 *    onDeviceUnreachable / onDeviceReachable callbacks are declared but never fire.
 *  - No allowlist gate yet — any client that can bind can call any method.
 */
class HidesService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /** Single mutex around the underlying HID send path so concurrent client calls cannot
     *  interleave report bytes. Held briefly per send. */
    private val sendLock = Any()

    /** Mutex for all refcount + listener bookkeeping below. */
    private val refcountLock = Any()

    /** address → set of PIDs with explicit acquireDevice holds (sticky; no idle timer). */
    private val explicitHolds = mutableMapOf<String, MutableSet<Int>>()

    /** address → set of PIDs with implicit (send-driven) holds (idle-timed). */
    private val implicitHolds = mutableMapOf<String, MutableSet<Int>>()

    /** Insertion order of when each address first got any hold; defines active-target priority. */
    private val firstHeldOrder = LinkedHashSet<String>()

    /** Per-(PID, address) idle timer for implicit holds. */
    private val implicitTimers = mutableMapOf<Pair<Int, String>, ScheduledFuture<*>>()

    /** PID → count of currently-registered listeners from that PID. A PID is considered to
     *  "have a listener" for the explicit-acquire eligibility check iff its count is > 0.
     *  Multi-count handles the activity-rotation case (old listener still alive briefly while
     *  new one registers) and any client that legitimately runs multiple listeners. When the
     *  count drops to zero, that PID's explicit holds are released. */
    private val listenerCountByPid = mutableMapOf<Int, Int>()

    /** All registered listeners for state fan-out. Concurrent so dispatch is lock-free. */
    private val listeners = ConcurrentHashMap<IBinder, IHidesStateListener>()

    /** Reverse lookup binder → PID for cleanup on listener death. */
    private val pidForBinder = ConcurrentHashMap<IBinder, Int>()

    private val idleScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "hides-idle").apply { isDaemon = true }
    }

    private var bondReceiver: BroadcastReceiver? = null

    // ---- Service lifecycle ----------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "onCreate")
        startForegroundWithNotification(HidRelayManager.state.value)
        HidRelayManager.register(this)
        HidRelayManager.setEnabled(true)

        scope.launch {
            HidRelayManager.state.collect { state ->
                updateNotification(state)
                dispatchStateChange(state)
            }
        }

        bondReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                    fireDeviceListChanged()
                }
            }
        }
        registerReceiver(bondReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        bondReceiver?.let { unregisterReceiver(it) }
        bondReceiver = null
        HidRelayManager.setEnabled(false)
        HidRelayManager.unregister()
        scope.cancel()
        idleScheduler.shutdownNow()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder = stub

    // ---- AIDL stub ------------------------------------------------------------------

    private val stub = object : IHidesService.Stub() {

        override fun getApiVersion(): Int = API_VERSION

        override fun listPairedDevices(): List<HidesDevice> = listHidCapableBondedDevices()

        override fun listConnectedDevices(): List<HidesDevice> =
            listHidCapableBondedDevices().filter { it.connectionState == BluetoothProfile.STATE_CONNECTED }

        override fun registerStateListener(listener: IHidesStateListener) {
            val pid = Binder.getCallingPid()
            val binder = listener.asBinder()
            // Reject duplicate registration of the same binder (idempotent — common pattern).
            if (listeners.putIfAbsent(binder, listener) != null) return
            pidForBinder[binder] = pid
            synchronized(refcountLock) { listenerCountByPid.merge(pid, 1, Int::plus) }

            val recipient = IBinder.DeathRecipient { onListenerDied(binder) }
            try {
                binder.linkToDeath(recipient, 0)
            } catch (e: RemoteException) {
                onListenerDied(binder)
                return
            }

            mainHandler.post {
                try {
                    listener.onDeviceListChanged()
                    // Bootstrap current state so a freshly-bound client doesn't have to wait
                    // for the next state transition to learn what's connected. Without this,
                    // a client that binds after HidesService already has an active host sees
                    // no device until something changes — which can be never.
                    val s = HidRelayManager.state.value
                    val mac = s.targetMac
                    if (mac != null) {
                        listener.onDeviceStateChanged(HidesDevice(
                            address = mac,
                            name = s.targetName ?: mac,
                            connectionState = when {
                                s.connected -> BluetoothProfile.STATE_CONNECTED
                                s.connecting -> BluetoothProfile.STATE_CONNECTING
                                else -> BluetoothProfile.STATE_DISCONNECTED
                            },
                        ))
                    }
                } catch (e: RemoteException) {
                    onListenerDied(binder)
                }
            }
        }

        override fun unregisterStateListener(listener: IHidesStateListener) {
            val binder = listener.asBinder()
            if (listeners.remove(binder) == null) return
            val pid = pidForBinder.remove(binder) ?: return
            decrementListenerCount(pid)
        }

        override fun acquireDevice(address: String) {
            val pid = Binder.getCallingPid()
            synchronized(refcountLock) {
                if ((listenerCountByPid[pid] ?: 0) == 0) {
                    throw IllegalStateException(
                        "acquireDevice requires a registered state listener (linkToDeath anchor). " +
                            "Call registerStateListener first, or use a send method to auto-acquire."
                    )
                }
                addExplicit(pid, address)
            }
            reconcileActiveTarget()
        }

        override fun releaseDevice(address: String) {
            val pid = Binder.getCallingPid()
            synchronized(refcountLock) {
                removeExplicit(pid, address)
                // Explicit release also drops any implicit hold for the same (pid, addr) —
                // user expressed clear intent to stop holding.
                implicitTimers.remove(pid to address)?.cancel(false)
                removeImplicit(pid, address)
            }
            reconcileActiveTarget()
        }

        override fun sendKeyboard(address: String, modifier: Int, keys: ByteArray): Boolean {
            ensureImplicitHold(Binder.getCallingPid(), address)
            return synchronized(sendLock) {
                if (!isActiveAndConnected(address)) return@synchronized false
                HidDataSender.getInstance().sendKeyboard(
                    modifier,
                    keys.byteAt(0), keys.byteAt(1), keys.byteAt(2),
                    keys.byteAt(3), keys.byteAt(4), keys.byteAt(5),
                )
            }
        }

        override fun sendMouse(address: String, buttons: Int, dx: Int, dy: Int, wheel: Int): Boolean {
            ensureImplicitHold(Binder.getCallingPid(), address)
            return synchronized(sendLock) {
                if (!isActiveAndConnected(address)) return@synchronized false
                val left = buttons and 1 != 0
                val right = buttons and 2 != 0
                val middle = buttons and 4 != 0
                HidDataSender.getInstance().sendMouse(left, right, middle, dx, dy, wheel)
            }
        }

        override fun typeString(address: String, text: String): Boolean {
            ensureImplicitHold(Binder.getCallingPid(), address)
            return synchronized(sendLock) {
                if (!isActiveAndConnected(address)) return@synchronized false
                runBlocking { StringTyper.type(text, HidRelayManager.keyOutput) }
            }
        }
    }

    // ---- Refcount internals (callers MUST hold refcountLock) ------------------------

    private fun anyHolders(address: String): Boolean =
        (explicitHolds[address]?.isNotEmpty() == true) ||
            (implicitHolds[address]?.isNotEmpty() == true)

    private fun addExplicit(pid: Int, address: String) {
        val firstTouch = !anyHolders(address)
        explicitHolds.getOrPut(address) { mutableSetOf() }.add(pid)
        if (firstTouch) firstHeldOrder.add(address)
    }

    private fun removeExplicit(pid: Int, address: String) {
        val set = explicitHolds[address] ?: return
        set.remove(pid)
        if (set.isEmpty()) explicitHolds.remove(address)
        if (!anyHolders(address)) firstHeldOrder.remove(address)
    }

    private fun addImplicit(pid: Int, address: String) {
        val firstTouch = !anyHolders(address)
        implicitHolds.getOrPut(address) { mutableSetOf() }.add(pid)
        if (firstTouch) firstHeldOrder.add(address)
    }

    private fun removeImplicit(pid: Int, address: String) {
        val set = implicitHolds[address] ?: return
        set.remove(pid)
        if (set.isEmpty()) implicitHolds.remove(address)
        if (!anyHolders(address)) firstHeldOrder.remove(address)
    }

    /** Implicit-acquire on send: refresh the idle timer; add the hold if new. */
    private fun ensureImplicitHold(pid: Int, address: String) {
        synchronized(refcountLock) {
            addImplicit(pid, address)
            val key = pid to address
            implicitTimers.remove(key)?.cancel(false)
            implicitTimers[key] = idleScheduler.schedule(
                { onImplicitTimeout(pid, address) },
                IDLE_HOLD_MS, TimeUnit.MILLISECONDS,
            )
        }
        reconcileActiveTarget()
    }

    private fun onImplicitTimeout(pid: Int, address: String) {
        val touched: Boolean
        synchronized(refcountLock) {
            val key = pid to address
            // If the entry's gone, our timer was already cancelled — nothing to do.
            if (implicitTimers.remove(key) == null) return
            removeImplicit(pid, address)
            touched = true
        }
        if (touched) reconcileActiveTarget()
    }

    private fun onListenerDied(binder: IBinder) {
        listeners.remove(binder)
        val pid = pidForBinder.remove(binder) ?: return
        Log.d(TAG, "listener died for pid=$pid")
        decrementListenerCount(pid)
    }

    /** Decrement the per-PID listener count. When it hits zero, release all holds for that PID. */
    private fun decrementListenerCount(pid: Int) {
        var droppedToZero = false
        synchronized(refcountLock) {
            val n = listenerCountByPid[pid] ?: return
            if (n > 1) {
                listenerCountByPid[pid] = n - 1
                return@synchronized
            }
            listenerCountByPid.remove(pid)
            droppedToZero = true
            val explicitAddrs = explicitHolds.entries
                .filter { it.value.contains(pid) }.map { it.key }
            for (addr in explicitAddrs) removeExplicit(pid, addr)
            val implicitAddrs = implicitHolds.entries
                .filter { it.value.contains(pid) }.map { it.key }
            for (addr in implicitAddrs) {
                implicitTimers.remove(pid to addr)?.cancel(false)
                removeImplicit(pid, addr)
            }
        }
        if (droppedToZero) reconcileActiveTarget()
    }

    /** Drive HidRelayManager's target to whatever's first in the held-order. */
    private fun reconcileActiveTarget() {
        val want = synchronized(refcountLock) { firstHeldOrder.firstOrNull() }
        mainHandler.post {
            val current = HidRelayManager.state.value.targetMac
            if (current != want) {
                Log.d(TAG, "active target: $current → $want")
                HidRelayManager.setTarget(want)
            }
        }
    }

    private fun isActiveAndConnected(address: String): Boolean {
        val s = HidRelayManager.state.value
        return s.connected && s.targetMac == address
    }

    // ---- Listener fan-out -----------------------------------------------------------

    /** Last targetMac we dispatched, so we can synthesize a DISCONNECTED for it when the
     *  target changes (or clears). Without this, releasing the only host leaves listeners
     *  with stale "Connected" UI for the prior device. */
    private var lastDispatchedMac: String? = null

    private fun dispatchStateChange(state: HidRelayManager.State) {
        val newMac = state.targetMac
        val oldMac = lastDispatchedMac
        if (oldMac != null && oldMac != newMac) {
            val cleared = HidesDevice(
                address = oldMac,
                name = oldMac,
                connectionState = BluetoothProfile.STATE_DISCONNECTED,
            )
            fanout(cleared)
        }
        lastDispatchedMac = newMac
        if (newMac == null) return
        val device = HidesDevice(
            address = newMac,
            name = state.targetName ?: newMac,
            connectionState = when {
                state.connected -> BluetoothProfile.STATE_CONNECTED
                state.connecting -> BluetoothProfile.STATE_CONNECTING
                else -> BluetoothProfile.STATE_DISCONNECTED
            },
        )
        fanout(device)
    }

    private fun fanout(device: HidesDevice) {
        for ((binder, listener) in listeners.entries.toList()) {
            try {
                listener.onDeviceStateChanged(device)
            } catch (e: RemoteException) {
                onListenerDied(binder)
            }
        }
    }

    private fun fireDeviceListChanged() {
        for ((binder, listener) in listeners.entries.toList()) {
            try {
                listener.onDeviceListChanged()
            } catch (e: RemoteException) {
                onListenerDied(binder)
            }
        }
    }

    // ---- Bonded device listing ------------------------------------------------------

    @Suppress("MissingPermission")
    private fun listHidCapableBondedDevices(): List<HidesDevice> {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return emptyList()
        val bonded = try {
            adapter.bondedDevices ?: return emptyList()
        } catch (e: SecurityException) {
            Log.w(TAG, "bondedDevices: missing BLUETOOTH_CONNECT permission")
            return emptyList()
        }
        val activeMac = HidRelayManager.state.value.takeIf { it.connected }?.targetMac
        return bonded.filter { isHidCapableHost(it) }.map { device ->
            HidesDevice(
                address = device.address,
                name = safeName(device),
                connectionState = if (device.address == activeMac)
                    BluetoothProfile.STATE_CONNECTED else BluetoothProfile.STATE_DISCONNECTED,
            )
        }
    }

    @Suppress("MissingPermission")
    private fun isHidCapableHost(device: BluetoothDevice): Boolean {
        // Reject devices that report themselves AS HID devices (other keyboards / mice).
        // Lifted from HidDeviceProfile.isProfileSupported. Audio-only devices pass through —
        // that's a known v1 noise source; clients just see connection attempts fail.
        val uuids = try { device.uuids } catch (e: SecurityException) { null } ?: return true
        for (u in uuids) {
            if (u == HID_UUID || u == HOGP_UUID) return false
        }
        return true
    }

    @Suppress("MissingPermission")
    private fun safeName(device: BluetoothDevice): String =
        try { device.name ?: device.address } catch (e: SecurityException) { device.address }

    private fun ByteArray.byteAt(i: Int): Int =
        if (i < size) this[i].toInt() and 0xFF else 0

    // ---- Foreground notification ----------------------------------------------------

    private fun startForegroundWithNotification(initialState: HidRelayManager.State) {
        ensureNotificationChannel()
        val notification = buildNotification(initialState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateNotification(state: HidRelayManager.State) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification(state))
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "HIDES", NotificationManager.IMPORTANCE_LOW)
                    .apply { description = "Owns the BT HID profile and routes client report sends" }
            )
        }
    }

    private fun buildNotification(state: HidRelayManager.State): Notification {
        val launchPi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = when {
            !state.appRegistered -> "HID profile registering…"
            state.connected -> "Connected → ${state.targetName ?: state.targetMac ?: "?"}"
            state.connecting -> "Connecting…"
            state.targetMac != null -> "Waiting for host"
            else -> "No active host"
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("HIDES")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(launchPi)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "HidesService"
        private const val CHANNEL_ID = "hides_service"
        private const val NOTIF_ID = 1

        /** Implicit-hold idle window. Sends inside this window keep the device held;
         *  silence longer than this drops the implicit hold. Tune later (placeholder). */
        private const val IDLE_HOLD_MS = 30_000L

        /** Wire-stable AIDL surface version. Bump on additive changes. */
        const val API_VERSION = 1

        private val HID_UUID = ParcelUuid.fromString("00001124-0000-1000-8000-00805f9b34fb")
        private val HOGP_UUID = ParcelUuid.fromString("00001812-0000-1000-8000-00805f9b34fb")

        /** Intent action for clients to bind: `Intent(ACTION_BIND).setPackage("com.scribblej.hides")`. */
        const val ACTION_BIND = "com.scribblej.hides.action.BIND"

        /** Convenience for in-app starters. */
        fun start(context: Context) {
            context.startForegroundService(Intent(context, HidesService::class.java))
        }
    }
}
