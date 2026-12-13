# AGENTS.md — Fitbit Air → Garmin Fenix 7 Pro BLE HR Bridge

Android (Kotlin + Jetpack Compose) BLE heart-rate relay: reads live `0x2A37` from **Google Fitbit Air** and rebroadcasts it as an unencrypted `0x180D` GATT peripheral for **Garmin Fenix 7 Pro** native workouts.

## Docs
- Before changing BLE architecture, protocol details, or requirements -> `SPEC.md`
- Before running hardware verification or adding test cases -> `PLAN.md` (local, not in git; may be absent)
- Device ids, MAC addresses and local paths of the local test setup -> `AGENTS.local.md` (not in git; may be absent)
- Before changing the screen layout or UI states -> `SPEC.md` §3.4 and the mock-up in `docs/design/`

## Build & Test
- Gradle Wrapper (Gradle 9.9.4, distribution pinned by SHA-256), AGP 9.5.3 with built-in Kotlin (no `org.jetbrains.kotlin.android` plugin; the Compose compiler plugin version selects Kotlin, 2.5.0), compileSdk 37 / targetSdk 36; builds work offline (`--offline`) once dependencies are in the Gradle cache
- Unit tests + debug APK: `./gradlew testDebugUnitTest assembleDebug`
- Release APK (R8 + resource shrinking, debug-signed for easy sideloading): `./gradlew assembleRelease` → `app/build/outputs/apk/release/app-release.apk`
- Releases: `.github/workflows/release.yml` runs on manual `workflow_dispatch` and publishes a GitHub Release `v<appVersionBase>.<run number>` (versionCode = run number; `appVersionBase` in `gradle.properties`) with release notes generated from commits since the previous `v*` tag; a commit whose message has a line `Changelog: skip` (trailer at the end of the body) is left out of them, so add it to commits with no user-visible effect. It signs with the key from secrets `RELEASE_KEYSTORE_BASE64`, `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD` and fails without them; local builds without `RELEASE_KEYSTORE_FILE` stay debug-signed with version 1 / `1.0`. Actions are pinned to commit SHAs with the version in a comment.
- Install/inspect on test phone via `mobile-mcp` (Samsung Galaxy S24 Ultra, Android 17; device id in `AGENTS.local.md`); leave `debug` installed on the test phone while testing workouts
- Launch the app with `adb shell am start -n com.hrbridge/.MainActivity`, never `adb shell monkey`: monkey turns the phone's auto-rotate back on when it exits, overriding the user's rotation lock.

## Hardware & BLE Invariants (Do Not Break)
- **No direct Air → Garmin path:** confirmed even with Always Visible on and free slot — the Android relay is required.
- **No `setIncludeDeviceName(true)` in legacy advertising:** a long system Bluetooth name (non-Latin characters take 2+ bytes each in UTF-8) can exceed 31 bytes and break advertising.
- **Single phone ATT database:** force-stop `nRF Connect` (`no.nordicsemi.android.mcp`) before testing so two `0x180D` services don't collide; track subscribers strictly via CCCD `0x2902` writes, never raw `onConnectionStateChange`.
- **Keep `bondedSubscribers` across disconnects:** Fenix 7 Pro is bonded with the phone (resolves RPA via Garmin Connect IRK) and may omit re-writing `0x2902` after short link drops; clear only on explicit `0x0000` write or Stop.
- **Garmin Connect single-link conflict:** Fenix 7 Pro cannot hold Garmin Connect and an external HR connection to the same phone simultaneously; use a Garmin Power Mode with Phone=Off during workouts.
- **Fitbit Air lookup, Google Health access & clean stop:** match by bonded device name/identity, not hardcoded MAC (Air uses RPA); it works over the existing bonded link with Google Health "Always visible" OFF, but the `0x2A37` subscription usually stays silent until the user opens Google Health → Fitbit Air → `Share heart rate`, typically on every Start (exceptions in `SPEC.md` §2.6), so the UI hint is driven by missing data, not shown on every Start. On `stop()`, explicitly write `DISABLE_NOTIFICATION_VALUE` (`0x0000`) to `0x2902` before `disconnect()/close()`, otherwise Fitbit Air keeps streaming over the shared Google Health link; that same write revokes the `Share heart rate` access — keep the write anyway. Details and the UI hint rules (Google Health label in the system language) in `SPEC.md` §2.6 and §3.4.
- **Low-latency relay + keepalive:** forward immediately in `onHeartRate`, not on a fixed 1 Hz tick (avoids ~1 s lag); keepalive ticker fires only when `>= 1000 ms` since last send and stops after configurable `staleTimeoutSec` (default 15 s).
- **Non-blocking GATT notify:** use a single-slot `latest` queue with 2 s in-flight timeout and call `notifyCharacteristicChanged` outside `synchronized(queueLock)`.
- **Android 14–17 / One UI:** request BLE permissions before `startForeground(CONNECTED_DEVICE)`, use `START_NOT_STICKY` + `stopSelf()` on null/unknown intents, keep `BluetoothAdapter.ACTION_STATE_CHANGED` receiver. Battery mode Unrestricted is not required: a 71-min screen-off workout ran under default optimization (`SPEC.md` §2.7).

## Current Status
- MVP implemented as a generic BLE `0x180D` relay (`HrSourceClient` + `HrBroadcastServer` + `Scan 0x180D`), unit-tested, and live-verified (Fitbit Air → S24 Ultra → Fenix 7 Pro, minimal lag), including a 71-min screen-off workout on 2026-12-08 (`SPEC.md` §2.7; with Fenix `Source Switching` on, the watch records external HR but keeps its optical LEDs on).
- All 6 P1 items and key P2 items from Claude code review are closed; debug and release APKs built.
- Single adaptive Compose screen (Material 3 only, English): content depends on permissions / Bluetooth / bridge state, Google Health hint driven by missing data — rules in `SPEC.md` §3.4.
- Next steps & future plans (workout verification + planned zero-dependency rewrite to pure `android.widget.*` + `Handler`) -> `PLAN.md` (local, may be absent)
