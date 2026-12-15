// Port of app/src/main/java/com/scooterlab/bletoolkit/protocol/NbCrypto.kt (which is itself a
// port of dnandha/miauth's Python/Java). See that file's doc comment and this repo's NOTICE.md
// for full provenance and the AGPL-3.0 implication. This file mirrors it near line-for-line so
// the two stay easy to diff against each other; the only structural difference is that every
// AES call here is async (see aes.js for why).
import { aesEcbEncryptBlock, sha1 } from './aes.js';

const FW_DATA = hexToBytes('97CFB802844143DE56002B3B34780A5D');

export function hexToBytes(hex) {
  const clean = hex.replace(/[^0-9A-Fa-f]/g, '');
  const out = new Uint8Array(clean.length / 2);
  for (let i = 0; i < out.length; i++) out[i] = parseInt(clean.substr(i * 2, 2), 16);
  return out;
}

export function bytesToHex(bytes) {
  return Array.from(bytes).map((b) => b.toString(16).padStart(2, '0').toUpperCase()).join(' ');
}

function xor(a, b, size) {
  const out = new Uint8Array(size);
  for (let i = 0; i < size; i++) out[i] = a[i] ^ b[i];
  return out;
}

// Mirrors Kotlin's `aesEcbEncrypt(data, key)` parameter order exactly (data/block first, key
// second) so call sites below can be diffed 1:1 against NbCrypto.kt.
function aesEcb(dataBlock, key) {
  return aesEcbEncryptBlock(key, dataBlock);
}

async function calcSha1Key(b1, b2) {
  const data = new Uint8Array(32);
  data.set(b1.subarray(0, 16), 0);
  data.set(b2.subarray(0, 16), 16);
  const digest = await sha1(data);
  return digest.slice(0, 16);
}

/** See NbCrypto.kt's cryptoNext doc comment -- keystream-XOR core, reused single block ("first"
 *  leg) vs. per-block-incrementing counter ("next" leg, once aesData is supplied). Mutates
 *  aesData[15] in place when supplied, same as the reference. */
async function cryptoNext(inpData, shaKey, aesData = null) {
  const result = new Uint8Array(inpData.length);
  let byteIdx = 0;
  let remaining = inpData.length;
  while (remaining > 0) {
    const tmpLen = Math.min(remaining, 16);
    const xorData1 = new Uint8Array(16);
    xorData1.set(inpData.subarray(byteIdx, byteIdx + tmpLen));

    let xorData2;
    if (aesData === null) {
      xorData2 = await aesEcb(FW_DATA, shaKey);
    } else {
      aesData[15] = (aesData[15] + 1) & 0xFF;
      xorData2 = await aesEcb(aesData, shaKey);
    }

    const block = xor(xorData1, xorData2, 16);
    result.set(block.subarray(0, tmpLen), byteIdx);
    remaining -= tmpLen;
    byteIdx += tmpLen;
  }
  return result;
}

function crc16(arr) {
  let sum = 0;
  for (const b of arr) sum += b & 0xff;
  const inv = ~sum & 0xffff;
  return new Uint8Array([inv & 0xff, (inv >> 8) & 0xff]);
}

/** CBC-MAC-style tag over the *original, unencrypted* packet bytes. See NbCrypto.kt's doc
 *  comment for why aesData is mutated both by cryptoNext (before this is called) and again
 *  inside this function. */
async function crcNext(data, shaKey = null, aesData = null) {
  if (shaKey === null || aesData === null) return crc16(data);

  let xorData2 = await aesEcb(aesData, shaKey);

  let xorData1 = new Uint8Array(16);
  xorData1.set(data.subarray(0, Math.min(3, data.length)));
  xorData2 = await aesEcb(xor(xorData1, xorData2, 16), shaKey);

  let remaining = data.length - 3;
  let byteIdx = 3;
  while (remaining > 0) {
    const tmpLen = Math.min(remaining, 16);
    xorData1 = new Uint8Array(16);
    xorData1.set(data.subarray(byteIdx, byteIdx + tmpLen));
    xorData2 = await aesEcb(xor(xorData1, xorData2, 16), shaKey);
    remaining -= tmpLen;
    byteIdx += tmpLen;
  }

  aesData[0] = 1;
  aesData[15] = 0;
  const finalBlock = await aesEcb(aesData, shaKey);
  const tag4 = new Uint8Array(16);
  tag4.set(finalBlock.subarray(0, 4));
  return xor(tag4, xorData2, 4);
}

export class NbCrypto {
  constructor() {
    this.name = new Uint8Array(0);
    this.shaKey = new Uint8Array(16);
    this.bleData = null;
    this.appData = null;
    this.it = 0;
  }

  async setName(nameBytes) {
    this.name = nameBytes;
    this.shaKey = await calcSha1Key(nameBytes, FW_DATA);
  }

  async setBleData(bleData) {
    this.bleData = bleData.slice(0, 16);
    this.shaKey = await calcSha1Key(this.name, this.bleData);
  }

  async setAppData(appData) {
    this.appData = appData.slice(0, 16);
    this.shaKey = await calcSha1Key(this.appData, this.bleData);
  }

  genAesData() {
    const aesData = new Uint8Array(16);
    aesData[0] = 1;
    aesData[1] = (this.it >>> 24) & 0xff;
    aesData[2] = (this.it >>> 16) & 0xff;
    aesData[3] = (this.it >>> 8) & 0xff;
    aesData[4] = this.it & 0xff;
    const ble = this.bleData ?? new Uint8Array(16);
    aesData.set(ble.subarray(0, 8), 5);
    aesData[15] = 0;
    return aesData;
  }

  /** Encrypts one full, unencrypted NbPacket.pack() frame into its wire form. */
  async encrypt(data) {
    const plLen = data.length - 3;
    const pl = data.subarray(3, 3 + plLen);

    if (this.it === 0 || this.bleData === null) {
      const crc = await crcNext(pl);
      const enc = await cryptoNext(pl, this.shaKey);
      const result = new Uint8Array(plLen + 9);
      result.set(data.subarray(0, 3), 0);
      result.set(enc, 3);
      result[plLen + 5] = crc[0];
      result[plLen + 6] = crc[1];
      return result;
    }

    this.it += 1;
    const aesData = this.genAesData();
    const enc = await cryptoNext(pl, this.shaKey, aesData);

    aesData[0] = 0x59;
    aesData[15] = plLen & 0xff;
    const crc = await crcNext(data, this.shaKey, aesData);

    const result = new Uint8Array(plLen + 9);
    result.set(data.subarray(0, 3), 0);
    result.set(enc, 3);
    result[plLen + 3] = crc[0];
    result[plLen + 4] = crc[1];
    result[plLen + 5] = crc[2];
    result[plLen + 6] = crc[3];
    result[plLen + 7] = (this.it >> 8) & 0xff;
    result[plLen + 8] = this.it & 0xff;
    return result;
  }

  /** Decrypts one reassembled wire frame; also updates `it` from the trailing 2 bytes. */
  async decrypt(data) {
    const plLen = data.length - 9;
    const pl = data.subarray(3, 3 + plLen);

    this.it = ((data[data.length - 2] & 0xff) << 8) | (data[data.length - 1] & 0xff);

    const dec = this.it === 0 || this.bleData === null
      ? await cryptoNext(pl, this.shaKey)
      : await cryptoNext(pl, this.shaKey, this.genAesData());

    const result = new Uint8Array(data.length - 6);
    result.set(data.subarray(0, 3), 0);
    result.set(dec, 3);
    return result;
  }
}
