package com.scooterlab.bletoolkit.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** One BLE advertiser, deduped by MAC address and refreshed on every re-advertisement. */
data class ScanDevice(
    val device: BluetoothDevice,
    val address: String,
    val name: String?,
    val rssi: Int,
    val manufacturerData: Map<Int, ByteArray>,
    val serviceUuids: List<ParcelUuid>,
    val isConnectable: Boolean,
    val lastSeenMillis: Long,
    val firstSeenMillis: Long,
) {
    /**
     * Best-effort "is this a Ninebot/Xiaomi-family scooter" guess, purely to sort likely
     * candidates to the top of the list. This is a heuristic, not a protocol check -- always
     * confirm via the GATT inspector (look for the Nordic UART service,
     * 6e400001-b5a3-f393-e0a9-e50e24dcca9e) before trusting it.
     */
    val looksLikeScooterCandidate: Boolean
        get() {
            val n = name?.uppercase().orEmpty()
            val nameHit = listOf("NINEBOT", "SEGWAY", "MI ", "XIAOMI")
                .any { n.startsWith(it) || n.contains("NINEBOT") }
            // Bluetooth SIG company ID assigned to Segway-Ninebot (16974 decimal, LE in the
            // manufacturer-data map's key), per ownbee/ninebot-ble's NINEBOT_MANUFACTURER_ID.
            val ninebotCompanyId = 16974
            // Bluetooth SIG company ID for Xiaomi Inc. -- used by the Mi Home-paired M365 family.
            val xiaomiCompanyId = 0x0157
            return nameHit || manufacturerData.containsKey(ninebotCompanyId) || manufacturerData.containsKey(xiaomiCompanyId)
        }
}

/**
 * Thin coroutine/Flow wrapper around [android.bluetooth.le.BluetoothLeScanner]. Does not do
 * anything with location data -- it only reads the device address, advertised name, RSSI,
 * manufacturer data and service UUID list from each advertisement.
 */
class BleScanner(private val context: Context) {

    private val _devices = MutableStateFlow<Map<String, ScanDevice>>(emptyMap())
    val devices: StateFlow<Map<String, ScanDevice>> = _devices

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError

    private val bluetoothManager: BluetoothManager? =
        ContextCompat.getSystemService(context, BluetoothManager::class.java)

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            upsert(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { upsert(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            _isScanning.value = false
            _lastError.value = "Scan failed, error code $errorCode (see ScanCallback.SCAN_FAILED_* )"
        }
    }

    @SuppressLint("MissingPermission")
    private fun upsert(result: ScanResult) {
        val record = result.scanRecord
        val manufacturerData = mutableMapOf<Int, ByteArray>()
        record?.manufacturerSpecificData?.let { sparse ->
            for (i in 0 until sparse.size()) {
                val key = sparse.keyAt(i)
                sparse.valueAt(i)?.let { manufacturerData[key] = it }
            }
        }
        val now = System.currentTimeMillis()
        // Re-sorting the list by live RSSI on every advertisement (which arrives several times a
        // second per device) made entries constantly swap positions under the user's finger.
        // firstSeenMillis is set once and never touched again, so ScanScreen can sort on it
        // instead -- order locks in the moment a device first appears and stays put from then on.
        val firstSeen = _devices.value[result.device.address]?.firstSeenMillis ?: now
        val entry = ScanDevice(
            device = result.device,
            address = result.device.address,
            name = record?.deviceName ?: result.device.name,
            rssi = result.rssi,
            manufacturerData = manufacturerData,
            serviceUuids = record?.serviceUuids.orEmpty(),
            isConnectable = result.isConnectable,
            lastSeenMillis = now,
            firstSeenMillis = firstSeen,
        )
        _devices.update { it + (entry.address to entry) }
    }

    /** Returns false (and sets [lastError]) if BLE isn't available/enabled rather than throwing. */
    @SuppressLint("MissingPermission")
    fun startScan(): Boolean {
        // Calling BluetoothLeScanner.startScan() twice on the same callback without an
        // intervening stopScan() fails with SCAN_FAILED_ALREADY_STARTED (error code 1) -- which
        // is exactly what happens leaving this screen (without pressing Stop) and coming back,
        // since the screen's LaunchedEffect calls startScan() again unconditionally. Idempotent
        // no-op instead, here rather than at each call site, so every caller is protected.
        if (_isScanning.value) return true
        if (!BlePermissions.allGranted(context)) {
            _lastError.value = "Missing runtime permissions: ${BlePermissions.required().joinToString()}"
            return false
        }
        val adapter = bluetoothManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _lastError.value = "Bluetooth adapter is unavailable or disabled"
            return false
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            _lastError.value = "BluetoothLeScanner unavailable (adapter likely off)"
            return false
        }
        _lastError.value = null
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        scanner.startScan(emptyList<ScanFilter>(), settings, callback)
        _isScanning.value = true
        return true
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        val adapter = bluetoothManager?.adapter
        adapter?.bluetoothLeScanner?.stopScan(callback)
        _isScanning.value = false
    }

    fun clear() {
        _devices.value = emptyMap()
    }
}
