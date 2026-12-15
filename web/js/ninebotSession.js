// Port of NinebotSession.kt. See that file for the ownbee/ninebot-ble handshake provenance
// (MIT) and NbCrypto.kt / nbcrypto.js for the AGPL-3.0-derived cipher provenance.
import { NbCrypto } from './nbcrypto.js';
import { NbPacket, DeviceId, Command, MAGIC } from './ninebotPacket.js';
import { targetDeviceId } from './ninebotRegisters.js';
import { AsyncQueue, sleep } from './util.js';

export const NORDIC_UART_SERVICE = '6e400001-b5a3-f393-e0a9-e50e24dcca9e';
export const NORDIC_UART_RX = '6e400002-b5a3-f393-e0a9-e50e24dcca9e'; // we write here
export const NORDIC_UART_TX = '6e400003-b5a3-f393-e0a9-e50e24dcca9e'; // we subscribe here

export const SessionStatus = {
  NOT_STARTED: 'NOT_STARTED',
  LOOKING_FOR_UART: 'LOOKING_FOR_UART',
  AWAITING_INIT: 'AWAITING_INIT',
  AWAITING_PAIRING_BUTTON: 'AWAITING_PAIRING_BUTTON',
  AUTHENTICATED: 'AUTHENTICATED',
  FAILED: 'FAILED',
};

export class NinebotSession {
  constructor(bleDevice) {
    this.ble = bleDevice;
    this.crypto = new NbCrypto();
    this.appKey = crypto.getRandomValues(new Uint8Array(16));
    this.rxChar = null;
    this.txChar = null;
    this.receiveBuffer = new Uint8Array(0);
    this.inbox = new AsyncQueue();
    this.status = SessionStatus.NOT_STARTED;
    this.failReason = null;
    this.statusListeners = [];
    this.pairingListeners = [];
  }

  onStatusChange(fn) {
    this.statusListeners.push(fn);
    return () => { this.statusListeners = this.statusListeners.filter((f) => f !== fn); };
  }

  /** fn({ attempt, remainingMs, totalMs }) -- fires roughly every ~1.5-2s while
   *  SessionStatus.AWAITING_PAIRING_BUTTON is active, so the UI can show a live countdown
   *  instead of one static line that looks the same whether this is working or stuck. */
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
    this.setStatus(SessionStatus.FAILED, reason);
    return SessionStatus.FAILED;
  }

  /** Narrates a handshake-level step into the Log tab -- separate from the raw TX/RX byte
   *  entries bleDevice.js already logs, so the log reads as a story ("asked for a session key,
   *  got one, now waiting on you") instead of just hex dumps. */
  note(message, isError = false) {
    this.ble.log?.emit(isError ? 'error' : 'info', message);
  }

  bindCharacteristics() {
    this.rxChar = this.ble.findCharacteristic(NORDIC_UART_SERVICE, NORDIC_UART_RX);
    this.txChar = this.ble.findCharacteristic(NORDIC_UART_SERVICE, NORDIC_UART_TX);
    return !!(this.rxChar && this.txChar);
  }

  /** Runs the full INIT/PING/PAIR handshake. May pause (up to pairingWaitMs) if the scooter
   *  needs its power button pressed to confirm a brand-new pairing -- same physical-presence
   *  check the official app relies on, not a bug. */
  async start(deviceName, pairingWaitMs = 90000) {
    this.setStatus(SessionStatus.LOOKING_FOR_UART);
    this.note('Looking for the Nordic UART service...');
    if (!this.bindCharacteristics()) {
      return this.fail('Nordic UART service (6e400001-...) not visible. Either this device doesn\'t expose it, or (Web Bluetooth-specific) it wasn\'t in optionalServices at connect time.');
    }
    this.note('Found it. Subscribing to notifications...');

    await this.crypto.setName(new TextEncoder().encode(deviceName || 'Unnamed'));
    await this.ble.setNotificationsEnabled(this.txChar, true, (bytes) => this.onNotification(bytes));

    this.setStatus(SessionStatus.AWAITING_INIT);
    this.note('Requesting a session key (INIT)...');
    const initResp = await this.request(new NbPacket(DeviceId.PC, DeviceId.ES_BLE, Command.INIT, 0));
    if (!initResp) return this.fail('No response to INIT -- scooter may not support this protocol, or is already connected elsewhere.');
    if (initResp.data.length < 16) return this.fail(`INIT response too short (${initResp.data.length} bytes).`);
    const receivedKey = initResp.data.slice(0, 16);
    const receivedSerial = initResp.data.slice(16);
    await this.crypto.setBleData(receivedKey);
    this.note('Got a session key. Sending our app key (PING)...');

    const pingResp = await this.request(new NbPacket(DeviceId.PC, DeviceId.ES_BLE, Command.PING, 0, this.appKey));
    if (!pingResp) return this.fail('No response to PING after key exchange.');

    if (pingResp.dataIndex === 0) {
      this.setStatus(SessionStatus.AWAITING_PAIRING_BUTTON);
      this.note("Scooter doesn't recognize this app yet -- it needs the power/light button pressed on the scooter itself to confirm pairing, same as first-time setup in the official app. Waiting...");
      const deadline = Date.now() + pairingWaitMs;
      let pairedViaPing = false;
      let paired = false;
      let attempt = 0;
      while (!paired && Date.now() < deadline) {
        attempt += 1;
        const remainingMs = Math.max(0, deadline - Date.now());
        this.pairingListeners.forEach((fn) => fn({ attempt, remainingMs, totalMs: pairingWaitMs }));
        await this.send(new NbPacket(DeviceId.PC, DeviceId.ES_BLE, Command.PAIR, 0, receivedSerial));
        const resp = await this.inbox.shift(1500);
        if (resp) {
          if (resp.command === Command.PING && resp.dataIndex === 1) { pairedViaPing = true; paired = true; }
          else if (resp.command === Command.PAIR && resp.dataIndex === 1) { paired = true; }
        }
        if (!paired) await sleep(500);
      }
      if (!paired) {
        return this.fail("Timed out waiting for pairing confirmation. Press and hold the scooter's power/light button right when you click “Run auth handshake”, then retry -- the window is about " + Math.round(pairingWaitMs / 1000) + "s.");
      }
      this.note('Pairing confirmed.');
      if (pairedViaPing) await this.crypto.setAppData(this.appKey);
    }

    await this.request(new NbPacket(DeviceId.PC, DeviceId.ES_BLE, Command.PAIR, 0, receivedSerial));
    this.note('Authenticated -- session is live.');
    this.setStatus(SessionStatus.AUTHENTICATED);
    return SessionStatus.AUTHENTICATED;
  }

  /** Reassembles BLE-UART notification fragments into decrypted NbPackets -- mirrors
   *  NinebotClient._read_callback / NinebotSession.kt's collectNotifications. */
  async onNotification(bytes) {
    this.receiveBuffer = (bytes.length >= 2 && bytes[0] === MAGIC[0] && bytes[1] === MAGIC[1])
      ? bytes
      : concatBytes(this.receiveBuffer, bytes);

    if (this.receiveBuffer.length < 9) return; // not enough to safely attempt a decrypt yet

    let decrypted;
    try {
      decrypted = await this.crypto.decrypt(this.receiveBuffer);
    } catch {
      return; // mid-reassembly; wait for the next fragment
    }
    const totalLen = (this.receiveBuffer[2] & 0xff) + 7;
    if (decrypted.length === totalLen) {
      const packet = NbPacket.unpack(decrypted);
      if (packet) this.inbox.push(packet);
    } else if (decrypted.length > totalLen) {
      this.receiveBuffer = new Uint8Array(0); // malformed/desynced; drop and wait for a fresh frame
    }
  }

  async send(packet) {
    const msg = await this.crypto.encrypt(packet.pack());
    let offset = 0;
    while (offset < msg.length) {
      const len = Math.min(20, msg.length - offset);
      const chunk = msg.slice(offset, offset + len);
      await this.ble.writeCharacteristic(this.rxChar, chunk);
      offset += len;
    }
  }

  /** Sends `packet` and waits (with bounded resends) for the matching reply. */
  async request(packet, timeoutMs = 5000) {
    const expectedReply = packet.command === Command.READ ? Command.READ_ACK : packet.command;
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      await this.send(packet);
      const attemptDeadline = Math.min(deadline, Date.now() + 1500);
      while (Date.now() < attemptDeadline) {
        const remaining = attemptDeadline - Date.now();
        if (remaining <= 0) break;
        const resp = await this.inbox.shift(remaining);
        if (!resp) break;
        const dataIndexOk = packet.command > 0x5 || resp.dataIndex === packet.dataIndex;
        if (resp.source === packet.target && resp.target === packet.source &&
            resp.command === expectedReply && dataIndexOk) {
          return resp;
        }
      }
    }
    return null;
  }

  /** Reads one register, looping over indexLen words and concatenating. */
  async readRegister(desc) {
    if (this.status !== SessionStatus.AUTHENTICATED) throw new Error('Session not authenticated yet');
    const target = targetDeviceId(desc.target);
    const bytes = [];
    for (let i = 0; i < desc.indexLen; i++) {
      const resp = await this.request(new NbPacket(DeviceId.PC, target, Command.READ, desc.indexStart + i, new Uint8Array([desc.readLen])));
      if (!resp) throw new Error(`Timed out reading ${desc.label} (word ${i + 1}/${desc.indexLen})`);
      bytes.push(...resp.data);
    }
    return desc.decode(new Uint8Array(bytes));
  }

  /** Writes a little-endian 16-bit value to a writable register's first word. */
  async writeRegisterLe16(desc, value) {
    if (!desc.writable) throw new Error(`${desc.label} is not marked writable`);
    if (this.status !== SessionStatus.AUTHENTICATED) throw new Error('Session not authenticated yet');
    const target = targetDeviceId(desc.target);
    const payload = new Uint8Array([value & 0xff, (value >>> 8) & 0xff]);
    const resp = await this.request(new NbPacket(DeviceId.PC, target, Command.WRITE, desc.indexStart, payload));
    if (!resp) throw new Error(`Timed out writing ${desc.label}`);
    if (resp.command !== Command.WRITE_ACK) throw new Error(`Unexpected reply to write: ${resp.command}`);
  }
}

function concatBytes(a, b) {
  const out = new Uint8Array(a.length + b.length);
  out.set(a, 0);
  out.set(b, a.length);
  return out;
}
