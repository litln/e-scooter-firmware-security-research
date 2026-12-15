package com.scooterlab.bletoolkit.ui.device

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.scooterlab.bletoolkit.ble.ConnectionState
import com.scooterlab.bletoolkit.ui.BleToolkitViewModel
import com.scooterlab.bletoolkit.ui.inspector.InspectorTab
import com.scooterlab.bletoolkit.ui.logconsole.LogTab
import com.scooterlab.bletoolkit.ui.ninebot.NinebotStatusTab

private val TAB_TITLES = listOf("Status (Ninebot)", "GATT Inspector", "Log")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceScreen(viewModel: BleToolkitViewModel, address: String, onBack: () -> Unit) {
    val session = remember(address) { viewModel.sessionFor(address) }

    if (session == null) {
        Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
            Text("No scanned device found for $address -- go back and scan again (the device object is only available right after a scan result, Android doesn't let you reconstruct it from a bare address).")
        }
        return
    }

    LaunchedEffect(address) { viewModel.connect(address) }

    val connectionState by session.gatt.state.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(session.deviceName ?: address) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            Text(
                text = "Connection: " + connectionStateLabel(connectionState),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            TabRow(selectedTabIndex = selectedTab) {
                TAB_TITLES.forEachIndexed { index, title ->
                    Tab(selected = selectedTab == index, onClick = { selectedTab = index }, text = { Text(title) })
                }
            }
            when (selectedTab) {
                0 -> NinebotStatusTab(session, connectionState)
                1 -> InspectorTab(session.gatt)
                2 -> LogTab(session.gatt)
            }
        }
    }
}

private fun connectionStateLabel(state: ConnectionState): String = when (state) {
    is ConnectionState.Disconnected -> "Disconnected"
    is ConnectionState.Connecting -> "Connecting…"
    is ConnectionState.Connected -> "Connected, discovering services…"
    is ConnectionState.DiscoveringServices -> "Discovering services…"
    is ConnectionState.Ready -> "Ready"
    is ConnectionState.Failed -> "Failed: ${state.reason}"
}
