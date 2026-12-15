// Single-block AES-128-ECB-encrypt and SHA-1, built on the browser's native SubtleCrypto
// instead of a hand-rolled AES implementation.
//
// SubtleCrypto deliberately does not expose raw ECB mode (it's considered unsafe to offer
// directly). The Ninebot/Xiaomi cipher (see nbcrypto.js) needs exactly one primitive though:
// "encrypt this one 16-byte block under this key, no chaining, no padding" -- which is also
// *exactly* what AES-CTR's internal keystream generator does for its first block. Per NIST
// SP800-38A: keystream_i = CIPHER_ENCRYPT(key, counter_i); ciphertext_i = plaintext_i XOR
// keystream_i. Feed AES-CTR a single all-zero 16-byte plaintext block with our desired value as
// the initial counter, and the "ciphertext" it returns IS keystream_0, i.e. exactly
// AES_ECB_encrypt(key, ourBlock) -- the XOR with zero is a no-op. Verified against the
// FIPS-197 Appendix B test vector before relying on this.
export async function aesEcbEncryptBlock(keyBytes, blockBytes) {
  const cryptoKey = await crypto.subtle.importKey('raw', keyBytes, { name: 'AES-CTR' }, false, ['encrypt']);
  const zeroPlaintext = new Uint8Array(16);
  const ciphertext = await crypto.subtle.encrypt(
    { name: 'AES-CTR', counter: blockBytes, length: 128 },
    cryptoKey,
    zeroPlaintext,
  );
  return new Uint8Array(ciphertext);
}

export async function sha1(data) {
  const digest = await crypto.subtle.digest('SHA-1', data);
  return new Uint8Array(digest);
}
