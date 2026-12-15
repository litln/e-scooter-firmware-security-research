# Third-party research this app is built on

This app is not independent reverse-engineering work -- it's a Kotlin/Android port that leans
directly on prior public research. In order of how much code/knowledge was taken:

## dnandha/miauth (GNU AGPL-3.0)
<https://github.com/dnandha/miauth>

`app/src/main/java/com/scooterlab/bletoolkit/protocol/NbCrypto.kt` is a close, function-by-
function port of `lib/python/miauth/nb/nbcrypto.py` and `lib/java/nbauth/Crypto.java` from this
project, which itself credits `scooterhacking/NinebotCrypto` as the origin of the reverse-
engineered cipher. **This makes `NbCrypto.kt` a derivative work under the GNU AGPL-3.0**, which
is why this whole repository is licensed AGPL-3.0 (see `LICENSE`) rather than something more
permissive -- AGPL's copyleft extends to the combined work, not just the one file.

**What this means in practice:** running this app privately on your own phone against your own
scooter does not trigger anything. If you distribute the APK, publish it (Play Store, F-Droid,
a GitHub release, etc.), or let other people use a server/service built from this code, AGPL-3.0
requires you to make the complete corresponding source available to those users (including any
modifications), under AGPL-3.0, with these notices intact. If that doesn't work for your plans,
you'd need to rewrite `NbCrypto.kt` from the protocol's *behavior* without referring to miauth's
implementation, or get separate permission from its author.

## ownbee/ninebot-ble (MIT)
<https://github.com/ownbee/ninebot-ble>

The handshake sequencing in `NinebotSession.kt` (INIT -> PING -> button-press-gated PAIR loop ->
final PAIR), the wire frame layout in `NinebotPacket.kt` (`Packet`/`DeviceId`/`Command`), the
Nordic UART characteristic UUIDs, the 20-byte BLE-UART chunking, and the register offsets in
`NinebotRegisters.kt` are all taken from this project's `transport.py` and `register.py`. MIT
licensed, no copyleft obligation, but the origin is credited in each file's doc comment and
here.

## What's original to this app
The BLE scanning layer, the generic `GattClient`/GATT inspector (the "does this device actually
enforce link-layer auth" diagnostic), all the Compose UI, the ViewModel/session plumbing, and
the curated register subset's Kotlin decode logic were written for this app, not ported.

## `web/` -- the Web Bluetooth / desktop port
`web/js/nbcrypto.js`, `web/js/ninebotPacket.js`, `web/js/ninebotRegisters.js` and
`web/js/ninebotSession.js` are direct JavaScript ports of the Kotlin files named above, line
for line where the two languages allow it (verified against the Android `NbCrypto.kt` by
running both on the same fixed test input and diffing the wire-format bytes). Same provenance,
same AGPL-3.0 obligation as a result (`NbCrypto.kt`/`nbcrypto.js` both trace to dnandha/miauth):
see `web/README.md` for how that applies to the packaged `.exe` specifically. Everything else
under `web/` (the Web Bluetooth wrapper, the static file server, the UI) is original to this
app, same as the Android side's equivalents.

## What's deliberately *not* included
No working "unlock" or "lock" write-command was found in the public sources this app draws on --
`ownbee/ninebot-ble` is read-only (a Home Assistant sensor client), and nothing else reviewed
during research documented one for the Ninebot F/MAX/ES register map. Rather than guess at a
byte sequence that would send an unverified command to a moving vehicle's controller, this app
only wires up the registers it could confirm (status bits, speed-limit/workmode/tail-light
writes). If you need an actual lock/unlock command, the honest way to get it is to capture your
own official app's traffic against your own scooter with an nRF52840 sniffer + Wireshark (see
the research summary) and add the resulting command to `NinebotRegisters.kt`/`NinebotSession.kt`
yourself.
