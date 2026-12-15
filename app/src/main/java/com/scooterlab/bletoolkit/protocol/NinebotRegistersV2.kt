//
// Register offsets below are copied from BobMcGlobus/ha-ninebot's protocol_v2.py
// (`V2_VCU_REGISTERS`), licensed under the GNU Affero General Public License v3.0 or later --
// see /LICENSE and /NOTICE.md at the repository root for what that requires if you distribute
// this app.
//
package com.scooterlab.bletoolkit.protocol

/**
 * Register map for newer Segway-Ninebot vehicles (Max G3 and relatives), speaking Encryption2.
 * Offsets copied from BobMcGlobus/ha-ninebot's protocol_v2.py (`V2_VCU_REGISTERS`), not
 * re-derived -- see that file's comments for how each was confirmed against the official app.
 *
 * Only a curated subset is exposed here (battery, mileage/range, ride mode, riding time,
 * temperature, charging flags, energy recovery) -- same "deliberately-trusted subset" approach
 * as [NinebotRegisters] takes for the legacy protocol. The BMS (voltage/current/cell) and
 * E-series dashboard tables from the upstream source are not ported yet, since those need
 * board-probing this app doesn't do.
 */
const val BOARD_VCU_V2 = 0x16

data class RegisterDescriptorV2(
    val id: String,
    val label: String,
    val index: Int,
    val length: Int,
    val board: Int = BOARD_VCU_V2,
    val writable: Boolean = false,
    val decode: (ByteArray) -> String,
)

private fun leU16(data: ByteArray): Int = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)

private fun leU32(data: ByteArray): Long =
    (data[0].toLong() and 0xFF) or
        ((data[1].toLong() and 0xFF) shl 8) or
        ((data[2].toLong() and 0xFF) shl 16) or
        ((data[3].toLong() and 0xFF) shl 24)

private fun bitAt(data: ByteArray, n: Int): Boolean = ((data[0].toInt() shr n) and 1) != 0

private val RIDE_MODES = mapOf(1 to "walk", 2 to "eco", 3 to "sport", 5 to "drive")
private val ENERGY_RECOVERY = mapOf(0 to "off", 1 to "low", 2 to "standard")

object NinebotRegistersV2 {
    val BATTERY = RegisterDescriptorV2("v2_battery", "Battery", index = 0x55, length = 2) {
        "${leU16(it)}%"
    }
    val TOTAL_MILEAGE = RegisterDescriptorV2("v2_total_mileage", "Total mileage", index = 0x62, length = 4) {
        "%.1f km".format(leU32(it) * 0.1)
    }
    val REMAINING_RANGE = RegisterDescriptorV2("v2_range", "Remaining range", index = 0x5F, length = 2) {
        "%.2f km".format(leU16(it) * 0.01)
    }
    val RIDE_MODE = RegisterDescriptorV2("v2_ride_mode", "Ride mode", index = 0x5A, length = 2) {
        RIDE_MODES[leU16(it)] ?: leU16(it).toString()
    }
    val RIDING_TIME = RegisterDescriptorV2("v2_riding_time", "Riding time", index = 0x66, length = 4) {
        "%.2f h".format(leU32(it) / 3600.0)
    }
    val TEMPERATURE = RegisterDescriptorV2("v2_temperature", "Temperature", index = 0x6B, length = 2) {
        "%.1f °C".format(leU16(it) * 0.1)
    }
    val CHARGER_CONNECTED = RegisterDescriptorV2("v2_charger_connected", "Charger connected", index = 0x1F, length = 2) {
        bitAt(it, 6).toString()
    }
    val CHARGING = RegisterDescriptorV2("v2_charging", "Charging", index = 0x1C, length = 2) {
        bitAt(it, 2).toString()
    }
    /** 0=off, 1=low, 2=standard. Writable. */
    val ENERGY_RECOVERY_REG = RegisterDescriptorV2(
        "v2_energy_recovery", "Energy recovery (0=off,1=low,2=standard)", index = 0x70, length = 2, writable = true,
    ) { ENERGY_RECOVERY[leU16(it)] ?: leU16(it).toString() }

    val DASHBOARD: List<RegisterDescriptorV2> = listOf(
        BATTERY, TOTAL_MILEAGE, REMAINING_RANGE, RIDE_MODE,
        RIDING_TIME, TEMPERATURE, CHARGER_CONNECTED, CHARGING, ENERGY_RECOVERY_REG,
    )
}
