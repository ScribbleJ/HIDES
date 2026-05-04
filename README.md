# HIDES — HID Emulation Service

HIDES is a foreground service that owns the Bluetooth HID Device profile on this phone
and exposes a small AIDL surface to client apps. Clients bind to HIDES and call
`sendKeyboard` / `sendMouse` / `typeString` to deliver HID reports to a paired host
(laptop, desktop, console, TV box) without ever having to register the HID profile
themselves.

The motivating client is [TapStrapApp](https://github.com/scribblej/TapStrapApp); this
document is for anyone writing the *client* side of the contract.

## Quick start

```kotlin
class MyHidActivity : ComponentActivity() {
    private lateinit var service: IHidesService
    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, b: IBinder) {
            service = IHidesService.Stub.asInterface(b)
            check(service.apiVersion >= 1)              // Bail on older HIDES.
            service.registerStateListener(stateListener) // Required if you'll acquireDevice.
        }
        override fun onServiceDisconnected(name: ComponentName) {}
    }
    private val stateListener = object : IHidesStateListener.Stub() {
        override fun onDeviceStateChanged(d: HidesDevice) { /* update UI */ }
        override fun onDeviceListChanged() { /* re-query listPairedDevices() */ }
        override fun onDeviceUnreachable(addr: String) {}
        override fun onDeviceReachable(addr: String) {}
    }

    override fun onStart() {
        super.onStart()
        bindService(
            Intent("com.scribblej.hides.action.BIND")
                .setPackage("com.scribblej.hides"),
            conn,
            Context.BIND_AUTO_CREATE,
        )
    }

    fun typePassword(addr: String, pw: String) = lifecycleScope.launch(Dispatchers.IO) {
        service.typeString(addr, pw)   // Blocks ~12ms/char; off the main thread.
    }
}
```

That's the whole minimum recipe. `typeString` / `sendKeyboard` / `sendMouse` auto-acquire
the device — you don't need to call `acquireDevice` for plain sends.

## Build setup

HIDES doesn't (yet) ship as a published library. To consume it from your app:

1. **Copy the AIDL files** into your project at
   `src/main/aidl/com/scribblej/hides/`:
    - `IHidesService.aidl`
    - `IHidesStateListener.aidl`
    - `HidesDevice.aidl`

2. **Copy `HidesDevice.kt`** (the `@Parcelize` impl) into
   `src/main/java/com/scribblej/hides/HidesDevice.kt`. Package must match the AIDL
   declaration. Add `kotlin-parcelize` to your module's plugins:
   ```kotlin
   plugins { id("kotlin-parcelize") }
   ```

3. **Declare the package query** in your client's `AndroidManifest.xml` (required on
   Android 11+ to even discover HIDES):
   ```xml
   <queries>
       <package android:name="com.scribblej.hides" />
   </queries>
   ```

4. **No other permissions are needed on the client.** HIDES holds all the Bluetooth
   permissions internally; clients just talk to HIDES.

5. **HIDES must be installed and have been opened once** by the user, so its runtime
   Bluetooth permissions get granted and its foreground service starts. After that,
   HIDES auto-restarts on boot.

## Authoritative API docs

The AIDL files are heavily javadoc'd and are the source of truth. Read these in
order:

- **`IHidesService.aidl`** — every method, with semantics, blocking behavior, and
  return-value meanings.
- **`IHidesStateListener.aidl`** — the four callbacks HIDES fires at you.
- **`HidesDevice.aidl`** / **`HidesDevice.kt`** — the parcelable type that crosses
  the boundary.

The rest of this README covers things that don't naturally fit in javadoc.

## State listener bootstrap

When you call `registerStateListener`, HIDES asynchronously fires *two* callbacks
back at you, in this order:

1. `onDeviceListChanged()` — your cue to call `listPairedDevices()` and prime your
   cache.
2. `onDeviceStateChanged(device)` — fired only if HIDES has an active host. Lets a
   freshly-bound client immediately see what's already connected, instead of having
   to wait for the next state transition (which may be never).

Both are oneway. They arrive on a binder thread; marshal to your UI thread.

## Acquire / release semantics

The simple recipe ("bind, send, forget") doesn't need to think about acquire. HIDES
implicitly holds a device for ~30 seconds after each send from your client; sends
within that window keep extending the hold. When all clients go quiet (or die), the
hold lapses and HIDES disconnects.

Use `acquireDevice(address)` only when you want to keep a connection alive *without*
sending — pre-warming, passive listening for state changes, foreground-app pin.
Pair every `acquireDevice` with a `releaseDevice` (or rely on linkToDeath cleanup
when your binder dies). `acquireDevice` requires a registered state listener to
exist for your PID; the listener's binder is the linkToDeath anchor used to release
holds on client crash. Without a registered listener, `acquireDevice` throws a
`SecurityException`.

If multiple clients hold the same device, the connection stays up until the *last*
hold drops. If clients hold different devices, see "Single-host" below.

## Threading

- All AIDL methods are synchronous on the calling binder thread.
- HIDES holds a single mutex inside the send path so concurrent client calls cannot
  interleave report bytes.
- Sends to a connected host complete in microseconds-to-milliseconds.
- `typeString` blocks for the duration of typing — roughly 12ms per character. For
  a 30-character password, expect ~400ms. Call from a worker thread.

## Single-host: known and final

The Android `BluetoothHidDevice` profile holds exactly one HID host at a time —
this is enforced in AOSP, so it's true on every Android device, not just Pixels.
HIDES tracks multiple acquired devices internally (first-acquired wins as the
active target; subsequent acquires sit dormant until the first releases) but only
one is actually connected at any moment. Calls to `sendKeyboard`/`sendMouse` for a
device that isn't the active connected target return `false`.

The API is intentionally keyed by address everywhere (`acquireDevice(addr)`,
`sendKeyboard(addr, ...)`) so that if Android ever lifts the ceiling, or if HIDES
moves to a multi-host transport, the contract doesn't change.

## Versioning

`getApiVersion()` returns the wire-stable surface version of the running HIDES.
Clients should compare against the version they were compiled against and either
fail loudly or gracefully degrade if the running service is older. The version is
incremented monotonically on additive surface changes; AIDL methods are never
removed or repurposed in place.

Current: **`apiVersion = 1`**.

## Known v1 limitations

- **No allowlist gate (yet).** Any package on the device that can bind to HIDES can
  drive HID. This will land before any wider distribution; for now, treat HIDES as
  a system-internal tool.
- **No reconnection backoff.** HIDES retries immediately on disconnect.
  `onDeviceUnreachable` / `onDeviceReachable` callbacks are declared in AIDL but
  are not yet wired up.
- **Idle-hold window is 30 seconds.** Placeholder; not tuned against real client
  patterns yet.
- **No `Send clipboard` smoke test.** The button exists in the HIDES control panel
  but hasn't been exercised end-to-end.

## A complete worked client

`app/src/main/java/com/scribblej/hides/TestClientActivity.kt` is a 100-line client
that lives in a separate process from HIDES (`android:process=":testclient"` in the
manifest) and exercises `typeString`, `sendKeyboard`, and `sendMouse` over a real
binder boundary. Read it as a reference for how a minimal cross-process consumer
looks.

## Reporting issues

File against this repo. Include:
- HIDES version (from `getApiVersion()`).
- Android version + device model.
- A clear description of what the host did vs. what was expected.
- HIDES logcat (filter on tags `HidesService`, `HidRelayManager`, `HidDataSender`).
