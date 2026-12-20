package com.shbridge.app.ui

import android.app.Activity
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.samsung.android.sdk.health.data.error.HealthDataException
import com.samsung.android.sdk.health.data.error.ResolvablePlatformException
import com.shbridge.app.BridgeApplication
import com.shbridge.app.healthconnect.HealthConnectAvailability
import com.shbridge.app.healthconnect.HealthConnectWriter
import com.shbridge.app.model.*
import com.shbridge.app.samsung.SamsungHealthReader
import com.shbridge.app.sync.BridgeSyncManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalTime
import java.time.format.DateTimeFormatter

data class BridgeUiState(
    val samsungInstalled: Boolean = false,
    val samsungGrantedCount: Int = 0,
    val samsungRequiredCount: Int = 0,
    val samsungStatusNote: String = "未检测",
    val hcAvailability: HealthConnectAvailability = HealthConnectAvailability.UNAVAILABLE,
    val hcSkinTempSupported: Boolean = false,
    val hcGrantedCount: Int = 0,
    val hcRequiredCount: Int = 0,
    val selectedCategories: Set<MetricCategory> = MetricCategory.allSet,
    val selectedRange: SyncRangePreset = SyncRangePreset.LAST_7_DAYS,
    val results: Map<MetricCategory, MetricSyncResult> = emptyMap(),
    val isSyncing: Boolean = false,
    val logs: List<SyncLogEntry> = emptyList(),
    val lastCrashTrace: String? = null
)

class BridgeViewModel(application: Application) : AndroidViewModel(application) {

    private val samsungReader = SamsungHealthReader(application)
    private val hcWriter = HealthConnectWriter(application)
    private val syncManager = BridgeSyncManager(samsungReader, hcWriter)
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm:ss")
    private var refreshJob: Job? = null

    private val _uiState = MutableStateFlow(BridgeUiState())
    val uiState: StateFlow<BridgeUiState> = _uiState.asStateFlow()

    init {
        val lastCrash = BridgeApplication.getLastCrashTrace(application)
        if (lastCrash != null) {
            _uiState.update { it.copy(lastCrashTrace = lastCrash) }
        }
        refreshStatus()
    }

    fun dismissCrashTrace() {
        BridgeApplication.clearLastCrashTrace(getApplication())
        _uiState.update { it.copy(lastCrashTrace = null) }
    }

    fun refreshStatus() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            val selected = _uiState.value.selectedCategories
            val samsungInstalled = samsungReader.isSamsungHealthInstalled()
            val hcAvail = hcWriter.getAvailability()

            val samsungRequired = samsungReader.permissionsFor(selected)
            var samsungGrantedCount = 0
            var samsungNote = if (!samsungInstalled) "未检测到 Samsung Health" else "已安装"

            if (samsungInstalled && samsungRequired.isNotEmpty()) {
                val res = withContext(Dispatchers.IO) {
                    try {
                        Result.success(samsungReader.getGrantedPermissions(selected))
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }
                }
                res.onSuccess { granted ->
                    samsungGrantedCount = granted.size
                    samsungNote = if (granted.containsAll(samsungRequired)) {
                        "全部已授权 (${granted.size}/${samsungRequired.size})"
                    } else {
                        "已授权 ${granted.size}/${samsungRequired.size}"
                    }
                }.onFailure { err ->
                    samsungNote = "读取权限状态失败: ${err.message ?: err::class.java.simpleName}"
                }
            }

            var hcSkinTempSupported = false
            var hcRequiredCount = 0
            var hcGrantedCount = 0
            if (hcAvail == HealthConnectAvailability.AVAILABLE) {
                hcSkinTempSupported = hcWriter.isSkinTemperatureSupported()
                val hcRequired = hcWriter.writePermissionsFor(selected)
                hcRequiredCount = hcRequired.size
                val hcGranted = withContext(Dispatchers.IO) {
                    try {
                        hcWriter.getGrantedPermissions()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        emptySet()
                    }
                }
                hcGrantedCount = hcRequired.count { it in hcGranted }
            }

            _uiState.update {
                it.copy(
                    samsungInstalled = samsungInstalled,
                    samsungGrantedCount = samsungGrantedCount,
                    samsungRequiredCount = samsungRequired.size,
                    samsungStatusNote = samsungNote,
                    hcAvailability = hcAvail,
                    hcSkinTempSupported = hcSkinTempSupported,
                    hcGrantedCount = hcGrantedCount,
                    hcRequiredCount = hcRequiredCount
                )
            }
        }
    }

    fun requestSamsungPermissions(activity: Activity) {
        viewModelScope.launch {
            val selected = _uiState.value.selectedCategories
            if (selected.isEmpty()) {
                appendLog(LogLevel.WARN, "请先至少勾选一项指标再申请 Samsung Health 权限。")
                return@launch
            }
            appendLog(LogLevel.INFO, "正在向 Samsung Health 申请 ${selected.size} 类指标的只读权限...")
            val result = withContext(Dispatchers.IO) {
                try {
                    Result.success(samsungReader.requestPermissions(activity, selected))
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }
            var launchedResolution = false
            result.onSuccess { granted ->
                appendLog(LogLevel.SUCCESS, "Samsung Health 授权返回：已授予 ${granted.size} 项权限。")
            }.onFailure { err ->
                if (err is ResolvablePlatformException && err.hasResolution) {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        appendLog(LogLevel.WARN, "Samsung Health 需要平台处理（code=${err.errorCode}），正在拉起解决界面...")
                        runCatching {
                            err.resolve(activity)
                            launchedResolution = true
                        }.onFailure { resolveErr ->
                            appendLog(LogLevel.ERROR, "无法拉起 Samsung Health 解决界面: ${resolveErr.message ?: resolveErr::class.java.simpleName}")
                        }
                    } else {
                        appendLog(LogLevel.WARN, "页面已重建，请重试点击“授权三星”。")
                    }
                } else {
                    val detail = if (err is HealthDataException) {
                        "code=${err.errorCode}, ${err.errorMessage ?: err.message}"
                    } else {
                        "${err::class.java.simpleName}: ${err.message}"
                    }
                    appendLog(
                        LogLevel.ERROR,
                        "Samsung Health 授权失败：$detail（请确认已开启 Developer mode for Data Read）"
                    )
                }
            }
            if (!launchedResolution) {
                refreshStatus()
            }
        }
    }

    fun getRequiredHealthConnectPermissions(): Set<String> {
        return hcWriter.writePermissionsFor(_uiState.value.selectedCategories)
    }

    fun onEmptyHealthConnectPermissionRequest() {
        if (_uiState.value.selectedCategories.isEmpty()) {
            appendLog(LogLevel.WARN, "请先至少勾选一项指标再申请 Health Connect 写入权限。")
        } else {
            appendLog(LogLevel.WARN, "所选指标在当前设备的 Health Connect 版本下暂无可申请的写入权限（例如设备暂不支持皮肤温度）。")
        }
    }

    fun onHealthConnectPermissionsResult(granted: Set<String>) {
        val req = getRequiredHealthConnectPermissions()
        val matched = req.count { it in granted }
        appendLog(
            if (matched == req.size) LogLevel.SUCCESS else LogLevel.WARN,
            "Health Connect 授权返回：当前已授予 $matched/${req.size} 项写入权限。"
        )
        refreshStatus()
    }

    fun toggleCategory(category: MetricCategory) {
        _uiState.update { state ->
            val updated = state.selectedCategories.toMutableSet()
            if (category in updated) updated.remove(category) else updated.add(category)
            state.copy(selectedCategories = updated)
        }
        refreshStatus()
    }

    fun selectPreset(categories: Set<MetricCategory>) {
        _uiState.update { it.copy(selectedCategories = categories) }
        refreshStatus()
    }

    fun selectRange(preset: SyncRangePreset) {
        _uiState.update { it.copy(selectedRange = preset) }
    }

    fun clearLogs() {
        _uiState.update { it.copy(logs = emptyList()) }
    }

    fun startManualSync() {
        val snapshot = _uiState.value
        if (snapshot.isSyncing) return
        if (snapshot.selectedCategories.isEmpty()) {
            appendLog(LogLevel.WARN, "请至少勾选一个要同步的指标。")
            return
        }
        if (!snapshot.samsungInstalled) {
            appendLog(LogLevel.ERROR, "手机未安装 Samsung Health，无法读取数据。")
            return
        }
        if (snapshot.hcAvailability != HealthConnectAvailability.AVAILABLE) {
            appendLog(LogLevel.ERROR, "Health Connect 不可用或需要更新，无法写入数据。")
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isSyncing = true,
                    results = snapshot.selectedCategories.associateWith { cat ->
                        MetricSyncResult(cat, MetricSyncStatus.IDLE)
                    }
                )
            }

            try {
                syncManager.syncSelected(
                    selectedCategories = snapshot.selectedCategories,
                    rangeDays = snapshot.selectedRange.days,
                    onMetricUpdate = { metricResult ->
                        _uiState.update { state ->
                            state.copy(results = state.results + (metricResult.category to metricResult))
                        }
                    },
                    onLog = { level, msg ->
                        appendLog(level, msg)
                    }
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val detail = if (t is HealthDataException) {
                    "SamsungSDK(code=${t.errorCode}): ${t.errorMessage ?: t.message}"
                } else {
                    "${t::class.java.simpleName}: ${t.message}"
                }
                appendLog(LogLevel.ERROR, "同步过程异常中断: $detail")
            } finally {
                _uiState.update { it.copy(isSyncing = false) }
                refreshStatus()
            }
        }
    }

    private fun appendLog(level: LogLevel, message: String) {
        val entry = SyncLogEntry(
            timestampText = LocalTime.now().format(timeFmt),
            level = level,
            message = message
        )
        _uiState.update { state ->
            state.copy(logs = (state.logs + entry).takeLast(300))
        }
    }
}
