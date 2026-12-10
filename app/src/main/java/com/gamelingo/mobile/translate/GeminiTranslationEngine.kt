package com.gamelingo.mobile.translate

import com.gamelingo.mobile.data.settings.SettingsRepository
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import retrofit2.HttpException

/**
 * Online translation through the Gemini generateContent API using the user's
 * own free AI Studio key (entered in settings, stored encrypted on-device).
 *
 * The default model is a free-tier Flash-Lite model: fast enough for live
 * subtitles and free of charge within the per-minute and per-day limits.
 * API failures are classified by HTTP status (quota vs provider down vs bad
 * key vs network) so the hybrid engine can back off instead of hammering a
 * spent quota, and so the user gets an honest error instead of a generic one.
 */
@Singleton
class GeminiTranslationEngine @Inject constructor(
    private val api: GeminiApi,
    private val settingsRepository: SettingsRepository,
    /** The same client Retrofit uses, so warm-up fills the shared connection pool. */
    private val okHttp: OkHttpClient = OkHttpClient(),
) : TranslationEngine {

    override val engineId: String = ENGINE_ID

    /**
     * Every online request goes through this gate: bounded concurrency and a
     * local cooldown after a 429. Settable so tests use an isolated instance.
     */
    internal var gate: OnlineRequestGate = OnlineRequestGate.shared

    /** Last connection warm-up, so session restarts do not re-probe constantly. */
    private val lastWarmupAtMs = AtomicLong(0L)

    /** Injectable clock and probe for tests. */
    internal var nowMs: () -> Long = System::currentTimeMillis
    internal var warmupProbe: suspend () -> Unit = { probeConnection() }

    /**
     * Warms DNS + TLS + HTTP/2 to the Gemini host at session start, so the
     * first subtitle does not pay the whole handshake (often the slowest
     * part of the first online line). Best-effort and quota-free: the probe
     * is an unauthenticated models-list request that the API rejects, sent
     * through the SAME OkHttp client Retrofit uses so the pooled connection
     * is reused. It never goes through the request gate and never counts
     * against the per-minute budget. Failure is silent: the first real
     * request simply pays the handshake as before.
     */
    override suspend fun ensureReady() {
        val now = nowMs()
        val last = lastWarmupAtMs.get()
        if (last != 0L && now - last < WARMUP_MIN_INTERVAL_MS) return
        if (!lastWarmupAtMs.compareAndSet(last, now)) return
        try {
            warmupProbe()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // Offline, DNS failure, timeout: warm-up is an optimisation,
            // never a session failure.
        }
    }

    private suspend fun probeConnection() {
        val client = okHttp.newBuilder()
            .callTimeout(WARMUP_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder().url(WARMUP_URL).get().build()
        withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { response ->
                // Any HTTP answer proves DNS+TLS+HTTP/2 are warm; the body
                // (an auth error, by design) is discarded unread.
                response.code
            }
        }
    }

    override suspend fun translate(request: TranslationRequest): TranslationResult {
        val apiKey = settingsRepository.settings.first().onlineApiKey.trim()
        if (apiKey.isEmpty()) {
            throw OnlineNotConfiguredException()
        }

        val response = gate.run {
            val answer = try {
                api.generateContent(
                    model = MODEL,
                    apiKey = apiKey,
                    request = GeminiRequest(
                        // Mode-appropriate mandate: the request carries the
                        // user's Arabic style (MSA or Egyptian); the profanity
                        // policy is identical in both.
                        systemInstruction = GeminiContent(
                            parts = listOf(GeminiPart(PromptComposer.systemPrompt(request.arabicMode, request.text))),
                        ),
                        contents = listOf(
                            GeminiContent(
                                role = "user",
                                parts = listOf(GeminiPart(ArabicStylePrompt.buildUserPrompt(request))),
                            ),
                        ),
                        generationConfig = GeminiGenerationConfig(
                            temperature = TEMPERATURE,
                            maxOutputTokens = maxOutputTokensFor(request.text.length),
                        ),
                        // Game dialogue carries profanity and violence the
                        // translation must PRESERVE, never soften or drop. The
                        // default safety filters silently swallow those lines;
                        // explicit BLOCK_NONE keeps the established profanity
                        // policy intact on the online path too.
                        safetySettings = SAFETY_SETTINGS,
                    ),
                )
            } catch (http: HttpException) {
                throw classifyHttpError(http, gate.now())
            }
            answer.error?.let { error ->
                throw classifyApiError(error.code ?: 0, error.status)
            }
            answer
        }

        val candidate = response.candidates?.firstOrNull()
        val finishReason = candidate?.finishReason
        // A truncated answer is NOT a successful translation: serving half a
        // sentence as if complete shows the user a wrong line. Treat it as a
        // provider failure so the chain degrades visibly to a full answer.
        if (finishReason == FINISH_MAX_TOKENS) {
            throw ProviderTruncatedException("Gemini truncated the translation (MAX_TOKENS)")
        }
        if (finishReason != null && finishReason != FINISH_STOP) {
            // SAFETY / RECITATION / OTHER: the line was refused. With
            // BLOCK_NONE this should be rare; when it still happens, degrade
            // visibly instead of passing silence off as a translation.
            throw ProviderRefusedException("Gemini refused the line ($finishReason)")
        }
        // The answer may arrive split over several parts; taking only the
        // first silently served a fragment as the whole translation.
        val translated = candidate
            ?.content
            ?.parts
            ?.mapNotNull { it.text }
            ?.joinToString("")
            ?.trim()
        if (translated.isNullOrEmpty()) {
            throw IOException("Gemini returned no translation")
        }
        return TranslationResult(translatedText = translated, engineId = engineId)
    }

    /**
     * One request for several lines. Same model, same style/profanity mandate,
     * same gate (so it counts as ONE request against the provider limit).
     * Entries that fail the number or source-echo check come back null (translate those
     * lines alone). Throws [BatchMisalignedException] when no entry is usable.
     */
    override suspend fun translateBatch(requests: List<TranslationRequest>): List<String?>? {
        if (requests.size < 2) return null
        val apiKey = settingsRepository.settings.first().onlineApiKey.trim()
        if (apiKey.isEmpty()) throw OnlineNotConfiguredException()
        val first = requests.first()
        val glossary = LinkedHashMap<String, String>()
        requests.forEach { glossary.putAll(it.glossary) }
        val hints = requests.withIndex()
            .filter { it.value.understandingHints.isNotBlank() }
            .associate { (it.index + 1) to it.value.understandingHints }
        val system = PromptComposer.batchSystemPrompt(first.arabicMode, requests.map { it.text })
        val user = BatchFormat.userPrompt(
            lines = requests.map { it.text },
            contextLines = first.contextLines,
            glossary = glossary,
            hints = hints,
            lineContexts = requests.map { it.contextLines },
            characterNames = requests.flatMap { it.characterNames },
        )

        val response = gate.run {
            val answer = try {
                api.generateContent(
                    model = MODEL,
                    apiKey = apiKey,
                    request = GeminiRequest(
                        systemInstruction = GeminiContent(parts = listOf(GeminiPart(system))),
                        contents = listOf(GeminiContent(role = "user", parts = listOf(GeminiPart(user)))),
                        generationConfig = GeminiGenerationConfig(
                            temperature = TEMPERATURE,
                            maxOutputTokens = BatchFormat.maxOutputTokens(
                                requests.size,
                                requests.sumOf { it.text.length },
                            ),
                        ),
                        safetySettings = SAFETY_SETTINGS,
                    ),
                )
            } catch (http: HttpException) {
                throw classifyHttpError(http, gate.now())
            }
            answer.error?.let { error -> throw classifyApiError(error.code ?: 0, error.status) }
            answer
        }
        val candidate = response.candidates?.firstOrNull()
        val finishReason = candidate?.finishReason
        if (finishReason == FINISH_MAX_TOKENS) {
            // Truncation, not misalignment: re-asking line by line online
            // would burn requests on the same budget problem.
            throw ProviderTruncatedException("Gemini truncated the batch (MAX_TOKENS)")
        }
        if (finishReason != null && finishReason != FINISH_STOP) {
            throw ProviderRefusedException("Gemini refused the batch ($finishReason)")
        }
        val raw = candidate?.content?.parts?.mapNotNull { it.text }?.joinToString("").orEmpty()
        val entries = BatchFormat.parseEntries(raw, requests.map { it.text })
        if (entries == null || entries.all { it == null }) {
            throw BatchMisalignedException("Gemini batch answer had no usable entry for ${requests.size} lines")
        }
        return entries
    }

    override fun close() = Unit

    companion object {
        /** Free-tier Flash-Lite model, fast and free within AI Studio limits. */
        const val MODEL = "gemini-3.5-flash-lite"
        const val ENGINE_ID = "gemini-flash-lite"
        /** Low: translation wants the faithful rendering, not a creative one. */
        const val TEMPERATURE = 0.15

        /** Unauthenticated probe target on the API host; rejected, quota-free. */
        const val WARMUP_URL = "https://generativelanguage.googleapis.com/v1beta/models"
        const val WARMUP_TIMEOUT_SEC = 5L

        /** Pooled connections idle out in minutes; re-warm at most this often. */
        const val WARMUP_MIN_INTERVAL_MS = 5 * 60_000L

        /**
         * Output budget proportional to the source line: a fixed 256 tokens
         * truncated long dialogue and was pure headroom on short barks.
         * Roughly two tokens per source character, bounded both ways.
         */
        fun maxOutputTokensFor(sourceChars: Int): Int =
            (96 + sourceChars * 2).coerceIn(128, 1_024)
        private const val FINISH_STOP = "STOP"
        private const val FINISH_MAX_TOKENS = "MAX_TOKENS"

        /** Profanity/violence in game dialogue must survive translation. */
        private val SAFETY_SETTINGS = listOf(
            GeminiSafetySetting("HARM_CATEGORY_HARASSMENT", "BLOCK_NONE"),
            GeminiSafetySetting("HARM_CATEGORY_HATE_SPEECH", "BLOCK_NONE"),
            GeminiSafetySetting("HARM_CATEGORY_SEXUALLY_EXPLICIT", "BLOCK_NONE"),
            GeminiSafetySetting("HARM_CATEGORY_DANGEROUS_CONTENT", "BLOCK_NONE"),
        )

        /** Maps an HTTP failure to the typed error the rest of the app understands. */
        private fun classifyHttpError(error: HttpException, nowMillis: Long): IOException = when (error.code()) {
            HTTP_TOO_MANY_REQUESTS -> {
                // Only whitelisted fields of the body are kept (status, quota
                // id, retry delay); the message text and headers other than
                // Retry-After are never stored.
                val body = runCatching { error.response()?.errorBody()?.string() }.getOrNull()
                val info = ProviderErrorInfo.parse(body)
                QuotaExceededException(
                    "Gemini quota or rate limit hit (429)",
                    retryAfterMs = RetryAfter.parseMillis(
                        error.response()?.headers()?.get("Retry-After"),
                        nowMillis,
                    ) ?: info.retryDelayMs,
                    provider = info,
                )
            }
            HTTP_UNAUTHORIZED, HTTP_FORBIDDEN ->
                ApiAuthException("Gemini rejected the API key (${error.code()})")
            HTTP_BAD_REQUEST ->
                ProviderBadRequestException("Gemini rejected the request (400)")
            in HTTP_SERVER_ERROR_START..HTTP_SERVER_ERROR_END ->
                ProviderUnavailableException("Gemini unavailable (${error.code()})")
            else -> IOException("Gemini HTTP ${error.code()}")
        }

        /** Same classification for a 200 response carrying an error body. */
        private fun classifyApiError(code: Int, status: String?): IOException = when (code) {
            HTTP_TOO_MANY_REQUESTS ->
                QuotaExceededException(
                    "Gemini quota ($code)",
                    provider = ProviderErrorInfo.parse("\"status\":\"${status.orEmpty()}\""),
                )
            HTTP_UNAUTHORIZED, HTTP_FORBIDDEN ->
                ApiAuthException("Gemini key error ($code)")
            HTTP_BAD_REQUEST ->
                ProviderBadRequestException("Gemini rejected the request ($code)")
            in HTTP_SERVER_ERROR_START..HTTP_SERVER_ERROR_END ->
                ProviderUnavailableException("Gemini unavailable ($code)")
            else -> IOException("Gemini API error $code")
        }

        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HTTP_SERVER_ERROR_START = 500
        private const val HTTP_SERVER_ERROR_END = 599
    }
}
