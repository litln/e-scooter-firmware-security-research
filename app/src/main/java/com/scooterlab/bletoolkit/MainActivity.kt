package com.scooterlab.bletoolkit

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.scooterlab.bletoolkit.ui.BleToolkitViewModel
import com.scooterlab.bletoolkit.ui.device.DeviceScreen
import com.scooterlab.bletoolkit.ui.scan.ScanScreen

class MainActivity : ComponentActivity() {
    private val viewModel: BleToolkitViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    BleToolkitApp(viewModel)
                }
            }
        }
    }
}

@Composable
fun BleToolkitApp(viewModel: BleToolkitViewModel) {
    val navController = rememberNavController()
    NavHost(navController = navController, startDestination = "scan") {
        composable("scan") {
            ScanScreen(
                viewModel = viewModel,
                onDeviceSelected = { address -> navController.navigate("device/$address") },
            )
        }
        composable(
            route = "device/{address}",
            arguments = listOf(navArgument("address") { type = NavType.StringType }),
        ) { backStackEntry ->
            val address = backStackEntry.arguments?.getString("address").orEmpty()
            DeviceScreen(viewModel = viewModel, address = address, onBack = { navController.popBackStack() })
        }
    }
}
