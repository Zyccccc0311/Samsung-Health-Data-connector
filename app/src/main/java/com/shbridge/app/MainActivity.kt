package com.shbridge.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import com.shbridge.app.ui.BridgeScreen
import com.shbridge.app.ui.BridgeViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: BridgeViewModel by viewModels()

    private val hcPermissionLauncher = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        viewModel.onHealthConnectPermissionsResult(granted)
    }

    private val hcAuditPermissionLauncher = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        viewModel.onAuditPermissionResult(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val colorScheme = lightColorScheme(
            primary = Color(0xFF0E7490),
            secondary = Color(0xFF0369A1),
            tertiary = Color(0xFF0F766E)
        )

        setContent {
            MaterialTheme(colorScheme = colorScheme) {
                val uiState by viewModel.uiState.collectAsState()
                BridgeScreen(
                    state = uiState,
                    onRefreshStatus = { viewModel.refreshStatus() },
                    onRequestSamsungPermissions = {
                        viewModel.requestSamsungPermissions(this)
                    },
                    onRequestHcPermissions = {
                        val perms = viewModel.getRequiredHealthConnectPermissions()
                        if (perms.isNotEmpty()) {
                            hcPermissionLauncher.launch(perms)
                        } else {
                            viewModel.onEmptyHealthConnectPermissionRequest()
                        }
                    },
                    onOpenHcSettings = {
                        openHealthConnectSettings()
                    },
                    onAuditTodaySteps = {
                        viewModel.requestOrRunTodayStepsAudit { perms ->
                            hcAuditPermissionLauncher.launch(perms)
                        }
                    },
                    onToggleCategory = { viewModel.toggleCategory(it) },
                    onSelectPreset = { viewModel.selectPreset(it) },
                    onSelectRange = { viewModel.selectRange(it) },
                    onStartSync = { viewModel.startManualSync() },
                    onClearLogs = { viewModel.clearLogs() },
                    onDismissCrashTrace = { viewModel.dismissCrashTrace() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshStatus()
    }

    private fun openHealthConnectSettings() {
        val intent = Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)
        runCatching { startActivity(intent) }
    }
}
