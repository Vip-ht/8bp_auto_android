package com.eightbp.automation.core

import android.content.Context
import android.content.Intent
import android.os.Build
import com.eightbp.automation.network.ConnectionState
import com.eightbp.automation.network.DeviceRole
import com.eightbp.automation.network.LanSyncManager
import com.eightbp.automation.network.TelegramRemoteManager
import com.eightbp.automation.service.FloatingMenuService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

object BotController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val syncManager = LanSyncManager()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning

    private val _statusText = MutableStateFlow("Sẵn sàng")
    val statusText: StateFlow<String> = _statusText

    private val _logText = MutableStateFlow("")
    val logText: StateFlow<String> = _logText

    private var currentEngine: BotEngine? = null
    private var botJob: Job? = null
    private var initialized = false

    // Lưu cấu hình gần nhất để bấm "TIẾP TỤC" ngay trên menu nổi
    private var lastRole: DeviceRole = DeviceRole.DEV1
    private var lastDeeplink: String = ""
    private var lastLoops: Int = 25

    fun init(context: Context) {
        if (initialized) return
        initialized = true

        val appCtx = context.applicationContext
        TelegramRemoteManager.getHostId(appCtx)
        _logText.value = LogStore.readAll(appCtx)

        syncManager.onLog = { line ->
            appendLog(appCtx, line)
        }

        syncManager.onRemoteStartRequested = { remoteLink, remoteLoops ->
            appendLog(appCtx, "[LAN] Nhận lệnh BẮT ĐẦU / TIẾP TỤC từ máy kia")
            if (!_isRunning.value) {
                val linkToUse = remoteLink.ifBlank { lastDeeplink }
                val loopsToUse = if (remoteLoops > 0) remoteLoops else lastLoops
                startBot(
                    context = appCtx,
                    role = syncManager.localRole,
                    deeplink = linkToUse,
                    loops = loopsToUse,
                    alsoStartPeer = false
                )
            }
        }

        syncManager.onRemoteStopRequested = { reason ->
            appendLog(appCtx, "[LAN] Nhận lệnh DỪNG từ máy kia: $reason")
            stopBot(appCtx, reason = "Dừng theo máy kia: $reason", notifyPeer = false)
        }

        syncManager.onRemoteResetRequested = { _, reason ->
            currentEngine?.notifyRemoteReset(reason)
        }

        syncManager.onPeerLost = { reason ->
            appendLog(appCtx, "[LAN] $reason")
            if (TelegramRemoteManager.isListening.value) {
                TelegramRemoteManager.sendMessage("⚠️ Mất kết nối LAN: $reason")
            }
            if (_isRunning.value) {
                stopBot(appCtx, reason = reason, notifyPeer = false)
            }
        }
    }

    fun appendLog(context: Context, line: String) {
        LogStore.append(context.applicationContext, line)
        val current = _logText.value
        val updated = if (current.isEmpty()) line else "$current\n$line"
        _logText.value = if (updated.length > 12000) updated.takeLast(12000) else updated
    }

    fun startBot(
        context: Context,
        role: DeviceRole,
        deeplink: String,
        loops: Int,
        alsoStartPeer: Boolean = false
    ) {
        if (_isRunning.value) return
        val appCtx = context.applicationContext

        if (syncManager.connectionState.value != ConnectionState.CONNECTED) {
            appendLog(appCtx, "[LỖI] Chưa ghép đôi LAN với thiết bị còn lại!")
            return
        }

        lastRole = role
        lastDeeplink = deeplink
        lastLoops = loops

        syncManager.localRole = role
        if (alsoStartPeer) {
            syncManager.sendStart(deeplink, loops)
        }

        _isRunning.value = true
        _statusText.value = "${role.name} | Đang chạy"
        _logText.value = ""

        val engine = BotEngine(
            context = appCtx,
            syncManager = syncManager,
            onLog = { line ->
                val current = _logText.value
                val updated = if (current.isEmpty()) line else "$current\n$line"
                _logText.value = if (updated.length > 12000) updated.takeLast(12000) else updated
            },
            onStatusUpdate = { status ->
                _statusText.value = status
            }
        )
        currentEngine = engine

        // Hiện menu nổi trong suốt
        val overlayIntent = Intent(appCtx, FloatingMenuService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appCtx.startForegroundService(overlayIntent)
        } else {
            appCtx.startService(overlayIntent)
        }

        botJob = scope.launch(Dispatchers.Default) {
            var summary = BotRunSummary(0, loops, 0, "0 giờ 0 phút")
            try {
                summary = engine.runBot(role, deeplink, loops)
            } finally {
                _isRunning.value = false
                _statusText.value = "${role.name} | Đã dừng"
                currentEngine = null
                if (TelegramRemoteManager.isListening.value) {
                    TelegramRemoteManager.sendMessage(
                        "✅ Bot đã dừng / hoàn tất (${role.name}) — Thành công: ${summary.successCount}/${summary.needLoops} (Tổng: ${summary.totalLoops}, ${summary.durationText})"
                    )
                }
                // Giữ menu nổi để người dùng có thể bấm "TIẾP TỤC" hoặc tự bấm "×" đóng
            }
        }
    }

    fun resumeBot(context: Context) {
        if (_isRunning.value) return
        startBot(
            context = context,
            role = lastRole,
            deeplink = lastDeeplink,
            loops = lastLoops,
            alsoStartPeer = true
        )
    }

    fun stopBot(
        context: Context,
        reason: String = "Người dùng bấm Dừng",
        notifyPeer: Boolean = true
    ) {
        val appCtx = context.applicationContext
        currentEngine?.requestStop(reason, notifyPeer)
        if (currentEngine == null && notifyPeer && syncManager.connectionState.value == ConnectionState.CONNECTED) {
            syncManager.sendStop(reason)
        }
        if (_isRunning.value) {
            _statusText.value = "Đang dừng..."
        }
    }

    fun closeFloatingMenu(context: Context) {
        val appCtx = context.applicationContext
        if (_isRunning.value) {
            stopBot(appCtx, reason = "Đóng menu nổi", notifyPeer = true)
        }
        appCtx.stopService(Intent(appCtx, FloatingMenuService::class.java))
    }
}
