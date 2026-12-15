package com.scooterlab.bletoolkit.protocol

/**
 * Frame format and address/command constants, ported from dnandha/miauth's `nbclient.py` /
 * ownbee/ninebot-ble's `transport.py` (`Packet`, `DeviceId`, `Command`). This is the plaintext
 * structure that [NbCrypto] encrypts/decrypts -- the wire bytes are
 * `0x5A 0xA5 <len> <encrypt(source target command dataIndex data...)> <6 trailer bytes>`.
 */
object NbMagic {
    val BYTES = byteArrayOf(0x5A, 0xA5.toByte())
}

/** Bus addresses used on the scooter's internal UART bus, reused as BLE packet addressing. */
enum class NbDeviceId(val value: Int) {
    ES_CONTROL(0x20), // Master controller of the scooter (ES)
    ES_BLE(0x21),      // The scooter's own BLE/bluetooth module
    ES_BATT(0x22),     // Built-in battery / BMS
    PC(0x3D),          // PC / serial-port / CAN debugger / generic IoT client
    PHONE(0x3E);       // A phone connected over BLE UART (what this app presents as)

    companion object {
        fun from(value: Int): NbDeviceId? = entries.find { it.value == value }
    }
}

enum class NbCommand(val value: Int) {
    READ(0x01),               // Read control-table data
    WRITE(0x02),               // Write control-table data, with reply
    WRITE_ACK_NO_REPLY(0x03),  // Write control-table data, no reply
    READ_ACK(0x04),            // Reply to a READ
    WRITE_ACK(0x05),           // Reply to a WRITE
    INIT(0x5B),                 // Handshake step 1: request the session key + serial
    PING(0x5C),                 // Handshake step 2: offer our app key / probe pairing state
    PAIR(0x5D);                  // Handshake step 3: commit pairing

    companion object {
        fun from(value: Int): NbCommand? = entries.find { it.value == value }
    }
}

data class NbPacket(
    val source: NbDeviceId,
    val target: NbDeviceId,
    val command: NbCommand,
    val dataIndex: Int,
    val data: ByteArray = ByteArray(0),
) {
    /** Plaintext frame bytes, before [NbCrypto.encrypt]. */
    fun pack(): ByteArray {
        val out = ByteArray(7 + data.size)
        out[0] = NbMagic.BYTES[0]
        out[1] = NbMagic.BYTES[1]
        out[2] = data.size.toByte()
        out[3] = source.value.toByte()
        out[4] = target.value.toByte()
        out[5] = command.value.toByte()
        out[6] = dataIndex.toByte()
        System.arraycopy(data, 0, out, 7, data.size)
        return out
    }

    override fun equals(other: Any?): Boolean =
        other is NbPacket && source == other.source && target == other.target &&
            command == other.command && dataIndex == other.dataIndex && data.contentEquals(other.data)

    override fun hashCode(): Int =
        listOf(source, target, command, dataIndex).hashCode() * 31 + data.contentHashCode()

    companion object {
        /** Parses the plaintext frame bytes produced by [NbCrypto.decrypt]. Null if malformed. */
        fun unpack(bytes: ByteArray): NbPacket? {
            if (bytes.size < 7) return null
            if (bytes[0] != NbMagic.BYTES[0] || bytes[1] != NbMagic.BYTES[1]) return null
            val segLen = bytes[2].toInt() and 0xFF
            if (bytes.size < 7 + segLen) return null
            val source = NbDeviceId.from(bytes[3].toInt() and 0xFF) ?: return null
            val target = NbDeviceId.from(bytes[4].toInt() and 0xFF) ?: return null
            val command = NbCommand.from(bytes[5].toInt() and 0xFF) ?: return null
            val dataIndex = bytes[6].toInt() and 0xFF
            val data = bytes.copyOfRange(7, 7 + segLen)
            return NbPacket(source, target, command, dataIndex, data)
        }
    }
}
