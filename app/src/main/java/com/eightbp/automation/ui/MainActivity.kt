package com.eightbp.automation.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.eightbp.automation.core.BotController
import com.eightbp.automation.databinding.ActivityMainBinding
import com.eightbp.automation.network.ConnectionState
import com.eightbp.automation.network.DeviceRole
import com.eightbp.automation.network.TelegramRemoteManager
import com.eightbp.automation.service.BotAccessibilityService
import com.eightbp.automation.service.RemoteListenerService
import com.eightbp.automation.service.ScreenCaptureService
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val prefs by lazy { getSharedPreferences("bot_prefs", Context.MODE_PRIVATE) }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svcIntent = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svcIntent)
            } else {
                startService(svcIntent)
            }
            Toast.makeText(this, "Đã cấp quyền chụp màn hình", Toast.LENGTH_SHORT).show()
            updatePermissionButtons()
        } else {
            Toast.makeText(this, "Bạn chưa cấp quyền chụp màn hình", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        BotController.init(this)
        loadSavedSettings()
        setupListeners()
        observeState()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionButtons()
        val ip = BotController.syncManager.getLocalIpAddress()
        val hostId = TelegramRemoteManager.getHostId(this)
        binding.tvLocalIp.text = "IP máy này: $ip | Host ID: $hostId"
    }

    private fun loadSavedSettings() {
        binding.etPeerIp.setText(prefs.getString("peer_ip", ""))
        binding.etDeeplink.setText(prefs.getString("deeplink", ""))
        binding.etLoops.setText(prefs.getInt("loops", 25).toString())
        val savedRole = prefs.getString("role", DeviceRole.DEV1.name)
        if (savedRole == DeviceRole.DEV2.name) {
            binding.rbDev2.isChecked = true
            BotController.syncManager.localRole = DeviceRole.DEV2
        } else {
            binding.rbDev1.isChecked = true
            BotController.syncManager.localRole = DeviceRole.DEV1
        }
    }

    private fun saveSettings() {
        val role = selectedRole()
        val loops = binding.etLoops.text.toString().toIntOrNull() ?: 25
        prefs.edit()
            .putString("peer_ip", binding.etPeerIp.text.toString().trim())
            .putString("deeplink", binding.etDeeplink.text.toString().trim())
            .putInt("loops", loops)
            .putString("role", role.name)
            .apply()
    }

    private fun selectedRole(): DeviceRole {
        return if (binding.rbDev2.isChecked) DeviceRole.DEV2 else DeviceRole.DEV1
    }

    private fun setupListeners() {
        binding.btnPermAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnPermOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
        }

        binding.btnPermCapture.setOnClickListener {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
        }

        binding.rgRole.setOnCheckedChangeListener { _, _ ->
            val role = selectedRole()
            BotController.syncManager.localRole = role
            if (BotController.syncManager.connectionState.value == ConnectionState.CONNECTED) {
                BotController.syncManager.sendHello()
            }
            saveSettings()
        }

        binding.btnHost.setOnClickListener {
            BotController.syncManager.localRole = selectedRole()
            BotController.syncManager.startAsHost()
        }

        binding.btnConnect.setOnClickListener {
            val ip = binding.etPeerIp.text.toString().trim()
            if (ip.isBlank()) {
                Toast.makeText(this, "Vui lòng nhập IP máy Host", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            saveSettings()
            BotController.syncManager.localRole = selectedRole()
            BotController.syncManager.connectToHost(ip)
        }

        binding.btnScanLan.setOnClickListener {
            BotController.syncManager.scanLanHosts(this)
            Toast.makeText(this, "Đang quét thiết bị Host trong mạng LAN...", Toast.LENGTH_SHORT).show()
        }

        binding.btnStart.setOnClickListener {
            startAutomation(alsoStartPeer = true)
        }

        binding.btnStop.setOnClickListener {
            BotController.stopBot(this, reason = "Người dùng bấm Dừng", notifyPeer = true)
        }

        binding.swTelegramRemote.isChecked = TelegramRemoteManager.isListening.value
        binding.swTelegramRemote.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                if (!TelegramRemoteManager.isConfigured()) {
                    binding.swTelegramRemote.isChecked = false
                    Toast.makeText(
                        this,
                        "Chưa điền TELEGRAM_BOT_TOKEN & TELEGRAM_CHAT_ID trong file .env!",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnCheckedChangeListener
                }
                val svc = Intent(this, RemoteListenerService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc)
                } else {
                    startService(svc)
                }
            } else {
                stopService(Intent(this, RemoteListenerService::class.java))
            }
        }
    }

    private fun startAutomation(alsoStartPeer: Boolean) {
        if (!BotAccessibilityService.isEnabled()) {
            Toast.makeText(this, "Vui lòng bật quyền Hỗ trợ (Accessibility)!", Toast.LENGTH_SHORT).show()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Vui lòng cấp quyền Menu nổi (Overlay)!", Toast.LENGTH_SHORT).show()
            return
        }
        if (!ScreenCaptureService.isReady()) {
            Toast.makeText(this, "Vui lòng cấp quyền Chụp màn hình!", Toast.LENGTH_SHORT).show()
            return
        }
        if (BotController.syncManager.connectionState.value != ConnectionState.CONNECTED) {
            Toast.makeText(this, "Cần ghép đôi LAN 2 thiết bị trước khi chạy!", Toast.LENGTH_SHORT).show()
            return
        }

        val role = selectedRole()
        val peerRole = BotController.syncManager.peerInfo.value?.role
        if (peerRole == role) {
            Toast.makeText(this, "Hai máy đang chọn trùng vai trò (${role.name})!", Toast.LENGTH_LONG).show()
            return
        }

        val deeplink = binding.etDeeplink.text.toString().trim()
        val loops = binding.etLoops.text.toString().toIntOrNull()
        if (loops == null || loops <= 0) {
            Toast.makeText(this, "Số vòng lặp phải là số nguyên dương!", Toast.LENGTH_SHORT).show()
            return
        }

        saveSettings()
        BotController.startBot(
            context = this,
            role = role,
            deeplink = deeplink,
            loops = loops,
            alsoStartPeer = alsoStartPeer
        )

        // Ẩn cửa sổ chính khi bắt đầu chạy (menu nổi trong suốt sẽ hiển thị)
        moveTaskToBack(true)
    }

    private fun observeState() {
        lifecycleScope.launch {
            BotController.syncManager.connectionState.collect { state ->
                val peer = BotController.syncManager.peerInfo.value
                binding.tvLanStatus.text = if (state == ConnectionState.CONNECTED && peer != null) {
                    "Đã kết nối: ${peer.name} (${peer.ip}) - ${peer.role.displayName}"
                } else {
                    "Trạng thái: ${state.label}"
                }
                binding.tvLanStatus.setTextColor(
                    if (state == ConnectionState.CONNECTED) Color.parseColor("#2E7D32")
                    else Color.parseColor("#D84315")
                )
            }
        }

        lifecycleScope.launch {
            BotController.syncManager.peerInfo.collect { peer ->
                val state = BotController.syncManager.connectionState.value
                if (state == ConnectionState.CONNECTED && peer != null) {
                    binding.tvLanStatus.text =
                        "Đã kết nối: ${peer.name} (${peer.ip}) - ${peer.role.displayName}"
                }
            }
        }

        lifecycleScope.launch {
            BotController.syncManager.discoveredHosts.collect { hosts ->
                if (hosts.isNotEmpty()) {
                    val labels = hosts.map { "${it.name} (${it.ip}) - ${it.role.name}" }.toTypedArray()
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Chọn máy Host trong LAN")
                        .setItems(labels) { _, idx ->
                            val chosen = hosts[idx]
                            binding.etPeerIp.setText(chosen.ip)
                            BotController.syncManager.localRole = selectedRole()
                            BotController.syncManager.connectToHost(chosen.ip)
                        }
                        .setNegativeButton("Đóng", null)
                        .show()
                }
            }
        }

        lifecycleScope.launch {
            BotController.isRunning.collect { running ->
                binding.btnStart.isEnabled = !running
                binding.btnStop.isEnabled = running
                if (running && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                    moveTaskToBack(true)
                }
            }
        }

        lifecycleScope.launch {
            BotController.logText.collect { text ->
                binding.tvLog.text = text
                binding.svLog.post {
                    binding.svLog.fullScroll(View.FOCUS_DOWN)
                }
            }
        }
    }

    private fun updatePermissionButtons() {
        val accOk = BotAccessibilityService.isEnabled()
        val overlayOk = Settings.canDrawOverlays(this)
        val capOk = ScreenCaptureService.isReady()

        binding.btnPermAccessibility.text = if (accOk) "Hỗ trợ ✓" else "Hỗ trợ"
        binding.btnPermOverlay.text = if (overlayOk) "Menu nổi ✓" else "Menu nổi"
        binding.btnPermCapture.text = if (capOk) "Chụp MH ✓" else "Chụp MH"
    }
}
