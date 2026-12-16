# Ninebot BLE Toolkit -- Web (Windows/macOS/Linux)

This is the desktop/browser port of the Android app in the repo root: the same generic GATT
inspector and the same Ninebot BLE-UART handshake/register client, built on the
[Web Bluetooth API](https://developer.mozilla.org/en-US/docs/Web/API/Web_Bluetooth_API)
instead of Android's native BLE stack. It runs in Chrome or Edge, on Windows, macOS or Linux.

**Browser support:** Chrome or Edge only (desktop or Android). Firefox and Safari do not
implement Web Bluetooth.

## Running it

### Option A -- the packaged Windows `.exe`

If you were given `NinebotBLEToolkit.exe` plus an `index.html`, `css/` and `js/` sitting next
to it in the same folder: just double-click the `.exe`. It starts a tiny local web server and
opens your default browser to it. Keep the folder together -- the `.exe` reads `index.html`,
`css/` and `js/` from next to itself.

Windows will very likely show a SmartScreen "unrecognized publisher" warning the first time,
because this is an unsigned binary built from source (see `build-exe.sh` below) -- that's
expected, not a sign of tampering. Click "More info" -> "Run anyway" if you trust the source
you got it from.

### Option B -- from source (any OS, needs Node.js)

Install [Node.js](https://nodejs.org) (any reasonably recent version), then:

```sh
# Windows: double-click start.bat, or:
node server.cjs

# macOS/Linux:
./start.sh
```

Either way it serves the app at `http://localhost:8743/` and opens your browser there.
(`http://localhost` counts as a Web Bluetooth "secure context"; a bare `file://` page does
not, which is the only reason this local server exists at all.)

## Building the `.exe` yourself

```sh
./build-exe.sh            # defaults to Node v22.23.5
./build-exe.sh 20.18.1     # or pick a specific Node version
```

This uses Node's own built-in
["single executable application" (SEA)](https://nodejs.org/api/single-executable-applications.html)
feature: it downloads the **official** Windows Node.js build straight from nodejs.org, then
injects `server.cjs` into a copy of it with Node's own `postject` tool. No third-party
Node-bundler service is involved. Output: `dist/NinebotBLEToolkit.exe` plus `index.html`,
`css/`, `js/` copied alongside it -- ship that whole `dist/` folder together.

The built `.exe` is not committed to this repo (it's a ~84 MB binary and git is a bad place for
that) -- build it yourself with the script above, or get it from wherever this project was
shared with you.

## What this is (and isn't)

- A **generic BLE GATT inspector**: scan/pick a device, browse its services and
  characteristics, read/subscribe, and see whether the browser reports a real error
  (`describeError()` in `js/bleDevice.js` flags auth-shaped error messages) -- but see the
  limitation below, this is weaker evidence than the Android app's raw ATT status codes.
- A **Ninebot/Segway BLE-UART client**: the INIT -> key exchange -> PING -> PAIR handshake and
  register read/write, ported from the same public sources as the Android app (see
  `/NOTICE.md` at the repo root for exact provenance and licensing -- this web app is bound by
  the same AGPL-3.0 terms as the Android app, for the same reason: `js/nbcrypto.js` is a direct
  port of AGPL-3.0-licensed code).
- **Not** a lock/unlock tool: no such command is implemented, because none is documented in
  either public source this was built from.

### Real limitations vs. the Android app (Web Bluetooth, not this app's choice)

1. **No continuous scan / device list.** `navigator.bluetooth.requestDevice()` is a one-shot
   native OS picker dialog -- there's no live RSSI-sorted scan results list like the Android
   app's Scan screen.
2. **Only pre-declared services are visible.** The browser hides any GATT service whose UUID
   you didn't list in `optionalServices` when requesting the device, even if the real device
   exposes it. The "Advanced" field in the Connect panel lets you add extra UUIDs to probe.
3. **No raw ATT status codes.** Android surfaces the actual `GATT_INSUFFICIENT_AUTHENTICATION`
   / `_AUTHORIZATION` / `_ENCRYPTION` codes; the browser only gives a generic `DOMException`
   name/message, so `describeError()` can only pattern-match on the message text -- useful, but
   less certain than the Android app's inspector.

See `js/bleDevice.js` for where each of these is implemented/worked around.

## Windows: auto-update watcher

`update-watcher.ps1` keeps a deployed copy of this app's Windows build up to date without
manual re-downloading. It polls GitHub's public commits API for changes to
`web/releases/NinebotBLEToolkit-web-win.zip` (the built zip lives at that fixed path and gets
replaced each time a new build ships), and when it sees a new commit: stops the running exe,
downloads the new zip from `raw.githubusercontent.com`, wipes and re-extracts the target
folder, and relaunches the exe.

```powershell
# One check, then exit -- good for Task Scheduler (see below).
powershell -ExecutionPolicy Bypass -File update-watcher.ps1 -Once

# Or run it as a long-lived loop in its own window, checking every 5 minutes:
powershell -ExecutionPolicy Bypass -File update-watcher.ps1
```

Defaults to `C:\Users\litnl\Desktop\Projects\NinebotBLEToolkit-web`; override with
`-TargetDir "<path>"`. Override the poll interval with `-CheckIntervalSeconds <n>`.

To run it "24/7" without leaving a terminal window open and without relying on the script's
own loop (so it survives logoff/reboot), register it as a scheduled task that fires every
5 minutes instead:

```powershell
schtasks /Create /TN "NinebotBLEToolkit Updater" /SC MINUTE /MO 5 /RL LIMITED `
  /TR "powershell -ExecutionPolicy Bypass -WindowStyle Hidden -File \"C:\path\to\update-watcher.ps1\" -Once"
```

This was written and syntax-reviewed without a Windows machine available to actually run it
on -- it only uses cmdlets built into PowerShell 5.1+ (shipped with Windows 10/11), but it
hasn't been run against the real thing yet. Try it and report back anything that breaks.

The exe itself also now opens Chrome specifically on launch (via `start chrome "<url>"`,
which resolves through the registry key Chrome's installer registers), instead of following
whatever browser Windows has set as the OS default.
