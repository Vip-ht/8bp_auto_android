package com.eightbp.automation.core

import android.content.Context
import com.eightbp.automation.network.ConnectionState
import com.eightbp.automation.network.DeviceRole
import com.eightbp.automation.network.LanSyncManager
import com.eightbp.automation.service.BotAccessibilityService
import com.eightbp.automation.service.FloatingMenuService
import com.eightbp.automation.service.ScreenCaptureService
import kotlinx.coroutines.delay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

object LogStore {
    private const val LOG_FILE_NAME = "last_run_log.txt"

    fun clear(context: Context) {
        runCatching {
            File(context.filesDir, LOG_FILE_NAME).writeText("")
        }
    }

    fun append(context: Context, line: String) {
        runCatching {
            File(context.filesDir, LOG_FILE_NAME).appendText(line + "\n")
        }
    }

    fun readAll(context: Context): String {
        return runCatching {
            val f = File(context.filesDir, LOG_FILE_NAME)
            if (f.exists()) f.readText() else ""
        }.getOrDefault("")
    }
}

data class BotRunSummary(
    val successCount: Int,
    val needLoops: Int,
    val totalLoops: Int,
    val durationText: String
)

class BotEngine(
    private val context: Context,
    private val syncManager: LanSyncManager,
    private val onLog: (String) -> Unit,
    private val onStatusUpdate: (String) -> Unit
) {
    companion object {
        const val GAME_PACKAGE = "com.miniclip.eightballpool"
        private const val PEER_SYNC_TIMEOUT_MS = 25000L
    }

    private val stopFlag = AtomicBoolean(false)
    private val remoteResetRequested = AtomicBoolean(false)
    private val vision = VisionProcessor(context, threshold = 0.7)

    fun requestStop(reason: String = "Đã nhận lệnh dừng", notifyPeer: Boolean = true) {
        if (stopFlag.compareAndSet(false, true)) {
            log("[!] $reason")
            if (notifyPeer && syncManager.connectionState.value == ConnectionState.CONNECTED) {
                syncManager.sendStop(reason)
            }
        }
    }

    fun notifyRemoteReset(reason: String) {
        log("[!] Máy kia báo lỗi/timeout ($reason), chuẩn bị reset vòng này...")
        remoteResetRequested.set(true)
    }

    fun isStopped(): Boolean = stopFlag.get()

    private fun isStoppedOrReset(): Boolean = isStopped() || remoteResetRequested.get()

    private suspend fun smartDelay(ms: Long): Boolean {
        var remaining = ms
        while (remaining > 0L) {
            if (isStoppedOrReset()) return false
            val step = minOf(remaining, 150L)
            delay(step)
            remaining -= step
        }
        return !isStoppedOrReset()
    }

    private fun log(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val line = "[$ts] $msg"
        LogStore.append(context, line)
        onLog(line)
    }

    private suspend fun waitAndClick(
        acc: BotAccessibilityService,
        capture: ScreenCaptureService,
        templatePath: String,
        timeoutSec: Int = 10,
        roi: IntArray? = null
    ): Boolean {
        log("Đang chờ tìm '$templatePath'...")
        val deadline = System.currentTimeMillis() + timeoutSec * 1000L

        while (System.currentTimeMillis() < deadline) {
            if (isStopped() || remoteResetRequested.get()) return false
            if (syncManager.connectionState.value != ConnectionState.CONNECTED) {
                log("[!] Mất kết nối LAN với máy kia.")
                return false
            }

            val bmp = capture.captureBitmap()
            val coords = try {
                vision.findTemplate(bmp, templatePath, roi)
            } finally {
                bmp?.recycle()
            }

            if (coords != null) {
                log("Đã thấy '$templatePath' tại (${coords.first}, ${coords.second}), đang click!")
                acc.tap(coords.first, coords.second)
                return true
            }

            delay(500L)
        }

        log("Timeout! Không thấy '$templatePath' sau ${timeoutSec}s.")
        return false
    }

    private suspend fun reset(acc: BotAccessibilityService) {
        log("Đang về Home và mở Thông tin ứng dụng để xóa dữ liệu...")
        acc.goHome()
        delay(1000L)
        acc.openAppInfo(GAME_PACKAGE)
        delay(2000L)

        // TODO: Phần thao tác click xóa dữ liệu trên màn hình App Info (sẽ tinh chỉnh chi tiết sau)
        // Thử tìm node theo text phổ biến trên Android (tiếng Việt & tiếng Anh)
        val storageClicked = acc.clickNodeByTexts(
            listOf("Lưu trữ", "Bộ nhớ", "Storage", "Storage & cache")
        )
        if (storageClicked) {
            delay(1000L)
            val clearClicked = acc.clickNodeByTexts(
                listOf("Xóa dữ liệu", "Xoá dữ liệu", "Clear data", "Clear storage")
            )
            if (clearClicked) {
                delay(1000L)
                acc.clickNodeByTexts(listOf("OK", "Xóa", "Xoá", "Delete"))
                delay(1000L)
            }
        } else {
            log("[Cảnh báo] Chưa tự tìm thấy nút Lưu trữ/Xóa dữ liệu trên giao diện App Info.")
        }

        acc.goHome()
        delay(2000L)
    }

    private suspend fun abortStepAndSync(loopIndex: Int, reason: String) {
        if (!isStopped() && !remoteResetRequested.get()) {
            syncManager.sendResetSync(loopIndex, reason)
        }
    }

    suspend fun runBot(role: DeviceRole, deeplink: String, needLoops: Int): BotRunSummary {
        stopFlag.set(false)
        remoteResetRequested.set(false)
        LogStore.clear(context)

        val acc = BotAccessibilityService.instance
        val capture = ScreenCaptureService.instance
        if (acc == null || capture == null || !ScreenCaptureService.isReady()) {
            log("[LỖI] Chưa bật đủ quyền Accessibility hoặc Chụp màn hình!")
            return BotRunSummary(0, needLoops, 0, "0 giờ 0 phút")
        }

        val startTime = System.currentTimeMillis()
        var total = 0
        var successCount = 0
        var summary = BotRunSummary(0, needLoops, 0, "0 giờ 0 phút")

        log("Khởi tạo Bot - Vai trò: ${role.displayName} | Số vòng: $needLoops")

        try {
            while (successCount < needLoops && !isStopped()) {
                if (syncManager.connectionState.value != ConnectionState.CONNECTED) {
                    log("[!] Mất kết nối LAN với máy kia. Dừng Bot.")
                    break
                }

                total += 1
                remoteResetRequested.set(false)
                syncManager.clearLoopSignals()
                onStatusUpdate("Vòng $successCount/$needLoops. Tổng $total")
                log("===== VÒNG LẶP THỨ $total | THÀNH CÔNG $successCount =====")

                reset(acc)
                if (isStopped()) break

                // Đồng bộ 2 máy trước khi mở game
                syncManager.sendState(total, "RESET_DONE")
                if (!syncManager.awaitPeerState(total, "RESET_DONE", PEER_SYNC_TIMEOUT_MS, ::isStoppedOrReset)) {
                    log("[!] Máy kia timeout ở bước Reset.")
                    continue
                }

                // --- BƯỚC 1: BẮT ĐẦU ---
                log("-> [Vòng ${successCount + 1}] Đang mở game qua deeplink")
                acc.openDeepLink(deeplink, GAME_PACKAGE)
                if (!smartDelay(5000L)) { reset(acc); continue }

                // --- BƯỚC 2: Tạo tk guest ---
                log("-> [Vòng ${successCount + 1}] Tạo tài khoản Guest")
                if (role == DeviceRole.DEV1) {
                    if (!waitAndClick(acc, capture, "caches/Accept.png", 10, intArrayOf(1205, 1095, 1740, 1240))) {
                        abortStepAndSync(total, "DEV1 Accept timeout"); reset(acc); continue
                    }
                    delay(500L)
                    if (!waitAndClick(acc, capture, "caches/Guest.png", 10, intArrayOf(2143, 1150, 2550, 1265))) {
                        abortStepAndSync(total, "DEV1 Guest timeout"); reset(acc); continue
                    }
                    syncManager.sendState(total, "DEV1_GUEST_DONE")
                    if (!syncManager.awaitPeerState(total, "DEV2_GUEST_DONE", 30000L, ::isStoppedOrReset)) {
                        reset(acc); continue
                    }
                } else {
                    if (!syncManager.awaitPeerState(total, "DEV1_GUEST_DONE", 30000L, ::isStoppedOrReset)) {
                        reset(acc); continue
                    }
                    // Đảm bảo 2 thao tác click Guest.png cách nhau ít nhất 10 giây
                    if (!smartDelay(10000L)) { reset(acc); continue }
                    if (!waitAndClick(acc, capture, "caches/Accept.png", 10, intArrayOf(1205, 1095, 1740, 1240))) {
                        abortStepAndSync(total, "DEV2 Accept timeout"); reset(acc); continue
                    }
                    delay(500L)
                    if (!waitAndClick(acc, capture, "caches/Guest.png", 10, intArrayOf(2143, 1150, 2550, 1265))) {
                        abortStepAndSync(total, "DEV2 Guest timeout"); reset(acc); continue
                    }
                    syncManager.sendState(total, "DEV2_GUEST_DONE")
                    if (!smartDelay(5000L)) { reset(acc); continue }
                }

                // --- BƯỚC 3: Bắn bi vàng ---
                if (!waitAndClick(acc, capture, "caches/Start.png", 10, intArrayOf(1375, 1028, 1584, 1135))) {
                    abortStepAndSync(total, "Start timeout"); reset(acc); continue
                }
                delay(500L)
                acc.tap(2233, 866)
                delay(500L)
                acc.swipe(2427, 850, 2407, 330, 500L)
                //acc.swipe(2422, 829, 2702, 148, 500L) // kéo cơ
                delay(2000L)
                acc.tap(122, 527)
                delay(150L)
                acc.swipe(122, 527, 130, 1082, 500L) // kéo lực

                // --- BƯỚC 4: Game đầu ---
                log("-> [Vòng ${successCount + 1}] Game 0")
                if (!waitAndClick(acc, capture, "caches/Letgo.png", 10, intArrayOf(1340, 1030, 1610, 1125))) {
                    abortStepAndSync(total, "Letgo timeout"); reset(acc); continue
                }
                delay(2500L)
                acc.tap(1568, 573)
                delay(500L)
                acc.tap(2220, 934)
                delay(500L)
                acc.tap(1485, 1160)
                delay(10000L)

                if (!waitAndClick(acc, capture, "caches/Exit.png", 10, intArrayOf(35, 40, 194, 145))) {
                    abortStepAndSync(total, "Exit0 timeout"); reset(acc); continue
                }
                delay(500L)
                acc.tap(200, 597)
                delay(1000L)
                acc.tap(1237, 993)

                if (!waitAndClick(acc, capture, "caches/Letgo2.png", 10, intArrayOf(1330, 1120, 1624, 1221))) {
                    abortStepAndSync(total, "Letgo2 timeout"); reset(acc); continue
                }
                delay(1000L)
                acc.tap(327, 716)
                delay(500L)

                // --- BƯỚC 5: Kết bạn ---
                if (role == DeviceRole.DEV1) {
                    if (!waitAndClick(acc, capture, "caches/GetID1.png", 10, intArrayOf(215, 43, 258, 90))) {
                        abortStepAndSync(total, "GetID1 timeout"); reset(acc); continue
                    }
                    delay(2500L)
                    if (!waitAndClick(acc, capture, "caches/pr5.png", 10, intArrayOf(255, 35, 510, 120))) {
                        abortStepAndSync(total, "Profile timeout"); reset(acc); continue
                    }
                    //acc.tap(382, 76)
                    if (!waitAndClick(acc, capture, "caches/GetID2.png", 10, intArrayOf(695, 1120, 770, 1204))) {
                        abortStepAndSync(total, "GetID2 timeout"); reset(acc); continue
                    }
                    delay(500L)
                    val copiedId = FloatingMenuService.instance?.readClipboardNumbersWithFocus()
                        ?: acc.getClipboardNumbers()
                    if (copiedId.isNullOrBlank()) {
                        log("[!] Không đọc được ID từ bộ nhớ tạm!")
                        abortStepAndSync(total, "Clipboard ID empty"); reset(acc); continue
                    }
                    log("-> [Vòng ${successCount + 1}] Đã copy ID ($copiedId), đợi Máy 2 hỏi ID...")
                    if (!syncManager.awaitPeerState(total, "READY_FOR_ID", PEER_SYNC_TIMEOUT_MS, ::isStoppedOrReset)) {
                        abortStepAndSync(total, "Wait READY_FOR_ID timeout"); reset(acc); continue
                    }
                    log("-> [Vòng ${successCount + 1}] Máy 2 đã sẵn sàng -> gửi ID: $copiedId")
                    syncManager.sendIdData(total, copiedId)
                    delay(300L)
                    acc.tap(82, 102)

                    waitAndClick(acc, capture, "caches/Add2.png", 15, intArrayOf(910, 32, 1000, 170))
                    syncManager.sendState(total, "DEV1_ADD_DONE")
                } else {
                    if (!waitAndClick(acc, capture, "caches/Add1.png", 15, intArrayOf(470, 1290, 600, 1395))) {
                        abortStepAndSync(total, "Add1 timeout"); reset(acc); continue
                    }
                    delay(1500L)
                    acc.tap(2705, 1338)
                    delay(1500L)
//                    acc.tap(2000, 255)
//                    delay(1500L)

                    syncManager.sendState(total, "READY_FOR_ID")
                    val receivedId = syncManager.awaitIdData(total, PEER_SYNC_TIMEOUT_MS, ::isStoppedOrReset)
                    if (receivedId.isNullOrBlank()) {
                        log("[!] Timeout chờ ID từ Máy 1!")
                        abortStepAndSync(total, "Await ID timeout"); reset(acc); continue
                    }
                    log("-> [Vòng ${successCount + 1}] Nhận ID từ Máy 1: $receivedId")
                    val copiedOk = FloatingMenuService.instance?.writeClipboardWithFocus(receivedId)
                        ?: run { acc.setClipboardText(receivedId); true }
                    log("-> Đã đưa ID vào clipboard Máy 2: $copiedOk")
                    // Nếu bạn bấm nút Dán của game theo tọa độ, có thể thay acc.inputText(...) bằng acc.tap(x, y)
                    if (!waitAndClick(acc, capture, "caches/Paste.png", 10, intArrayOf(2400, 220, 2460, 280))) {
                        abortStepAndSync(total, "Paste timeout"); reset(acc); continue
                    }
//                    delay(1500L)
//                    acc.tap(2680, 250)
                    delay(1500L)
                    acc.tap(2560, 538)

                    if (!syncManager.awaitPeerState(total, "DEV1_ADD_DONE", PEER_SYNC_TIMEOUT_MS, ::isStoppedOrReset)) {
                        reset(acc); continue
                    }
                }
                delay(500L)

                // --- BƯỚC 6: game 1 ---
                log("-> [Vòng ${successCount + 1}] game 1")
                if (role == DeviceRole.DEV2) {
                    acc.tap(2560, 538) // thách đấu
                    delay(1500L)
                    acc.swipe(100, 778, 2834, 789, 500L) // vuốt bàn
                    delay(1000L)
                    acc.tap(698, 786) // chọn london
                    delay(1000L)
                    acc.tap(90, 94) // back
                    delay(1000L)
                    acc.tap(90, 94) // back
                    delay(1000L)
                    acc.tap(531, 1335) // mở lại bạn bè
                    delay(1500L)
                    acc.tap(2040, 269) // xóa kb
                    delay(1000L)
                    acc.tap(1714, 1036) // xác nhận
                    delay(1000L)
                    acc.tap(90, 94) // back
                    syncManager.sendState(total, "G1_CHALLENGED")
                } else {
                    if (!syncManager.awaitPeerState(total, "G1_CHALLENGED", PEER_SYNC_TIMEOUT_MS, ::isStoppedOrReset)) {
                        reset(acc); continue
                    }
                }

                if (!waitAndClick(acc, capture, "caches/Accept2.png", 10, intArrayOf(1890, 93, 2152, 185))) {
                    abortStepAndSync(total, "G1 Accept2 timeout"); reset(acc); continue
                }
                if (!smartDelay(10000L)) { reset(acc); continue }

                if (role == DeviceRole.DEV2) {
                    if (!waitAndClick(acc, capture, "caches/Exit.png", 10, intArrayOf(35, 40, 194, 145))) {
                        abortStepAndSync(total, "G1 Exit timeout"); reset(acc); continue
                    }
                    delay(1000L)
                    acc.tap(200, 597)
                    delay(1500L)
                    acc.tap(1237, 993)
                    if (!smartDelay(1500L)) { reset(acc); continue }
                    acc.tap(354, 729) // mở 1v1 load poolpass
                    if (!smartDelay(10000L)) { reset(acc); continue }
                    waitAndClick(acc, capture, "caches/Back.png", 10, intArrayOf(30, 30, 105, 120))
                    syncManager.sendState(total, "G1_DONE")
                } else {
                    waitAndClick(acc, capture, "caches/Win1.png", 15, intArrayOf(2425, 55, 2554, 167))
                    delay(1000L)
                    acc.tap(123, 1332)
                    if (!syncManager.awaitPeerState(total, "G1_DONE", PEER_SYNC_TIMEOUT_MS, ::isStoppedOrReset)) {
                        reset(acc); continue
                    }
                }
                if (!smartDelay(8000L)) { reset(acc); continue }

                // --- BƯỚC 7: game 2 ---
                log("-> [Vòng ${successCount + 1}] game 2")
                if (!playSimpleMatch(
                        acc, capture, role, total,
                        challenger = DeviceRole.DEV2,
                        leaver = DeviceRole.DEV2,
                        openFriendsWithTemplate = true,
                        checkLv3OnWinner = true,
                        tag = "G2"
                    )
                ) {
                    reset(acc); continue
                }

                // --- BƯỚC 8: game 3 ---
                log("-> [Vòng ${successCount + 1}] game 3")
                if (!playSimpleMatch(
                        acc, capture, role, total,
                        challenger = DeviceRole.DEV2,
                        leaver = DeviceRole.DEV2,
                        openFriendsWithTemplate = false,
                        checkLv3OnWinner = false,
                        tag = "G3"
                    )
                ) {
                    reset(acc); continue
                }

                // --- BƯỚC 9: game 4 ---
                log("-> [Vòng ${successCount + 1}] game 4")
                if (!playSimpleMatch(
                        acc, capture, role, total,
                        challenger = DeviceRole.DEV2,
                        leaver = DeviceRole.DEV1,
                        openFriendsWithTemplate = false,
                        checkLv3OnWinner = false,
                        tag = "G4"
                    )
                ) {
                    reset(acc); continue
                }

                // --- BƯỚC 10: game 5 ---
                log("-> [Vòng ${successCount + 1}] game 5")
                if (!playSimpleMatch(
                        acc, capture, role, total,
                        challenger = DeviceRole.DEV1,
                        leaver = DeviceRole.DEV1,
                        openFriendsWithTemplate = false,
                        checkLv3OnWinner = true,
                        tag = "G5"
                    )
                ) {
                    reset(acc); continue
                }

                // --- BƯỚC 11: game 6 ---
                log("-> [Vòng ${successCount + 1}] game 6")
                if (!playSimpleMatch(
                        acc, capture, role, total,
                        challenger = DeviceRole.DEV1,
                        leaver = DeviceRole.DEV1,
                        openFriendsWithTemplate = false,
                        checkLv3OnWinner = false,
                        tag = "G6"
                    )
                ) {
                    reset(acc); continue
                }

                // --- BƯỚC 12: HOÀN THÀNH VÒNG ---
                successCount += 1
                log("-> [Vòng $successCount] Hoàn thành, đang reset")
                //reset(acc)
            }
        } finally {
            val elapsedSec = ((System.currentTimeMillis() - startTime) / 1000L).toInt()
            val hours = elapsedSec / 3600
            val minutes = (elapsedSec % 3600) / 60
            val durationText = "$hours giờ $minutes phút"
            summary = BotRunSummary(successCount, needLoops, total, durationText)
            log("-> Đã hoàn thành. Tổng cộng: $total, thành công: $successCount")
            log("-> Tổng thời gian chạy: $durationText")
            vision.release()
        }
        return summary
    }

    private suspend fun playSimpleMatch(
        acc: BotAccessibilityService,
        capture: ScreenCaptureService,
        role: DeviceRole,
        loop: Int,
        challenger: DeviceRole,
        leaver: DeviceRole,
        openFriendsWithTemplate: Boolean,
        checkLv3OnWinner: Boolean,
        tag: String
    ): Boolean {
        val winner = if (leaver == DeviceRole.DEV1) DeviceRole.DEV2 else DeviceRole.DEV1

        if (role == challenger) {
            if (openFriendsWithTemplate) {
                if (!waitAndClick(acc, capture, "caches/Add1.png", 10, intArrayOf(470, 1290, 600, 1395))) {
                    abortStepAndSync(loop, "$tag Add1 timeout"); return false
                }
            } else {
                acc.tap(327, 1335)
            }
            delay(1000L)
            acc.tap(2562, 110)
            delay(1000L)
            acc.tap(2648, 350)
            delay(1500L)
            acc.swipe(100, 778, 2834, 789, 500L)
            delay(1000L)
            acc.tap(698, 786)
            syncManager.sendState(loop, "${tag}_CHALLENGED")
        } else {
            if (!syncManager.awaitPeerState(loop, "${tag}_CHALLENGED", PEER_SYNC_TIMEOUT_MS, ::isStoppedOrReset)) {
                return false
            }
        }

        if (!waitAndClick(acc, capture, "caches/Accept2.png", 10, intArrayOf(1890, 93, 2152, 185))) {
            abortStepAndSync(loop, "$tag Accept2 timeout"); return false
        }
        if (!smartDelay(10000L)) return false

        if (role == leaver) {
            if (!waitAndClick(acc, capture, "caches/Exit2.png", 10, intArrayOf(35, 45, 145, 135))) {
                abortStepAndSync(loop, "$tag Exit2 timeout"); return false
            }
            delay(500L)
            acc.tap(200, 597)
            delay(1000L)
            acc.tap(1237, 993)
            syncManager.sendState(loop, "${tag}_LEFT")
        } else {
            if (!syncManager.awaitPeerState(loop, "${tag}_LEFT", PEER_SYNC_TIMEOUT_MS, ::isStoppedOrReset)) {
                return false
            }
        }

        if (!smartDelay(5000L)) return false
        if (role == winner) {
            if (checkLv3OnWinner) {
                if (!waitAndClick(acc, capture, "caches/Lv3.png", 10, intArrayOf(1365, 996, 1588, 1100))) {
                    abortStepAndSync(loop, "$tag Lv3 timeout"); return false
                }
                delay(1000L)
                acc.tap(114, 1306)
            } else {
                acc.tap(123, 1332)
            }
            syncManager.sendState(loop, "${tag}_DONE")
        } else {
            if (!syncManager.awaitPeerState(loop, "${tag}_DONE", PEER_SYNC_TIMEOUT_MS, ::isStoppedOrReset)) {
                return false
            }
        }
        return smartDelay(3000L)
    }
}
