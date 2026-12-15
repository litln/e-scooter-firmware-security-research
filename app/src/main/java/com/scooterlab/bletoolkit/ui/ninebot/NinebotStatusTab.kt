package com.scooterlab.bletoolkit.ui.ninebot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.OutlinedTextField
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
import com.scooterlab.bletoolkit.ble.ConnectionState
import com.scooterlab.bletoolkit.protocol.NinebotRegisters
import com.scooterlab.bletoolkit.protocol.RegisterDescriptor
import com.scooterlab.bletoolkit.protocol.SessionStatus
import com.scooterlab.bletoolkit.ui.DeviceSession
import kotlinx.coroutines.launch

/**
 * The actual "does BLE auth work" screen for Ninebot/Segway scooters: runs the real INIT/PING/
 * PAIR handshake (see [com.scooterlab.bletoolkit.protocol.NinebotSession]), then lets you read
 * the (small, deliberately-curated) register set in [NinebotRegisters] and write the writable
 * ones. If your scooter isn't a Ninebot/Segway on this protocol, the handshake will fail
 * cleanly (no Nordic UART service, or no response to INIT) -- use the GATT Inspector tab
 * instead for anything else.
 */
@Composable
fun NinebotStatusTab(session: DeviceSession, connectionState: ConnectionState) {
    val status by session.ninebot.status.collectAsState()
    val results by session.registerResults.collectAsState()
    val scope = rememberCoroutineScope()

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text("Handshake status: " + statusLabel(status))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = connectionState is ConnectionState.Ready && status !is SessionStatus.Authenticated,
                onClick = {
                    scope.launch { session.ninebot.start(session.deviceName) }
                },
            ) { Text("Run auth handshake") }
        }
        if (status is SessionStatus.AwaitingPairingButtonPress) {
            Text("⚠ Press and hold the scooter's power button now to confirm pairing (same as the official app's first-time setup).")
        }
        (status as? SessionStatus.Failed)?.let { Text("✗ ${it.reason}") }

        Spacer(modifier = Modifier.padding(4.dp))

        LazyColumn(modifier = Modifier.fillMaxWidth()) {
            items(NinebotRegisters.DASHBOARD, key = { it.id }) { desc ->
                RegisterRow(
                    desc = desc,
                    result = results[desc.id],
                    enabled = status is SessionStatus.Authenticated,
                    onRead = {
                        scope.launch {
                            session.recordResult(desc, session.ninebot.readRegister(desc))
                        }
                    },
                    onWrite = { value ->
                        scope.launch {
                            val writeResult = session.ninebot.writeRegisterLe16(desc, value)
                            writeResult.onSuccess {
                                session.recordResult(desc, session.ninebot.readRegister(desc))
                            }.onFailure {
                                session.recordResult(desc, Result.failure(it))
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun RegisterRow(
    desc: RegisterDescriptor,
    result: Result<String>?,
    enabled: Boolean,
    onRead: () -> Unit,
    onWrite: (Int) -> Unit,
) {
    var writeValue by remember(desc.id) { mutableStateOf("") }

    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(modifier = Modifier.padding(8.dp)) {
            Text(desc.label)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = enabled, onClick = onRead) { Text("Read") }
                if (desc.writable) {
                    OutlinedTextField(
                        value = writeValue,
                        onValueChange = { writeValue = it },
                        label = { Text("raw value") },
                        modifier = Modifier.width(120.dp),
                    )
                    Button(
                        enabled = enabled && writeValue.toIntOrNull() != null,
                        onClick = { writeValue.toIntOrNull()?.let(onWrite) },
                    ) { Text("Write") }
                }
            }
            when {
                result == null -> Text("(not read yet)")
                result.isSuccess -> Text("= ${result.getOrNull()}")
                else -> Text("error: ${result.exceptionOrNull()?.message}")
            }
        }
    }
}

private fun statusLabel(status: SessionStatus): String = when (status) {
    is SessionStatus.NotStarted -> "Not started"
    is SessionStatus.LookingForUartService -> "Looking for Nordic UART service…"
    is SessionStatus.AwaitingInit -> "Exchanging session key (INIT)…"
    is SessionStatus.AwaitingPairingButtonPress -> "Waiting for power-button confirmation…"
    is SessionStatus.Authenticated -> "✓ Authenticated — BLE auth handshake succeeded"
    is SessionStatus.Failed -> "Failed"
}
