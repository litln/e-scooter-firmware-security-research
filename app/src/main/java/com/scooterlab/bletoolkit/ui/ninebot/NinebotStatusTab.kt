package com.scooterlab.bletoolkit.ui.ninebot

import androidx.compose.foundation.background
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
import com.scooterlab.bletoolkit.protocol.NinebotRegistersV2
import com.scooterlab.bletoolkit.protocol.PairingProgress
import com.scooterlab.bletoolkit.protocol.SessionStatus
import com.scooterlab.bletoolkit.protocol.SessionStatusV2
import com.scooterlab.bletoolkit.ui.DeviceSession
import kotlinx.coroutines.launch

/**
 * The actual "does BLE auth work" screen for Ninebot/Segway scooters: runs the real INIT/PING/
 * PAIR handshake (see [com.scooterlab.bletoolkit.protocol.NinebotSession]), then lets you read
 * the (small, deliberately-curated) register set in [NinebotRegisters] and write the writable
 * ones. If the legacy handshake gets no answer at all (the signature of a newer, Encryption2-
 * speaking vehicle such as a Max G3 rather than something actually broken), this tab
 * automatically retries with [com.scooterlab.bletoolkit.protocol.NinebotSessionV2] instead --
 * see [isNoAnswer] below for exactly which failures trigger that.
 */
@Composable
fun NinebotStatusTab(session: DeviceSession, connectionState: ConnectionState) {
    var usingV2 by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }

    val legacyStatus by session.ninebot.status.collectAsState()
    val v2Status by session.ninebotV2.status.collectAsState()
    val legacyPairing by session.ninebot.pairingProgress.collectAsState()
    val v2Pairing by session.ninebotV2.pairingProgress.collectAsState()
    val results by session.registerResults.collectAsState()
    val resultsV2 by session.registerResultsV2.collectAsState()
    val scope = rememberCoroutineScope()

    val view = if (usingV2) viewForV2(v2Status) else viewForLegacy(legacyStatus)
    val pairingProgress = if (usingV2) v2Pairing else legacyPairing

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                enabled = connectionState is ConnectionState.Ready && !view.authenticated,
                onClick = {
                    started = true
                    scope.launch {
                        usingV2 = false
                        val result = session.ninebot.start(session.deviceName)
                        if (result is SessionStatus.Failed && isNoAnswer(result.reason)) {
                            session.gatt.note("No answer on the legacy protocol -- trying the newer Encryption2 protocol used by the Max G3 and similar models...")
                            usingV2 = true
                            session.ninebotV2.start(session.deviceName)
                        }
                    }
                },
            ) { Text("Run auth handshake") }
            Text(view.label, color = if (view.failed) MaterialTheme.colorScheme.error else Color.Unspecified)
            if (started) ProtocolBadge(usingV2)
        }

        Spacer(modifier = Modifier.padding(6.dp))
        HandshakeSteps(view)

        if (view.waitingForButton) {
            Spacer(modifier = Modifier.padding(6.dp))
            PairingCallout(pairingProgress)
        }

        Spacer(modifier = Modifier.padding(4.dp))

        if (!usingV2) {
            LazyColumn(modifier = Modifier.fillMaxWidth()) {
                items(NinebotRegisters.DASHBOARD, key = { it.id }) { desc ->
                    RegisterRow(
                        id = desc.id,
                        label = desc.label,
                        writable = desc.writable,
                        result = results[desc.id],
                        enabled = view.authenticated,
                        onRead = {
                            scope.launch {
                                session.recordResult(desc, session.ninebot.readRegister(desc))
                            }
                        },
                        onWrite = { value ->
                            scope.launch {
                                session.ninebot.writeRegisterLe16(desc, value).onSuccess {
                                    session.recordResult(desc, session.ninebot.readRegister(desc))
                                }.onFailure {
                                    session.recordResult(desc, Result.failure(it))
                                }
                            }
                        },
                    )
                }
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxWidth()) {
                items(NinebotRegistersV2.DASHBOARD, key = { it.id }) { desc ->
                    RegisterRow(
                        id = desc.id,
                        label = desc.label,
                        writable = desc.writable,
                        result = resultsV2[desc.id],
                        enabled = view.authenticated,
                        onRead = {
                            scope.launch {
                                session.recordResultV2(desc, session.ninebotV2.readRegister(desc))
                            }
                        },
                        onWrite = { value ->
                            scope.launch {
                                session.ninebotV2.writeRegisterLe16(desc, value).onSuccess {
                                    session.recordResultV2(desc, session.ninebotV2.readRegister(desc))
                                }.onFailure {
                                    session.recordResultV2(desc, Result.failure(it))
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ProtocolBadge(isV2: Boolean) {
    val bg = if (isV2) Color(0xFF3A2F5C) else MaterialTheme.colorScheme.secondaryContainer
    val fg = if (isV2) Color(0xFFC3A9F0) else MaterialTheme.colorScheme.onSecondaryContainer
    Text(
        if (isV2) "ENCRYPTION2" else "LEGACY",
        style = MaterialTheme.typography.labelSmall,
        color = fg,
        modifier = Modifier
            .background(bg, RoundedCornerShape(999.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

@Composable
private fun RegisterRow(
    id: String,
    label: String,
    writable: Boolean,
    result: Result<String>?,
    enabled: Boolean,
    onRead: () -> Unit,
    onWrite: (Int) -> Unit,
) {
    var writeValue by remember(id) { mutableStateOf("") }

    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(modifier = Modifier.padding(8.dp)) {
            Text(label)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = enabled, onClick = onRead) { Text("Read") }
                if (writable) {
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

/** Legacy fail() reasons that mean "nothing answered at all" rather than "answered, but then
 *  something else went wrong" (pairing timeout, bad auth) -- only these are worth silently
 *  retrying on the newer Encryption2 protocol, since a vehicle that got further than this IS
 *  speaking the legacy protocol and switching away from it would just be confusing. */
private fun isNoAnswer(reason: String): Boolean =
    reason.contains("Nordic UART service") || reason.contains("No response to INIT")

/** Protocol-agnostic view of a handshake's current status, so [HandshakeSteps] and the rest of
 *  this screen don't need to branch on which sealed class produced it. */
private data class HandshakeView(
    val stepIndex: Int,
    val label: String,
    val failed: Boolean,
    val authenticated: Boolean,
    val waitingForButton: Boolean,
)

private fun viewForLegacy(status: SessionStatus): HandshakeView = when (status) {
    is SessionStatus.NotStarted -> HandshakeView(-1, "Not started", false, false, false)
    is SessionStatus.LookingForUartService -> HandshakeView(0, "Looking for Nordic UART service…", false, false, false)
    is SessionStatus.AwaitingInit -> HandshakeView(1, "Exchanging session key (INIT)…", false, false, false)
    is SessionStatus.AwaitingPairingButtonPress -> HandshakeView(2, "Waiting for you to confirm pairing on the scooter…", false, false, true)
    is SessionStatus.Authenticated -> HandshakeView(4, "Authenticated — handshake succeeded", false, true, false)
    is SessionStatus.Failed -> HandshakeView(-1, "Failed: ${status.reason}", true, false, false)
}

private fun viewForV2(status: SessionStatusV2): HandshakeView = when (status) {
    is SessionStatusV2.NotStarted -> HandshakeView(-1, "Not started", false, false, false)
    is SessionStatusV2.LookingForService -> HandshakeView(0, "Looking for the Ninebot/Nordic UART service (Encryption2)…", false, false, false)
    is SessionStatusV2.ExchangingChallenge -> HandshakeView(1, "Exchanging the pairing challenge (PRE_COMM)…", false, false, false)
    is SessionStatusV2.AwaitingPairingButtonPress -> HandshakeView(2, "Waiting for you to confirm pairing on the scooter…", false, false, true)
    is SessionStatusV2.Authenticating -> HandshakeView(3, "Verifying the pairing password (AUTH)…", false, false, false)
    is SessionStatusV2.Authenticated -> HandshakeView(4, "Authenticated — handshake succeeded", false, true, false)
    is SessionStatusV2.Failed -> HandshakeView(-1, "Failed: ${status.reason}", true, false, false)
}

private data class HandshakeStepInfo(val label: String)

private val HANDSHAKE_STEPS = listOf(
    HandshakeStepInfo("Find UART service"),
    HandshakeStepInfo("Exchange session key"),
    HandshakeStepInfo("Confirm pairing"),
    HandshakeStepInfo("Authenticated"),
)

/** Small horizontal step tracker: a plain status line reads the same whether the handshake is
 *  progressing normally or stuck, which is exactly what made "it just says waiting" confusing.
 *  This makes which step is active/done/failed visible at a glance. Shared across both
 *  protocols via [HandshakeView] -- AUTHENTICATING (Encryption2's distinct AUTH phase) lands on
 *  the same step index as "Authenticated" since the legacy protocol has no separate visible
 *  phase for it. */
@Composable
private fun HandshakeSteps(view: HandshakeView) {
    val lastLiveStep = remember { mutableIntStateOf(0) }
    if (!view.failed && view.stepIndex >= 0) lastLiveStep.intValue = view.stepIndex
    val effectiveStep = if (view.failed) lastLiveStep.intValue else view.stepIndex

    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        HANDSHAKE_STEPS.forEachIndexed { i, step ->
            val state = when {
                view.failed && i == effectiveStep -> StepState.Failed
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
