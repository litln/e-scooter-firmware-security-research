// Web Bluetooth wrapper, playing the same role as GattClient.kt + BleScanner.kt on Android --
// but Web Bluetooth is a meaningfully more restricted platform than Android's native BLE API,
// in ways worth being upfront about rather than papering over:
//
// 1. No continuous background scan with a results list. `navigator.bluetooth.requestDevice()`
//    pops the BROWSER'S OWN native device chooser; we never see the raw advertisement list the
//    way the Android app's Scan tab does. The user picks a device in that native UI, we get a
//    BluetoothDevice handle back.
// 2. A device only exposes the GATT services you declared in `optionalServices` (or `filters`)
//    at requestDevice() time -- anything else is invisible to JS even though it's really on
//    the device, as a deliberate Chrome privacy restriction. See DEFAULT_OPTIONAL_SERVICES
//    below; the UI lets you add more UUIDs before connecting.
// 3. No raw ATT status codes. A rejected read/write throws a DOMException with a `name` like
//    "NetworkError" or "NotSupportedError" and a free-text `message` -- there is no
//    GATT_INSUFFICIENT_AUTHENTICATION-style numeric code exposed to the page. We surface
//    whatever the browser gives us; it's a weaker signal than the Android app's Inspector tab.

export const DEFAULT_OPTIONAL_SERVICES = [
  'generic_access',
  'generic_attribute',
  'device_information',
  'battery_service',
  '6e400001-b5a3-f393-e0a9-e50e24dcca9e', // Nordic UART Service (legacy Ninebot/Xiaomi BLE-UART)
  '6e400001-0000-0000-006e-696e65626f74', // Ninebot custom service (Encryption2 -- Max G3 and similar)
];

export class BleLog {
  constructor() {
    this.entries = [];
    this.listeners = [];
  }

  emit(direction, message, bytes = null) {
    const entry = { timestamp: Date.now(), direction, message, bytes };
    this.entries.push(entry);
    if (this.entries.length > 1000) this.entries.shift();
    this.listeners.forEach((fn) => fn(entry));
  }

  onEntry(fn) {
    this.listeners.push(fn);
    return () => { this.listeners = this.listeners.filter((f) => f !== fn); };
  }
}

export class BleDevice {
  constructor(log = new BleLog()) {
    this.device = null;
    this.server = null;
    this.services = []; // [{ service, characteristics: [...] }]
    this.log = log;
  }

  static get isSupported() {
    return typeof navigator !== 'undefined' && !!navigator.bluetooth;
  }

  /** Opens the browser's native device picker. extraServiceUuids are appended to
   *  DEFAULT_OPTIONAL_SERVICES so the user can reach services this app doesn't know about. */
  async requestDevice(extraServiceUuids = []) {
    const optionalServices = [...DEFAULT_OPTIONAL_SERVICES, ...extraServiceUuids];
    this.device = await navigator.bluetooth.requestDevice({ acceptAllDevices: true, optionalServices });
    this.device.addEventListener('gattserverdisconnected', () => {
      this.log.emit('info', 'Disconnected');
      this.server = null;
    });
    return this.device;
  }

  async connect() {
    if (!this.device) throw new Error('No device selected -- call requestDevice() first');
    this.log.emit('info', `Connecting to ${this.device.name || this.device.id}...`);
    this.server = await this.device.gatt.connect();
    this.log.emit('info', 'Connected, discovering services...');
    await this.discoverAll();
    this.log.emit('info', `Service discovery complete: ${this.services.length} service(s) visible (only ones requested via optionalServices can be -- see bleDevice.js header).`);
    return this.server;
  }

  async discoverAll() {
    const services = await this.server.getPrimaryServices();
    this.services = [];
    for (const service of services) {
      const characteristics = await service.getCharacteristics();
      this.services.push({ service, characteristics });
    }
    return this.services;
  }

  findCharacteristic(serviceUuid, characteristicUuid) {
    const entry = this.services.find((s) => s.service.uuid === serviceUuid);
    if (!entry) return null;
    return entry.characteristics.find((c) => c.uuid === characteristicUuid) ?? null;
  }

  async readCharacteristic(characteristic) {
    this.log.emit('tx', `READ request ${characteristic.uuid}`);
    try {
      const value = await characteristic.readValue();
      const bytes = new Uint8Array(value.buffer);
      this.log.emit('rx', `READ ${characteristic.uuid} -> ok`, bytes);
      return { ok: true, value: bytes };
    } catch (err) {
      this.log.emit('error', `READ ${characteristic.uuid} -> ${describeError(err)}`);
      return { ok: false, error: err };
    }
  }

  async writeCharacteristic(characteristic, bytes) {
    this.log.emit('tx', `WRITE ${characteristic.uuid}`, bytes);
    try {
      if (characteristic.properties.writeWithoutResponse) {
        await characteristic.writeValueWithoutResponse(bytes);
      } else {
        await characteristic.writeValueWithResponse(bytes);
      }
      this.log.emit('info', `WRITE ${characteristic.uuid} ack -> ok`);
      return { ok: true };
    } catch (err) {
      this.log.emit('error', `WRITE ${characteristic.uuid} -> ${describeError(err)}`);
      return { ok: false, error: err };
    }
  }

  async setNotificationsEnabled(characteristic, enabled, onValue) {
    try {
      if (enabled) {
        await characteristic.startNotifications();
        characteristic._handler = (event) => {
          const bytes = new Uint8Array(event.target.value.buffer);
          this.log.emit('rx', `NOTIFY ${characteristic.uuid}`, bytes);
          onValue?.(bytes);
        };
        characteristic.addEventListener('characteristicvaluechanged', characteristic._handler);
      } else {
        await characteristic.stopNotifications();
        if (characteristic._handler) {
          characteristic.removeEventListener('characteristicvaluechanged', characteristic._handler);
        }
      }
      this.log.emit('info', `${enabled ? 'Subscribed to' : 'Unsubscribed from'} ${characteristic.uuid}`);
      return { ok: true };
    } catch (err) {
      this.log.emit('error', `${enabled ? 'SUBSCRIBE' : 'UNSUBSCRIBE'} ${characteristic.uuid} -> ${describeError(err)}`);
      return { ok: false, error: err };
    }
  }

  disconnect() {
    this.device?.gatt?.disconnect();
  }
}

function describeError(err) {
  const name = err?.name ?? 'Error';
  const message = err?.message ?? String(err);
  const authHint = /auth|encrypt|insufficient/i.test(message) ? ' [looks auth/encryption-related]' : '';
  return `${name}: ${message}${authHint}`;
}

export function propertySummary(properties) {
  const flags = [];
  if (properties.read) flags.push('READ');
  if (properties.write) flags.push('WRITE');
  if (properties.writeWithoutResponse) flags.push('WRITE_NO_RESPONSE');
  if (properties.notify) flags.push('NOTIFY');
  if (properties.indicate) flags.push('INDICATE');
  return flags.length ? flags.join(', ') : '(none)';
}
