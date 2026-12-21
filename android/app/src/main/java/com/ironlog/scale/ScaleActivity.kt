package com.ironlog.scale

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ironlog.scale.ui.IronTheme
import com.ironlog.scale.ui.MainViewModel
import com.ironlog.scale.ui.SettingsScreen
import com.ironlog.scale.ui.WeighScreen
import kotlinx.coroutines.launch

/** Scale details (profile, pairing, Health Connect, Bluetooth log), opened from the Scale card on Iron Log's Weight tab. */
class ScaleActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    private val blePermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasBle() = blePermissions.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { IronTheme { App() } }
    }

    override fun onResume() {
        super.onResume()
        if (hasBle()) vm.scale.start()
        vm.syncAll()
    }

    override fun onPause() {
        super.onPause()
        vm.scale.stop()
    }

    @Composable
    private fun App() {
        val ui by vm.ui.collectAsStateWithLifecycle()
        val scale by vm.scale.state.collectAsStateWithLifecycle()
        var tab by rememberSaveable { mutableIntStateOf(1) }
        val scope = rememberCoroutineScope()

        val bleLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (hasBle()) vm.scale.start()
        }
        val enableBt = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (hasBle()) vm.scale.start()
        }
        val hcLauncher = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) {
            scope.launch { vm.refreshHealth(); vm.syncAll() }
        }
        LaunchedEffect(Unit) { if (!hasBle()) bleLauncher.launch(blePermissions) }

        Scaffold(
            bottomBar = {
                NavigationBar {
                    NavigationBarItem(tab == 0, { tab = 0 }, { Icon(Icons.Filled.Home, null) }, label = { Text("Weigh") })
                    NavigationBarItem(tab == 1, { tab = 1 }, { Icon(Icons.Filled.Settings, null) }, label = { Text("Settings") })
                }
            }
        ) { pad ->
            Box(Modifier.padding(pad)) {
                when (tab) {
                    0 -> WeighScreen(
                        ui = ui, scale = scale, hasBle = hasBle(),
                        askBle = { bleLauncher.launch(blePermissions) },
                        enableBluetooth = { enableBt.launch(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)) },
                        retry = { vm.scale.stop(); vm.scale.start() },
                        goSettings = { tab = 1 },
                        done = { finish() },
                    )
                    else -> SettingsScreen(
                        ui = ui, scale = scale, vm = vm,
                        askHealth = { hcLauncher.launch(vm.health.permissions) },
                        openHealthConnect = {
                            runCatching {
                                startActivity(Intent("androidx.health.ACTION_HEALTH_CONNECT_SETTINGS"))
                            }.recoverCatching {
                                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(
                                    "market://details?id=com.google.android.apps.healthdata")))
                            }
                        },
                    )
                }
            }
        }
    }
}
