//
// This file is a close port of dnandha/miauth (lib/python/miauth/nb/nbcrypto.py and
// lib/java/nbauth/Crypto.java), https://github.com/dnandha/miauth, Copyright (C) Daljeet
// Nandha, which is itself based on https://github.com/scooterhacking/NinebotCrypto.
//
// Licensed under the GNU Affero General Public License v3.0 or later -- see /LICENSE and
// /NOTICE.md at the repository root for what that requires if you distribute this app.
//
package com.scooterlab.bletoolkit.protocol

import com.scooterlab.bletoolkit.ble.hexToByteArray
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Kotlin port of the Ninebot/Xiaomi BLE-UART session cipher reverse-engineered by the
 * scooterhacking/NinebotCrypto project, via dnandha/miauth's Python (`miauth.nb.nbcrypto`)
 * and Java (`nbauth.Crypto`) ports -- this is a line-by-line transliteration of the Python
 * version (`lib/python/miauth/nb/nbcrypto.py`), not an independent reimplementation, because
 * this scheme is undocumented/reverse-engineered and small deviations silently produce a
 * garbage keystream rather than a clean error.
 *
 * It is NOT a standard, reviewed cipher: it's a bespoke CBC/CTR-like construction built out of
 * raw AES-ECB single-block encryptions used as a keystream generator, plus a CBC-MAC-style
 * checksum used in place of a real MAC. Treat it as "this is what the real app and firmware
 * happen to do", not as an example of how to design BLE session crypto.
 *
 * One session cipher instance exists per connection and is stateful: [it] (the device's
 * reported message counter) and the active key change together as the handshake in
 * [NinebotSession] progresses through set_name -> set_ble_data -> set_app_data.
 */
class NbCrypto {
    companion object {
        // Fixed "firmware data" constant baked into every Ninebot/Xiaomi BLE152 firmware image;
        // used only for the very first (unauthenticated) message of the handshake.
        private val FW_DATA = "97CFB802844143DE56002B3B34780A5D".hexToByteArray()

        private fun aesEcbEncrypt(data: ByteArray, key: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
            return cipher.doFinal(data)
        }

        private fun xor(d1: ByteArray, d2: ByteArray, size: Int): ByteArray {
            val result = ByteArray(size)
            for (i in 0 until size) result[i] = (d1[i].toInt() xor d2[i].toInt()).toByte()
            return result
        }

        fun calcSha1Key(b1: ByteArray, b2: ByteArray): ByteArray {
            val data = ByteArray(32)
            System.arraycopy(b1, 0, data, 0, minOf(16, b1.size))
            System.arraycopy(b2, 0, data, 16, minOf(16, b2.size))
            val digest = MessageDigest.getInstance("SHA-1").digest(data)
            return digest.copyOf(16)
        }

        /**
         * Keystream-XOR core. Without [aesData] every 16-byte block is XORed with the SAME
         * keystream block (AES_ECB(FW_DATA, key)) -- that's intentional (matches the "first
         * message" / unauthenticated leg of the handshake, which reuses one block of
         * keystream). With [aesData] supplied, each block advances a counter embedded in
         * aesData[15] first, giving a different keystream block per 16 bytes (CTR-like).
         *
         * [aesData], if given, is mutated in place by this call (its last byte is incremented
         * once per 16-byte chunk) -- callers that reuse the same array afterwards for a CRC
         * calculation (see [NbCrypto.encrypt]) depend on that mutation, exactly as the
         * original Python/Java implementations do.
         */
        fun cryptoNext(inpData: ByteArray, shaKey: ByteArray, aesData: ByteArray? = null): ByteArray {
            val result = ByteArray(inpData.size)
            var byteIdx = 0
            var remaining = inpData.size
            while (remaining > 0) {
                val tmpLen = minOf(remaining, 16)
                val xorData1 = ByteArray(16)
                System.arraycopy(inpData, byteIdx, xorData1, 0, tmpLen)

                val xorData2: ByteArray = if (aesData == null) {
                    aesEcbEncrypt(FW_DATA, shaKey)
                } else {
                    aesData[15] = (aesData[15] + 1).toByte()
                    aesEcbEncrypt(aesData, shaKey)
                }

                val block = xor(xorData1, xorData2, 16)
                System.arraycopy(block, 0, result, byteIdx, tmpLen)

                remaining -= tmpLen
                byteIdx += tmpLen
            }
            return result
        }

        /** Trivial additive checksum used only for the very first, unauthenticated message. */
        private fun crc16(arr: ByteArray): ByteArray {
            var sum = 0
            for (b in arr) sum += (b.toInt() and 0xFF)
            val inv = (sum.inv()) and 0xFFFF
            return byteArrayOf((inv and 0xFF).toByte(), ((inv shr 8) and 0xFF).toByte())
        }

        /**
         * CBC-MAC-style tag over the *original, unencrypted* packet bytes, chained from a seed
         * derived from [aesData]. Only used once the session is authenticated ([aesData] and
         * [shaKey] both non-null); the plain [crc16] above covers the handshake's first leg.
         *
         * [aesData] is mutated in place (see [cryptoNext]) and then mutated further here
         * (`aesData[0] = 1; aesData[15] = 0`) to derive the finalization block -- again, this
         * mirrors the reference implementation's mutable-aliasing behaviour intentionally.
         */
        fun crcNext(data: ByteArray, shaKey: ByteArray? = null, aesData: ByteArray? = null): ByteArray {
            if (shaKey == null || aesData == null) return crc16(data)

            var xorData2 = aesEcbEncrypt(aesData, shaKey)

            var xorData1 = ByteArray(16)
            System.arraycopy(data, 0, xorData1, 0, minOf(3, data.size))
            xorData2 = aesEcbEncrypt(xor(xorData1, xorData2, 16), shaKey)

            var remaining = data.size - 3
            var byteIdx = 3
            while (remaining > 0) {
                val tmpLen = minOf(remaining, 16)
                xorData1 = ByteArray(16)
                System.arraycopy(data, byteIdx, xorData1, 0, tmpLen)
                xorData2 = aesEcbEncrypt(xor(xorData1, xorData2, 16), shaKey)
                remaining -= tmpLen
                byteIdx += tmpLen
            }

            aesData[0] = 1
            aesData[15] = 0
            val finalBlock = aesEcbEncrypt(aesData, shaKey)
            val tag4 = ByteArray(16)
            System.arraycopy(finalBlock, 0, tag4, 0, 4)
            return xor(tag4, xorData2, 4)
        }
    }

    private var name: ByteArray = ByteArray(0)
    private var shaKey: ByteArray = ByteArray(16)
    var bleData: ByteArray? = null
        private set
    private var appData: ByteArray? = null

    /** Device-reported message counter; drives first-vs-next keystream selection below. */
    var it: Int = 0
        private set

    fun setName(name: ByteArray) {
        this.name = name
        shaKey = calcSha1Key(name, FW_DATA)
    }

    /** Called once the 16-byte BLE session key arrives in the INIT response. */
    fun setBleData(bleData: ByteArray) {
        this.bleData = bleData.copyOf(16)
        shaKey = calcSha1Key(name, this.bleData!!)
    }

    /** Called once the scooter has confirmed the locally-generated app key is paired. */
    fun setAppData(appData: ByteArray) {
        this.appData = appData.copyOf(16)
        shaKey = calcSha1Key(this.appData!!, bleData!!)
    }

    private fun genAesData(): ByteArray {
        val aesData = ByteArray(16)
        aesData[0] = 1
        aesData[1] = ((it ushr 24) and 0xFF).toByte()
        aesData[2] = ((it ushr 16) and 0xFF).toByte()
        aesData[3] = ((it ushr 8) and 0xFF).toByte()
        aesData[4] = (it and 0xFF).toByte()
        val ble = bleData ?: ByteArray(16)
        System.arraycopy(ble, 0, aesData, 5, 8)
        aesData[15] = 0
        return aesData
    }

    /** Encrypts one full, unencrypted [NbPacket.pack] frame into its wire form. */
    fun encrypt(data: ByteArray): ByteArray {
        val plLen = data.size - 3
        val pl = data.copyOfRange(3, 3 + plLen)

        return if (it == 0 || bleData == null) {
            val crc = crcNext(pl)
            val enc = cryptoNext(pl, shaKey)
            val result = ByteArray(plLen + 9)
            System.arraycopy(data, 0, result, 0, 3)
            System.arraycopy(enc, 0, result, 3, plLen)
            // result[plLen+3], [+4] stay 0 (padding where the "next" variant puts CRC bytes 3-4)
            result[plLen + 5] = crc[0]
            result[plLen + 6] = crc[1]
            // result[plLen+7], [+8] stay 0 (our reported "it" trailer for this leg is always 0)
            result
        } else {
            it += 1
            val aesData = genAesData()
            val enc = cryptoNext(pl, shaKey, aesData)

            aesData[0] = 0x59
            aesData[15] = plLen.toByte()
            val crc = crcNext(data, shaKey, aesData)

            val result = ByteArray(plLen + 9)
            System.arraycopy(data, 0, result, 0, 3)
            System.arraycopy(enc, 0, result, 3, plLen)
            result[plLen + 3] = crc[0]
            result[plLen + 4] = crc[1]
            result[plLen + 5] = crc[2]
            result[plLen + 6] = crc[3]
            result[plLen + 7] = ((it shr 8) and 0xFF).toByte()
            result[plLen + 8] = (it and 0xFF).toByte()
            result
        }
    }

    /**
     * Decrypts one reassembled wire frame back into the plaintext [NbPacket.pack] bytes.
     * Also updates [it] from the trailing 2 bytes the remote always appends -- that's how this
     * class (and therefore the whole session) tracks the remote's idea of the message counter.
     */
    fun decrypt(data: ByteArray): ByteArray {
        val plLen = data.size - 9
        val pl = data.copyOfRange(3, 3 + plLen)

        it = (((data[data.size - 2].toInt() and 0xFF) shl 8) or (data[data.size - 1].toInt() and 0xFF))

        val dec = if (it == 0 || bleData == null) {
            cryptoNext(pl, shaKey)
        } else {
            cryptoNext(pl, shaKey, genAesData())
        }

        val result = ByteArray(data.size - 6)
        System.arraycopy(data, 0, result, 0, 3)
        System.arraycopy(dec, 0, result, 3, dec.size)
        return result
    }
}
