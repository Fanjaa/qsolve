package com.fanja.solvequiz.network

import com.fanja.solvequiz.data.AiProvider
import com.fanja.solvequiz.data.GeminiAnswer
import com.fanja.solvequiz.data.ParsedQuiz
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Low-latency multi-provider AI client (Gemini, Groq, OpenRouter, OpenAI)
 * sharing an OkHttp HTTP/2 connection pool & keep-alive.
 */
object AiClient {

    private const val GEMINI_BASE_URL =
        "https://generativelanguage.googleapis.com/v1beta/models"
    private const val GROQ_ENDPOINT = "https://api.groq.com/openai/v1/chat/completions"
    private const val OPENROUTER_ENDPOINT = "https://openrouter.ai/api/v1/chat/completions"
    private const val OPENAI_ENDPOINT = "https://api.openai.com/v1/chat/completions"

    private val GEMINI_FALLBACK_MODELS = listOf(
        "gemini-3.5-flash-lite",
        "gemini-2.5-flash-lite",
        "gemini-2.0-flash"
    )
    private val OPENAI_FALLBACK_MODELS = listOf(
        "gpt-4o-mini",
        "gpt-4.1-mini",
        "gpt-4.1-nano"
    )

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    @Volatile
    private var cachedGroqModel: String? = null
    @Volatile
    private var lastUsedModel: String? = null

    private const val SYSTEM_PROMPT =
        "You are an ultra-fast, high-accuracy quiz solver. " +
            "Analyze the multiple-choice question and options. " +
            "Reply ONLY with strict JSON in the format {\"answer\":\"C\",\"text\":\"Laos\"} " +
            "where \"answer\" is the uppercase option letter (e.g. A, B, C, D, E, or F) and \"text\" is the exact option text. " +
            "Do not include any explanation or markdown."

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)
            .writeTimeout(4, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Pre-warms the TLS/HTTP2 socket for the selected provider.
     */
    suspend fun prewarm(provider: AiProvider, apiKey: String) = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext
        runCatching {
            val req = when (provider) {
                AiProvider.GEMINI -> Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/${provider.modelId}")
                    .header("x-goog-api-key", apiKey)
                    .get()
                    .build()
                AiProvider.GROQ -> Request.Builder()
                    .url("https://api.groq.com/openai/v1/models")
                    .header("Authorization", "Bearer $apiKey")
                    .get()
                    .build()
                AiProvider.OPENROUTER -> Request.Builder()
                    .url("https://openrouter.ai/api/v1/models")
                    .header("Authorization", "Bearer $apiKey")
                    .get()
                    .build()
                AiProvider.OPENAI -> Request.Builder()
                    .url("https://api.openai.com/v1/models")
                    .header("Authorization", "Bearer $apiKey")
                    .get()
                    .build()
            }
            client.newCall(req).execute().use { /* socket warmed */ }
        }
    }

    suspend fun testConnection(provider: AiProvider, apiKey: String): Result<Pair<String, Long>> =
        executePrompt(
            provider = provider,
            apiKey = apiKey,
            question = "1+1=?",
            options = listOf("A" to "1", "B" to "2", "C" to "3", "D" to "4")
        ).map { (_, latencyMs) ->
            val modelName = if (provider == AiProvider.GROQ) {
                cachedGroqModel ?: provider.modelId
            } else {
                lastUsedModel ?: provider.modelId
            }
            modelName to latencyMs
        }

    suspend fun solveQuiz(
        provider: AiProvider,
        apiKey: String,
        quiz: ParsedQuiz
    ): Result<Pair<GeminiAnswer, Long>> =
        executePrompt(
            provider = provider,
            apiKey = apiKey,
            question = quiz.question,
            options = quiz.options.map { it.letter to it.text }
        )

    private suspend fun executePrompt(
        provider: AiProvider,
        apiKey: String,
        question: String,
        options: List<Pair<String, String>>
    ): Result<Pair<GeminiAnswer, Long>> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("API Key kosong"))
        }

        val startNs = System.nanoTime()
        val userPrompt = buildUserPrompt(question, options)
        var activeGroqModel = cachedGroqModel ?: provider.modelId
        var geminiModelIdx = 0
        var openAiModelIdx = 0
        val maxAttempts = 3
        var lastFailure: Result<Pair<GeminiAnswer, Long>>? = null

        for (attempt in 0 until maxAttempts) {
            var shouldRetry = false
            val currentModel = when (provider) {
                AiProvider.GEMINI -> GEMINI_FALLBACK_MODELS.getOrElse(geminiModelIdx) { provider.modelId }
                AiProvider.GROQ -> activeGroqModel
                AiProvider.OPENROUTER -> provider.modelId
                AiProvider.OPENAI -> OPENAI_FALLBACK_MODELS.getOrElse(openAiModelIdx) { provider.modelId }
            }
            try {
                val request = buildProviderRequest(provider, apiKey, userPrompt, currentModel)
                client.newCall(request).execute().use { response ->
                    val bodyStr = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        val rawText = if (provider == AiProvider.GEMINI) {
                            extractGeminiText(bodyStr)
                        } else {
                            extractOpenAiCompatText(bodyStr)
                        }
                        if (rawText.isBlank() && provider == AiProvider.GROQ && attempt < maxAttempts - 1) {
                            lastFailure = Result.failure(IOException("Respons model kosong"))
                            val nextModel = discoverGroqModel(apiKey, exclude = activeGroqModel)
                            if (nextModel != null) activeGroqModel = nextModel
                            shouldRetry = true
                        } else {
                            if (provider == AiProvider.GROQ) cachedGroqModel = activeGroqModel
                            lastUsedModel = if (provider == AiProvider.GEMINI) {
                                currentModel
                            } else {
                                JSONObject(bodyStr).optString("model", currentModel).ifBlank { currentModel }
                            }
                            val answer = parseJsonAnswer(rawText)
                            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                            return@withContext Result.success(answer to elapsedMs)
                        }
                    } else {
                        val errMsg = extractApiError(bodyStr)
                        lastFailure = Result.failure(IOException("HTTP ${response.code}: $errMsg"))
                        val isRetryableStatus = response.code == 404 || response.code == 429 || response.code == 503
                        if (attempt < maxAttempts - 1 && isRetryableStatus) {
                            when (provider) {
                                AiProvider.GROQ -> {
                                    if (response.code == 404 || response.code == 429) {
                                        val discovered = discoverGroqModel(apiKey, exclude = activeGroqModel)
                                        if (discovered != null) activeGroqModel = discovered
                                    }
                                    shouldRetry = true
                                }
                                AiProvider.GEMINI -> {
                                    if (geminiModelIdx < GEMINI_FALLBACK_MODELS.lastIndex) {
                                        geminiModelIdx++
                                    }
                                    shouldRetry = true
                                }
                                AiProvider.OPENAI -> {
                                    if (openAiModelIdx < OPENAI_FALLBACK_MODELS.lastIndex) {
                                        openAiModelIdx++
                                    }
                                    shouldRetry = true
                                }
                                AiProvider.OPENROUTER -> {
                                    if (response.code == 429 || response.code == 503) {
                                        shouldRetry = true
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: IOException) {
                lastFailure = Result.failure(e)
                if (attempt == 0) {
                    shouldRetry = true
                }
            } catch (e: Exception) {
                return@withContext Result.failure(e)
            }

            if (shouldRetry) {
                delay(350L * (attempt + 1))
            } else {
                break
            }
        }

        lastFailure ?: Result.failure(IOException("Request gagal"))
    }

    private fun buildProviderRequest(
        provider: AiProvider,
        apiKey: String,
        userPrompt: String,
        modelOverride: String = provider.modelId
    ): Request {
        return when (provider) {
            AiProvider.GEMINI -> buildGeminiRequest(apiKey, userPrompt, modelOverride)
            AiProvider.GROQ -> buildOpenAiCompatRequest(
                url = GROQ_ENDPOINT,
                apiKey = apiKey,
                model = modelOverride,
                userPrompt = userPrompt,
                enforceJsonObject = false
            )
            AiProvider.OPENROUTER -> buildOpenAiCompatRequest(
                url = OPENROUTER_ENDPOINT,
                apiKey = apiKey,
                model = provider.modelId,
                userPrompt = userPrompt,
                enforceJsonObject = false,
                extraHeaders = mapOf(
                    "HTTP-Referer" to "https://github.com/Fanjaa/qsolve",
                    "X-Title" to "QSolve"
                )
            )
            AiProvider.OPENAI -> buildOpenAiCompatRequest(
                url = OPENAI_ENDPOINT,
                apiKey = apiKey,
                model = modelOverride,
                userPrompt = userPrompt,
                enforceJsonObject = true
            )
        }
    }

    private fun buildUserPrompt(question: String, options: List<Pair<String, String>>): String {
        return buildString(256) {
            append("Pertanyaan:\n").append(question).append("\n\nPilihan:\n")
            for ((letter, text) in options) {
                append(letter).append(". ").append(text).append('\n')
            }
            append("\nBalas hanya dalam format JSON: {\"answer\":\"A\",\"text\":\"...\"}")
        }
    }

    private fun buildGeminiRequest(apiKey: String, userPrompt: String, model: String): Request {
        val root = JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT))
                )
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", userPrompt))
                        )
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.0)
                    put("maxOutputTokens", 64)
                    put("responseMimeType", "application/json")
                    if (model.startsWith("gemini-3")) {
                        put("thinkingConfig", JSONObject().put("thinkingLevel", "minimal"))
                    }
                }
            )
        }
        return Request.Builder()
            .url("$GEMINI_BASE_URL/$model:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(root.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    private fun buildOpenAiCompatRequest(
        url: String,
        apiKey: String,
        model: String,
        userPrompt: String,
        enforceJsonObject: Boolean,
        extraHeaders: Map<String, String> = emptyMap()
    ): Request {
        val root = JSONObject().apply {
            put("model", model)
            put("temperature", 0.0)
            put("max_tokens", 512)
            if (enforceJsonObject) {
                put("response_format", JSONObject().put("type", "json_object"))
            }
            put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
                    .put(JSONObject().put("role", "user").put("content", userPrompt))
            )
        }
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .post(root.toString().toRequestBody(JSON_MEDIA_TYPE))

        extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        return builder.build()
    }

    private fun discoverGroqModel(apiKey: String, exclude: String): String? {
        return runCatching {
            val req = Request.Builder()
                .url("https://api.groq.com/openai/v1/models")
                .header("Authorization", "Bearer $apiKey")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("data")
                    ?: return@runCatching null
                val candidates = buildList {
                    for (i in 0 until arr.length()) {
                        val id = arr.getJSONObject(i).optString("id", "").trim()
                        val lower = id.lowercase()
                        if (id.isNotEmpty() &&
                            id != exclude &&
                            !lower.contains("whisper") &&
                            !lower.contains("guard") &&
                            !lower.contains("tts") &&
                            !lower.contains("playai") &&
                            !lower.contains("safeguard") &&
                            !lower.contains("orpheus")
                        ) {
                            add(id)
                        }
                    }
                }
                candidates.firstOrNull { !it.contains("oss", ignoreCase = true) }
                    ?: candidates.firstOrNull()
            }
        }.getOrNull()
    }

    private fun extractGeminiText(rawBody: String): String {
        val root = JSONObject(rawBody)
        val candidates = root.optJSONArray("candidates") ?: throw IOException("Response tanpa candidates")
        if (candidates.length() == 0) throw IOException("Candidates kosong")
        val content = candidates.getJSONObject(0).optJSONObject("content") ?: throw IOException("Content kosong")
        val parts = content.optJSONArray("parts") ?: throw IOException("Parts kosong")
        return buildString {
            for (i in 0 until parts.length()) {
                append(parts.getJSONObject(i).optString("text", ""))
            }
        }.trim()
    }

    private fun extractOpenAiCompatText(rawBody: String): String {
        val root = JSONObject(rawBody)
        val choices = root.optJSONArray("choices") ?: throw IOException("Response tanpa choices")
        if (choices.length() == 0) throw IOException("Choices kosong")
        val message = choices.getJSONObject(0).optJSONObject("message") ?: throw IOException("Message kosong")
        return message.optString("content", "").trim()
    }

    private fun parseJsonAnswer(rawText: String): GeminiAnswer {
        if (rawText.isBlank()) {
            throw IOException("Model mengembalikan respons kosong")
        }
        val cleaned = rawText
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val startIdx = cleaned.indexOf('{')
        val endIdx = cleaned.lastIndexOf('}')
        val jsonSlice = if (startIdx != -1 && endIdx > startIdx) {
            cleaned.substring(startIdx, endIdx + 1)
        } else {
            cleaned
        }

        val jsonObj = JSONObject(jsonSlice)
        val letter = jsonObj.optString("answer", "").trim().uppercase().take(1)
        val text = jsonObj.optString("text", "").trim()
        if (letter.isEmpty() && text.isEmpty()) {
            throw IOException("JSON jawaban tidak valid: $jsonSlice")
        }
        return GeminiAnswer(answer = letter, text = text)
    }

    private fun extractApiError(bodyStr: String): String {
        return runCatching {
            val obj = JSONObject(bodyStr)
            obj.optJSONObject("error")?.optString("message")
                ?: obj.optString("message").takeIf { it.isNotBlank() }
                ?: bodyStr.take(120)
        }.getOrElse {
            bodyStr.take(120).ifBlank { "Unknown error" }
        }
    }
}
