// Port of BobMcGlobus/ha-ninebot's protocol_v2.py -- the Encryption2 handshake and VCU register
// map for newer Segway-Ninebot vehicles (Max G3 and similar kick scooters). AGPL-3.0; see
// NOTICE.md. Mirrors ninebotSession.js's shape (SessionStatus-style enum, onStatusChange,
// onPairingProgress, note(), readRegister/writeRegisterLe16) deliberately, so app.js can drive
// either session through the same calls once a NinebotSessionV2 is substituted in.
//
// These vehicles usually still advertise the classic Nordic UART service but never answer on
// it -- the real giveaway that a scooter needs this file instead of ninebotSession.js is
// exactly the symptom this app's legacy path reports: "No response to INIT" with the GATT write
// itself acknowledged (see app.js's auto-fallback).
import { NbCryptoV2, FW_DATA } from './nbcryptoV2.js';
import { AsyncQueue, sleep } from './util.js';

export const SYNC1 = 0x5a;
export const BT_ID = 0x3e;

// Two generations differ in more than the keystream: the second sync byte and the preferred
// GATT service change too. A frame with the wrong sync byte is invisible -- the vehicle's
// parser never recognises it and stays silent, same as the legacy protocol's own silent-on-
// mismatch behavior.
export const GENERATIONS = {
  gen3: {
    // 0x5AB5, zero keystream, Ninebot's own service -- newer models (Max G3 and similar).
    sync2: 0xb5,
    gen2Keystream: false,
    serviceUuid: '6e400001-0000-0000-006e-696e65626f74',
    writeUuid: '6e400002-0000-0000-006e-696e65626f74',
    notifyUuid: '6e400004-0000-0000-006e-696e65626f74',
  },
  gen2: {
    // 0x5AA5, FW_DATA keystream, classic Nordic UART -- E125S and older.
    sync2: 0xa5,
    gen2Keystream: true,
    serviceUuid: '6e400001-b5a3-f393-e0a9-e50e24dcca9e',
    writeUuid: '6e400002-b5a3-f393-e0a9-e50e24dcca9e',
    notifyUuid: '6e400003-b5a3-f393-e0a9-e50e24dcca9e',
  },
};

const GENERIC_ACCESS_SERVICE = '00001800-0000-1000-8000-00805f9b34fb';
const GATT_DEVICE_NAME_CHAR = '00002a00-0000-1000-8000-00805f9b34fb';

// Boards (handshake-level targets; separate from the VCU/BMS board targets used once
// authenticated -- see V2Target below).
export const BOARD_BLE = 0x04;
export const BOARD_BLE_CLASSIC = 0x21; // classic-numbered BLE board; some vehicles answer here

export const CmdV2 = {
  READ: 0x01,
  WRITE: 0x02,
  WRITE_NO_REPLY: 0x03,
  READ_RESP: 0x04,
  WRITE_RESP: 0x05,
  PRE_COMM: 0x5b,
  SET_PWD: 0x5c,
  AUTH: 0x5d,
};

export function buildFrameV2(target, command, index, payload = new Uint8Array(0), sync2 = 0xa5) {
  const out = new Uint8Array(7 + payload.length);
  out[0] = SYNC1;
  out[1] = sync2;
  out[2] = payload.length & 0xff;
  out[3] = BT_ID;
  out[4] = target & 0xff;
  out[5] = command & 0xff;
  out[6] = index & 0xff;
  out.set(payload, 7);
  return out;
}

/** Decode a plaintext reply. Replies carry the source board where requests carry BT_ID, so
 *  `target`/`command`/`index` below read the same offsets as buildFrameV2's target/command/
 *  index -- the field at offset 3 is just interpreted as "who answered" instead of "who to". */
export function parseFrameV2(plaintext) {
  if (plaintext.length < 7 || plaintext[0] !== SYNC1) return null;
  if (plaintext[1] !== 0xa5 && plaintext[1] !== 0xb5) return null;
  const length = plaintext[2];
  if (plaintext.length < 7 + length) return null;
  return {
    target: plaintext[3],
    command: plaintext[5],
    index: plaintext[6],
    payload: plaintext.slice(7, 7 + length),
  };
}

export const SessionStatusV2 = {
  NOT_STARTED: 'NOT_STARTED',
  LOOKING_FOR_SERVICE: 'LOOKING_FOR_SERVICE',
  EXCHANGING_CHALLENGE: 'EXCHANGING_CHALLENGE',
  AWAITING_PAIRING_BUTTON: 'AWAITING_PAIRING_BUTTON',
  AUTHENTICATING: 'AUTHENTICATING',
  AUTHENTICATED: 'AUTHENTICATED',
  FAILED: 'FAILED',
};

export class NinebotSessionV2 {
  constructor(bleDevice) {
    this.ble = bleDevice;
    this.crypto = null;
    this.generation = null;
    this.board = null; // handshake board (0x04 / 0x21), resolved by preComm()
    this.sync2 = 0xa5;
    this.writeChar = null;
    this._writeCharsByGen = {};
    this._notifyChars = [];
    this.serial = null;
    this.authParam = null;
    this.password = null; // reused across runs in this page session, like the official app does
    this.receiveBuffer = new Uint8Array(0);
    this.inbox = new AsyncQueue();
    this.status = SessionStatusV2.NOT_STARTED;
    this.failReason = null;
    this.statusListeners = [];
    this.pairingListeners = [];
    this._recentTx = [];
    this._undecryptable = 0; // replies seen during SET_PWD that decrypted with the wrong key --
    // i.e. the vehicle is actively talking back, just not to us (see setPassword()).
    this._manualPassword = false; // true once setManualPassword() has been used -- see start().
  }

  /** For a vehicle that's already bound to another client (the official app) and will never
   *  accept a brand-new SET_PWD -- see setPassword()'s "bound to another client" fail reasons.
   *  ha-ninebot's own config flow hits the same wall and solves it the same way: there is no
   *  way to register a new password on such a vehicle, so skip that step entirely and go
   *  straight to AUTH with a password recovered some other way (e.g. a capture of the official
   *  app's own SET_PWD exchange, decrypted with the same device-name-derived key this app uses
   *  for that phase -- that key isn't secret, only the random password it carries is).
   *  hex must be exactly 32 hex characters (16 bytes). Call before start(). */
  setManualPassword(hex) {
    const clean = String(hex || '').replace(/[^0-9a-fA-F]/g, '');
    if (clean.length !== 32) {
      throw new Error(`Pairing password must be 16 bytes (32 hex characters); got ${clean.length}.`);
    }
    const out = new Uint8Array(16);
    for (let i = 0; i < 16; i++) out[i] = parseInt(clean.substr(i * 2, 2), 16);
    this.password = out;
    this._manualPassword = true;
  }

  /** True while the native GATT link is actually open. Checked on every SET_PWD poll so a
   *  vehicle that drops the connection (because it isn't going to pair) fails fast instead of
   *  spending the rest of pairingWaitMs writing into a dead connection -- see setPassword(). */
  isConnected() {
    return !!(this.ble.device && this.ble.device.gatt && this.ble.device.gatt.connected);
  }

  // -- password persistence ------------------------------------------------------------------
  // Real clients (the official app, XioDash) do the SET_PWD/button-press ceremony once and keep
  // the resulting password forever after, which is what lets them "just connect" on every later
  // open instead of re-pairing. Without this, every run of this app looked like a brand-new
  // first-time pairing attempt to the vehicle -- which a vehicle that already holds someone
  // else's password will never accept (see setPassword()'s fail reasons). Keyed by serial, not
  // the Web Bluetooth device.id: that id is a browser-generated, per-origin opaque value, not
  // the vehicle's own stable identifier.
  static _storageKey(serial) {
    return `ninebot-v2-password:${serial}`;
  }

  loadSavedPassword(serial) {
    if (!serial || typeof localStorage === 'undefined') return null;
    const hex = localStorage.getItem(NinebotSessionV2._storageKey(serial));
    if (!hex || hex.length !== 32) return null;
    try {
      const out = new Uint8Array(16);
      for (let i = 0; i < 16; i++) out[i] = parseInt(hex.substr(i * 2, 2), 16);
      return out;
    } catch {
      return null;
    }
  }

  savePassword(serial, pwd) {
    if (!serial || typeof localStorage === 'undefined') return;
    const hex = Array.from(pwd).map((b) => b.toString(16).padStart(2, '0')).join('');
    localStorage.setItem(NinebotSessionV2._storageKey(serial), hex);
  }

  forgetSavedPassword(serial) {
    if (!serial || typeof localStorage === 'undefined') return;
    localStorage.removeItem(NinebotSessionV2._storageKey(serial));
  }

  onStatusChange(fn) {
    this.statusListeners.push(fn);
    return () => { this.statusListeners = this.statusListeners.filter((f) => f !== fn); };
  }

  onPairingProgress(fn) {
    this.pairingListeners.push(fn);
    return () => { this.pairingListeners = this.pairingListeners.filter((f) => f !== fn); };
  }

  setStatus(status, failReason = null) {
    this.status = status;
    this.failReason = failReason;
    this.statusListeners.forEach((fn) => fn(status, failReason));
  }

  fail(reason) {
    this.note(`Failed: ${reason}`, true);
    this.setStatus(SessionStatusV2.FAILED, reason);
    return SessionStatusV2.FAILED;
  }

  note(message, isError = false) {
    this.ble.log?.emit(isError ? 'error' : 'info', message);
  }

  drain() {
    this.inbox.items.length = 0;
  }

  /** Subscribes to every notify characteristic under either generation's service, and records
   *  each generation's write characteristic (when present) for preComm() to try. Mirrors
   *  protocol_v2.py's "subscribe to anything that can notify, not just the documented one" --
   *  Web Bluetooth only ever shows services declared in optionalServices (see bleDevice.js), so
   *  a generation whose service wasn't requested there simply won't appear here. */
  async bindCharacteristics() {
    let any = false;
    for (const [gen, spec] of Object.entries(GENERATIONS)) {
      const writeChar = this.ble.findCharacteristic(spec.serviceUuid, spec.writeUuid);
      if (writeChar) {
        this._writeCharsByGen[gen] = writeChar;
        any = true;
      }
      const notifyChar = this.ble.findCharacteristic(spec.serviceUuid, spec.notifyUuid);
      if (notifyChar && !this._notifyChars.includes(notifyChar)) {
        this._notifyChars.push(notifyChar);
        await this.ble.setNotificationsEnabled(notifyChar, true, (bytes) => this.onNotification(bytes));
      }
    }
    return any;
  }

  /** Runs the three-phase Encryption2 handshake (PRE_COMM / SET_PWD / AUTH). May pause (up to
   *  pairingWaitMs) if the vehicle needs its power button pressed to confirm a brand-new
   *  pairing, exactly like the legacy protocol's own pairing-button wait. */
  async start(deviceName, pairingWaitMs = 90000) {
    this.setStatus(SessionStatusV2.LOOKING_FOR_SERVICE);
    this.note('Looking for the Ninebot custom service or Nordic UART (Encryption2)...');
    const found = await this.bindCharacteristics();
    if (!found) {
      return this.fail('Neither the Ninebot custom service (6e400001-0000-...) nor Nordic UART is visible for Encryption2.');
    }
    this.note('Found it. Reading the vehicle name (it is also the encryption key)...');

    let name = deviceName || '';
    try {
      const nameChar = this.ble.findCharacteristic(GENERIC_ACCESS_SERVICE, GATT_DEVICE_NAME_CHAR);
      if (nameChar) {
        const result = await this.ble.readCharacteristic(nameChar);
        if (result.ok) {
          const gattName = new TextDecoder('ascii', { fatal: false }).decode(result.value).replace(/\0/g, '').trim();
          if (gattName) name = gattName;
        }
      }
    } catch { /* advisory only -- the advertised name still works as a fallback */ }

    this.setStatus(SessionStatusV2.EXCHANGING_CHALLENGE);
    this.note('Requesting the pairing challenge (PRE_COMM)...');
    const response = await this.preComm(name);
    if (!response) {
      return this.fail(
        'Vehicle never answered the Encryption2 handshake on any generation/board combination '
        + 'tried (0x5AB5 over the Ninebot service, 0x5AA5 over Nordic UART; boards 0x04 and '
        + '0x21). Make sure it is switched on and the official Segway-Ninebot app is not '
        + 'connected.',
      );
    }
    if (response.payload.length < 30) {
      return this.fail(`Short PRE_COMM response (${response.payload.length} bytes) -- cannot read the authentication parameters.`);
    }

    this.authParam = response.payload.slice(0, 16);
    this.serial = new TextDecoder('ascii', { fatal: false }).decode(response.payload.slice(16, 30)).replace(/\0/g, '').trim();
    const hasStoredPassword = response.index !== 0;
    if (!this.password) {
      // A password this app registered on an earlier run -- see loadSavedPassword()'s doc
      // comment for why this is what lets a later connection skip straight to AUTH.
      const saved = this.loadSavedPassword(this.serial);
      if (saved) {
        this.password = saved;
        this.note('Using a password saved from a previous pairing with this vehicle.');
      }
    }
    this.note(`Got a challenge from ${this.generation === 'gen3' ? 'the Ninebot service' : 'Nordic UART'}; serial ${this.serial || '(unknown)'}. Stored pairing reported: ${hasStoredPassword}.`);

    this.crypto.setAuth(this.authParam);
    this.crypto.startSn();
    this.receiveBuffer = new Uint8Array(0);
    this.drain();

    // A manually-supplied password (setManualPassword(), for a vehicle that will never accept a
    // new SET_PWD) always skips straight to AUTH, regardless of what the vehicle's own
    // hasStoredPassword flag says -- it's talking about *its* idea of a stored password, which
    // is exactly the one we're trying to route around.
    if (!(this.password && (hasStoredPassword || this._manualPassword))) {
      await this.crypto.setKey(new TextEncoder().encode(name), this.authParam);
      const ok = await this.setPassword(pairingWaitMs, hasStoredPassword);
      if (ok !== true) return ok;
    } else if (this._manualPassword) {
      this.note('Using the manually-entered pairing password; skipping SET_PWD.');
    }

    this.setStatus(SessionStatusV2.AUTHENTICATING);
    this.note('Sending AUTH...');
    const payload = padRight(new TextEncoder().encode(this.serial || ''), 14);
    await this.crypto.setKey(this.password, this.authParam);
    // Some models won't answer AUTH until the password is re-asserted this session, even when
    // PRE_COMM already reported a stored one -- the upstream project's own decrypted capture of
    // the official app on a real device shows three ignored AUTH attempts before SET_PWD, then
    // the next AUTH answered. Budget enough cycles for that, not just one retry.
    const maxAuthCycles = 4;
    let auth = null;
    for (let cycle = 0; cycle < maxAuthCycles && !auth; cycle++) {
      if (!this.isConnected()) {
        return this.fail(
          'The vehicle closed the connection during authentication. It is most likely still '
          + 'linked to another client and refusing this session.',
        );
      }
      // eslint-disable-next-line no-await-in-loop
      auth = await this.request(this.board, CmdV2.AUTH, 0, payload, CmdV2.AUTH, 4000);
      if (auth || cycle === maxAuthCycles - 1) break;
      if (!this.isConnected()) {
        return this.fail(
          'The vehicle closed the connection during authentication. It is most likely still '
          + 'linked to another client and refusing this session.',
        );
      }
      this.note(`AUTH unanswered (attempt ${cycle + 1}/${maxAuthCycles}); re-asserting the password and retrying...`);
      // eslint-disable-next-line no-await-in-loop
      await this.request(this.board, CmdV2.SET_PWD, 0, this.password, CmdV2.SET_PWD, 8000);
      // eslint-disable-next-line no-await-in-loop
      await this.crypto.setKey(this.password, this.authParam);
    }
    if (!auth) {
      return this.fail(
        `Vehicle did not answer authentication after ${maxAuthCycles} attempts, with or without `
        + 're-asserting the password. The usual cause is a wrong pairing password -- a frame '
        + 'the vehicle cannot authenticate is dropped silently rather than refused.',
      );
    }
    if (auth.index !== 1) {
      this.password = null; // force a fresh pairing next time
      this.forgetSavedPassword(this.serial); // it's not valid anymore; don't keep offering it
      return this.fail('Vehicle rejected authentication -- the stored pairing is no longer valid. Reconnect and confirm pairing on the vehicle again.');
    }
    this.savePassword(this.serial, this.password); // so the next connection can skip SET_PWD entirely
    this.note('Authenticated -- session is live.');
    this.setStatus(SessionStatusV2.AUTHENTICATED);
    return SessionStatusV2.AUTHENTICATED;
  }

  /** Tries every (generation, board) combination this link actually exposes a write
   *  characteristic for, in order, until one answers PRE_COMM. A vehicle answers only when the
   *  sync byte, the keystream and the GATT channel all match its generation -- every wrong
   *  combination fails the same silent way, so the sweep tries the real ones rather than mixing
   *  them. */
  async preComm(name) {
    const boards = [BOARD_BLE, BOARD_BLE_CLASSIC];
    for (const gen of ['gen3', 'gen2']) {
      const spec = GENERATIONS[gen];
      const writeChar = this._writeCharsByGen[gen];
      if (!writeChar) continue;
      for (const board of boards) {
        this.generation = gen;
        this.board = board;
        this.writeChar = writeChar;
        this.sync2 = spec.sync2;
        this.crypto = new NbCryptoV2(spec.gen2Keystream);
        this.crypto.resetSn();
        await this.crypto.setKey(new TextEncoder().encode(name), spec.gen2Keystream ? FW_DATA : null);
        this.note(`PRE_COMM try: ${gen} (sync 5A${spec.sync2.toString(16).toUpperCase()}, board 0x${board.toString(16).toUpperCase().padStart(2, '0')})`);
        this.drain();
        try {
          // eslint-disable-next-line no-await-in-loop
          const resp = await this.request(board, CmdV2.PRE_COMM, 0, new Uint8Array(0), CmdV2.PRE_COMM, 2500);
          if (resp) return resp;
        } catch { /* try the next combination */ }
      }
    }
    return null;
  }

  /** Registers a session password, waiting for the user to confirm on the vehicle. */
  async setPassword(pairingWaitMs, alreadyPaired) {
    const password = crypto.getRandomValues(new Uint8Array(16));
    const deadline = Date.now() + pairingWaitMs;
    let notified = false;
    this._undecryptable = 0;
    this.setStatus(SessionStatusV2.AWAITING_PAIRING_BUTTON);
    let attempt = 0;
    while (true) {
      attempt += 1;
      // The vehicle drops the link when it isn't going to pair -- writing on regardless just
      // produces a wall of confusing GATT-disconnected errors until the deadline eventually
      // arrives. Bail the moment it happens.
      if (!this.isConnected()) {
        return this.fail('The vehicle closed the connection during pairing. It is most likely still linked to another client and refusing to pair.');
      }
      const remainingMs = Math.max(0, deadline - Date.now());
      this.pairingListeners.forEach((fn) => fn({ attempt, remainingMs, totalMs: pairingWaitMs }));
      // eslint-disable-next-line no-await-in-loop
      const resp = await this.request(this.board, CmdV2.SET_PWD, 0, password, CmdV2.SET_PWD, 2500);
      if (resp && resp.index === 1) {
        this.password = password;
        this.note('Pairing confirmed on the vehicle.');
        return true;
      }
      if (!resp && this._undecryptable > 0) {
        // The vehicle did answer, just encrypted with a key we don't have -- it's still bound to
        // another client and is talking to us with that client's password. Waiting cannot fix
        // this, so don't wait out the rest of the deadline to say so.
        return this.fail('The vehicle answered the pairing request but encrypted its reply with a key we do not have, so it is still bound to another client. Unlink it in the Segway-Ninebot app and try again.');
      }
      if (!notified && !alreadyPaired) {
        this.note("Scooter doesn't recognize this app yet -- it needs the power button pressed on the scooter itself to confirm pairing, same as first-time setup in the official app. Waiting...");
        notified = true;
      }
      if (Date.now() >= deadline) {
        if (alreadyPaired) {
          return this.fail('The vehicle refuses to register a new pairing because it is still linked to another client. Unlink it in the Segway-Ninebot app and try again.');
        }
        return this.fail(`Pairing was not confirmed on the vehicle. Press its power button once while this page is connecting, then retry -- the window is about ${Math.round(pairingWaitMs / 1000)}s.`);
      }
      // eslint-disable-next-line no-await-in-loop
      await sleep(500);
    }
  }

  /** How many leading bytes of `raw` echo a frame we just sent, or 0. Some vehicles (protocol_v2.py
   *  notes this on an E110SE) send back the frames they take in, ours included -- with writes cut
   *  to 20 bytes that can come back as a whole sent frame, or as a cut-off start of one followed by
   *  the next real frame's sync bytes. Decrypting an echo with our own key succeeds (it's exactly
   *  what we just encrypted), which is harmless; a *partial* echo straddling a chunk boundary does
   *  not decrypt, and -- critically -- during setPassword() that gets misread as "the vehicle
   *  replied with a key we don't have, so it's bound to another client", a false positive this
   *  exists to rule out. Matching only a few header bytes would not do: the header is the same for
   *  every frame of a given length. */
  echoLength(raw) {
    for (const sent of this._recentTx) {
      let common = 0;
      const n = Math.min(sent.length, raw.length);
      while (common < n && sent[common] === raw[common]) common += 1;
      const next2 = raw.slice(common, common + 2);
      const looksLikeSync = next2.length === 2 && next2[0] === SYNC1 && (next2[1] === 0xa5 || next2[1] === 0xb5);
      if (common === sent.length || (common >= 9 && looksLikeSync)) return common;
    }
    return 0;
  }

  /** Reassembles notification fragments into decrypted frames, same sync-byte scan as
   *  protocol_v2.py's _on_notify. */
  async onNotification(bytes) {
    this.receiveBuffer = concatBytes(this.receiveBuffer, bytes);

    while (true) {
      let start = -1;
      for (const marker of [0xa5, 0xb5]) {
        const idx = indexOfPair(this.receiveBuffer, SYNC1, marker);
        if (idx >= 0 && (start < 0 || idx < start)) start = idx;
      }
      if (start < 0) {
        this.receiveBuffer = this.receiveBuffer.slice(-1);
        return;
      }
      if (start > 0) this.receiveBuffer = this.receiveBuffer.slice(start);
      if (this.receiveBuffer.length < 3) return;

      const total = (this.receiveBuffer[2] & 0xff) + 13; // 7 header/plaintext bytes + 6 tail
      if (this.receiveBuffer.length < total) return;

      const raw = this.receiveBuffer.slice(0, total);
      this.receiveBuffer = this.receiveBuffer.slice(total);

      const echo = this.echoLength(raw);
      if (echo) {
        this.receiveBuffer = concatBytes(raw.slice(echo), this.receiveBuffer);
        this.note(`Ignoring the vehicle's echo of our own frame (${echo} bytes).`);
        continue;
      }

      // eslint-disable-next-line no-await-in-loop
      const { plaintext, status } = await this.crypto.decrypt(raw);
      if (status !== 0) {
        // A reply we cannot decrypt is indistinguishable from no reply at all unless we say so --
        // during SET_PWD it means the vehicle is answering with a password we don't hold (bound
        // to another client). See setPassword(), which inspects this count.
        this._undecryptable += 1;
        continue;
      }
      const frame = parseFrameV2(plaintext);
      if (!frame) continue;
      if (this.inbox.items.length >= 32) this.inbox.items.shift();
      this.inbox.push(frame);
    }
  }

  async send(plaintext) {
    const data = await this.crypto.encrypt(plaintext);
    this._recentTx = [...this._recentTx.slice(-3), data];
    // Chunked to 20 bytes like ninebotSession.js's send() -- Web Bluetooth exposes no portable
    // MTU query, and AUTH (27 bytes) / SET_PWD (29 bytes) both exceed the minimum ATT MTU, so
    // some fragmentation is unavoidable without one. The vehicle is expected to reassemble.
    let offset = 0;
    while (offset < data.length) {
      const len = Math.min(20, data.length - offset);
      // eslint-disable-next-line no-await-in-loop
      await this.ble.writeCharacteristic(this.writeChar, data.slice(offset, offset + len));
      offset += len;
    }
  }

  /** Sends one frame and waits (no resend) for the matching reply -- matches protocol_v2.py's
   *  _request, which relies on the caller re-invoking it (see preComm's sweep, setPassword's
   *  polling loop) rather than resending internally. */
  async request(target, command, index, payload, expect, timeoutMs = 3000) {
    this.drain();
    await this.send(buildFrameV2(target, command, index, payload, this.sync2));
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      const remaining = deadline - Date.now();
      if (remaining <= 0) break;
      // eslint-disable-next-line no-await-in-loop
      const frame = await this.inbox.shift(remaining);
      if (!frame) break;
      if (frame.command === expect) return frame;
    }
    return null;
  }

  /** Reads one register on `desc.board` (defaults to the VCU, 0x16 -- see V2Target). Distinct
   *  from `this.board`, the handshake board: once authenticated, register reads/writes target
   *  the vehicle's data boards, not the BLE board PRE_COMM/SET_PWD/AUTH went to. */
  async readRegister(desc) {
    if (this.status !== SessionStatusV2.AUTHENTICATED) throw new Error('Session not authenticated yet');
    const resp = await this.request(desc.board ?? V2Target.VCU, CmdV2.READ, desc.index, new Uint8Array([desc.length]), CmdV2.READ_RESP, 3000);
    if (!resp) throw new Error(`Timed out reading ${desc.label}`);
    return desc.decode(resp.payload.slice(0, desc.length));
  }

  async writeRegisterLe16(desc, value) {
    if (!desc.writable) throw new Error(`${desc.label} is not writable`);
    if (this.status !== SessionStatusV2.AUTHENTICATED) throw new Error('Session not authenticated yet');
    const payload = new Uint8Array([value & 0xff, (value >>> 8) & 0xff]);
    const resp = await this.request(desc.board ?? V2Target.VCU, CmdV2.WRITE, desc.index, payload, CmdV2.WRITE_RESP, 3000);
    if (!resp) throw new Error(`Timed out writing ${desc.label}`);
    if (resp.command !== CmdV2.WRITE_RESP) throw new Error(`Unexpected reply to write: 0x${resp.command.toString(16)}`);
  }
}

function concatBytes(a, b) {
  const out = new Uint8Array(a.length + b.length);
  out.set(a, 0);
  out.set(b, a.length);
  return out;
}

function indexOfPair(bytes, b0, b1) {
  for (let i = 0; i + 1 < bytes.length; i++) {
    if (bytes[i] === b0 && bytes[i + 1] === b1) return i;
  }
  return -1;
}

function padRight(bytes, len) {
  const out = new Uint8Array(len);
  out.set(bytes.subarray(0, Math.min(len, bytes.length)));
  return out;
}

// --- Register map (VCU board: kick scooters, Max G3 and relatives) ---------------------------
// Offsets copied from protocol_v2.py's V2_VCU_REGISTERS, not re-derived -- see that file's
// comments for how each was confirmed against the official app. Only a curated subset is
// exposed here (battery, mileage/range, ride mode, riding time, temperature, charging flags,
// energy recovery); the BMS (voltage/current/cell) and E-series dashboard tables are not
// ported yet since they need board-probing this app doesn't do.

export const V2Target = { VCU: 0x16 };

function leU16(data) { return (data[0] & 0xff) | ((data[1] & 0xff) << 8); }
function leU32(data) {
  return ((data[0] & 0xff) | ((data[1] & 0xff) << 8) | ((data[2] & 0xff) << 16) | ((data[3] & 0xff) << 24)) >>> 0;
}
function bitAt(data, n) { return (data[0] >> n) & 1; }

const RIDE_MODES = { 1: 'walk', 2: 'eco', 3: 'sport', 5: 'drive' };
const ENERGY_RECOVERY = { 0: 'off', 1: 'low', 2: 'standard' };

function v2reg(id, label, index, length, decode, writable = false, board = V2Target.VCU) {
  return { id, label, board, index, length, decode, writable };
}

export const V2_BATTERY = v2reg('v2_battery', 'Battery', 0x55, 2, (b) => `${leU16(b)}%`);
export const V2_TOTAL_MILEAGE = v2reg('v2_total_mileage', 'Total mileage', 0x62, 4, (b) => `${(leU32(b) * 0.1).toFixed(1)} km`);
export const V2_REMAINING_RANGE = v2reg('v2_range', 'Remaining range', 0x5f, 2, (b) => `${(leU16(b) * 0.01).toFixed(2)} km`);
export const V2_RIDE_MODE = v2reg('v2_ride_mode', 'Ride mode', 0x5a, 2, (b) => RIDE_MODES[leU16(b)] ?? String(leU16(b)));
export const V2_RIDING_TIME = v2reg('v2_riding_time', 'Riding time', 0x66, 4, (b) => `${(leU32(b) / 3600).toFixed(2)} h`);
export const V2_TEMPERATURE = v2reg('v2_temperature', 'Temperature', 0x6b, 2, (b) => `${(leU16(b) * 0.1).toFixed(1)} °C`);
export const V2_CHARGER_CONNECTED = v2reg('v2_charger_connected', 'Charger connected', 0x1f, 2, (b) => String(!!bitAt(b, 6)));
export const V2_CHARGING = v2reg('v2_charging', 'Charging', 0x1c, 2, (b) => String(!!bitAt(b, 2)));
export const V2_ENERGY_RECOVERY = v2reg('v2_energy_recovery', 'Energy recovery (0=off,1=low,2=standard)', 0x70, 2, (b) => ENERGY_RECOVERY[leU16(b)] ?? String(leU16(b)), true);

export const V2_DASHBOARD = [
  V2_BATTERY, V2_TOTAL_MILEAGE, V2_REMAINING_RANGE, V2_RIDE_MODE,
  V2_RIDING_TIME, V2_TEMPERATURE, V2_CHARGER_CONNECTED, V2_CHARGING, V2_ENERGY_RECOVERY,
];
