package com.eightbp.automation.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.eightbp.automation.R
import com.eightbp.automation.core.BotController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class FloatingMenuService : Service() {

    companion object {
        private const val CHANNEL_ID = "floating_menu_channel"
        private const val NOTIFICATION_ID = 1002

        @Volatile
        var instance: FloatingMenuService? = null
            private set
    }

    private lateinit var windowManager: WindowManager
    private var floatingView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var statusJob: Job? = null
    private var runningJob: Job? = null

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = LayoutInflater.from(this).inflate(R.layout.layout_floating_menu, null)
        floatingView = view

        val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 220
        }
        layoutParams = params

        val tvStatus = view.findViewById<TextView>(R.id.tvFloatingStatus)
        val btnAction = view.findViewById<Button>(R.id.btnFloatingStop)
        val btnClose = view.findViewById<Button>(R.id.btnFloatingClose)

        btnAction.setOnClickListener {
            if (BotController.isRunning.value) {
                BotController.stopBot(this, reason = "Bấm Dừng trên menu nổi", notifyPeer = true)
            } else {
                BotController.resumeBot(this)
            }
        }

        btnClose.setOnClickListener {
            BotController.closeFloatingMenu(this)
        }

        // Hỗ trợ kéo thả menu nổi
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager.updateViewLayout(view, params)
                    true
                }

                else -> false
            }
        }

        windowManager.addView(view, params)

        statusJob = serviceScope.launch {
            BotController.statusText.collect { status ->
                tvStatus.text = status
            }
        }

        runningJob = serviceScope.launch {
            BotController.isRunning.collect { running ->
                if (running) {
                    btnAction.text = "DỪNG"
                    btnAction.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#CCDD2C00"))
                    btnClose.visibility = View.GONE
                } else {
                    btnAction.text = "TIẾP TỤC"
                    btnAction.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#CC2E7D32"))
                    btnClose.visibility = View.VISIBLE
                }
            }
        }
    }

    /**
     * Tạm thời gỡ FLAG_NOT_FOCUSABLE trên cửa sổ nổi để nhận Window Focus thao tác Clipboard trên Android 10+,
     * sau đó khôi phục lại cờ ngay lập tức.
     */
    private suspend fun <T> runWithOverlayFocus(block: (ClipboardManager) -> T): T? =
        withContext(Dispatchers.Main) {
            val view = floatingView ?: return@withContext null
            val params = layoutParams ?: return@withContext null
            val originalFlags = params.flags

            try {
                params.flags = originalFlags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                windowManager.updateViewLayout(view, params)
                view.isFocusable = true
                view.isFocusableInTouchMode = true
                view.requestFocus()

                var waited = 0
                while (!view.hasWindowFocus() && waited < 450) {
                    delay(50L)
                    waited += 50
                }
                delay(50L)

                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                block(clipboard)
            } catch (_: Exception) {
                null
            } finally {
                runCatching {
                    view.isFocusableInTouchMode = false
                    view.isFocusable = false
                    params.flags = originalFlags
                    windowManager.updateViewLayout(view, params)
                }
            }
        }

    suspend fun readClipboardNumbersWithFocus(): String? = runWithOverlayFocus { clipboard ->
        val clip = clipboard.primaryClip ?: return@runWithOverlayFocus null
        if (clip.itemCount == 0) return@runWithOverlayFocus null
        val raw = clip.getItemAt(0).coerceToText(this@FloatingMenuService)?.toString()
            ?: return@runWithOverlayFocus null
        val numbers = raw.replace(Regex("\\D"), "")
        numbers.ifEmpty { null }
    }

    suspend fun writeClipboardWithFocus(text: String): Boolean = runWithOverlayFocus { clipboard ->
        clipboard.setPrimaryClip(ClipData.newPlainText("id", text))
        true
    } == true

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        statusJob?.cancel()
        runningJob?.cancel()
        serviceScope.cancel()
        floatingView?.let {
            runCatching { windowManager.removeView(it) }
        }
        floatingView = null
        layoutParams = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Menu nổi điều khiển Bot",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("8BP Automation")
            .setContentText("Menu nổi đang hiển thị")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
    }
}
