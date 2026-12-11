package com.fanja.solvequiz.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.text.InputType
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.fanja.solvequiz.data.OverlayStatus
import com.fanja.solvequiz.data.ParsedQuiz
import com.fanja.solvequiz.data.QuizStateBus
import com.fanja.solvequiz.data.ReadMode
import com.fanja.solvequiz.data.ReadSource
import com.fanja.solvequiz.data.ScreenTextNode
import com.fanja.solvequiz.data.TriggerMode
import com.fanja.solvequiz.network.AiClient
import com.fanja.solvequiz.ocr.ScreenCaptureManager
import com.fanja.solvequiz.parser.QuizParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume

/**
 * Layer 1 screen reader + gesture dispatcher.
 * Strictly enforces package whitelisting, password node filtering,
 * 120ms UI debounce, SHA-256 anti-duplicate caching, and long-question auto-scroll.
 */
class QuizAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val processMutex = Mutex()

    private lateinit var securePrefs: com.fanja.solvequiz.data.SecurePrefs
    private var debounceJob: Job? = null
    private var activeScanJob: Job? = null
    private var autoWatchJob: Job? = null
    private var pendingRescanAfterActive = false
    private var debounceFirstQueuedMs: Long = 0L

    private var lastAnsweredHash: String? = null
    private var lastAnsweredQuestion: String? = null
    private var lastAnsweredOptions: List<String>? = null
    private var lastSwipedHash: String? = null
    private var lastFailedHash: String? = null
    private var lastFailedTimeMs: Long = 0L
    private var lastAiRequestMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        securePrefs = com.fanja.solvequiz.data.SecurePrefs(applicationContext)
        QuizStateBus.setTriggerMode(securePrefs.getTriggerMode())
        QuizStateBus.setAccessibilityConnected(true)

        serviceScope.launch {
            QuizStateBus.rescanTrigger.collectLatest {
                lastAnsweredHash = null
                lastAnsweredQuestion = null
                lastAnsweredOptions = null
                lastFailedHash = null
                if (securePrefs.getTriggerMode() == TriggerMode.AUTO) {
                    scheduleScan(delayMs = 50L)
                }
            }
        }

        serviceScope.launch {
            QuizStateBus.manualScanTrigger.collectLatest {
                lastAnsweredHash = null
                lastAnsweredQuestion = null
                lastAnsweredOptions = null
                lastFailedHash = null
                debounceJob?.cancel()
                startScanJob(forceManual = true)
            }
        }

        // Safety watcher for in-place transitions or Canvas/OCR apps that don't emit final AccessibilityEvents
        autoWatchJob = serviceScope.launch {
            while (true) {
                val intervalMs = if (securePrefs.getReadMode() == ReadMode.OCR_ONLY) {
                    AUTO_WATCH_OCR_INTERVAL_MS
                } else {
                    AUTO_WATCH_INTERVAL_MS
                }
                delay(intervalMs)
                if (QuizStateBus.overlayRunning.value &&
                    !QuizStateBus.isPaused.value &&
                    securePrefs.getTriggerMode() == TriggerMode.AUTO &&
                    activeScanJob?.isActive != true &&
                    debounceJob?.isActive != true
                ) {
                    startScanJob(forceManual = false)
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!QuizStateBus.overlayRunning.value || QuizStateBus.isPaused.value) return
        if (securePrefs.getTriggerMode() == TriggerMode.MANUAL) return

        val eventPkg = event.packageName?.toString().orEmpty()
        val targetPkg = securePrefs.getTargetPackage()
        if (targetPkg.isBlank() || eventPkg != targetPkg) return
        if (eventPkg == packageName) return

        val type = event.eventType
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) {
            scheduleScan(delayMs = DEBOUNCE_MS)
        }
    }

    override fun onInterrupt() {
        debounceJob?.cancel()
        activeScanJob?.cancel()
    }

    override fun onDestroy() {
        QuizStateBus.setAccessibilityConnected(false)
        autoWatchJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun scheduleScan(delayMs: Long) {
        if (activeScanJob?.isActive == true) {
            pendingRescanAfterActive = true
            return
        }
        val now = System.currentTimeMillis()
        if (debounceJob?.isActive == true && debounceFirstQueuedMs > 0L && (now - debounceFirstQueuedMs) >= MAX_DEBOUNCE_WAIT_MS) {
            return
        }
        if (debounceJob?.isActive != true) {
            debounceFirstQueuedMs = now
        }
        debounceJob?.cancel()
        debounceJob = serviceScope.launch {
            delay(delayMs)
            debounceFirstQueuedMs = 0L
            startScanJob()
        }
    }

    private fun startScanJob(forceManual: Boolean = false) {
        if (activeScanJob?.isActive == true) {
            if (!forceManual) {
                pendingRescanAfterActive = true
            }
            return
        }
        activeScanJob = serviceScope.launch {
            try {
                processCurrentScreen(forceManual = forceManual)
            } finally {
                activeScanJob = null
                if (pendingRescanAfterActive) {
                    pendingRescanAfterActive = false
                    if (securePrefs.getTriggerMode() == TriggerMode.AUTO) {
                        scheduleScan(delayMs = 80L)
                    }
                }
            }
        }
    }

    private suspend fun processCurrentScreen(forceManual: Boolean = false) = processMutex.withLock {
        if (!QuizStateBus.overlayRunning.value) return
        if (!forceManual && QuizStateBus.isPaused.value) return

        val targetPkg = securePrefs.getTargetPackage()
        if (targetPkg.isBlank()) {
            if (forceManual) QuizStateBus.setStatus(OverlayStatus.Error("Aplikasi target belum dipilih"))
            return
        }

        if (forceManual) {
            QuizStateBus.setStatus(OverlayStatus.Scanning)
        }

        val root = rootInActiveWindow
        if (root == null) {
            if (forceManual) QuizStateBus.setStatus(OverlayStatus.Error("Layar tidak terbaca"))
            return
        }
        val activePkg = root.packageName?.toString().orEmpty()
        if (activePkg != targetPkg) {
            @Suppress("DEPRECATION")
            root.recycle()
            if (forceManual) QuizStateBus.setStatus(OverlayStatus.Error("Buka aplikasi target dulu"))
            return
        }

        val (screenW, screenH) = getScreenDimensions()
        val readMode = securePrefs.getReadMode()

        var parsed: ParsedQuiz? = null
        val accNodes = mutableListOf<ScreenTextNode>()

        if (readMode == ReadMode.AUTO || readMode == ReadMode.ACCESSIBILITY_ONLY) {
            collectVisibleNodes(root, accNodes, parentClickable = false, screenHeight = screenH)
            parsed = QuizParser.parse(accNodes, screenW, screenH, ReadSource.ACCESSIBILITY)
        }

        @Suppress("DEPRECATION")
        root.recycle()

        var activeNodes: List<ScreenTextNode> = accNodes
        if ((parsed == null || parsed.options.size < 2) &&
            (readMode == ReadMode.AUTO || readMode == ReadMode.OCR_ONLY) &&
            ScreenCaptureManager.isReady()
        ) {
            val ocrNodes = ScreenCaptureManager.captureAndRecognize()
            val ocrParsed = QuizParser.parse(ocrNodes, screenW, screenH, ReadSource.OCR)
            if (ocrParsed != null) {
                parsed = ocrParsed
                activeNodes = ocrNodes
            }
        }

        val quiz = parsed
        if (quiz == null) {
            if (forceManual) {
                QuizStateBus.setStatus(OverlayStatus.Error("Soal tidak terdeteksi"))
            } else if (QuizStateBus.status.value is OverlayStatus.Answered) {
                QuizStateBus.setStatus(OverlayStatus.Idle)
            }
            return
        }

        val currentOptions = quiz.options.map { it.text }
        val sameOptions = lastAnsweredOptions != null && currentOptions == lastAnsweredOptions
        val sameQuestionText = quiz.questionHash == lastAnsweredHash ||
            (lastAnsweredQuestion != null && QuizParser.isSameQuestion(quiz.question, lastAnsweredQuestion!!))

        // Anti-duplicate: skip AI call in AUTO mode only if BOTH question and options match
        if (!forceManual && sameQuestionText && sameOptions) {
            return
        }

        // Cooldown on same failed/errored question to prevent rapid API error loops in AUTO mode
        val nowMs = System.currentTimeMillis()
        if (!forceManual && quiz.questionHash == lastFailedHash && (nowMs - lastFailedTimeMs) < ERROR_COOLDOWN_MS) {
            return
        }

        // Handle very long questions where options are cut off or partially scrolled out
        if (quiz.needsScroll && lastSwipedHash != quiz.questionHash) {
            lastSwipedHash = quiz.questionHash
            performGentleSwipeUp(screenW, screenH)
            delay(320L)
            scheduleScan(delayMs = 80L)
            return
        }

        val provider = securePrefs.getProvider()
        val apiKey = securePrefs.getApiKey(provider)
        if (apiKey.isBlank()) {
            QuizStateBus.setStatus(OverlayStatus.Error("API Key ${provider.displayName} kosong"))
            return
        }

        // Respect 30 RPM (~1 req / 2s) in AUTO mode without adding delay when >=2s has already passed
        if (!forceManual && lastAiRequestMs > 0L) {
            val sinceLastReq = System.currentTimeMillis() - lastAiRequestMs
            if (sinceLastReq in 0 until MIN_AUTO_REQUEST_INTERVAL_MS) {
                delay(MIN_AUTO_REQUEST_INTERVAL_MS - sinceLastReq)
            }
        }

        QuizStateBus.setOptionCount(quiz.options.size)
        QuizStateBus.setStatus(OverlayStatus.Scanning)
        lastAiRequestMs = System.currentTimeMillis()

        val result = AiClient.solveQuiz(provider, apiKey, quiz)
        result.fold(
            onSuccess = { (answer, latencyMs) ->
                val matched = QuizParser.matchOption(answer, quiz.options)
                if (matched != null) {
                    // Race-condition guard: verify the same question is still on screen before tapping
                    if (quiz.source == ReadSource.ACCESSIBILITY &&
                        !isQuestionStillOnScreen(targetPkg, quiz, screenW, screenH)
                    ) {
                        scheduleScan(delayMs = 40L)
                        return@withLock
                    }
                    lastAnsweredHash = quiz.questionHash
                    lastAnsweredQuestion = quiz.question
                    lastAnsweredOptions = currentOptions
                    lastFailedHash = null
                    QuizStateBus.setStatus(OverlayStatus.Answered(matched.letter, latencyMs))
                    performTap(
                        x = matched.bounds.centerX().toFloat(),
                        y = matched.bounds.centerY().toFloat()
                    )
                } else if (answer.answer.isNotBlank()) {
                    lastAnsweredHash = quiz.questionHash
                    lastAnsweredQuestion = quiz.question
                    lastAnsweredOptions = currentOptions
                    lastFailedHash = null
                    QuizStateBus.setStatus(OverlayStatus.Answered(answer.answer, latencyMs))
                } else {
                    lastFailedHash = quiz.questionHash
                    lastFailedTimeMs = System.currentTimeMillis()
                    QuizStateBus.setStatus(OverlayStatus.Error("Opsi ${answer.answer} tidak ditemukan"))
                }
            },
            onFailure = { err ->
                lastFailedHash = quiz.questionHash
                lastFailedTimeMs = System.currentTimeMillis()
                QuizStateBus.setStatus(
                    OverlayStatus.Error(err.message ?: "API Error")
                )
            }
        )
    }

    /**
     * Recursively collects visible, non-sensitive text nodes and their screen bounds.
     * Only propagates clickability from compact containers (cards/buttons), not full-screen WebViews.
     */
    private fun collectVisibleNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<ScreenTextNode>,
        parentClickable: Boolean,
        screenHeight: Int
    ) {
        if (!node.isVisibleToUser) return
        if (isSensitiveInputNode(node)) return

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val isCompactClickable = node.isClickable && rect.height() in 1..(screenHeight * 0.22f).toInt()
        val effectiveClickable = isCompactClickable || parentClickable
        val rawText = (node.text ?: node.contentDescription)?.toString()?.trim().orEmpty()

        if (rawText.isNotEmpty()) {
            out.add(
                ScreenTextNode(
                    text = rawText,
                    bounds = rect,
                    isClickable = effectiveClickable,
                    viewId = node.viewIdResourceName.orEmpty()
                )
            )
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                collectVisibleNodes(child, out, effectiveClickable, screenHeight)
            } finally {
                @Suppress("DEPRECATION")
                child.recycle()
            }
        }
    }

    private fun isSensitiveInputNode(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword) return true
        val variation = node.inputType and InputType.TYPE_MASK_VARIATION
        return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
    }

    private fun isQuestionStillOnScreen(
        targetPkg: String,
        originalQuiz: ParsedQuiz,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val freshRoot = rootInActiveWindow ?: return false
        val pkg = freshRoot.packageName?.toString().orEmpty()
        if (pkg != targetPkg) {
            @Suppress("DEPRECATION")
            freshRoot.recycle()
            return false
        }
        val nodes = mutableListOf<ScreenTextNode>()
        collectVisibleNodes(freshRoot, nodes, parentClickable = false, screenHeight = screenHeight)
        @Suppress("DEPRECATION")
        freshRoot.recycle()

        val freshQuiz = QuizParser.parse(nodes, screenWidth, screenHeight, ReadSource.ACCESSIBILITY)
            ?: return false
        return freshQuiz.questionHash == originalQuiz.questionHash ||
            QuizParser.isSameQuestion(freshQuiz.question, originalQuiz.question)
    }

    private suspend fun performTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MS)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        suspendCancellableCoroutine { cont ->
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(Unit)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(Unit)
                    }
                },
                null
            )
            if (!dispatched && cont.isActive) {
                cont.resume(Unit)
            }
        }
    }

    private fun performGentleSwipeUp(screenWidth: Int, screenHeight: Int) {
        val cx = screenWidth * 0.5f
        val startY = screenHeight * 0.72f
        val endY = screenHeight * 0.38f
        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, SWIPE_DURATION_MS)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun getScreenDimensions(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val bounds = wm.currentWindowMetrics.bounds
        return bounds.width() to bounds.height()
    }

    companion object {
        private const val DEBOUNCE_MS = 120L
        private const val MAX_DEBOUNCE_WAIT_MS = 320L
        private const val AUTO_WATCH_INTERVAL_MS = 900L
        private const val AUTO_WATCH_OCR_INTERVAL_MS = 1400L
        private const val TAP_DURATION_MS = 65L
        private const val SWIPE_DURATION_MS = 220L
        private const val ERROR_COOLDOWN_MS = 4000L
        private const val MIN_AUTO_REQUEST_INTERVAL_MS = 2000L
    }
}
