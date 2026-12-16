package com.scooterlab.bletoolkit.ui

import android.app.Application
import android.bluetooth.BluetoothDevice
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scooterlab.bletoolkit.ble.BleScanner
import com.scooterlab.bletoolkit.ble.GattClient
import com.scooterlab.bletoolkit.protocol.NinebotSession
import com.scooterlab.bletoolkit.protocol.NinebotSessionV2
import com.scooterlab.bletoolkit.protocol.RegisterDescriptor
import com.scooterlab.bletoolkit.protocol.RegisterDescriptorV2
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** One connected device's state: GATT client, the Ninebot protocol session(s) on top of it
 *  (legacy and the newer Encryption2 protocol -- see [NinebotSessionV2]), and the last
 *  value/error read for each register the Status tab has tried, per protocol. */
class DeviceSession(device: BluetoothDevice, context: android.content.Context, scope: CoroutineScope) {
    val gatt = GattClient(context, device)
    val ninebot = NinebotSession(gatt, scope)
    val ninebotV2 = NinebotSessionV2(gatt, scope, context)
    val deviceName: String? = try { device.name } catch (_: SecurityException) { null }

    private val _registerResults = MutableStateFlow<Map<String, Result<String>>>(emptyMap())
    val registerResults: StateFlow<Map<String, Result<String>>> = _registerResults

    private val _registerResultsV2 = MutableStateFlow<Map<String, Result<String>>>(emptyMap())
    val registerResultsV2: StateFlow<Map<String, Result<String>>> = _registerResultsV2

    fun recordResult(desc: RegisterDescriptor, result: Result<String>) {
        _registerResults.value = _registerResults.value + (desc.id to result)
    }

    fun recordResultV2(desc: RegisterDescriptorV2, result: Result<String>) {
        _registerResultsV2.value = _registerResultsV2.value + (desc.id to result)
    }
}

class BleToolkitViewModel(app: Application) : AndroidViewModel(app) {
    val scanner = BleScanner(app)

    private val sessions = mutableMapOf<String, DeviceSession>()

    fun sessionFor(address: String): DeviceSession? {
        sessions[address]?.let { return it }
        val device = scanner.devices.value[address]?.device ?: return null
        val created = DeviceSession(device, getApplication(), viewModelScope)
        sessions[address] = created
        return created
    }

    fun connect(address: String) {
        val session = sessions[address] ?: return
        viewModelScope.launch { session.gatt.connect() }
    }

    override fun onCleared() {
        super.onCleared()
        sessions.values.forEach { it.ninebot.close(); it.ninebotV2.close(); it.gatt.close() }
    }
}
