// Port of NinebotRegisters.kt -- same curated subset of ownbee/ninebot-ble's register.py, same
// offsets, copied not re-derived. See that file's doc comment for why it's a subset.
import { DeviceId } from './ninebotPacket.js';

export const RegisterTarget = { CONTROL: 'CONTROL', BATTERY: 'BATTERY' };

function le16(data) {
  return ((data[1] & 0xff) << 8) | (data[0] & 0xff);
}

function signedLe16(data) {
  const v = le16(data);
  return v >= 0x8000 ? v - 0x10000 : v;
}

function bitSet(data, bit) {
  return (le16(data) & (1 << bit)) !== 0;
}

function versionString(data) {
  const v = le16(data);
  return `${v >>> 8}.${(v >>> 4) & 0xf}.${v & 0xf}`;
}

function reg(id, label, target, indexStart, indexLen, readLen, decode, writable = false) {
  return { id, label, target, indexStart, indexLen, readLen, decode, writable };
}

export const SERIAL_NUMBER = reg('ctrl_sn', 'Serial number', RegisterTarget.CONTROL, 0x10, 7, 2, (b) => new TextDecoder('ascii').decode(b));
export const FIRMWARE_VERSION = reg('ctrl_fw', 'Controller firmware', RegisterTarget.CONTROL, 0x1a, 1, 2, versionString);
export const ERROR_CODE = reg('ctrl_err', 'Error code', RegisterTarget.CONTROL, 0x1b, 1, 2, (b) => String(le16(b)));
export const SPEED_LIMITED = reg('ctrl_speed_limited', 'Speed limited', RegisterTarget.CONTROL, 0x1d, 1, 2, (b) => String(bitSet(b, 0)));
export const LOCKED = reg('ctrl_locked', 'Scooter locked', RegisterTarget.CONTROL, 0x1d, 1, 2, (b) => String(bitSet(b, 1)));
export const ACTIVATED = reg('ctrl_activated', 'Scooter activated', RegisterTarget.CONTROL, 0x1d, 1, 2, (b) => String(bitSet(b, 11)));
export const BLE_FIRMWARE_VERSION = reg('ctrl_ble_fw', 'BLE module firmware', RegisterTarget.CONTROL, 0x68, 1, 2, versionString);
export const SPEED_LIMIT_VALUE = reg('ctrl_speed_limit_value', 'Speed limit (limited mode, km/h)', RegisterTarget.CONTROL, 0x74, 1, 2, (b) => String(signedLe16(b) / 10), true);
export const WORK_MODE = reg('ctrl_work_mode', 'Operating mode (0=normal,1=eco,2=sport)', RegisterTarget.CONTROL, 0x75, 1, 2, (b) => String(le16(b)), true);
export const TAIL_LIGHT = reg('ctrl_tail_light', 'Tail light', RegisterTarget.CONTROL, 0x7d, 1, 2, (b) => String(le16(b)), true);

export const BATTERY_SERIAL = reg('batt_sn', 'Battery serial', RegisterTarget.BATTERY, 0x10, 7, 2, (b) => Array.from(b).map((x) => x.toString(16).padStart(2, '0').toUpperCase()).join(''));
export const BATTERY_PERCENT = reg('batt_pct', 'Battery charge', RegisterTarget.BATTERY, 0x32, 1, 2, (b) => `${le16(b)}%`);
export const BATTERY_VOLTAGE = reg('batt_voltage', 'Battery voltage', RegisterTarget.BATTERY, 0x34, 1, 2, (b) => `${le16(b) / 100} V`);
export const BATTERY_HEALTH = reg('batt_health', 'Battery health', RegisterTarget.BATTERY, 0x3b, 1, 2, (b) => `${le16(b)}%`);

export const DASHBOARD = [
  SERIAL_NUMBER, FIRMWARE_VERSION, BLE_FIRMWARE_VERSION, ERROR_CODE,
  LOCKED, ACTIVATED, SPEED_LIMITED, SPEED_LIMIT_VALUE, WORK_MODE, TAIL_LIGHT,
  BATTERY_SERIAL, BATTERY_PERCENT, BATTERY_VOLTAGE, BATTERY_HEALTH,
];

export function targetDeviceId(target) {
  return target === RegisterTarget.CONTROL ? DeviceId.ES_CONTROL : DeviceId.ES_BATT;
}
