// Port of NinebotPacket.kt. See that file for the ownbee/ninebot-ble provenance (MIT).
export const MAGIC = new Uint8Array([0x5a, 0xa5]);

export const DeviceId = {
  ES_CONTROL: 0x20,
  ES_BLE: 0x21,
  ES_BATT: 0x22,
  PC: 0x3d,
  PHONE: 0x3e,
};

export const Command = {
  READ: 0x01,
  WRITE: 0x02,
  WRITE_ACK_NO_REPLY: 0x03,
  READ_ACK: 0x04,
  WRITE_ACK: 0x05,
  INIT: 0x5b,
  PING: 0x5c,
  PAIR: 0x5d,
};

export class NbPacket {
  constructor(source, target, command, dataIndex, data = new Uint8Array(0)) {
    this.source = source;
    this.target = target;
    this.command = command;
    this.dataIndex = dataIndex;
    this.data = data;
  }

  /** Plaintext frame bytes, before NbCrypto.encrypt. */
  pack() {
    const out = new Uint8Array(7 + this.data.length);
    out[0] = MAGIC[0];
    out[1] = MAGIC[1];
    out[2] = this.data.length & 0xff;
    out[3] = this.source & 0xff;
    out[4] = this.target & 0xff;
    out[5] = this.command & 0xff;
    out[6] = this.dataIndex & 0xff;
    out.set(this.data, 7);
    return out;
  }

  /** Parses the plaintext frame bytes produced by NbCrypto.decrypt. Null if malformed. */
  static unpack(bytes) {
    if (bytes.length < 7) return null;
    if (bytes[0] !== MAGIC[0] || bytes[1] !== MAGIC[1]) return null;
    const segLen = bytes[2] & 0xff;
    if (bytes.length < 7 + segLen) return null;
    const source = bytes[3] & 0xff;
    const target = bytes[4] & 0xff;
    const command = bytes[5] & 0xff;
    const dataIndex = bytes[6] & 0xff;
    const data = bytes.slice(7, 7 + segLen);
    return new NbPacket(source, target, command, dataIndex, data);
  }
}
