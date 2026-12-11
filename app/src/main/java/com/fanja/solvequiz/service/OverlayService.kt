package com.fanja.solvequiz.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.fanja.solvequiz.R
import com.fanja.solvequiz.data.OverlayStatus
import com.fanja.solvequiz.data.QuizStateBus
import com.fanja.solvequiz.data.SecurePrefs
import com.fanja.solvequiz.data.TriggerMode
import com.fanja.solvequiz.network.AiClient
import com.fanja.solvequiz.ocr.ScreenCaptureManager
import com.fanja.solvequiz.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Foreground service hosting the compact, draggable floating pill controller.
 * Semi-transparent when idle, opaque when active/scanning or dragged.
 */
class OverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var windowManager: WindowManager
    private lateinit var rootContainer: LinearLayout
    private lateinit var overlayView: LinearLayout
    private lateinit var answerBadge: TextView
    private lateinit var errorDetailCard: TextView
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var playPauseBtn: ImageButton
    private lateinit var layoutParams: WindowManager.LayoutParams
    private var isErrorExpanded = false
    private var currentFullError: String? = null
    private var answerResetJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        createNotificationChannel()
        startForegroundWithType()
        ScreenCaptureManager.activateIfPending(this)

        buildOverlayPill()
        QuizStateBus.setOverlayRunning(true)

        val prefs = SecurePrefs(applicationContext)
        val provider = prefs.getProvider()
        val apiKey = prefs.getApiKey(provider)
        QuizStateBus.setTriggerMode(prefs.getTriggerMode())
        serviceScope.launch {
            AiClient.prewarm(provider, apiKey)
        }

        observeState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_ACTIVATE_CAPTURE) {
            startForegroundWithType()
            ScreenCaptureManager.activateIfPending(this)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        QuizStateBus.setOverlayRunning(false)
        ScreenCaptureManager.release()
        if (::rootContainer.isInitialized && rootContainer.isAttachedToWindow) {
            windowManager.removeView(rootContainer)
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startForegroundWithType() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val type = if (ScreenCaptureManager.hasTokenOrActive()) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildOverlayPill() {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
        }

        val pillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999).toFloat()
            colors = intArrayOf(
                Color.parseColor("#F20F172A"),
                Color.parseColor("#F21E293B")
            )
            orientation = GradientDrawable.Orientation.LEFT_RIGHT
            setStroke(dp(1), Color.parseColor("#3DFFFFFF"))
        }

        overlayView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg
            elevation = dp(10).toFloat()
            alpha = IDLE_ALPHA
            setPadding(dp(7), dp(6), dp(8), dp(6))
        }

        // Action button: Play/Pause in AUTO mode, or Scan in MANUAL mode
        playPauseBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_pill_pause)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                colors = intArrayOf(
                    Color.parseColor("#3B82F6"),
                    Color.parseColor("#2563EB")
                )
                orientation = GradientDrawable.Orientation.TOP_BOTTOM
            }
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(7), dp(7), dp(7), dp(7))
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            contentDescription = "Scan atau Play/Pause"
            setOnClickListener {
                if (QuizStateBus.triggerMode.value == TriggerMode.MANUAL) {
                    QuizStateBus.triggerManualScan()
                } else {
                    QuizStateBus.setPaused(!QuizStateBus.isPaused.value)
                }
            }
        }

        // Status indicator dot
        statusDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#4ADE80"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                marginStart = dp(10)
                marginEnd = dp(6)
            }
        }

        // Real-time status label (tap when Error to expand/collapse full detail)
        statusText = TextView(this).apply {
            text = "Idle"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
            maxWidth = dp(150)
            setOnClickListener {
                if (currentFullError != null) {
                    isErrorExpanded = !isErrorExpanded
                    errorDetailCard.visibility = if (isErrorExpanded) View.VISIBLE else View.GONE
                }
            }
        }

        // Single glowing answer badge shown only when Answered (e.g., "A", "C", "E")
        answerBadge = TextView(this).apply {
            text = ""
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-bold", Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#22C55E"))
            }
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                marginEnd = dp(8)
            }
        }

        // Quick close button
        val closeBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_pill_close)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#18FFFFFF"))
            }
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(5), dp(5), dp(5), dp(5))
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
            contentDescription = "Tutup Overlay"
            setOnClickListener { stopSelf() }
        }

        overlayView.addView(playPauseBtn)
        overlayView.addView(statusDot)
        overlayView.addView(statusText)
        overlayView.addView(answerBadge)
        overlayView.addView(closeBtn)

        errorDetailCard = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.parseColor("#FECACA"))
            textSize = 11.5f
            setPadding(dp(12), dp(8), dp(12), dp(8))
            maxWidth = dp(280)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#F21F1215"))
                setStroke(dp(1), Color.parseColor("#66F87171"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
            setOnClickListener {
                isErrorExpanded = false
                visibility = View.GONE
            }
        }

        rootContainer.addView(overlayView)
        rootContainer.addView(errorDetailCard)

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(24)
            y = dp(120)
        }

        attachDragListener()
        windowManager.addView(rootContainer, layoutParams)
    }

    private fun attachDragListener() {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        overlayView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = layoutParams.x
                    initialY = layoutParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    overlayView.alpha = ACTIVE_ALPHA
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) {
                        isDragging = true
                        layoutParams.x = initialX + dx
                        layoutParams.y = initialY + dy
                        windowManager.updateViewLayout(rootContainer, layoutParams)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        overlayView.performClick()
                    }
                    val currentStatus = QuizStateBus.status.value
                    overlayView.alpha =
                        if (currentStatus is OverlayStatus.Idle || currentStatus is OverlayStatus.Paused) {
                            IDLE_ALPHA
                        } else {
                            ACTIVE_ALPHA
                        }
                    true
                }
                else -> false
            }
        }
    }

    private fun observeState() {
        serviceScope.launch {
            combine(
                QuizStateBus.isPaused,
                QuizStateBus.status,
                QuizStateBus.triggerMode
            ) { paused, status, mode ->
                Triple(paused, status, mode)
            }.collectLatest { (paused, status, mode) ->
                playPauseBtn.setImageResource(
                    when {
                        mode == TriggerMode.MANUAL -> R.drawable.ic_pill_scan
                        paused -> R.drawable.ic_pill_play
                        else -> R.drawable.ic_pill_pause
                    }
                )

                val (label, dotColor, targetAlpha) = when (status) {
                    is OverlayStatus.Idle -> Triple(
                        if (mode == TriggerMode.MANUAL) "Manual" else "Idle",
                        "#4ADE80",
                        IDLE_ALPHA
                    )
                    is OverlayStatus.Paused -> Triple("Paused", "#94A3B8", IDLE_ALPHA)
                    is OverlayStatus.Scanning -> Triple("Scanning...", "#FACC15", ACTIVE_ALPHA)
                    is OverlayStatus.Answered -> Triple(
                        "Answered • ${status.latencyMs}ms",
                        "#38BDF8",
                        ACTIVE_ALPHA
                    )
                    is OverlayStatus.Error -> Triple(status.message, "#F87171", ACTIVE_ALPHA)
                }

                statusText.text = label
                (statusDot.background as? GradientDrawable)?.setColor(Color.parseColor(dotColor))
                if (status is OverlayStatus.Error) {
                    currentFullError = status.message
                    errorDetailCard.text = "${status.message}\n(Ketuk untuk tutup)"
                } else {
                    currentFullError = null
                    isErrorExpanded = false
                    errorDetailCard.visibility = View.GONE
                }
                updateAnswerBadge(status)
                answerResetJob?.cancel()
                if (status is OverlayStatus.Answered) {
                    answerResetJob = serviceScope.launch {
                        delay(2500L)
                        if (QuizStateBus.status.value is OverlayStatus.Answered) {
                            QuizStateBus.setStatus(
                                if (QuizStateBus.isPaused.value) OverlayStatus.Paused else OverlayStatus.Idle
                            )
                        }
                    }
                }
                overlayView.animate().alpha(targetAlpha).setDuration(150).start()
            }
        }
    }

    private fun updateAnswerBadge(status: OverlayStatus) {
        if (status is OverlayStatus.Answered && status.letter.isNotBlank()) {
            answerBadge.text = status.letter.uppercase()
            answerBadge.visibility = View.VISIBLE
            answerBadge.scaleX = 0.8f
            answerBadge.scaleY = 0.8f
            answerBadge.animate().scaleX(1.0f).scaleY(1.0f).setDuration(150).start()
        } else {
            answerBadge.visibility = View.GONE
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.overlay_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle(getString(R.string.overlay_notification_title))
            .setContentText(getString(R.string.overlay_notification_text))
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "solvequiz_overlay_channel"
        private const val NOTIFICATION_ID = 1001
        private const val IDLE_ALPHA = 0.72f
        private const val ACTIVE_ALPHA = 0.96f
        const val ACTION_STOP = "com.fanja.solvequiz.ACTION_STOP_OVERLAY"
        const val ACTION_ACTIVATE_CAPTURE = "com.fanja.solvequiz.ACTION_ACTIVATE_CAPTURE"
    }
}
