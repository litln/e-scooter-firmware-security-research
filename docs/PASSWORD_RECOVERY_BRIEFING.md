# Briefing: recovering the Encryption2 pairing password for a locked Ninebot G3

Read this whole document before doing anything. It is written so a fresh Claude
session with zero prior context can pick this up and keep going without the user
re-explaining anything. Everything in it is already confirmed on real hardware
this session — do not re-derive or re-litigate it unless new evidence contradicts
it.

## TL;DR / the goal

The user has a real **Segway-Ninebot Max G3** scooter (serial confirmed on
hardware: `1CGBF2539C0280`) that is already paired with the official
Segway-Ninebot phone app. They want to control/read it from their own app
(`litln/e-scooter-firmware-security-research`, a custom BLE toolkit, both an
Android app and a Web Bluetooth + packaged-Windows-exe web app). The vehicle
refuses to register a *new* pairing because it already has one — this is a real,
documented, confirmed protocol-level lock, not a bug in the custom app. **The
only way in is recovering the actual 16-byte password the vehicle already has**,
then entering it directly (our app already has a field for this — see "Once you
have a password" below).

Three independent lines of evidence this session all point to the same
conclusion (see "What's already confirmed" below) — do not spend more time
trying to prove the lock is real. Spend time on recovering the password instead.

## Repos involved

- **`litln/e-scooter-firmware-security-research`** — the user's own repo (they
  own it). Contains:
  - `app/` — the Android app (Kotlin, Jetpack Compose)
  - `web/` — the Web Bluetooth port + Node.js local server + Windows exe
    packaging (`web/build-exe.sh`, uses Node's SEA feature)
  - This is where any code changes for the custom app go.
- **`BobMcGlobus/ha-ninebot`** — a Home Assistant integration (AGPL-3.0,
  credited in this repo's `NOTICE.md`). This is the **reference implementation**
  the custom app's Encryption2 support was ported from, and it already has
  **two working password-recovery tools** (see "Recovery tools already built"
  below). Clone it read-only for reference:
  `git clone https://github.com/BobMcGlobus/ha-ninebot`
  Do not modify it; it is someone else's project, used for reference and for
  running its `tools/*.py` scripts.

## What's already confirmed (do not re-test this)

On this specific G3, across three independent real-hardware test rounds this
session:
1. PRE_COMM always succeeds (gen2, sync bytes `5A A5`, board `0x04`), and
   reports `hasStoredPassword: true` (called `index != 0` in the wire reply).
2. Every attempt to register a new password via SET_PWD gets a reply that
   **fails to decrypt** (not silence, not a clean rejection — the vehicle
   answers, but encrypts its reply with a key we don't have). This is the
   signature of "the vehicle is still using a different, already-registered
   password," not a transport/timing bug.
3. The exact same conclusion was independently reached a *second* way: the
   user did their own protocol analysis (without seeing `ha-ninebot`'s source)
   and arrived at byte-for-byte the same key derivation formula and opcodes
   this app already implements (see "Exact protocol details" below) — cross-
   checked and confirmed identical, not a coincidence.
4. `ha-ninebot`'s own README documents, from their own hardware testing, that
   **none of the following clear a G3's stored password**: unlinking the
   vehicle in the official app, deleting the Bluetooth bond on the phone,
   clearing the app's storage/cache, a button-combo factory reset on the
   scooter, or re-registering to a different Segway account. This is a
   real, hardware-confirmed vehicle-side lock.
5. One **unconfirmed but documented** lead: the same README says "a fresh
   pairing — installing the app on another phone, for instance — can replace
   the one the vehicle holds." It is NOT confirmed whether this is a genuine
   BLE-level re-pair (which would be capturable) or the app silently syncing
   the existing password down from Segway's cloud account (which would not
   produce any new BLE traffic to capture). This is the basis for the
   nRF-sniffing experiment below — treat it as worth trying, not as certain.

Do not waste a test round re-confirming the lock itself — go straight to
recovery attempts.

## Exact protocol details (Encryption2 / crypto_v2)

This app's web implementation: `web/js/ninebotSessionV2.js`. Android:
`app/src/main/java/com/scooterlab/bletoolkit/protocol/NinebotSessionV2.kt`.
Reference: `BobMcGlobus/ha-ninebot`'s
`custom_components/ninebot_scooter/ninebot_ble/{crypto_v2.py,protocol_v2.py}`.

- Three-phase handshake over BLE GATT:
  - **PRE_COMM** (opcode `0x5B` / decimal 91): non-secret, keyed by the
    vehicle's advertised device name. Replies with a 16-byte challenge
    (`authParam`) + 14-byte ASCII serial + a status flag (`hasStoredPassword`).
  - **SET_PWD** (opcode `0x5C` / decimal 92): registers a new 16-byte random
    password. On a vehicle with no existing password, needs a physical
    power-button press on the vehicle to confirm. On a vehicle that already
    has one (this G3), gets rejected (see above).
  - **AUTH** (opcode `0x5D` / decimal 93): sends the 14-byte serial, keyed by
    the (now-registered, or previously-saved) password. Success is
    `index == 1` in the reply.
- **Key derivation** (not secret, same for every device/app version):
  ```
  FW_DATA = 97CFB802844143DE56002B3B34780A5D   (16 bytes, fixed constant)
  derive_key(key1, key2) = SHA1(key1[:16] ++ key2[:16])[:16]   # AES-128 key
  ```
  PRE_COMM and the pre-password phase of SET_PWD use
  `derive_key(device_name, FW_DATA_or_challenge)`. Once a password is known,
  AUTH uses `derive_key(password, challenge)`.
- **Cipher**: AES-128 in a **custom CTR-like mode with CBC-MAC
  authentication** — NOT plain AES-ECB. (A simplified writeup may describe it
  as straight AES-ECB; that is an approximation. Check `crypto_v2.py`'s
  `encrypt`/`decrypt` functions for the real construction — nonce built from a
  counter + half the auth challenge, CBC-MAC over the plaintext for integrity,
  then XORed as a stream cipher.) Get this exactly right if re-implementing
  anything — a subtly wrong cipher mode produces exactly the silent-failure
  symptoms this project spent most of this session chasing.
- **GATT characteristics seen on this G3**: Nordic UART
  (`6e400002-b5a3-f393-e0a9-e50e24dcca9e` write,
  `6e400003-b5a3-f393-e0a9-e50e24dcca9e` notify) for gen2/board `0x04`. A
  separate custom Ninebot service variant exists for gen3-style boards
  (`6e400002/3/4-0000-0000-006e-696e65626f74`) but did not respond on this
  vehicle — PRE_COMM only answered on the Nordic UART / gen2 / board `0x04`
  combination.
- There is no BLE link-layer pairing/bonding/encryption in use here — all
  encryption is at the application layer, inside plain GATT writes/notifies.
  A BLE sniffer will see the raw custom-protocol bytes directly (same bytes
  already visible in this app's own Log tab).
- A known transport quirk, already handled in this app's code (see
  `echoLength()` in `ninebotSessionV2.js`): some vehicles echo back the BLE
  chunk they just received, which with 20-byte MTU chunking can reassemble
  into a tail-of-echo + start-of-real-frame and fail to decrypt, looking like
  a false "bound to another client." Already filtered out in both platforms'
  code — do not re-diagnose this as a new bug.

## Recovery tools already built (in `BobMcGlobus/ha-ninebot`, tested)

- **`tools/extract_pairing_password.py btsnoop_hci.log --name <SERIAL>`** —
  reads a password straight out of a BLE capture, **but only works for a
  genuinely fresh first-time pairing** (SET_PWD succeeding for the first
  time), not a reconnect. Because the key for that one phase is derivable
  (device name + challenge, not secret), a captured SET_PWD ciphertext from a
  fresh pairing can be decrypted directly.
- **`tools/recover_password_from_app.py APPDATA --capture btsnoop_hci.log
  --name <SERIAL>`** — for an already-bound vehicle (this G3's situation).
  Scans an app-data dump (Android `shared_prefs`/sqlite/`adb backup`, or an
  iOS `com.ninebot.segway.plist`) for every 16-byte value (raw/hex/base64),
  and **verifies each candidate against a real BLE capture's AUTH exchange**
  before printing anything — so the password it gives is mathematically
  confirmed correct, not a guess. The capture for this one does NOT need to
  be a fresh pairing — any ordinary successful reconnect works fine as the
  verification oracle, since it only needs the challenge + a genuine AUTH
  ciphertext to check candidates against.
- Read `BobMcGlobus/ha-ninebot`'s README.md section "Getting in anyway: reuse
  the app's password" for the full writeup with caveats (already summarized
  above).

## The three live recovery paths, ranked by effort for the user

### Path A — nRF52840 BLE sniffing (in progress, user has the hardware)

User has a **"Super Mini nRF52840"** board (NOT the ESP Thread router they
also mentioned — wrong chip family, Nordic's sniffer firmware doesn't run on
Espressif silicon, don't pursue that board for this).

Setup:
1. Install **nRF Connect for Desktop** (Nordic's free app).
2. Add the **"Bluetooth Low Energy"** app within it — installs sniffer
   firmware + the Wireshark extcap plugin.
3. Put the board in DFU/bootloader mode (hold its button while plugging in
   via USB; exact method may vary for this clone board — check its listing
   if the standard method doesn't work).
4. Flash the **nRF Sniffer for Bluetooth LE** firmware via nRF Connect's
   Programmer app (dongle-compatible build).
5. Open **Wireshark** — the board should appear as a capture interface via
   the extcap plugin.

**Critical**: BLE connections hop channels in a pattern the sniffer must lock
onto at connection time. **Start the Wireshark capture and select the target
device BEFORE initiating the connection on the phone** — capturing only after
the phone is already connected misses the hop-pattern handshake and the rest
of the session is unfollowable. To find the scooter's real BLE MAC to target
(Web Bluetooth hides it, Android's native scanner does not): use this
project's own Android app's Scan tab, or the web app will show it once
connected.

What to capture, in priority order:
1. **An ordinary reconnect** (user's current phone, official app, normal
   use). Will NOT contain the password (confirmed — never retransmitted once
   registered) but gives a ready verification oracle for
   `recover_password_from_app.py` the moment a candidate password exists from
   any other source. Low effort, do this regardless.
2. **The real target**: get a second Android phone that has **never run the
   Segway-Ninebot app** (no root needed), install it fresh, log into the
   user's existing/working Segway account, approach the scooter, and see if
   it prompts a genuine first-time-pairing dance (button press etc.). If it
   does, **that** capture — taken from the very start of that connection —
   may contain a recoverable password via `extract_pairing_password.py`
   directly (simpler tool, no app-data needed at all). This is unconfirmed to
   actually trigger a BLE-level re-pair (see caveat above) but costs little
   to try.

Once a `.pcap`/`.pcapng` capture exists: run the appropriate tool from
`BobMcGlobus/ha-ninebot/tools/` against it (see above). The capture file
needs to be in **btsnoop** format for these tools — check whether they accept
a Wireshark pcap directly or need conversion (`tshark`/`editcap` can convert
pcap to btsnoop format if needed: check the tools' `read_btsnoop()` function
for the exact expected format before assuming compatibility).

### Path B — iPhone backup (easiest if available, not yet attempted)

Doesn't need to be the user's own iPhone — the password is tied to the
Segway account + vehicle serial, not to a specific device. Any iPhone,
temporarily:
1. Install the official app, log into the user's real account, let it show
   the already-bound G3.
2. Make a normal **unencrypted** Finder/iTunes backup (no jailbreak needed).
3. Open with the free **iBackup Viewer** app, navigate to
   `AppDomain → com.ninebot.segway → Library/Preferences/com.ninebot.segway.plist`,
   find key **`<SERIAL>_decrypt`** (serial `1CGBF2539C0280` for this vehicle) —
   its value is the password, human-readable, no tooling needed to extract it.
   (Not run through the verifier in this case — if AUTH then fails, double
   check the right key was copied; a wrong-byte password fails *silently*,
   not with a clear rejection.)

### Path C — rooted Android app data (fallback, needs root)

1. Root any spare Android phone (doesn't need to be the user's primary
   phone), install the official app, log into the account.
2. Pull `/data/data/com.ninebot.segway/shared_prefs/` (and any sqlite dbs in
   that app's data dir).
3. Also get one BLE capture of that phone connecting normally to the scooter
   (Settings → Developer Options → Bug report → Full — contains
   `FS/data/log/bt/btsnoop_hci.log`, **no root needed for this specific
   step**) or reuse a capture from Path A.
4. Run `recover_password_from_app.py` against both.

### Path D — real APK decompile (lower priority now, partially attempted)

The user attempted to get the real Segway-Ninebot APK but the file uploaded
turned out to be **Uptodown's own "Uptodown App Store" app** (`com.uptodown`),
not the target app — a common mixup with that aggregator's download flow. If
revisited: get the APK either via a Play-Store "APK Extractor" app, or
`adb shell pm path com.ninebot.segway` + `adb pull` (no root needed for
pulling the APK itself, as opposed to its data). Confirmed Android package
name: **`com.ninebot.segway`**. Decompile tools already set up and verified
working in the cloud sandbox session (not necessarily present in a fresh
session): `apktool` (via `apt-get install apktool`) and `androguard` (via
`pip install androguard`), both plain-installable from standard package
mirrors. Goal if pursued: confirm exact password storage mechanism/location,
check for Android Keystore wrapping (would block offline extraction even with
root), and look for the hardcoded constants needed for a possibly-unrelated
"AUTHORIZATION" opcode the user found in their own research — **cross-checked
this session and confirmed that opcode (`0xA0`/160) is NOT part of Segway's
crypto_v2 protocol at all** (in `ha-ninebot`, `0xA0` is just a battery
cell-voltage telemetry register index) — it's very likely from the separate,
Xiaomi-cloud-linked M365 protocol family and does not apply to this vehicle.
Don't chase it further unless new evidence says otherwise.

## Once you have a password

The web app already has a field for this — no further code changes needed to
*use* a recovered password:
1. Open the web app, go to the **Status (Ninebot)** tab.
2. Expand **"Already have a pairing password? (vehicle bound to another
   client)"**.
3. Paste the password as 32 hex characters, click **"Use this password"**.
4. Click **"Run auth handshake"** — this skips SET_PWD entirely and goes
   straight to AUTH with the supplied password
   (`NinebotSessionV2.setManualPassword()` in `ninebotSessionV2.js`).
5. On success it's saved automatically (`localStorage`, keyed by serial) for
   future connections.

**Gap**: this manual-password-entry feature was only added to the **web app**
this session, not yet ported to the Android app's
`NinebotSessionV2.kt`/Compose UI. If the user wants to use a recovered
password from the Android app instead of the web/exe version, that port
still needs to be done — same pattern as `setManualPassword()` in the JS
version.

## Where things stand in the app itself (for context, not immediately blocking)

- A disconnect-during-AUTH regression was found and fixed this session (both
  platforms) — AUTH retry loop now fails fast with a clear message instead of
  ~30s of GATT-disconnected spam.
- Password persistence across runs is implemented (web: `localStorage`;
  Android: `SharedPreferences`), keyed by vehicle serial.
- A Windows auto-update watcher (`web/update-watcher.ps1`) and a Chrome-vs-
  default-browser launch fix both shipped this session — unrelated to the
  password problem, mentioned here only so a fresh session doesn't duplicate
  that work if asked about it again.
- Git identity for this repo: commits are authored as `Claude
  <noreply@anthropic.com>` — never use the user's real email in commits.

## Bottom line for whoever picks this up

The crypto and protocol implementation in this app is already independently
confirmed correct, twice over. There is no more code-level debugging to do on
the handshake itself. The only remaining work is **obtaining the real 16-byte
password** through one of the four paths above, then pasting it into the
already-built manual-password field. Prioritize whichever path the user has
made progress on (ask them before starting a new one from scratch) — this
document should mean no re-explaining is needed either way.
