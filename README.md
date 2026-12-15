# Ninebot BLE Toolkit

An Android app for inspecting and talking to Ninebot/Segway-protocol electric scooters over
BLE: a generic GATT inspector (does this device enforce link-layer auth at all?) plus a real
implementation of the Ninebot BLE-UART handshake and register read/write.

Built for personal use on a scooter you own. See **Scope and licensing** below before you
distribute it to anyone else.

## What it actually does

- **Scan tab**: lists nearby BLE advertisers, flags ones that look like a Ninebot/Segway/Xiaomi
  scooter by name or manufacturer ID (heuristic only -- always confirm with the inspector).
- **GATT Inspector tab**: for *any* BLE device, browse every discovered service/characteristic,
  read/subscribe to each, and see the real ATT status code. `GATT_INSUFFICIENT_AUTHENTICATION`
  or `GATT_INSUFFICIENT_ENCRYPTION` means the stack is actually enforcing pairing/encryption on
  that characteristic; a clean read with no prompt means it isn't. This is the direct answer to
  "is BLE auth actually working here" for anything you point it at.
- **Status (Ninebot) tab**: runs the real INIT -> key exchange -> PING -> (physical button-press
  pairing, same as the official app) -> PAIR handshake against the Nordic UART service, then
  reads serial number, firmware versions, lock/activated/speed-limited status bits, battery
  percent/voltage/health, and writes the speed-limit/work-mode/tail-light registers. A
  successful handshake *is* the proof that BLE auth works end-to-end on this device.
- **Log tab**: every TX/RX byte this app has sent/received on the current connection, in hex,
  timestamped, so you can diff it against an independent nRF Sniffer + Wireshark capture.

## Building

Needs the Android SDK (compileSdk/targetSdk 35, minSdk 26) and a JDK 17+. From the project root:

```
./gradlew assembleDebug      # or open in Android Studio and hit Run
```

The Gradle wrapper is included, so you don't need Gradle installed separately -- just an Android
SDK (`ANDROID_HOME`/`local.properties` pointing at it) and JDK 17+.

## Using it against your scooter

1. Open the app, grant the Bluetooth permissions it asks for, tap **Start scan**.
2. Tap your scooter in the list (it's flagged with a star if it looks like a match).
3. **GATT Inspector tab** works immediately on connect -- good first step on any device, Ninebot
   or not, to see what it actually exposes and whether anything is auth-gated.
4. **Status tab** -> **Run auth handshake**. If the scooter has never paired with this app
   before, it'll ask you to press and hold its power button (identical UX to the official app's
   first pairing) -- that physical-presence check is the actual authorization step, not a key
   you need to extract from anywhere.
5. Once it says **Authenticated**, tap **Read** on any register to pull live values, or fill in
   a raw value and **Write** on the writable ones.

If step 4 never finds the Nordic UART service, or INIT gets no response, your scooter isn't
exposing this specific protocol variant -- fall back to the Inspector tab to see what it does
expose.

## Scope and licensing -- read this before sharing the app

This is a research/diagnostic tool assembled from public reverse-engineering work, most notably
[dnandha/miauth](https://github.com/dnandha/miauth) (the session cipher) and
[ownbee/ninebot-ble](https://github.com/ownbee/ninebot-ble) (the handshake/register map). Full
attribution and exact provenance per file is in `NOTICE.md`.

Because the cipher port is a derivative of miauth's AGPL-3.0-licensed code, **this whole repo is
licensed AGPL-3.0** (`LICENSE`). Running it privately on your own phone is unaffected by this.
If you give the APK to anyone else, publish it, or run a service built from this code, AGPL-3.0
requires making the complete corresponding source available to those users under the same
license. Read `NOTICE.md` before doing any of that.

**No lock/unlock command is implemented.** The public sources this was built from don't document
one for this register map -- see `NOTICE.md` for why that was left out rather than guessed at.

**This talks to a physical vehicle's controller.** The writable registers (speed limit, work
mode, tail light) send real commands. Test on a scooter you own, stationary, before trusting any
of this while riding.
