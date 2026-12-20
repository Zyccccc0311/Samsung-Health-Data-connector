package com.shbridge.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shbridge.app.healthconnect.HealthConnectAvailability
import com.shbridge.app.model.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BridgeScreen(
    state: BridgeUiState,
    onRefreshStatus: () -> Unit,
    onRequestSamsungPermissions: () -> Unit,
    onRequestHcPermissions: () -> Unit,
    onOpenHcSettings: () -> Unit,
    onAuditTodaySteps: () -> Unit,
    onToggleCategory: (MetricCategory) -> Unit,
    onSelectPreset: (Set<MetricCategory>) -> Unit,
    onSelectRange: (SyncRangePreset) -> Unit,
    onStartSync: () -> Unit,
    onClearLogs: () -> Unit,
    onDismissCrashTrace: () -> Unit
) {
    val clipboard = LocalClipboardManager.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "Samsung Health → Health Connect",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "个人本地同步桥接 · 供 Muse 直接读取",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onRefreshStatus, enabled = !state.isSyncing) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新状态")
                    }
                }
            )
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp, shadowElevation = 6.dp) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Button(
                        onClick = onStartSync,
                        enabled = !state.isSyncing && state.selectedCategories.isNotEmpty(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        if (state.isSyncing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(Modifier.width(10.dp))
                            Text("正在同步中，请保持在前台...")
                        } else {
                            Icon(BridgeIcons.Sync, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "立即同步所选 ${state.selectedCategories.size} 类指标（${state.selectedRange.label}）",
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 0. Last Crash Trace Diagnostic Card (if any)
            if (state.lastCrashTrace != null) {
                item {
                    CrashTraceCard(
                        trace = state.lastCrashTrace,
                        onCopy = { clipboard.setText(AnnotatedString(state.lastCrashTrace)) },
                        onDismiss = onDismissCrashTrace
                    )
                }
            }

            // 1. Connection & Permissions Card
            item {
                PermissionsStatusCard(
                    state = state,
                    onRequestSamsungPermissions = onRequestSamsungPermissions,
                    onRequestHcPermissions = onRequestHcPermissions,
                    onOpenHcSettings = onOpenHcSettings,
                    onAuditTodaySteps = onAuditTodaySteps
                )
            }

            // 2. Time Range Selector Card
            item {
                TimeRangeCard(
                    selected = state.selectedRange,
                    enabled = !state.isSyncing,
                    onSelect = onSelectRange
                )
            }

            // 3. Metric Selection Header + Preset Buttons
            item {
                MetricPresetHeader(
                    selectedCount = state.selectedCategories.size,
                    totalCount = MetricCategory.entries.size,
                    enabled = !state.isSyncing,
                    onSelectAll = { onSelectPreset(MetricCategory.allSet) },
                    onSelectGapFill = { onSelectPreset(MetricCategory.gapFillSet) },
                    onClearAll = { onSelectPreset(emptySet()) }
                )
            }

            // 4. Metric Category Checklist
            items(MetricCategory.entries, key = { it.name }) { category ->
                MetricRowCard(
                    category = category,
                    checked = category in state.selectedCategories,
                    result = state.results[category],
                    enabled = !state.isSyncing,
                    onToggle = { onToggleCategory(category) }
                )
            }

            // 5. Notes & Caveats Card
            item {
                UsageTipsCard()
            }

            // 6. Sync Logs Card
            item {
                SyncLogsCard(
                    logs = state.logs,
                    onCopy = {
                        val text = state.logs.joinToString("\n") {
                            "[${it.timestampText}][${it.level}] ${it.message}"
                        }
                        clipboard.setText(AnnotatedString(text))
                    },
                    onClear = onClearLogs
                )
            }

            item { Spacer(Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun CrashTraceCard(
    trace: String,
    onCopy: () -> Unit,
    onDismiss: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "检测到上次闪退日志（点右侧复制）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                Row {
                    IconButton(onClick = onCopy) {
                        Icon(
                            BridgeIcons.ContentCopy,
                            contentDescription = "复制闪退日志",
                            tint = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            BridgeIcons.DeleteSweep,
                            contentDescription = "清除",
                            tint = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }
            Text(
                text = trace.lines().take(12).joinToString("\n"),
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                ),
                color = MaterialTheme.colorScheme.onErrorContainer
            )
        }
    }
}

@Composable
private fun PermissionsStatusCard(
    state: BridgeUiState,
    onRequestSamsungPermissions: () -> Unit,
    onRequestHcPermissions: () -> Unit,
    onOpenHcSettings: () -> Unit,
    onAuditTodaySteps: () -> Unit
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "1. 双端连接与授权状态",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )

            // Samsung Health status
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Samsung Health（只读）", fontWeight = FontWeight.Medium)
                    Text(
                        text = state.samsungStatusNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.samsungInstalled && state.samsungGrantedCount >= state.samsungRequiredCount && state.samsungRequiredCount > 0) {
                            Color(0xFF15803D)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                Spacer(Modifier.width(8.dp))
                FilledTonalButton(
                    onClick = onRequestSamsungPermissions,
                    enabled = state.samsungInstalled && !state.isSyncing
                ) {
                    Text("授权三星")
                }
            }

            HorizontalDivider()

            // Health Connect status
            val hcStatusText = when (state.hcAvailability) {
                HealthConnectAvailability.AVAILABLE -> {
                    val skinNote = if (state.hcSkinTempSupported) "支持皮肤温度" else "暂不支持皮肤温度"
                    "已授权 ${state.hcGrantedCount}/${state.hcRequiredCount} 项写入 · $skinNote"
                }
                HealthConnectAvailability.UPDATE_REQUIRED -> "Health Connect 需要更新"
                HealthConnectAvailability.UNAVAILABLE -> "当前设备不支持 Health Connect"
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text("Health Connect（写入）", fontWeight = FontWeight.Medium)
                    Text(
                        text = hcStatusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.hcAvailability == HealthConnectAvailability.AVAILABLE &&
                            state.hcGrantedCount >= state.hcRequiredCount &&
                            state.hcRequiredCount > 0
                        ) {
                            Color(0xFF15803D)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = onRequestHcPermissions,
                        enabled = state.hcAvailability == HealthConnectAvailability.AVAILABLE && !state.isSyncing,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("授权 HC", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onAuditTodaySteps,
                        enabled = state.hcAvailability == HealthConnectAvailability.AVAILABLE &&
                            !state.isSyncing &&
                            !state.isAuditingSteps,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (state.isAuditingSteps) "对账中..." else "步数对账", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onOpenHcSettings,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("HC 设置", maxLines = 1)
                    }
                }
            }

            if (state.samsungHcConflictCount > 0) {
                Surface(
                    color = Color(0xFFFEF3C7),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "⚠️ 检测到三星健康仍开启了 ${state.samsungHcConflictCount} 项重叠的 HC 写入权限，会导致步数/热量在 HC 与 Muse 中虚高。请点「设置」关闭三星健康的 HC 写入权限并清理其旧记录。",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF92400E),
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun TimeRangeCard(
    selected: SyncRangePreset,
    enabled: Boolean,
    onSelect: (SyncRangePreset) -> Unit
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "2. 选择同步时间范围",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SyncRangePreset.entries.forEach { preset ->
                    FilterChip(
                        selected = preset == selected,
                        onClick = { if (enabled) onSelect(preset) },
                        enabled = enabled,
                        label = { Text(preset.label) }
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricPresetHeader(
    selectedCount: Int,
    totalCount: Int,
    enabled: Boolean,
    onSelectAll: () -> Unit,
    onSelectGapFill: () -> Unit,
    onClearAll: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "3. 选择要同步的指标 ($selectedCount/$totalCount)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AssistChip(
                onClick = onSelectAll,
                enabled = enabled,
                label = { Text("全选（全量接管）") }
            )
            AssistChip(
                onClick = onSelectGapFill,
                enabled = enabled,
                label = { Text("仅原生缺失项") }
            )
            AssistChip(
                onClick = onClearAll,
                enabled = enabled,
                label = { Text("清空") }
            )
        }
    }
}

@Composable
private fun MetricRowCard(
    category: MetricCategory,
    checked: Boolean,
    result: MetricSyncResult?,
    enabled: Boolean,
    onToggle: () -> Unit
) {
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onToggle),
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = { if (enabled) onToggle() },
                enabled = enabled
            )
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = category.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (category.nativeSyncOftenMissing) {
                        Spacer(Modifier.width(6.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(MaterialTheme.colorScheme.secondaryContainer)
                                .padding(horizontal = 5.dp, vertical = 1.dp)
                        ) {
                            Text(
                                text = "原生常缺",
                                style = MaterialTheme.typography.labelSmall,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                }
                Text(
                    text = category.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (result != null && result.message.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    val statusColor = when (result.status) {
                        MetricSyncStatus.SUCCESS -> Color(0xFF15803D)
                        MetricSyncStatus.ERROR -> MaterialTheme.colorScheme.error
                        MetricSyncStatus.SKIPPED -> Color(0xFFB45309)
                        MetricSyncStatus.SYNCING -> MaterialTheme.colorScheme.primary
                        MetricSyncStatus.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Text(
                        text = result.message,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (result != null) {
                Spacer(Modifier.width(8.dp))
                when (result.status) {
                    MetricSyncStatus.SYNCING -> CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp
                    )
                    MetricSyncStatus.SUCCESS -> Icon(
                        Icons.Default.CheckCircle,
                        contentDescription = "成功",
                        tint = Color(0xFF15803D),
                        modifier = Modifier.size(20.dp)
                    )
                    MetricSyncStatus.SKIPPED -> Icon(
                        Icons.Default.Warning,
                        contentDescription = "跳过",
                        tint = Color(0xFFB45309),
                        modifier = Modifier.size(20.dp)
                    )
                    MetricSyncStatus.ERROR -> Icon(
                        BridgeIcons.Error,
                        contentDescription = "错误",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(20.dp)
                    )
                    MetricSyncStatus.IDLE -> Unit
                }
            }
        }
    }
}

@Composable
private fun UsageTipsCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
        )
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                Icons.Default.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "防重复与指标边界说明",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "• 幂等去重：本工具写入 Health Connect 的每条记录都带固定 clientRecordId，反复点击同步不会产生重复数据。\n" +
                        "• 避免与三星原生重复：若选择「全选（全量接管）」，建议在 Health Connect 设置中关闭 Samsung Health 的写入权限；若保留三星原生同步，可点「仅原生缺失项」。\n" +
                        "• 三星未开放指标：HRV 与呼吸率目前未在 Samsung Health Data SDK 中开放；静息心率通过睡眠期心率第 10 百分位近似推算。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SyncLogsCard(
    logs: List<SyncLogEntry>,
    onCopy: () -> Unit,
    onClear: () -> Unit
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "同步日志 (${logs.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Row {
                    IconButton(onClick = onCopy, enabled = logs.isNotEmpty()) {
                        Icon(BridgeIcons.ContentCopy, contentDescription = "复制日志")
                    }
                    IconButton(onClick = onClear, enabled = logs.isNotEmpty()) {
                        Icon(BridgeIcons.DeleteSweep, contentDescription = "清空日志")
                    }
                }
            }
            if (logs.isEmpty()) {
                Text(
                    text = "暂无同步记录。完成双端授权后点击底部按钮开始手动同步。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    logs.asReversed().take(50).forEach { entry ->
                        val color = when (entry.level) {
                            LogLevel.SUCCESS -> Color(0xFF15803D)
                            LogLevel.WARN -> Color(0xFFB45309)
                            LogLevel.ERROR -> MaterialTheme.colorScheme.error
                            LogLevel.INFO -> MaterialTheme.colorScheme.onSurface
                        }
                        Text(
                            text = "[${entry.timestampText}] ${entry.message}",
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp
                            ),
                            color = color
                        )
                    }
                }
            }
        }
    }
}
