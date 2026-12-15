//
// This file is a close port of BobMcGlobus/ha-ninebot's crypto_v2.py (the "Encryption2" cipher
// used by newer Segway-Ninebot vehicles -- Max G3, G2, E-series -- as distinct from [NbCrypto]'s
// older AES-ECB-keystream cipher, which only the older F-/ES-series speak), itself documented by
// the segway-ninebot-ble project (MIT).
//
// ha-ninebot is licensed under the GNU Affero General Public License v3.0 or later -- see
// /LICENSE and /NOTICE.md at the repository root for what that requires if you distribute this
// app.
//
package com.scooterlab.bletoolkit.protocol

import com.scooterlab.bletoolkit.ble.hexToByteArray
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Kotlin port of crypto_v2.py's `NbCryptoV2`: AES-128 in a custom CTR-like mode with CBC-MAC
 * authentication. This is a line-by-line port against the Python original, not an independent
 * reimplementation, for the same reason as [NbCrypto]: this is undocumented/reverse-engineered
 * crypto where small deviations silently produce a garbage keystream rather than a clean error.
 *
 * One instance exists per handshake *attempt* -- see [NinebotSessionV2.preComm], which creates a
 * fresh one per (generation, board) combination it tries, since the generation decides whether
 * non-SN mode uses [FW_DATA] or all zeros as its static keystream input ([gen2]).
 */
class NbCryptoV2(gen2: Boolean = false) {
    companion object {
        // Fixed protocol parameter shared by every device and app version (not a secret, not
        // device-specific). Gen2 devices use it as the static ECB input in non-SN mode; Gen3
        // devices use zeros.
        val FW_DATA: ByteArray = "97CFB802844143DE56002B3B34780A5D".hexToByteArray()
        private val ZEROS16 = ByteArray(16)

        const val SUCCESS = 0
        const val ERR_AUTH = -2
        const val ERR_REPLAY = -3

        private fun aesEcbBlock(key: ByteArray, block: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
            return cipher.doFinal(block)
        }

        /** (bytes + 16 zero bytes)[:16] -- pads with zeros and truncates to exactly 16 bytes. */
        private fun pad16(bytes: ByteArray): ByteArray {
            val out = ByteArray(16)
            System.arraycopy(bytes, 0, out, 0, minOf(16, bytes.size))
            return out
        }

        private fun xor(a: ByteArray, b: ByteArray, size: Int = minOf(a.size, b.size)): ByteArray {
            val out = ByteArray(size)
            for (i in 0 until size) out[i] = (a[i].toInt() xor b[i].toInt()).toByte()
            return out
        }

        /** AES key for a key pair: SHA-1 of both keys, each padded to 16 bytes. [key2] may be
         *  null (Gen3 PRE_COMM, which has no second key material) -- treated as 16 zero bytes,
         *  NOT as key1 padded again. */
        private fun deriveKey(key1: ByteArray, key2: ByteArray?): ByteArray {
            val k1 = pad16(key1)
            val k2 = if (key2 != null && key2.isNotEmpty()) pad16(key2) else ZEROS16
            val digest = MessageDigest.getInstance("SHA-1").digest(k1 + k2)
            return digest.copyOf(16)
        }

        /** 13-byte nonce: counter (big-endian, 4 bytes) + first 8 bytes of (auth padded with
         *  zeros) + 1 zero byte. */
        private fun buildNonce(counter: Int, auth: ByteArray): ByteArray {
            val out = ByteArray(13)
            out[0] = ((counter ushr 24) and 0xFF).toByte()
            out[1] = ((counter ushr 16) and 0xFF).toByte()
            out[2] = ((counter ushr 8) and 0xFF).toByte()
            out[3] = (counter and 0xFF).toByte()
            System.arraycopy(pad16(auth), 0, out, 4, 8)
            out[12] = 0
            return out
        }
    }

    private var aesKey: ByteArray = deriveKey(ByteArray(0), null)
    private var auth: ByteArray = ZEROS16

    // Static ECB input for non-SN mode (used only for PRE_COMM); differs between generations.
    private val ecbInput: ByteArray = if (gen2) FW_DATA else ZEROS16

    private var counter = 0
    private var snMode = false
    private var lastRxCounter = -1

    /** Set the key pair for the current handshake phase. [key2] may be null. */
    fun setKey(key1: ByteArray, key2: ByteArray?) {
        aesKey = deriveKey(key1, key2)
    }

    fun setAuth(auth: ByteArray) {
        this.auth = auth
    }

    /** Go back to non-SN mode (counter 0), used for PRE_COMM. */
    fun resetSn() {
        counter = 0
        snMode = false
        lastRxCounter = -1
    }

    /** Enable SN mode; the first encrypted frame will use counter 2. */
    fun startSn() {
        counter = 1
        snMode = true
    }

    /** Encrypt a plaintext frame (the sync/length header stays unencrypted). */
    fun encrypt(plaintext: ByteArray): ByteArray {
        if (!snMode) return encryptNonSn(plaintext)

        counter += 1
        val counterNow = counter
        val nonce = buildNonce(counterNow, auth)
        val payload = plaintext.copyOfRange(3, plaintext.size)

        val rawTag = cbcMac(plaintext, nonce)

        val ciphertext = ByteArray(payload.size)
        var index = 1
        var offset = 0
        while (offset < payload.size) {
            val end = minOf(offset + 16, payload.size)
            val block = payload.copyOfRange(offset, end)
            val keystream = aesEcbBlock(aesKey, byteArrayOf(0x01) + nonce + byteArrayOf(0x00, (index and 0xFF).toByte()))
            System.arraycopy(xor(block, keystream, block.size), 0, ciphertext, offset, block.size)
            offset += 16
            index += 1
        }

        val a0 = aesEcbBlock(aesKey, byteArrayOf(0x01) + nonce + byteArrayOf(0x00, 0x00))
        val encTag = xor(rawTag, a0, 4)
        val counterBytes = byteArrayOf(((counterNow ushr 8) and 0xFF).toByte(), (counterNow and 0xFF).toByte())

        return plaintext.copyOfRange(0, 3) + ciphertext + encTag + counterBytes
    }

    private fun encryptNonSn(plaintext: ByteArray): ByteArray {
        val payload = plaintext.copyOfRange(3, plaintext.size)
        var sum = 0
        for (b in payload) sum += (b.toInt() and 0xFF)
        val checksum = sum.inv() and 0xFFFF
        val keystream = aesEcbBlock(aesKey, ecbInput)

        val ciphertext = ByteArray(payload.size)
        var offset = 0
        while (offset < payload.size) {
            val end = minOf(offset + 16, payload.size)
            val block = payload.copyOfRange(offset, end)
            System.arraycopy(xor(block, keystream, block.size), 0, ciphertext, offset, block.size)
            offset += 16
        }

        val trailer = byteArrayOf(
            0x00, 0x00,
            (checksum and 0xFF).toByte(), ((checksum ushr 8) and 0xFF).toByte(),
            0x00, 0x00,
        )
        return plaintext.copyOfRange(0, 3) + ciphertext + trailer
    }

    /** Decrypt a received frame. Returns plaintext to one of [SUCCESS]/[ERR_AUTH]/[ERR_REPLAY]. */
    fun decrypt(data: ByteArray): Pair<ByteArray, Int> {
        if (data.size < 9) return ByteArray(0) to ERR_AUTH

        val header = data.copyOfRange(0, 3)
        val counterRecv = ((data[data.size - 2].toInt() and 0xFF) shl 8) or (data[data.size - 1].toInt() and 0xFF)
        val receivedTag = data.copyOfRange(data.size - 6, data.size - 2)
        val payload = data.copyOfRange(3, data.size - 6)

        if (counterRecv == 0) {
            // Non-SN reply (PRE_COMM). The trailing 4 "tag" bytes here are actually [0x00,
            // 0x00, checksum_lo, checksum_hi] -- the reference implementation does not verify
            // this checksum on decrypt, so neither do we.
            val keystream = aesEcbBlock(aesKey, ecbInput)
            val plain = ByteArray(payload.size)
            var offset = 0
            while (offset < payload.size) {
                val end = minOf(offset + 16, payload.size)
                val block = payload.copyOfRange(offset, end)
                System.arraycopy(xor(block, keystream, block.size), 0, plain, offset, block.size)
                offset += 16
            }
            return (header + plain) to SUCCESS
        }

        if (counterRecv <= lastRxCounter) return ByteArray(0) to ERR_REPLAY

        val nonce = buildNonce(counterRecv, auth)
        val plain = ByteArray(payload.size)
        var index = 1
        var offset = 0
        while (offset < payload.size) {
            val end = minOf(offset + 16, payload.size)
            val block = payload.copyOfRange(offset, end)
            val keystream = aesEcbBlock(aesKey, byteArrayOf(0x01) + nonce + byteArrayOf(0x00, (index and 0xFF).toByte()))
            System.arraycopy(xor(block, keystream, block.size), 0, plain, offset, block.size)
            offset += 16
            index += 1
        }

        val plaintext = header + plain
        val a0 = aesEcbBlock(aesKey, byteArrayOf(0x01) + nonce + byteArrayOf(0x00, 0x00))
        val expected = xor(receivedTag, a0, 4)
        val actual = cbcMac(plaintext, nonce)
        if (!actual.contentEquals(expected)) return ByteArray(0) to ERR_AUTH

        lastRxCounter = counterRecv
        return plaintext to SUCCESS
    }

    private fun cbcMac(plaintext: ByteArray, nonce: ByteArray): ByteArray {
        val payload = plaintext.copyOfRange(3, plaintext.size)
        val b0 = byteArrayOf(0x59) + nonce + byteArrayOf(0x00, (payload.size and 0xFF).toByte())
        var x = aesEcbBlock(aesKey, b0)
        val headerBlock = plaintext.copyOfRange(0, 3) + ByteArray(13)
        x = aesEcbBlock(aesKey, xor(x, headerBlock, 16))
        var offset = 0
        while (offset < payload.size) {
            val end = minOf(offset + 16, payload.size)
            val chunk = pad16(payload.copyOfRange(offset, end))
            x = aesEcbBlock(aesKey, xor(x, chunk, 16))
            offset += 16
        }
        return x.copyOfRange(0, 4)
    }
}
