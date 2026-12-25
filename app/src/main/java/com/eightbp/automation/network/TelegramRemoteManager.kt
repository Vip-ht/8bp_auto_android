package com.eightbp.automation.network

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import com.eightbp.automation.BuildConfig
import com.eightbp.automation.core.BotController
import com.eightbp.automation.service.BotAccessibilityService
import com.eightbp.automation.service.ScreenCaptureService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object TelegramRemoteManager {

    private const val DEFAULT_REMOTE_LOOPS = 23

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollingJob: Job? = null

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening

    @Volatile
    private var cachedHostId: String = ""

    private val token: String get() = BuildConfig.TELEGRAM_BOT_TOKEN.trim()
    private val allowedChatId: String get() = BuildConfig.TELEGRAM_CHAT_ID.trim()

    fun isConfigured(): Boolean = token.isNotBlank() && allowedChatId.isNotBlank()

    @SuppressLint("HardwareIds")
    fun getHostId(context: Context): String {
        val androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID
        ).orEmpty()
        val resolved = if (androidId.length >= 4) {
            androidId.takeLast(4).uppercase()
        } else {
            Build.MODEL.replace(Regex("[^A-Za-z0-9]"), "").take(4).uppercase().ifEmpty { "HOST" }
        }
        cachedHostId = resolved
        return resolved
    }

    fun start(context: Context) {
        if (!isConfigured()) {
            BotController.appendLog(
                context,
                "[Telegram] Chưa cấu hình TELEGRAM_BOT_TOKEN hoặc TELEGRAM_CHAT_ID trong file .env"
            )
            return
        }
        if (pollingJob?.isActive == true) return

        val appCtx = context.applicationContext
        val hostId = getHostId(appCtx)
        _isListening.value = true
        BotController.appendLog(appCtx, "[Telegram] Bắt đầu lắng nghe lệnh từ xa (Host ID: $hostId)")

        pollingJob = scope.launch {
            var lastHandledUpdateId = fetchLatestUpdateId()
            sendMessage(
                "🤖 Máy Host [$hostId - ${Build.MODEL}] đã sẵn sàng!\n" +
                    "• /devices : xem các máy đang online\n" +
                    "• /status [$hostId] : xem trạng thái\n" +
                    "• /run $hostId <deeplink> [số_vòng] : chạy (mặc định $DEFAULT_REMOTE_LOOPS)\n" +
                    "• /stop [$hostId] : dừng cặp máy"
            )

            while (isActive) {
                try {
                    // Giữ nguyên hàng đợi trên Telegram (không tăng offset lên latest+1) để nhiều máy Host
                    // dùng chung 1 Bot đều đọc được cùng 1 tin nhắn; chỉ dọn khi danh sách quá dài (>80).
                    val urlStr =
                        "https://api.telegram.org/bot$token/getUpdates?limit=100&timeout=25&allowed_updates=%5B%22message%22%5D"
                    val response = httpGet(urlStr, readTimeoutMs = 30000)
                    if (response != null) {
                        val json = JSONObject(response)
                        if (json.optBoolean("ok", false)) {
                            val results = json.optJSONArray("result")
                            if (results != null) {
                                for (i in 0 until results.length()) {
                                    val update = results.getJSONObject(i)
                                    val updateId = update.optLong("update_id", 0L)
                                    if (updateId <= lastHandledUpdateId) continue
                                    lastHandledUpdateId = updateId

                                    val msg = update.optJSONObject("message") ?: continue
                                    val chatId = msg.optJSONObject("chat")?.optLong("id")?.toString().orEmpty()
                                    if (chatId != allowedChatId) continue

                                    val text = msg.optString("text", "").trim()
                                    if (text.isNotEmpty()) {
                                        handleCommand(appCtx, hostId, text)
                                    }
                                }

                                // Nếu hàng đợi gần đầy 100 tin, chỉ dọn bớt các tin cũ hẳn (giữ lại 20 tin cuối)
                                if (results.length() >= 85) {
                                    val trimOffset = results.getJSONObject(results.length() - 20).optLong("update_id", 0L)
                                    if (trimOffset > 0) {
                                        httpGet("https://api.telegram.org/bot$token/getUpdates?offset=$trimOffset&limit=1", 5000)
                                    }
                                }
                            }
                        }
                    }
                    delay(800L)
                } catch (_: Exception) {
                    delay(3000L)
                }
            }
        }
    }

    fun stop() {
        pollingJob?.cancel()
        pollingJob = null
        _isListening.value = false
    }

    private fun fetchLatestUpdateId(): Long {
        return try {
            val resp = httpGet("https://api.telegram.org/bot$token/getUpdates?limit=100", 10000)
                ?: return 0L
            val json = JSONObject(resp)
            val arr = json.optJSONArray("result") ?: return 0L
            if (arr.length() > 0) {
                arr.getJSONObject(arr.length() - 1).optLong("update_id", 0L)
            } else {
                0L
            }
        } catch (_: Exception) {
            0L
        }
    }

    private fun buildStatusSummary(appCtx: Context, hostId: String): String {
        val localIp = BotController.syncManager.getLocalIpAddress()
        val localRole = BotController.syncManager.localRole.name
        val lanState = BotController.syncManager.connectionState.value.label
        val peer = BotController.syncManager.peerInfo.value
        val peerText = if (peer != null) "${peer.name} (${peer.ip}) - ${peer.role.name}" else "Chưa ghép đôi"
        val botState = BotController.statusText.value
        return "📱 Host ID: $hostId (${Build.MODEL})\n" +
            "• IP / Vai trò: $localIp ($localRole)\n" +
            "• LAN: $lanState\n" +
            "• Máy cặp: $peerText\n" +
            "• Trạng thái: $botState"
    }

    private fun handleCommand(appCtx: Context, hostId: String, rawText: String) {
        val parts = rawText.trim().split(Regex("\\s+"))
        if (parts.isEmpty()) return
        val cmd = parts[0].lowercase()

        when (cmd) {
            "/devices" -> {
                sendMessage(buildStatusSummary(appCtx, hostId))
            }

            "/status" -> {
                val targetId = parts.getOrNull(1)
                if (targetId != null && !targetId.equals(hostId, ignoreCase = true)) return
                sendMessage(buildStatusSummary(appCtx, hostId))
            }

            "/stop" -> {
                val targetId = parts.getOrNull(1)
                if (targetId != null && !targetId.equals(hostId, ignoreCase = true)) return
                BotController.stopBot(appCtx, reason = "Lệnh /stop từ Telegram", notifyPeer = true)
                sendMessage("🛑 [$hostId] Đã gửi lệnh DỪNG tới cả cặp máy.")
            }

            "/run" -> {
                if (parts.size < 3) {
                    // Chỉ máy đầu tiên hoặc tất cả nhắc cú pháp nếu sai định dạng
                    sendMessage("⚠️ [$hostId] Cú pháp đúng: /run <id_host> <deeplink> [số_vòng]")
                    return
                }
                val targetId = parts[1]
                if (!targetId.equals(hostId, ignoreCase = true)) return

                val deeplink = parts[2]
                val loops = parts.getOrNull(3)?.toIntOrNull()?.takeIf { it > 0 } ?: DEFAULT_REMOTE_LOOPS

                if (BotController.isRunning.value) {
                    sendMessage("⚠️ [$hostId] Bot đang chạy rồi (${BotController.statusText.value}). Gửi /stop $hostId nếu muốn dừng.")
                    return
                }
                if (BotController.syncManager.connectionState.value != ConnectionState.CONNECTED) {
                    sendMessage("❌ [$hostId] Chưa ghép đôi LAN 2 thiết bị, không thể bắt đầu.")
                    return
                }
                if (!BotAccessibilityService.isEnabled() || !ScreenCaptureService.isReady() || !Settings.canDrawOverlays(appCtx)) {
                    sendMessage("❌ [$hostId] Chưa bật đủ quyền (Hỗ trợ / Menu nổi / Chụp màn hình).")
                    return
                }

                BotController.appendLog(appCtx, "[Telegram] [$hostId] Nhận lệnh /run -> Chạy $loops vòng")
                BotController.startBot(
                    context = appCtx,
                    role = BotController.syncManager.localRole,
                    deeplink = deeplink,
                    loops = loops,
                    alsoStartPeer = true
                )
                sendMessage("🚀 [$hostId] Đã nhận lệnh!\nĐang khởi chạy $loops vòng trên cả cặp máy.")
            }
        }
    }

    fun sendMessage(text: String) {
        if (!isConfigured()) return
        val hostPrefix = cachedHostId
        val finalText = if (hostPrefix.isNotBlank() && !text.startsWith("[$hostPrefix]")) {
            "[$hostPrefix] $text"
        } else {
            text
        }
        scope.launch {
            try {
                val url = URL("https://api.telegram.org/bot$token/sendMessage")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 10000
                    readTimeout = 10000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                }
                val body = "chat_id=${URLEncoder.encode(allowedChatId, "UTF-8")}&text=${URLEncoder.encode(finalText, "UTF-8")}"
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
                conn.responseCode
                conn.disconnect()
            } catch (_: Exception) {
                // Bỏ qua lỗi mạng tạm thời khi gửi log Telegram
            }
        }
    }

    private fun httpGet(urlStr: String, readTimeoutMs: Int): String? {
        val url = URL(urlStr)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = readTimeoutMs
        }
        return try {
            if (conn.responseCode in 200..299) {
                BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            } else {
                null
            }
        } finally {
            conn.disconnect()
        }
    }
}
