package com.scooterlab.bletoolkit.ui.inspector

import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.scooterlab.bletoolkit.ble.GattClient
import com.scooterlab.bletoolkit.ble.gattStatusDescription
import com.scooterlab.bletoolkit.ble.isAuthRelatedStatus
import com.scooterlab.bletoolkit.ble.toHexString
import kotlinx.coroutines.launch

/**
 * Generic GATT browser: every service/characteristic this device actually exposes, with
 * read/write/subscribe buttons and the real ATT status code for each attempt. This is the
 * "does this thing actually enforce BLE auth" tool from the research write-up -- a bare read
 * that just works means no auth; GATT_INSUFFICIENT_AUTHENTICATION/ENCRYPTION means it does.
 */
@Composable
fun InspectorTab(gatt: GattClient) {
    val services by gatt.services.collectAsState()
    val scope = rememberCoroutineScope()

    if (services.isEmpty()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text("No services discovered yet. If the device just connected, service discovery runs automatically; if it's been a while, it may not support GATT or the connection failed (see the Log tab).")
        }
        return
    }

    LazyColumn(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
        items(services, key = { it.uuid.toString() }) { service ->
            ServiceCard(service = service, gatt = gatt, scope = scope)
        }
    }
}

@Composable
private fun ServiceCard(service: BluetoothGattService, gatt: GattClient, scope: kotlinx.coroutines.CoroutineScope) {
    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(modifier = Modifier.padding(8.dp)) {
            Text("Service ${service.uuid}")
            service.characteristics.forEach { characteristic ->
                CharacteristicRow(characteristic, gatt, scope)
            }
        }
    }
}

@Composable
private fun CharacteristicRow(
    characteristic: BluetoothGattCharacteristic,
    gatt: GattClient,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    var lastResult by remember(characteristic.uuid) { mutableStateOf<String?>(null) }
    var subscribed by remember(characteristic.uuid) { mutableStateOf(false) }
    val props = propertySummary(characteristic.properties)

    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text("  ${characteristic.uuid}")
        Text("    properties: $props")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) {
                Button(onClick = {
                    scope.launch {
                        val result = gatt.readCharacteristic(characteristic)
                        lastResult = formatResult("READ", result.status, result.value)
                    }
                }) { Text("Read") }
            }
            if (characteristic.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                Button(onClick = {
                    scope.launch {
                        val enable = !subscribed
                        val result = gatt.setNotificationsEnabled(characteristic, enable)
                        if (result.ok) subscribed = enable
                        lastResult = formatResult(if (enable) "SUBSCRIBE" else "UNSUBSCRIBE", result.status, null)
                    }
                }) { Text(if (subscribed) "Unsubscribe" else "Subscribe") }
            }
        }
        lastResult?.let { Text("    -> $it") }
    }
}

private fun formatResult(op: String, status: Int, value: ByteArray?): String {
    val desc = gattStatusDescription(status)
    val authNote = if (isAuthRelatedStatus(status)) " [AUTH/ENCRYPTION REQUIRED]" else ""
    val valueNote = value?.let { " data=${it.toHexString()}" } ?: ""
    return "$op status=$status ($desc)$authNote$valueNote"
}

private fun propertySummary(properties: Int): String {
    val flags = mutableListOf<String>()
    if (properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) flags += "READ"
    if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) flags += "WRITE"
    if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) flags += "WRITE_NO_RESPONSE"
    if (properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) flags += "NOTIFY"
    if (properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) flags += "INDICATE"
    return if (flags.isEmpty()) "(none)" else flags.joinToString(", ")
}
