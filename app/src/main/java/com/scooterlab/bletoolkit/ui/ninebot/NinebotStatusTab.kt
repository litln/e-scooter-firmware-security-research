package com.scooterlab.bletoolkit.ui.ninebot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.scooterlab.bletoolkit.ble.ConnectionState
import com.scooterlab.bletoolkit.protocol.NinebotRegisters
import com.scooterlab.bletoolkit.protocol.PairingProgress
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
    val pairingProgress by session.ninebot.pairingProgress.collectAsState()
    val results by session.registerResults.collectAsState()
    val scope = rememberCoroutineScope()

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                enabled = connectionState is ConnectionState.Ready && status !is SessionStatus.Authenticated,
                onClick = {
                    scope.launch { session.ninebot.start(session.deviceName) }
                },
            ) { Text("Run auth handshake") }
            Text(
                statusLabel(status),
                color = if (status is SessionStatus.Failed) MaterialTheme.colorScheme.error else Color.Unspecified,
            )
        }

        Spacer(modifier = Modifier.padding(6.dp))
        HandshakeSteps(status)

        if (status is SessionStatus.AwaitingPairingButtonPress) {
            Spacer(modifier = Modifier.padding(6.dp))
            PairingCallout(pairingProgress)
        }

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
    is SessionStatus.AwaitingPairingButtonPress -> "Waiting for you to confirm pairing on the scooter…"
    is SessionStatus.Authenticated -> "Authenticated — handshake succeeded"
    is SessionStatus.Failed -> "Failed: ${status.reason}"
}

private data class HandshakeStepInfo(val label: String)

private val HANDSHAKE_STEPS = listOf(
    HandshakeStepInfo("Find UART service"),
    HandshakeStepInfo("Exchange session key"),
    HandshakeStepInfo("Confirm pairing"),
    HandshakeStepInfo("Authenticated"),
)

/** Index of the step "current" for a given status -- everything before it is done, everything
 *  after is still pending. Mirrors the web build's stepper so both surfaces give the same
 *  at-a-glance read of where the handshake actually is. */
private fun currentStepIndex(status: SessionStatus): Int = when (status) {
    is SessionStatus.NotStarted -> -1
    is SessionStatus.LookingForUartService -> 0
    is SessionStatus.AwaitingInit -> 1
    is SessionStatus.AwaitingPairingButtonPress -> 2
    is SessionStatus.Authenticated -> 4 // past the last step -- all done
    is SessionStatus.Failed -> -1 // caller falls back to the last known-live step instead
}

/** Small horizontal step tracker: a plain status line reads the same whether the handshake is
 *  progressing normally or stuck, which is exactly what made "it just says waiting" confusing.
 *  This makes which step is active/done/failed visible at a glance. */
@Composable
private fun HandshakeSteps(status: SessionStatus) {
    val live = currentStepIndex(status)
    val lastLiveStep = remember { mutableIntStateOf(0) }
    if (status !is SessionStatus.Failed && live >= 0) lastLiveStep.value = live
    val effectiveStep = if (status is SessionStatus.Failed) lastLiveStep.value else live

    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        HANDSHAKE_STEPS.forEachIndexed { i, step ->
            val state = when {
                status is SessionStatus.Failed && i == effectiveStep -> StepState.Failed
                i < effectiveStep -> StepState.Done
                i == effectiveStep -> StepState.Active
                else -> StepState.Pending
            }
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                when (state) {
                    StepState.Done -> Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = "done",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    StepState.Active -> CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                    StepState.Failed -> Icon(
                        Icons.Filled.Cancel,
                        contentDescription = "failed",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(20.dp),
                    )
                    StepState.Pending -> Icon(
                        Icons.Filled.RadioButtonUnchecked,
                        contentDescription = "pending",
                        tint = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Spacer(modifier = Modifier.padding(2.dp))
                Text(
                    step.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = when (state) {
                        StepState.Pending -> MaterialTheme.colorScheme.outline
                        StepState.Failed -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                )
            }
        }
    }
}

private enum class StepState { Pending, Active, Done, Failed }

/** The "go press the button" callout, with a live countdown -- this is the actual fix for "it
 *  says it didn't work": the handshake IS waiting and retrying the whole time, it just never
 *  showed that, so a slow button press looked indistinguishable from a stuck/broken app. */
@Composable
private fun PairingCallout(progress: PairingProgress?) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF3A2F18)),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                "Press & hold the power / light button on the scooter now",
                style = MaterialTheme.typography.titleSmall,
                color = Color(0xFFF3D8A0),
            )
            Spacer(modifier = Modifier.padding(3.dp))
            Text(
                "It isn't stuck — the scooter is refusing to pair until you confirm physical " +
                    "presence on the scooter itself, the same as first-time setup in the official app.",
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(modifier = Modifier.padding(6.dp))
            val fraction = if (progress != null && progress.totalMs > 0) {
                (progress.remainingMs.toFloat() / progress.totalMs.toFloat()).coerceIn(0f, 1f)
            } else 1f
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth().height(6.dp),
                color = Color(0xFFE0AD4F),
                trackColor = Color(0x40000000),
            )
            Spacer(modifier = Modifier.padding(3.dp))
            Text(
                if (progress != null) {
                    "Attempt ${progress.attempt} • ${(progress.remainingMs / 1000)}s left — still sending pairing requests, this is normal."
                } else {
                    "Starting…"
                },
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
