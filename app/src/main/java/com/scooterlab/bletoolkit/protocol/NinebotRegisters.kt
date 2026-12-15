package com.scooterlab.bletoolkit.protocol

/**
 * A small, deliberately-trusted subset of the Ninebot control-table register map, ported
 * directly from ownbee/ninebot-ble's `register.py` (`_CTRL_TABLE` / `_BATT_TABLE`). That file
 * documents ~40 registers; this app only wires up the ones needed to answer "is the BLE link
 * actually authenticated, and what does the scooter currently report" without transcribing
 * (and risking typos in) the entire table. Add more by copying further entries from the source
 * file the same way -- every offset below is copied, not derived or guessed.
 *
 * Multi-byte registers are read by issuing one READ per `indexStart + i` (i in 0 until
 * indexLen) and concatenating the replies, exactly like `NinebotClient.read_reg` does.
 */
enum class RegisterTarget { CONTROL, BATTERY }

data class RegisterDescriptor(
    val id: String,
    val label: String,
    val target: RegisterTarget,
    val indexStart: Int,
    val indexLen: Int,
    val readLen: Int,
    val writable: Boolean = false,
    val decode: (ByteArray) -> String,
)

private fun le16(data: ByteArray): Int {
    require(data.size >= 2)
    return (data[1].toInt() and 0xFF shl 8) or (data[0].toInt() and 0xFF)
}

private fun signedLe16(data: ByteArray): Int = le16(data).let { if (it >= 0x8000) it - 0x10000 else it }

private fun bitSet(data: ByteArray, bit: Int): Boolean = (le16(data) and (1 shl bit)) != 0

private fun versionString(data: ByteArray): String {
    val v = le16(data)
    return "${v ushr 8}.${(v ushr 4) and 0xF}.${v and 0xF}"
}

object NinebotRegisters {
    // --- Controller (ES_CONTROL) registers ---
    val SERIAL_NUMBER = RegisterDescriptor("ctrl_sn", "Serial number", RegisterTarget.CONTROL, 0x10, 7, 2) {
        String(it, Charsets.US_ASCII)
    }
    val FIRMWARE_VERSION = RegisterDescriptor("ctrl_fw", "Controller firmware", RegisterTarget.CONTROL, 0x1A, 1, 2) {
        versionString(it)
    }
    val ERROR_CODE = RegisterDescriptor("ctrl_err", "Error code", RegisterTarget.CONTROL, 0x1B, 1, 2) {
        le16(it).toString()
    }
    val SPEED_LIMITED = RegisterDescriptor("ctrl_speed_limited", "Speed limited", RegisterTarget.CONTROL, 0x1D, 1, 2) {
        bitSet(it, 0).toString()
    }
    val LOCKED = RegisterDescriptor("ctrl_locked", "Scooter locked", RegisterTarget.CONTROL, 0x1D, 1, 2) {
        bitSet(it, 1).toString()
    }
    val ACTIVATED = RegisterDescriptor("ctrl_activated", "Scooter activated", RegisterTarget.CONTROL, 0x1D, 1, 2) {
        bitSet(it, 11).toString()
    }
    val BLE_FIRMWARE_VERSION = RegisterDescriptor("ctrl_ble_fw", "BLE module firmware", RegisterTarget.CONTROL, 0x68, 1, 2) {
        versionString(it)
    }
    /** "Speed limit value in speed-limited mode" -- tenths of km/h, signed. Writable. */
    val SPEED_LIMIT_VALUE = RegisterDescriptor(
        "ctrl_speed_limit_value", "Speed limit (limited mode, km/h)", RegisterTarget.CONTROL, 0x74, 1, 2, writable = true,
    ) { (signedLe16(it) / 10.0).toString() }
    /** 0=normal, 1=eco, 2=sport. Writable. */
    val WORK_MODE = RegisterDescriptor("ctrl_work_mode", "Operating mode (0=normal,1=eco,2=sport)", RegisterTarget.CONTROL, 0x75, 1, 2, writable = true) {
        le16(it).toString()
    }
    /** Tail light on/off. Writable. */
    val TAIL_LIGHT = RegisterDescriptor("ctrl_tail_light", "Tail light", RegisterTarget.CONTROL, 0x7D, 1, 2, writable = true) {
        le16(it).toString()
    }

    // --- Battery / BMS (ES_BATT) registers ---
    val BATTERY_SERIAL = RegisterDescriptor("batt_sn", "Battery serial", RegisterTarget.BATTERY, 0x10, 7, 2) {
        it.joinToString("") { b -> "%02X".format(b) }
    }
    val BATTERY_PERCENT = RegisterDescriptor("batt_pct", "Battery charge", RegisterTarget.BATTERY, 0x32, 1, 2) {
        "${le16(it)}%"
    }
    val BATTERY_VOLTAGE = RegisterDescriptor("batt_voltage", "Battery voltage", RegisterTarget.BATTERY, 0x34, 1, 2) {
        "${le16(it) / 100.0} V"
    }
    val BATTERY_HEALTH = RegisterDescriptor("batt_health", "Battery health", RegisterTarget.BATTERY, 0x3B, 1, 2) {
        "${le16(it)}%"
    }

    /** Read-oriented registers shown on the status dashboard, roughly in display order. */
    val DASHBOARD: List<RegisterDescriptor> = listOf(
        SERIAL_NUMBER, FIRMWARE_VERSION, BLE_FIRMWARE_VERSION, ERROR_CODE,
        LOCKED, ACTIVATED, SPEED_LIMITED, SPEED_LIMIT_VALUE, WORK_MODE, TAIL_LIGHT,
        BATTERY_SERIAL, BATTERY_PERCENT, BATTERY_VOLTAGE, BATTERY_HEALTH,
    )

    fun targetDeviceId(target: RegisterTarget): NbDeviceId =
        if (target == RegisterTarget.CONTROL) NbDeviceId.ES_CONTROL else NbDeviceId.ES_BATT
}
