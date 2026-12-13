# HR Bridge

An Android app that reads live heart rate from a BLE heart-rate sensor (developed and tested with a Google Fitbit Air band) and re-broadcasts it as a standard BLE Heart Rate (`0x180D`) sensor, so watches, bike trainers, and fitness apps (tested with a Garmin fēnix 7 Pro) can use it. It exists because the band cannot connect directly to the watch.

| Stopped | Waiting for heart rate | Relaying to the watch |
|:---:|:---:|:---:|
| <img src="docs/screenshots/idle.png" width="240" alt="Bridge stopped with Google Fitbit Air selected as the source"> | <img src="docs/screenshots/waiting.png" width="240" alt="Bridge running, waiting for data, with a hint to turn on heart rate sharing in Google Health"> | <img src="docs/screenshots/live.png" width="240" alt="Bridge relaying 71 bpm from Google Fitbit Air to a connected fenix 7 Pro"> |

## Requirements

- Android 12 or newer (`minSdk 31`, `targetSdk 36`)
- `arm64-v8a` device (32-bit ARM and x86 are not supported)
- Phone with BLE peripheral and advertising support
- Permissions: Bluetooth ("Nearby devices": scan, connect, advertise) and notifications (Android 13+, used for the foreground service notification; optional for operation)

## Usage

1. Select a heart-rate source from your paired devices or run a BLE `0x180D` scan, then tap **Start Bridge**.
2. For a Fitbit band, open **Google Health → your band → Share heart rate** so the band starts streaming. If no data arrives, the app shows a hint with a button to open Google Health.
3. On your watch, bike trainer, or app, add or pair the external heart-rate sensor.
4. If the watch does not connect, turn off its phone connection: a watch linked to the same phone through its own companion app may refuse a second BLE connection.
5. Tap **Stop Bridge** (in the app or from the notification) when finished.

## Build from source

Build a release APK (minified with R8, output at `app/build/outputs/apk/release/app-release.apk`):

```sh
./gradlew assembleRelease
```

Local release builds are signed with your debug key, which is fine for sideloading on your own phone. Published APKs come from GitHub Releases, built, signed and published by a manually run workflow, so the app can be tracked with an updater such as Obtainium.

Run unit tests:

```sh
./gradlew testDebugUnitTest
```

Detailed architecture and protocol notes are in [SPEC.md](SPEC.md), and UI mock-up sources are in `docs/design`.

## Privacy

The app runs entirely on the device. It does not request the `INTERNET` permission and contains no cloud services or telemetry.

## Known limitations

- Google Health's **Share heart rate** access is revoked when you stop the bridge and may not survive a phone Bluetooth restart or leaving BLE range, so it typically needs to be re-enabled when starting a session.
- Leaving BLE range and automatic recovery on both sides (including address rotation during a disconnect) have not yet been fully field-tested.

## License

MIT — see [LICENSE](LICENSE).

Fitbit, Google Health and Garmin are trademarks of their owners; this project is not affiliated with or endorsed by them.
