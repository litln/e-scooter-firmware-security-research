package com.scooterlab.bletoolkit.ble

import java.util.Locale

enum class LogDirection { TX, RX, INFO, ERROR }

data class GattLogEntry(
    val timestampMillis: Long,
    val direction: LogDirection,
    val message: String,
    val bytes: ByteArray? = null,
) {
    fun hex(): String? = bytes?.toHexString()
}

fun ByteArray.toHexString(): String =
    joinToString(" ") { String.format(Locale.US, "%02X", it) }

fun String.hexToByteArray(): ByteArray {
    val clean = trim().replace(Regex("[^0-9A-Fa-f]"), "")
    require(clean.length % 2 == 0) { "Hex string must have an even number of digits" }
    return ByteArray(clean.length / 2) { i ->
        clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
}

/**
 * Human-readable meaning of the ATT/GATT status codes that matter for this app's whole purpose:
 * telling you whether a characteristic is actually protected by link-layer auth/encryption,
 * as opposed to just not working for some other reason.
 *
 * Values match android.bluetooth.BluetoothGatt's GATT_* constants (which mirror the Bluetooth
 * Core Spec's ATT error codes).
 */
fun gattStatusDescription(status: Int): String = when (status) {
    0 -> "GATT_SUCCESS"
    1 -> "GATT_INVALID_HANDLE"
    2 -> "GATT_READ_NOT_PERMITTED"
    3 -> "GATT_WRITE_NOT_PERMITTED"
    5 -> "GATT_INSUFFICIENT_AUTHENTICATION — the stack/remote device requires pairing/bonding before this operation is allowed. This is the strongest signal that link-layer auth is actually enforced here."
    6 -> "GATT_REQUEST_NOT_SUPPORTED"
    7 -> "GATT_INVALID_OFFSET"
    8 -> "GATT_INSUFFICIENT_AUTHORIZATION"
    13 -> "GATT_INVALID_ATTRIBUTE_LENGTH"
    15 -> "GATT_INSUFFICIENT_ENCRYPTION — the link needs to be encrypted first; Android will normally trigger pairing automatically and retry."
    133 -> "GATT_ERROR (0x85) — generic/unknown failure from the Android BLE stack. Common causes: device out of range, stale cached connection, or the remote rejected the operation without a specific ATT error."
    137 -> "GATT_CONNECTION_CONGESTED"
    257 -> "GATT_FAILURE"
    else -> "Unrecognized status code $status"
}

fun isAuthRelatedStatus(status: Int): Boolean = status == 5 || status == 8 || status == 15
