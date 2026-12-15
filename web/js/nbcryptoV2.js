// Port of BobMcGlobus/ha-ninebot's crypto_v2.py -- the "Encryption2" cipher used by newer
// Segway-Ninebot vehicles (Max G3, G2, E-series), as distinct from the older AES-ECB-keystream
// cipher in nbcrypto.js that only the older F-/ES-series speak. AGPL-3.0; see this repo's
// NOTICE.md for full provenance. AES-128 in a custom CTR-like mode with CBC-MAC
// authentication, documented by the segway-ninebot-ble project (MIT). Ported close to
// line-for-line against crypto_v2.py so the two stay easy to diff; every AES call here is async
// (see aes.js for why -- SubtleCrypto has no synchronous API).
import { aesEcbEncryptBlock, sha1 } from './aes.js';

export const FW_DATA = hexToBytes('97CFB802844143DE56002B3B34780A5D');
const ZEROS16 = new Uint8Array(16);

export const SUCCESS = 0;
export const ERR_AUTH = -2;
export const ERR_REPLAY = -3;

function hexToBytes(hexStr) {
  const out = new Uint8Array(hexStr.length / 2);
  for (let i = 0; i < out.length; i++) out[i] = parseInt(hexStr.substr(i * 2, 2), 16);
  return out;
}

/** (bytes + 16 zero bytes)[:16] -- pads with zeros and truncates to exactly 16 bytes. */
function pad16(bytes) {
  const out = new Uint8Array(16);
  out.set(bytes.subarray(0, Math.min(16, bytes.length)));
  return out;
}

function xor(a, b, len = Math.min(a.length, b.length)) {
  const out = new Uint8Array(len);
  for (let i = 0; i < len; i++) out[i] = a[i] ^ b[i];
  return out;
}

function concat(...parts) {
  const len = parts.reduce((n, p) => n + p.length, 0);
  const out = new Uint8Array(len);
  let offset = 0;
  for (const p of parts) { out.set(p, offset); offset += p.length; }
  return out;
}

function bytesEqual(a, b) {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) if (a[i] !== b[i]) return false;
  return true;
}

/** AES key for a key pair: SHA-1 of both keys, each padded to 16 bytes. key2 may be null
 *  (Gen3 PRE_COMM, which has no second key material), in which case it is treated as 16
 *  zero bytes -- NOT as key1 padded again. */
async function deriveKey(key1, key2) {
  const k1 = pad16(key1);
  const k2 = key2 && key2.length ? pad16(key2) : ZEROS16;
  const digest = await sha1(concat(k1, k2));
  return digest.slice(0, 16);
}

/** 13-byte nonce: counter (big-endian, 4 bytes) + first 8 bytes of (auth padded with
 *  zeros) + 1 zero byte. */
function buildNonce(counter, auth) {
  const out = new Uint8Array(13);
  out[0] = (counter >>> 24) & 0xff;
  out[1] = (counter >>> 16) & 0xff;
  out[2] = (counter >>> 8) & 0xff;
  out[3] = counter & 0xff;
  out.set(pad16(auth).subarray(0, 8), 4);
  out[12] = 0;
  return out;
}

/** Encryption2 session state: keys, auth parameter and packet counters. One instance per
 *  handshake attempt (see ninebotSessionV2.js's generation/board sweep in preComm()). */
export class NbCryptoV2 {
  constructor(gen2 = false) {
    this._aesKey = ZEROS16;
    this.auth = ZEROS16;
    // Static ECB input for non-SN mode (used only for PRE_COMM); differs between generations.
    this.ecbInput = gen2 ? FW_DATA : ZEROS16;
    this.counter = 0;
    this.snMode = false;
    this.lastRxCounter = -1;
  }

  /** Set the key pair for the current handshake phase. key2 may be null. */
  async setKey(key1, key2) {
    this._aesKey = await deriveKey(key1, key2);
  }

  setAuth(auth) {
    this.auth = auth;
  }

  /** Go back to non-SN mode (counter 0), used for PRE_COMM. */
  resetSn() {
    this.counter = 0;
    this.snMode = false;
    this.lastRxCounter = -1;
  }

  /** Enable SN mode; the first encrypted frame will use counter 2. */
  startSn() {
    this.counter = 1;
    this.snMode = true;
  }

  /** Encrypt a plaintext frame (the sync/length header stays unencrypted). */
  async encrypt(plaintext) {
    if (!this.snMode) return this._encryptNonSn(plaintext);

    this.counter += 1;
    const counter = this.counter;
    const nonce = buildNonce(counter, this.auth);
    const payload = plaintext.subarray(3);

    const rawTag = await this._cbcMac(plaintext, nonce);

    const ciphertext = new Uint8Array(payload.length);
    for (let offset = 0, index = 1; offset < payload.length; offset += 16, index++) {
      const block = payload.subarray(offset, offset + 16);
      const keystream = await aesEcbEncryptBlock(
        this._aesKey,
        concat(new Uint8Array([0x01]), nonce, new Uint8Array([0x00, index & 0xff])),
      );
      ciphertext.set(xor(block, keystream, block.length), offset);
    }

    const a0 = await aesEcbEncryptBlock(
      this._aesKey,
      concat(new Uint8Array([0x01]), nonce, new Uint8Array([0x00, 0x00])),
    );
    const encTag = xor(rawTag, a0.subarray(0, 4), 4);

    return concat(
      plaintext.subarray(0, 3),
      ciphertext,
      encTag,
      new Uint8Array([(counter >>> 8) & 0xff, counter & 0xff]),
    );
  }

  async _encryptNonSn(plaintext) {
    const payload = plaintext.subarray(3);
    let sum = 0;
    for (const b of payload) sum += b & 0xff;
    const checksum = (~sum) & 0xffff;
    const keystream = await aesEcbEncryptBlock(this._aesKey, this.ecbInput);

    const ciphertext = new Uint8Array(payload.length);
    for (let offset = 0; offset < payload.length; offset += 16) {
      const block = payload.subarray(offset, offset + 16);
      ciphertext.set(xor(block, keystream, block.length), offset);
    }

    return concat(
      plaintext.subarray(0, 3),
      ciphertext,
      new Uint8Array([0x00, 0x00, checksum & 0xff, (checksum >>> 8) & 0xff, 0x00, 0x00]),
    );
  }

  /** Decrypt a received frame. Returns { plaintext, status }. */
  async decrypt(data) {
    if (data.length < 9) return { plaintext: new Uint8Array(0), status: ERR_AUTH };

    const header = data.subarray(0, 3);
    const counter = ((data[data.length - 2] & 0xff) << 8) | (data[data.length - 1] & 0xff);
    const receivedTag = data.subarray(data.length - 6, data.length - 2);
    const payload = data.subarray(3, data.length - 6);

    if (counter === 0) {
      // Non-SN reply (PRE_COMM). The trailing 4 "tag" bytes here are actually [0x00, 0x00,
      // checksum_lo, checksum_hi] -- the reference implementation does not verify this
      // checksum on decrypt, so neither do we.
      const keystream = await aesEcbEncryptBlock(this._aesKey, this.ecbInput);
      const plain = new Uint8Array(payload.length);
      for (let offset = 0; offset < payload.length; offset += 16) {
        const block = payload.subarray(offset, offset + 16);
        plain.set(xor(block, keystream, block.length), offset);
      }
      return { plaintext: concat(header, plain), status: SUCCESS };
    }

    if (counter <= this.lastRxCounter) return { plaintext: new Uint8Array(0), status: ERR_REPLAY };

    const nonce = buildNonce(counter, this.auth);
    const plain = new Uint8Array(payload.length);
    for (let offset = 0, index = 1; offset < payload.length; offset += 16, index++) {
      const block = payload.subarray(offset, offset + 16);
      const keystream = await aesEcbEncryptBlock(
        this._aesKey,
        concat(new Uint8Array([0x01]), nonce, new Uint8Array([0x00, index & 0xff])),
      );
      plain.set(xor(block, keystream, block.length), offset);
    }

    const plaintext = concat(header, plain);

    const a0 = await aesEcbEncryptBlock(
      this._aesKey,
      concat(new Uint8Array([0x01]), nonce, new Uint8Array([0x00, 0x00])),
    );
    const expected = xor(receivedTag, a0.subarray(0, 4), 4);
    const actual = await this._cbcMac(plaintext, nonce);
    if (!bytesEqual(actual, expected)) return { plaintext: new Uint8Array(0), status: ERR_AUTH };

    this.lastRxCounter = counter;
    return { plaintext, status: SUCCESS };
  }

  async _cbcMac(plaintext, nonce) {
    const payload = plaintext.subarray(3);
    const b0 = concat(new Uint8Array([0x59]), nonce, new Uint8Array([0x00, payload.length & 0xff]));
    let x = await aesEcbEncryptBlock(this._aesKey, b0);
    const headerBlock = concat(plaintext.subarray(0, 3), new Uint8Array(13));
    x = await aesEcbEncryptBlock(this._aesKey, xor(x, headerBlock, 16));
    for (let offset = 0; offset < payload.length; offset += 16) {
      const chunk = pad16(payload.subarray(offset, offset + 16));
      x = await aesEcbEncryptBlock(this._aesKey, xor(x, chunk, 16));
    }
    return x.subarray(0, 4);
  }
}
