package com.scooterlab.bletoolkit.ui.scan

import android.bluetooth.BluetoothManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.scooterlab.bletoolkit.ble.BlePermissions
import com.scooterlab.bletoolkit.ui.BleToolkitViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScanScreen(viewModel: BleToolkitViewModel, onDeviceSelected: (String) -> Unit) {
    val context = LocalContext.current
    val devicesByAddress by viewModel.scanner.devices.collectAsState()
    val isScanning by viewModel.scanner.isScanning.collectAsState()
    val lastError by viewModel.scanner.lastError.collectAsState()
    var hasPermissions by remember { mutableStateOf(BlePermissions.allGranted(context)) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        hasPermissions = results.values.all { it }
        if (hasPermissions) viewModel.scanner.startScan()
    }

    LaunchedEffect(Unit) {
        if (BlePermissions.allGranted(context)) {
            hasPermissions = true
            viewModel.scanner.startScan()
        }
    }

    val bluetoothManager = remember { ContextCompat.getSystemService(context, BluetoothManager::class.java) }
    val bluetoothEnabled = bluetoothManager?.adapter?.isEnabled == true

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(title = { Text("Ninebot BLE Toolkit") })
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                "Scans for nearby BLE devices. Entries that look like a Ninebot/Segway/Xiaomi " +
                    "scooter (by advertised name or manufacturer ID) are marked and sorted first " +
                    "-- tap any device to connect and inspect it either way.",
            )
            Spacer(modifier = Modifier.height(8.dp))
            if (!hasPermissions) {
                Button(onClick = { permissionLauncher.launch(BlePermissions.required()) }) {
                    Text("Grant Bluetooth permissions")
                }
            } else if (!bluetoothEnabled) {
                Text("Bluetooth is off. Turn it on, then come back to this screen.")
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        if (isScanning) viewModel.scanner.stopScan() else viewModel.scanner.startScan()
                    }) {
                        Text(if (isScanning) "Stop scan" else "Start scan")
                    }
                    Button(onClick = { viewModel.scanner.clear() }) { Text("Clear list") }
                }
            }
            lastError?.let {
                Spacer(modifier = Modifier.height(8.dp))
                Text("Error: $it")
            }
        }

        // Sorted by first-seen order (stable once a device appears), not live RSSI -- RSSI
        // fluctuates on every advertisement, which used to reorder the whole list several times a
        // second and make entries jump around under the user's finger. RSSI is still shown per
        // row below, just no longer driving the sort.
        val sorted = devicesByAddress.values.sortedWith(
            compareByDescending<com.scooterlab.bletoolkit.ble.ScanDevice> { it.looksLikeScooterCandidate }
                .thenBy { it.firstSeenMillis },
        )

        LazyColumn(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            items(sorted, key = { it.address }) { device ->
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clickable { onDeviceSelected(device.address) },
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            (device.name ?: "(unnamed)") + if (device.looksLikeScooterCandidate) "  ★ likely scooter" else "",
                        )
                        Text("${device.address}  •  RSSI ${device.rssi} dBm  •  ${if (device.isConnectable) "connectable" else "not connectable"}")
                        if (device.manufacturerData.isNotEmpty()) {
                            Text("Manufacturer IDs: " + device.manufacturerData.keys.joinToString { "0x%04X".format(it) })
                        }
                    }
                }
            }
        }
    }
}
