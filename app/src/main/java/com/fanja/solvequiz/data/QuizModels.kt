package com.fanja.solvequiz.data

import android.graphics.Rect

enum class AiProvider(
    val displayName: String,
    val modelId: String,
    val badge: String,
    val keyHint: String
) {
    GEMINI(
        displayName = "Google Gemini",
        modelId = "gemini-3.5-flash-lite",
        badge = "Gratis",
        keyHint = "AQ... / AIza..."
    ),
    GROQ(
        displayName = "Groq",
        modelId = "llama-3.3-70b-versatile",
        badge = "Gratis & Cepat",
        keyHint = "gsk_..."
    ),
    OPENROUTER(
        displayName = "OpenRouter",
        modelId = "openrouter/free",
        badge = "Gratis",
        keyHint = "sk-or-..."
    ),
    OPENAI(
        displayName = "OpenAI",
        modelId = "gpt-4o-mini",
        badge = "Berbayar",
        keyHint = "sk-..."
    )
}

enum class TriggerMode(val label: String, val description: String) {
    AUTO(
        label = "Otomatis",
        description = "Scan & jawab otomatis setiap soal baru muncul"
    ),
    MANUAL(
        label = "Manual (Tombol Scan)",
        description = "Hanya scan saat tombol Scan di overlay diklik"
    )
}

enum class ReadMode(val label: String, val description: String) {
    AUTO(
        label = "Auto (Accessibility + OCR)",
        description = "Utama via UI tree, otomatis beralih ke OCR jika Canvas/WebView"
    ),
    ACCESSIBILITY_ONLY(
        label = "Accessibility Only",
        description = "Hanya membaca node UI native (tanpa izin Screen Capture)"
    ),
    OCR_ONLY(
        label = "OCR Only (ML Kit)",
        description = "Membaca teks langsung dari gambar layar menggunakan ML Kit"
    )
}

enum class ReadSource {
    ACCESSIBILITY,
    OCR
}

/**
 * Dynamic screen element extracted either from AccessibilityNodeInfo or ML Kit TextBlock.
 */
data class ScreenTextNode(
    val text: String,
    val bounds: Rect,
    val isClickable: Boolean = false,
    val viewId: String = ""
)

/**
 * Represents one detected multiple-choice option on screen.
 */
data class QuizOption(
    val letter: String,
    val text: String,
    val bounds: Rect
)

/**
 * Parsed quiz state ready to be sent to the AI provider.
 */
data class ParsedQuiz(
    val question: String,
    val options: List<QuizOption>,
    val questionHash: String,
    val needsScroll: Boolean,
    val source: ReadSource
)

/**
 * Strict JSON response contract from AI providers.
 */
data class GeminiAnswer(
    val answer: String,
    val text: String
)

/**
 * Real-time status displayed on the floating overlay pill.
 */
sealed interface OverlayStatus {
    data object Idle : OverlayStatus
    data object Paused : OverlayStatus
    data object Scanning : OverlayStatus
    data class Answered(val letter: String, val latencyMs: Long) : OverlayStatus
    data class Error(val message: String) : OverlayStatus
}

data class AppInfo(
    val packageName: String,
    val label: String
)

data class SavedApiKey(
    val id: String,
    val provider: AiProvider,
    val label: String,
    val key: String
)
