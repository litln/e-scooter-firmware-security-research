package com.scooterlab.bletoolkit.ble

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Centralizes the permission set this app actually needs, which differs by API level.
 *
 * Pre-Android 12 (API < 31): BLE scanning is gated behind ACCESS_FINE_LOCATION at the OS
 * level (historically, BLE beacons could be used to approximate location, so the platform
 * required location permission for any app that scanned). This app does not read or store
 * location data anywhere; it only reads BLE advertisement/GATT payloads.
 *
 * Android 12+ (API 31+): the platform split this into BLUETOOTH_SCAN and BLUETOOTH_CONNECT,
 * and added the `neverForLocation` manifest flag we use so ACCESS_FINE_LOCATION is not
 * required for us on these versions.
 */
object BlePermissions {

    fun required(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun allGranted(context: Context): Boolean =
        required().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
}
