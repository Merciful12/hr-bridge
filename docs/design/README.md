# UI mock-up

Source files of the Claude Design canvas with the app's single screen, one artboard per state (canvas link: `AGENTS.local.md`).

- `canvas.json` — artboard layout and the two notes: Material 3 Compose component mapping and show rules.
- `*.dc.html` — one artboard each: `Permissions`, `Main` (idle), `IdleSources`, `RunningWaiting`, `RunningLive`, `RunningDetails`.
- `Icons.dc.html` — app icon concepts; B (heart broadcast) is the one in `app/src/main/res` (`drawable/ic_launcher_*`, `mipmap-anydpi-v26/`, notification icon `drawable/ic_stat_bridge`).

The `.dc.html` files load `./support.js` from the canvas runtime, so they do not render when opened directly in a browser; view them on the canvas.

The behaviour rules themselves live in `SPEC.md` §3.4; when they change, update the code, `SPEC.md` and this mock-up together.
