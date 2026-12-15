package com.scooterlab.bletoolkit.ui.logconsole

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.scooterlab.bletoolkit.ble.GattClient
import com.scooterlab.bletoolkit.ble.GattLogEntry
import com.scooterlab.bletoolkit.ble.LogDirection
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val MAX_ENTRIES = 500

/** Raw TX/RX console -- every GATT operation this app has made on this connection, with the
 *  hex bytes, so you can correlate it against an external capture (nRF Sniffer + Wireshark) if
 *  you're validating the Ninebot protocol port against a real device. */
@Composable
fun LogTab(gatt: GattClient) {
    val entries = remember { mutableStateListOf<GattLogEntry>() }
    LaunchedEffect(gatt) {
        gatt.log.collect { entry ->
            entries.add(entry)
            if (entries.size > MAX_ENTRIES) entries.removeAt(0)
        }
    }
    val formatter = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }

    LazyColumn(modifier = Modifier.fillMaxSize().padding(8.dp)) {
        items(entries.asReversed()) { entry ->
            val prefix = when (entry.direction) {
                LogDirection.TX -> "TX"
                LogDirection.RX -> "RX"
                LogDirection.INFO -> "**"
                LogDirection.ERROR -> "!!"
            }
            val time = formatter.format(Date(entry.timestampMillis))
            val hex = entry.hex()?.let { "  [$it]" } ?: ""
            Text("$time $prefix ${entry.message}$hex")
        }
    }
}
