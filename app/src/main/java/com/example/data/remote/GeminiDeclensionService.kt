package com.example.data.remote

import android.content.Context
import com.example.data.AiModelInfo
import com.example.data.ApiKeyManager
import com.example.data.AttemptRecord
import com.example.data.AttemptReport
import com.example.data.CatalogFallbackReason
import com.example.data.GeminiClock
import com.example.data.GenerationErrorState
import com.example.data.KeySource
import com.example.data.ModelProvider
import com.example.data.SystemGeminiClock
import com.example.data.model.WordDeclensionResult
import com.example.util.NetworkUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

sealed interface GeminiCatalogHttpResult {
    data class Success(val aggregatedModelsJson: String) : GeminiCatalogHttpResult
    data class Error(
        val reason: CatalogFallbackReason,
        val keySource: KeySource,
        val statusCode: Int? = null,
        val message: String? = null
    ) : GeminiCatalogHttpResult
}

data class GeminiGenerationResponse(
    val rawContent: String,
    val requestedModelId: String,
    val usedModelId: String,
    val attemptedModels: List<String>,
    val httpAttemptsCount: Int,
    val resolvedModelVersion: String? = null,
    val failoverTriggeredBy404: Boolean = false,
    val healedInPlace: Boolean = false,
    val attemptReport: AttemptReport = AttemptReport()
)

data class GrammarFetchResult(
    val grammarResult: com.example.data.model.GrammarResult,
    val requestedModelId: String,
    val usedModelId: String,
    val attemptedModels: List<String>,
    val resolvedModelVersion: String? = null,
    val failoverTriggeredBy404: Boolean = false,
    val healedInPlace: Boolean = false,
    val attemptReport: AttemptReport = AttemptReport()
)

class GeminiExecutionException(
    val errorState: GenerationErrorState,
    message: String
) : IOException(message)

class GeminiDeclensionService @JvmOverloads constructor(
    private val context: Context? = null,
    private val client: OkHttpClient = createDefaultClient(),
    private val clock: GeminiClock = SystemGeminiClock,
    private val geminiBaseUrl: String = "https://generativelanguage.googleapis.com",
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val networkCheckOverride: (() -> Boolean)? = null
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val modelCooldowns = ConcurrentHashMap<String, Long>()

    companion object {
        const val DEFAULT_GEMINI_MODEL = "gemini-3.8-flash"
        const val DEFAULT_OPENROUTER_MODEL = "openrouter/auto"

        // Budget & Deadlines (R1 & Confirmed Decision 2)
        const val MAX_MODELS_PER_LOOKUP = 6
        const val LOOKUP_TOTAL_BUDGET_MS = 75_000L
        const val MIN_REMAINING_BUDGET_TO_START_MS = 8_000L
        const val PER_MODEL_CALL_TIMEOUT_MS = 30_000L
        const val MAX_CONSECUTIVE_MODEL_TIMEOUTS = 2

        // Cooldowns (R2)
        const val COOLDOWN_EMPTY_OR_JSON_MS = 2 * 60_000L
        const val COOLDOWN_400_UNHEALED_MS = 10 * 60_000L
        const val COOLDOWN_404_MS = 24 * 60 * 60_000L
        const val COOLDOWN_429_MIN_MS = 5 * 60_000L
        const val COOLDOWN_429_MAX_MS = 30 * 60_000L
        const val COOLDOWN_5XX_MS = 2 * 60_000L
        const val COOLDOWN_TIMEOUT_MS = 2 * 60_000L

        private const val MAX_CATALOG_PAGES = 20

        fun createDefaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()

        /**
         * Normalizes model IDs without coercing live-discovered Gemini models to a hardcoded fallback.
         */
        fun sanitizeModelId(provider: ModelProvider, rawModelId: String): String {
            return if (provider == ModelProvider.GEMINI) {
                ModelDescriptorParser.normalizeModelId(rawModelId)
            } else {
                val trimmed = rawModelId.trim().removePrefix("models/")
                when {
                    trimmed.isBlank() -> DEFAULT_OPENROUTER_MODEL
                    trimmed.equals("google/gemini-2.0-flash-exp:free", ignoreCase = true) -> DEFAULT_OPENROUTER_MODEL
                    trimmed.equals("google/gemini-2.5-flash", ignoreCase = true) -> DEFAULT_OPENROUTER_MODEL
                    else -> trimmed
                }
            }
        }
    }

    fun isInCooldown(modelId: String): Boolean {
        val norm = ModelDescriptorParser.normalizeModelId(modelId)
        if (norm.isBlank()) return false
        val until = modelCooldowns[norm] ?: return false
        if (clock.nowMillis() < until) return true
        modelCooldowns.remove(norm, until)
        return false
    }

    fun getCooldownUntil(modelId: String): Long? {
        val norm = ModelDescriptorParser.normalizeModelId(modelId)
        if (norm.isBlank()) return null
        val until = modelCooldowns[norm] ?: return null
        return if (clock.nowMillis() < until) until else {
            modelCooldowns.remove(norm, until)
            null
        }
    }

    fun markCooldown(modelId: String, durationMs: Long) {
        val norm = ModelDescriptorParser.normalizeModelId(modelId)
        if (norm.isBlank() || durationMs <= 0L) return
        val newUntil = clock.nowMillis() + durationMs
        modelCooldowns.compute(norm) { _, existing ->
            if (existing == null || newUntil > existing) newUntil else existing
        }
    }

    fun clearCooldown(modelId: String) {
        val norm = ModelDescriptorParser.normalizeModelId(modelId)
        if (norm.isNotBlank()) {
            modelCooldowns.remove(norm)
        }
    }

    fun clearAllCooldowns() {
        modelCooldowns.clear()
    }

    fun checkNetworkAvailable(): Boolean {
        return networkCheckOverride?.invoke() ?: (context == null || NetworkUtils.isNetworkAvailable(context))
    }

    suspend fun fetchDeclension(
        word: String,
        apiKey: String,
        provider: ModelProvider = ModelProvider.GEMINI,
        selectedModelId: String = DEFAULT_GEMINI_MODEL,
        translationLang: String = "en"
    ): WordDeclensionResult = withContext(ioDispatcher) {
        val result = fetchGrammar(word, com.example.data.model.GrammarType.NOMEN, apiKey, provider, selectedModelId, translationLang)
        when (result) {
            is com.example.data.model.GrammarResult.Noun -> result.declension
            is com.example.data.model.GrammarResult.Sentence -> result.declension
            is com.example.data.model.GrammarResult.NomenList -> result.declension
            is com.example.data.model.GrammarResult.Verb -> throw IllegalStateException("Erwartetes Nomen, aber Verb erhalten.")
            is com.example.data.model.GrammarResult.Adjektiv -> throw IllegalStateException("Erwartetes Nomen, aber Adjektiv erhalten.")
        }
    }

    suspend fun fetchGrammar(
        word: String,
        type: com.example.data.model.GrammarType,
        apiKey: String,
        provider: ModelProvider = ModelProvider.GEMINI,
        selectedModelId: String = DEFAULT_GEMINI_MODEL,
        translationLang: String = "en",
        keySource: KeySource = KeySource.USER,
        failoverCatalogModels: List<AiModelInfo> = emptyList(),
        initialInvalidatedModelIds: Set<String> = emptySet(),
        onModelInvalidated: (String) -> Unit = {}
    ): com.example.data.model.GrammarResult {
        return fetchGrammarWithMetadata(
            word = word,
            type = type,
            apiKey = apiKey,
            provider = provider,
            selectedModelId = selectedModelId,
            translationLang = translationLang,
            keySource = keySource,
            failoverCatalogModels = failoverCatalogModels,
            initialInvalidatedModelIds = initialInvalidatedModelIds,
            onModelInvalidated = onModelInvalidated
        ).grammarResult
    }

    suspend fun fetchGrammarWithMetadata(
        word: String,
        type: com.example.data.model.GrammarType,
        apiKey: String,
        provider: ModelProvider = ModelProvider.GEMINI,
        selectedModelId: String = DEFAULT_GEMINI_MODEL,
        translationLang: String = "en",
        keySource: KeySource = KeySource.USER,
        failoverCatalogModels: List<AiModelInfo> = emptyList(),
        initialInvalidatedModelIds: Set<String> = emptySet(),
        onModelInvalidated: (String) -> Unit = {},
        lastKnownGoodModelId: String? = null,
        activeWorkingModelId: String? = null,
        capabilityOverrideLookup: (String) -> CapabilityOverride? = { null },
        onCapabilityOverrideSaved: (CapabilityOverride) -> Unit = {},
        catalogVersionLookup: (String) -> String = { "" }
    ): GrammarFetchResult = withContext(ioDispatcher) {
        val trimmedWord = word.trim()
        if (trimmedWord.isEmpty()) {
            val typeLabel = if (type == com.example.data.model.GrammarType.NOMEN) "deutsches Nomen" else "deutsches Verb"
            throw IllegalArgumentException("Bitte geben Sie ein $typeLabel ein.")
        }

        if (apiKey.isBlank()) {
            throw GeminiExecutionException(
                GenerationErrorState.MissingKey,
                "Bitte konfigurieren Sie Ihren API-Schlüssel für ${provider.displayName} in den Einstellungen."
            )
        }

        if (!checkNetworkAvailable()) {
            throw GeminiExecutionException(
                GenerationErrorState.Offline,
                "Keine Internetverbindung. Die Textgenerierung erfordert eine aktive Internetverbindung."
            )
        }

        val prompt = when (type) {
            com.example.data.model.GrammarType.NOMEN -> buildNounPrompt(trimmedWord, translationLang)
            com.example.data.model.GrammarType.VERB -> buildVerbPrompt(trimmedWord, translationLang)
            com.example.data.model.GrammarType.SENTENCE -> buildSentencePrompt(trimmedWord, translationLang)
            com.example.data.model.GrammarType.NOMEN_LIST -> buildNomenListPrompt(trimmedWord, translationLang)
            com.example.data.model.GrammarType.ADJEKTIV -> buildAdjektivPrompt(trimmedWord, translationLang)
        }

        val effectiveModelId = sanitizeModelId(provider, selectedModelId)

        if (provider == ModelProvider.GEMINI) {
            val genResponse = executeGeminiWithPolicy(
                prompt = prompt,
                apiKey = apiKey.trim(),
                keySource = keySource,
                requestedModelId = effectiveModelId,
                failoverCatalogModels = failoverCatalogModels,
                initialInvalidatedModelIds = initialInvalidatedModelIds,
                onModelInvalidated = onModelInvalidated,
                lastKnownGoodModelId = lastKnownGoodModelId,
                activeWorkingModelId = activeWorkingModelId,
                capabilityOverrideLookup = capabilityOverrideLookup,
                onCapabilityOverrideSaved = onCapabilityOverrideSaved,
                catalogVersionLookup = catalogVersionLookup
            )
            val grammar = com.example.data.model.GrammarResult.fromJson(
                jsonStr = genResponse.rawContent,
                fallbackType = type,
                fallbackWord = trimmedWord
            )
            GrammarFetchResult(
                grammarResult = grammar,
                requestedModelId = genResponse.requestedModelId,
                usedModelId = genResponse.usedModelId,
                attemptedModels = genResponse.attemptedModels,
                resolvedModelVersion = genResponse.resolvedModelVersion,
                failoverTriggeredBy404 = genResponse.failoverTriggeredBy404,
                healedInPlace = genResponse.healedInPlace,
                attemptReport = genResponse.attemptReport
            )
        } else {
            val jsonContent = fetchRawFromOpenAiCompatible(prompt, apiKey, provider, effectiveModelId)
            val grammar = com.example.data.model.GrammarResult.fromJson(
                jsonStr = jsonContent,
                fallbackType = type,
                fallbackWord = trimmedWord
            )
            GrammarFetchResult(
                grammarResult = grammar,
                requestedModelId = effectiveModelId,
                usedModelId = effectiveModelId,
                attemptedModels = listOf(effectiveModelId)
            )
        }
    }

    private sealed interface SingleHttpOutcome {
        data class Valid(
            val text: String,
            val modelVersion: String?,
            val durationMs: Long
        ) : SingleHttpOutcome
        data class SafetyBlocked(
            val finishReason: String,
            val modelVersion: String?,
            val durationMs: Long
        ) : SingleHttpOutcome
        data class EmptyOrTruncated(
            val finishReason: String,
            val modelVersion: String?,
            val detail: String,
            val durationMs: Long
        ) : SingleHttpOutcome
        data class InvalidJson(
            val rawText: String,
            val modelVersion: String?,
            val durationMs: Long
        ) : SingleHttpOutcome
        data class HttpError(
            val code: Int,
            val body: String,
            val errorMessage: String,
            val retryAfterSeconds: Long?,
            val apiStatus: String?,
            val durationMs: Long
        ) : SingleHttpOutcome
        data class ModelTimeout(
            val cause: IOException,
            val durationMs: Long
        ) : SingleHttpOutcome
        data class NetworkDown(
            val cause: IOException,
            val durationMs: Long
        ) : SingleHttpOutcome
        data class UserCancelled(
            val cause: Throwable
        ) : SingleHttpOutcome
    }

    /**
     * Executes Gemini `:generateContent` under Revised Reliability Plan (R1-R5, Section 4):
     * - Per-lookup budget: max 6 distinct models, 75s wall-clock, never start with < 8s left.
     * - 30s per-model deadline (connect 10s, read 30s, write 15s, call 30s), final attempt clamped to remaining.
     * - Quick failover on 503/5xx/429/404/empty/JSON/timeout; max 1 in-place healed retry on HTTP 400.
     * - In-memory model cooldowns (R2), network-down short-circuit (R3), systematic-400 2-gen stop (R4),
     *   and generation-aware payloads + per-generation override sharing (R5).
     */
    private suspend fun executeGeminiWithPolicy(
        prompt: String,
        apiKey: String,
        keySource: KeySource,
        requestedModelId: String,
        failoverCatalogModels: List<AiModelInfo>,
        initialInvalidatedModelIds: Set<String>,
        onModelInvalidated: (String) -> Unit,
        lastKnownGoodModelId: String? = null,
        activeWorkingModelId: String? = null,
        capabilityOverrideLookup: (String) -> CapabilityOverride? = { null },
        onCapabilityOverrideSaved: (CapabilityOverride) -> Unit = {},
        catalogVersionLookup: (String) -> String = { "" }
    ): GeminiGenerationResponse {
        val lookupStartMs = clock.nowMillis()
        val normalizedRequested = ModelDescriptorParser.normalizeModelId(requestedModelId)
        val normalizedActiveWorking = activeWorkingModelId
            ?.let { ModelDescriptorParser.normalizeModelId(it) }
            ?.takeIf { it.isNotBlank() }
        val invalidatedModels = initialInvalidatedModelIds
            .map { ModelDescriptorParser.normalizeModelId(it) }
            .filter { it.isNotBlank() }
            .toMutableSet()

        // Build complete eligible pool: all live active text models from catalog (+ requested if non-empty & non-retired)
        val basePoolById = LinkedHashMap<String, AiModelInfo>()
        for (item in failoverCatalogModels) {
            val norm = ModelDescriptorParser.normalizeModelId(item.id)
            if (norm.isBlank()) continue
            val desc = ModelDescriptorParser.parse(norm)
            if (!desc.isTextGeneration || ModelDescriptorParser.isShutDownModel(norm)) continue
            if (invalidatedModels.contains(norm)) continue
            basePoolById[norm] = item.copy(id = norm)
        }
        if (normalizedRequested.isNotBlank() &&
            !basePoolById.containsKey(normalizedRequested) &&
            !invalidatedModels.contains(normalizedRequested) &&
            !ModelDescriptorParser.isShutDownModel(normalizedRequested)
        ) {
            val desc = ModelDescriptorParser.parse(normalizedRequested)
            if (desc.isTextGeneration) {
                basePoolById[normalizedRequested] = AiModelInfo(
                    id = normalizedRequested,
                    name = normalizedRequested,
                    provider = ModelProvider.GEMINI,
                    isFreeTier = ApiKeyManager.isFlashOrLiteModelId(normalizedRequested),
                    isAlias = desc.isAlias,
                    isPreview = desc.isPreview
                )
            }
        }

        if (basePoolById.isEmpty()) {
            val emptyReport = AttemptReport(summaryReason = "No compatible Gemini text model available")
            throw GeminiExecutionException(
                GenerationErrorState.ModelNotFound(normalizedRequested, attemptReport = emptyReport),
                "Kein kompatibles Gemini-Modell ausgewählt."
            )
        }

        val triedModelsInLookup = linkedSetOf<String>()
        val attemptedOrdered = mutableListOf<String>()
        val attemptRecords = mutableListOf<AttemptRecord>()
        val timedOutModelsInStreak = linkedSetOf<String>()
        val failed400GensBySignature = LinkedHashMap<String, MutableSet<String>>()

        var saw404 = false
        var sawOverload503 = false
        var overloadFailures = 0
        var nonOverloadFailures = 0
        var lastErrorMessage: String? = null
        var lastFailureWasTimeout = false
        var lastFailureCode: Int? = null
        var lastRetryDelaySeconds: Long? = null

        fun buildReport(summary: String): AttemptReport = AttemptReport(
            records = attemptRecords.toList(),
            summaryReason = summary
        )

        fun pickNextCandidate(
            justFailedModelId: String?,
            preferLighterTierForQuota: Boolean
        ): String? {
            val untriedPool = basePoolById.values.filter {
                !triedModelsInLookup.contains(it.id) && !invalidatedModels.contains(it.id)
            }
            if (untriedPool.isEmpty()) return null

            val nonCooling = untriedPool.filter { !isInCooldown(it.id) }
            if (nonCooling.isNotEmpty()) {
                val nonCoolingIds = nonCooling.map { it.id }.toSet()
                // Rule 1: Default first (at start of lookup), if listed and not in cooldown
                if (triedModelsInLookup.isEmpty() &&
                    normalizedRequested.isNotBlank() &&
                    nonCoolingIds.contains(normalizedRequested)
                ) {
                    return normalizedRequested
                }
                // Rule 2: Active working model next (if different & not in cooldown)
                if (!normalizedActiveWorking.isNullOrBlank() &&
                    nonCoolingIds.contains(normalizedActiveWorking) &&
                    normalizedActiveWorking != justFailedModelId
                ) {
                    return normalizedActiveWorking
                }
                // Rule 3: Remaining in deterministic Section 4 order
                val failedRef = justFailedModelId ?: normalizedRequested
                val ranked = ApiKeyManager.buildDeterministicFailoverCandidates(
                    failedOrPrimaryModelId = failedRef,
                    availableModels = nonCooling,
                    invalidatedModelIds = invalidatedModels,
                    attemptedModelIds = triedModelsInLookup,
                    lastKnownGoodModelId = lastKnownGoodModelId,
                    failureWasPayloadClass = false,
                    preferLighterTierForQuota = preferLighterTierForQuota,
                    preferAlternateGenerationOrLiteForOverload = false,
                    activeWorkingModelId = normalizedActiveWorking
                )
                return ranked.firstOrNull() ?: nonCooling.firstOrNull()?.id
            }

            // Decision 4 fallback: EVERY candidate is in cooldown -> pick the soonest-expiring one
            return untriedPool.minWithOrNull(
                compareBy<AiModelInfo> { getCooldownUntil(it.id) ?: 0L }
                    .thenBy { ModelDescriptorParser.parse(it.id).stability.rank }
                    .thenBy { if (it.id == normalizedRequested) 0 else 1 }
                    .thenBy { if (it.id == normalizedActiveWorking) 0 else 1 }
            )?.id
        }

        fun remainingBudgetMs(): Long =
            (LOOKUP_TOTAL_BUDGET_MS - (clock.nowMillis() - lookupStartMs)).coerceAtLeast(0L)

        fun throwExhaustedException(): Nothing {
            val msg = lastErrorMessage ?: "Alle Kandidaten-Versuche fehlgeschlagen."
            val report = buildReport(msg)
            val errState = when {
                lastFailureWasTimeout && nonOverloadFailures == 0 && overloadFailures == 0 ->
                    GenerationErrorState.Timeout(report)
                sawOverload503 && overloadFailures >= nonOverloadFailures ->
                    GenerationErrorState.ServerOverloaded(attemptedOrdered, msg, report)
                attemptedOrdered.size > 1 ->
                    GenerationErrorState.AllCandidatesFailed(attemptedOrdered, msg, report)
                lastFailureCode == 404 ->
                    GenerationErrorState.ModelNotFound(attemptedOrdered.firstOrNull().orEmpty(), msg, report)
                lastFailureCode == 429 ->
                    GenerationErrorState.QuotaExceeded(lastRetryDelaySeconds, msg, report)
                lastFailureCode == 400 ->
                    GenerationErrorState.BadRequest(msg, report)
                lastFailureCode != null && lastFailureCode in 500..599 ->
                    GenerationErrorState.ServerError(lastFailureCode, msg, report)
                lastFailureWasTimeout ->
                    GenerationErrorState.Timeout(report)
                else ->
                    GenerationErrorState.ServerError(lastFailureCode, msg, report)
            }
            throw GeminiExecutionException(errState, msg)
        }

        var currentModel = pickNextCandidate(justFailedModelId = null, preferLighterTierForQuota = false)
            ?: throwExhaustedException()
        var currentOverride: CapabilityOverride? = capabilityOverrideLookup(currentModel)
        var retriedHealForCurrent = false
        var healedInPlace = false

        while (true) {
            currentCoroutineContext().ensureActive()

            val isNewModel = !triedModelsInLookup.contains(currentModel)
            if (isNewModel && triedModelsInLookup.size >= MAX_MODELS_PER_LOOKUP) {
                throwExhaustedException()
            }

            val remaining = remainingBudgetMs()
            if (remaining < MIN_REMAINING_BUDGET_TO_START_MS) {
                throwExhaustedException()
            }

            if (isNewModel) {
                triedModelsInLookup.add(currentModel)
                attemptedOrdered.add(currentModel)
            }

            val callDeadlineMs = minOf(PER_MODEL_CALL_TIMEOUT_MS, remaining)
            val outcome = performSingleGeminiHttpCall(
                prompt = prompt,
                apiKey = apiKey,
                targetModel = currentModel,
                override = currentOverride,
                forceOmitThinking = false,
                maxOutputTokensOverride = null,
                strictJsonInstruction = false,
                callDeadlineMs = callDeadlineMs
            )

            when (outcome) {
                is SingleHttpOutcome.UserCancelled -> {
                    throw CancellationException("Request cancelled")
                }

                is SingleHttpOutcome.NetworkDown -> {
                    // R3: Network down -> stop immediately, no cooldown
                    attemptRecords.add(
                        AttemptRecord(
                            modelId = currentModel,
                            classification = "network_down",
                            durationMs = outcome.durationMs,
                            actionTaken = "network_down_stop",
                            outcome = ErrorClassifierAndHealer.redactSensitiveText(
                                outcome.cause.message ?: "network_error",
                                apiKey
                            )
                        )
                    )
                    throw GeminiExecutionException(
                        GenerationErrorState.Offline,
                        outcome.cause.message ?: "Keine Internetverbindung."
                    )
                }

                is SingleHttpOutcome.Valid -> {
                    clearCooldown(currentModel)
                    attemptRecords.add(
                        AttemptRecord(
                            modelId = currentModel,
                            resolvedModelVersion = outcome.modelVersion,
                            httpCode = 200,
                            classification = "valid_json",
                            durationMs = outcome.durationMs,
                            actionTaken = when {
                                currentModel != (attemptedOrdered.firstOrNull() ?: currentModel) -> "failover"
                                healedInPlace -> "heal_retry"
                                else -> "primary"
                            },
                            outcome = "success"
                        )
                    )
                    return GeminiGenerationResponse(
                        rawContent = outcome.text,
                        requestedModelId = attemptedOrdered.firstOrNull() ?: normalizedRequested,
                        usedModelId = currentModel,
                        attemptedModels = attemptedOrdered.toList(),
                        httpAttemptsCount = attemptRecords.size,
                        resolvedModelVersion = outcome.modelVersion,
                        failoverTriggeredBy404 = saw404 && currentModel != normalizedRequested,
                        healedInPlace = healedInPlace && currentModel == normalizedRequested,
                        attemptReport = buildReport("Succeeded on $currentModel")
                    )
                }

                is SingleHttpOutcome.SafetyBlocked -> {
                    // Safety / blocked prompt: stop immediately, no cooldown
                    attemptRecords.add(
                        AttemptRecord(
                            modelId = currentModel,
                            resolvedModelVersion = outcome.modelVersion,
                            httpCode = 200,
                            errorStatus = outcome.finishReason,
                            classification = "safety_blocked",
                            durationMs = outcome.durationMs,
                            actionTaken = "safety_stop",
                            outcome = "blocked"
                        )
                    )
                    val report = buildReport("Blocked by safety policy (${outcome.finishReason})")
                    throw GeminiExecutionException(
                        GenerationErrorState.SafetyBlocked(outcome.finishReason, report),
                        "Content blocked by safety policy (${outcome.finishReason})."
                    )
                }

                is SingleHttpOutcome.ModelTimeout -> {
                    markCooldown(currentModel, COOLDOWN_TIMEOUT_MS)
                    lastFailureWasTimeout = true
                    lastFailureCode = null
                    lastErrorMessage = outcome.cause.message ?: "Model request timed out"
                    timedOutModelsInStreak.add(currentModel)
                    attemptRecords.add(
                        AttemptRecord(
                            modelId = currentModel,
                            errorStatus = "TIMEOUT",
                            classification = "model_timeout",
                            durationMs = outcome.durationMs,
                            actionTaken = "timeout_failover",
                            outcome = ErrorClassifierAndHealer.redactSensitiveText(lastErrorMessage.orEmpty(), apiKey)
                        )
                    )

                    if (timedOutModelsInStreak.size >= MAX_CONSECUTIVE_MODEL_TIMEOUTS) {
                        throw GeminiExecutionException(
                            GenerationErrorState.Timeout(
                                buildReport("Two consecutive model timeouts across ${timedOutModelsInStreak.joinToString(", ")}")
                            ),
                            lastErrorMessage ?: "Zeitüberschreitung bei der Anfrage."
                        )
                    }

                    val next = pickNextCandidate(justFailedModelId = currentModel, preferLighterTierForQuota = false)
                        ?: throwExhaustedException()
                    currentModel = next
                    currentOverride = capabilityOverrideLookup(currentModel)
                    retriedHealForCurrent = false
                    healedInPlace = false
                }

                is SingleHttpOutcome.EmptyOrTruncated -> {
                    timedOutModelsInStreak.clear()
                    lastFailureWasTimeout = false
                    lastFailureCode = 200
                    nonOverloadFailures++
                    lastErrorMessage = outcome.detail
                    markCooldown(currentModel, COOLDOWN_EMPTY_OR_JSON_MS)
                    attemptRecords.add(
                        AttemptRecord(
                            modelId = currentModel,
                            resolvedModelVersion = outcome.modelVersion,
                            httpCode = 200,
                            errorStatus = outcome.finishReason,
                            classification = "empty_or_truncated",
                            durationMs = outcome.durationMs,
                            actionTaken = "empty_failover",
                            outcome = outcome.detail
                        )
                    )
                    val next = pickNextCandidate(justFailedModelId = currentModel, preferLighterTierForQuota = false)
                        ?: throwExhaustedException()
                    currentModel = next
                    currentOverride = capabilityOverrideLookup(currentModel)
                    retriedHealForCurrent = false
                    healedInPlace = false
                }

                is SingleHttpOutcome.InvalidJson -> {
                    timedOutModelsInStreak.clear()
                    lastFailureWasTimeout = false
                    lastFailureCode = 200
                    nonOverloadFailures++
                    val msg = "Invalid JSON response from model"
                    lastErrorMessage = msg
                    markCooldown(currentModel, COOLDOWN_EMPTY_OR_JSON_MS)
                    attemptRecords.add(
                        AttemptRecord(
                            modelId = currentModel,
                            resolvedModelVersion = outcome.modelVersion,
                            httpCode = 200,
                            errorStatus = "INVALID_JSON",
                            classification = "invalid_json",
                            durationMs = outcome.durationMs,
                            actionTaken = "invalid_json_failover",
                            outcome = msg
                        )
                    )
                    val next = pickNextCandidate(justFailedModelId = currentModel, preferLighterTierForQuota = false)
                        ?: throwExhaustedException()
                    currentModel = next
                    currentOverride = capabilityOverrideLookup(currentModel)
                    retriedHealForCurrent = false
                    healedInPlace = false
                }

                is SingleHttpOutcome.HttpError -> {
                    timedOutModelsInStreak.clear()
                    lastFailureWasTimeout = false
                    val code = outcome.code
                    val msg = outcome.errorMessage
                    lastFailureCode = code
                    lastErrorMessage = msg

                    if (ErrorClassifierAndHealer.isAuthFailure(code, outcome.body)) {
                        attemptRecords.add(
                            AttemptRecord(
                                modelId = currentModel,
                                httpCode = code,
                                errorStatus = outcome.apiStatus,
                                classification = "auth_error",
                                durationMs = outcome.durationMs,
                                actionTaken = "auth_stop",
                                outcome = "rejected"
                            )
                        )
                        val report = buildReport("Authentication rejected (HTTP $code)")
                        throw GeminiExecutionException(
                            GenerationErrorState.AuthError(keySource, msg, report),
                            msg
                        )
                    }

                    if (code == 400) {
                        nonOverloadFailures++
                        val catalogVersion = catalogVersionLookup(currentModel)
                        val healResult = ErrorClassifierAndHealer.healFrom400(
                            modelId = currentModel,
                            responseBody = outcome.body,
                            currentOverride = currentOverride,
                            catalogVersion = catalogVersion,
                            nowMillis = clock.nowMillis()
                        )
                        onCapabilityOverrideSaved(healResult.updatedOverride)

                        if (!retriedHealForCurrent && remainingBudgetMs() >= MIN_REMAINING_BUDGET_TO_START_MS) {
                            attemptRecords.add(
                                AttemptRecord(
                                    modelId = currentModel,
                                    httpCode = 400,
                                    errorStatus = outcome.apiStatus ?: "INVALID_ARGUMENT",
                                    classification = "bad_request_400",
                                    durationMs = outcome.durationMs,
                                    strippedFields = healResult.newlyStrippedFields,
                                    actionTaken = "heal_retry",
                                    outcome = ErrorClassifierAndHealer.redactSensitiveText(msg, apiKey)
                                )
                            )
                            retriedHealForCurrent = true
                            currentOverride = healResult.updatedOverride
                            healedInPlace = true
                            continue
                        }

                        // Heal failed -> cooldown 10 min & check R4 systematic 400 across 2 generations
                        markCooldown(currentModel, COOLDOWN_400_UNHEALED_MS)
                        attemptRecords.add(
                            AttemptRecord(
                                modelId = currentModel,
                                httpCode = 400,
                                errorStatus = outcome.apiStatus ?: "INVALID_ARGUMENT",
                                classification = "bad_request_400_unhealed",
                                durationMs = outcome.durationMs,
                                strippedFields = healResult.newlyStrippedFields,
                                actionTaken = "heal_exhausted",
                                outcome = ErrorClassifierAndHealer.redactSensitiveText(msg, apiKey)
                            )
                        )

                        val sig = ErrorClassifierAndHealer.extract400Signature(outcome.body, outcome.apiStatus)
                        val genKey = ModelDescriptorParser.parse(currentModel).generationKey()
                        val gensForSig = failed400GensBySignature.getOrPut(sig) { linkedSetOf() }
                        gensForSig.add(genKey)
                        if (gensForSig.size >= 2) {
                            val report = buildReport("Request format rejected across ${gensForSig.size} generations")
                            throw GeminiExecutionException(
                                GenerationErrorState.FormatRejected(msg, report),
                                msg
                            )
                        }

                        val next = pickNextCandidate(justFailedModelId = currentModel, preferLighterTierForQuota = false)
                            ?: throwExhaustedException()
                        currentModel = next
                        currentOverride = capabilityOverrideLookup(currentModel)
                        retriedHealForCurrent = false
                        healedInPlace = false
                        continue
                    }

                    if (code == 429) {
                        nonOverloadFailures++
                        val retryDelay = ErrorClassifierAndHealer.parseRetryDelaySeconds(
                            responseBody = outcome.body,
                            retryAfterHeaderSeconds = outcome.retryAfterSeconds
                        )
                        lastRetryDelaySeconds = retryDelay
                        val cooldownMs = ((retryDelay ?: 0L) * 1000L)
                            .coerceAtLeast(COOLDOWN_429_MIN_MS)
                            .coerceAtMost(COOLDOWN_429_MAX_MS)
                        markCooldown(currentModel, cooldownMs)

                        attemptRecords.add(
                            AttemptRecord(
                                modelId = currentModel,
                                httpCode = 429,
                                errorStatus = outcome.apiStatus ?: "RESOURCE_EXHAUSTED",
                                classification = "rate_limit_429",
                                durationMs = outcome.durationMs,
                                actionTaken = "failover_after_429",
                                outcome = if (retryDelay != null) "retryDelay=${retryDelay}s" else ErrorClassifierAndHealer.redactSensitiveText(msg, apiKey)
                            )
                        )

                        val next = pickNextCandidate(justFailedModelId = currentModel, preferLighterTierForQuota = true)
                            ?: throwExhaustedException()
                        currentModel = next
                        currentOverride = capabilityOverrideLookup(currentModel)
                        retriedHealForCurrent = false
                        healedInPlace = false
                        continue
                    }

                    if (code == 404) {
                        nonOverloadFailures++
                        saw404 = true
                        markCooldown(currentModel, COOLDOWN_404_MS)
                        invalidatedModels.add(currentModel)
                        onModelInvalidated(currentModel)

                        attemptRecords.add(
                            AttemptRecord(
                                modelId = currentModel,
                                httpCode = 404,
                                errorStatus = outcome.apiStatus ?: "NOT_FOUND",
                                classification = "not_found_404",
                                durationMs = outcome.durationMs,
                                actionTaken = "invalidate_and_failover",
                                outcome = "model_not_found"
                            )
                        )

                        val next = pickNextCandidate(justFailedModelId = currentModel, preferLighterTierForQuota = false)
                            ?: throwExhaustedException()
                        currentModel = next
                        currentOverride = capabilityOverrideLookup(currentModel)
                        retriedHealForCurrent = false
                        healedInPlace = false
                        continue
                    }

                    if (ErrorClassifierAndHealer.isOverloadFailure(code, outcome.apiStatus, outcome.body)) {
                        sawOverload503 = true
                        overloadFailures++
                        markCooldown(currentModel, COOLDOWN_5XX_MS)

                        attemptRecords.add(
                            AttemptRecord(
                                modelId = currentModel,
                                httpCode = code,
                                errorStatus = outcome.apiStatus ?: "UNAVAILABLE",
                                classification = "overload_503",
                                durationMs = outcome.durationMs,
                                actionTaken = "failover_after_503",
                                outcome = ErrorClassifierAndHealer.redactSensitiveText(msg, apiKey)
                            )
                        )

                        val next = pickNextCandidate(justFailedModelId = currentModel, preferLighterTierForQuota = false)
                            ?: throwExhaustedException()
                        currentModel = next
                        currentOverride = capabilityOverrideLookup(currentModel)
                        retriedHealForCurrent = false
                        healedInPlace = false
                        continue
                    }

                    if (code in 500..599) {
                        nonOverloadFailures++
                        markCooldown(currentModel, COOLDOWN_5XX_MS)

                        attemptRecords.add(
                            AttemptRecord(
                                modelId = currentModel,
                                httpCode = code,
                                errorStatus = outcome.apiStatus,
                                classification = "server_error_${code}",
                                durationMs = outcome.durationMs,
                                actionTaken = "failover_after_5xx",
                                outcome = ErrorClassifierAndHealer.redactSensitiveText(msg, apiKey)
                            )
                        )

                        val next = pickNextCandidate(justFailedModelId = currentModel, preferLighterTierForQuota = false)
                            ?: throwExhaustedException()
                        currentModel = next
                        currentOverride = capabilityOverrideLookup(currentModel)
                        retriedHealForCurrent = false
                        healedInPlace = false
                        continue
                    }

                    attemptRecords.add(
                        AttemptRecord(
                            modelId = currentModel,
                            httpCode = code,
                            errorStatus = outcome.apiStatus,
                            classification = "http_error_$code",
                            durationMs = outcome.durationMs,
                            actionTaken = "http_error_stop",
                            outcome = ErrorClassifierAndHealer.redactSensitiveText(msg, apiKey)
                        )
                    )
                    val report = buildReport(msg)
                    throw GeminiExecutionException(
                        GenerationErrorState.ServerError(code, msg, report),
                        msg
                    )
                }
            }
        }
    }

    private fun performSingleGeminiHttpCall(
        prompt: String,
        apiKey: String,
        targetModel: String,
        override: CapabilityOverride?,
        forceOmitThinking: Boolean,
        maxOutputTokensOverride: Int?,
        strictJsonInstruction: Boolean,
        callDeadlineMs: Long = PER_MODEL_CALL_TIMEOUT_MS
    ): SingleHttpOutcome {
        val normalizedModel = ModelDescriptorParser.normalizeModelId(targetModel)
        val descriptor = ModelDescriptorParser.parse(normalizedModel)
        val requestJson = PayloadBuilder.buildGenerateContentJson(
            prompt = prompt,
            descriptor = descriptor,
            override = override,
            forceOmitThinking = forceOmitThinking,
            maxOutputTokensOverride = maxOutputTokensOverride,
            strictJsonInstruction = strictJsonInstruction
        )

        val encodedModel = URLEncoder.encode(normalizedModel, "UTF-8")
        val url = "$geminiBaseUrl/v1beta/models/$encodedModel:generateContent"
        val request = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .post(requestJson.toString().toRequestBody(jsonMediaType))
            .build()

        val effectiveDeadlineMs = callDeadlineMs.coerceIn(1L, PER_MODEL_CALL_TIMEOUT_MS)
        val activeClient = if (effectiveDeadlineMs < PER_MODEL_CALL_TIMEOUT_MS) {
            val baseCall = client.callTimeoutMillis.takeIf { it > 0 }?.toLong() ?: PER_MODEL_CALL_TIMEOUT_MS
            val baseRead = client.readTimeoutMillis.takeIf { it > 0 }?.toLong() ?: PER_MODEL_CALL_TIMEOUT_MS
            if (effectiveDeadlineMs < baseCall || effectiveDeadlineMs < baseRead) {
                client.newBuilder()
                    .callTimeout(minOf(baseCall, effectiveDeadlineMs), TimeUnit.MILLISECONDS)
                    .readTimeout(minOf(baseRead, effectiveDeadlineMs), TimeUnit.MILLISECONDS)
                    .build()
            } else {
                client
            }
        } else {
            client
        }

        val callStartMs = clock.nowMillis()
        fun elapsedCallMs(): Long = (clock.nowMillis() - callStartMs).coerceAtLeast(0L)

        return try {
            activeClient.newCall(request).execute().use { response ->
                val durationMs = elapsedCallMs()
                val responseBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val retryAfter = response.header("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it >= 0L }
                    val errorMsg = parseGeminiErrorMessage(response.code, responseBody)
                    val apiStatus = parseGeminiErrorStatus(responseBody)
                    SingleHttpOutcome.HttpError(response.code, responseBody, errorMsg, retryAfter, apiStatus, durationMs)
                } else {
                    when (val validated = ResponseValidator.validate(responseBody)) {
                        is ValidatedGeminiResponse.Valid ->
                            SingleHttpOutcome.Valid(validated.cleanedJsonText, validated.modelVersion, durationMs)
                        is ValidatedGeminiResponse.SafetyBlocked ->
                            SingleHttpOutcome.SafetyBlocked(validated.finishReason, validated.modelVersion, durationMs)
                        is ValidatedGeminiResponse.EmptyOrTruncated ->
                            SingleHttpOutcome.EmptyOrTruncated(validated.finishReason, validated.modelVersion, validated.detail, durationMs)
                        is ValidatedGeminiResponse.InvalidJson ->
                            SingleHttpOutcome.InvalidJson(validated.rawText, validated.modelVersion, durationMs)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            SingleHttpOutcome.ModelTimeout(e, elapsedCallMs())
        } catch (e: InterruptedIOException) {
            val durationMs = elapsedCallMs()
            val msg = e.message.orEmpty()
            when {
                msg.contains("cancel", ignoreCase = true) -> SingleHttpOutcome.UserCancelled(e)
                msg.contains("timeout", ignoreCase = true) || msg.contains("timed out", ignoreCase = true) ->
                    SingleHttpOutcome.ModelTimeout(e, durationMs)
                else -> classifyIoException(e, durationMs)
            }
        } catch (e: IOException) {
            classifyIoException(e, elapsedCallMs())
        }
    }

    private fun classifyIoException(e: IOException, durationMs: Long): SingleHttpOutcome {
        var cursor: Throwable? = e
        var depth = 0
        while (cursor != null && depth < 8) {
            if (cursor is CancellationException) throw cursor
            val msg = cursor.message.orEmpty()
            if (msg.contains("Canceled", ignoreCase = true) || msg.contains("Cancelled", ignoreCase = true)) {
                return SingleHttpOutcome.UserCancelled(e)
            }
            if (cursor is SocketTimeoutException) {
                return SingleHttpOutcome.ModelTimeout(e, durationMs)
            }
            if (cursor is InterruptedIOException &&
                (msg.contains("timeout", ignoreCase = true) || msg.contains("timed out", ignoreCase = true))
            ) {
                return SingleHttpOutcome.ModelTimeout(e, durationMs)
            }
            if (cursor is UnknownHostException ||
                cursor is ConnectException ||
                cursor is NoRouteToHostException ||
                cursor is SSLException
            ) {
                return SingleHttpOutcome.NetworkDown(e, durationMs)
            }
            cursor = cursor.cause
            depth++
        }
        return SingleHttpOutcome.NetworkDown(e, durationMs)
    }

    /**
     * Executes query via OpenAI-compatible endpoints (Groq, Cerebras, OpenRouter, Mistral)
     */
    private fun fetchRawFromOpenAiCompatible(
        prompt: String,
        apiKey: String,
        provider: ModelProvider,
        selectedModelId: String
    ): String {
        val endpointUrl = "${provider.baseUrl}/chat/completions"
        val targetModel = sanitizeModelId(provider, selectedModelId)

        val requestJson = JSONObject().apply {
            put("model", targetModel)
            val messages = JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system")
                    put("content", "You are an authoritative German linguistic dictionary. If the user's input word contains spelling errors, typos, or incorrect casing, silently correct it to the intended valid German word without asking or commenting. Return strictly raw valid JSON matching the exact specified schema. No markdown backticks, no explanations, no thinking text.")
                })
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", prompt)
                })
            }
            put("messages", messages)
            put("temperature", 0.1)
        }

        val requestBuilder = Request.Builder()
            .url(endpointUrl)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")

        if (provider == ModelProvider.OPENROUTER) {
            requestBuilder.addHeader("HTTP-Referer", "https://deklination.app")
            requestBuilder.addHeader("X-Title", "Deklo")
        }

        val request = requestBuilder
            .post(requestJson.toString().toRequestBody(jsonMediaType))
            .build()

        client.newCall(request).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val errorMsg = parseOpenAiErrorMessage(provider, response.code, responseBody)
                throw IOException(errorMsg)
            }

            return extractOpenAiContentText(responseBody)
        }
    }

    /**
     * Verifies API Key with a lightweight request
     */
    suspend fun testApiKey(
        provider: ModelProvider,
        apiKey: String,
        modelId: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            return@withContext Result.failure(Exception("Bitte API-Schlüssel eingeben (Key required)"))
        }

        if (context != null && !NetworkUtils.isNetworkAvailable(context)) {
            return@withContext Result.failure(Exception("Keine Internetverbindung (Offline)"))
        }

        try {
            if (provider == ModelProvider.GEMINI) {
                val url = "$geminiBaseUrl/v1beta/models"
                val request = Request.Builder()
                    .url(url)
                    .addHeader("x-goog-api-key", trimmedKey)
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.isSuccessful && body.isNotBlank()) {
                        Result.success("✓ Schlüssel gültig (Google Gemini)")
                    } else {
                        if (response.code in listOf(400, 401, 403) && (body.contains("API_KEY_INVALID", ignoreCase = true) || body.contains("API key not valid", ignoreCase = true))) {
                            Result.failure(Exception("Invalid Gemini API Key. Please check your key at ai.google.dev."))
                        } else {
                            Result.failure(Exception(parseGeminiErrorMessage(response.code, body)))
                        }
                    }
                }
            } else {
                // OpenRouter: First check the official /auth/key endpoint for key details and usage
                val authKeyUrl = "https://openrouter.ai/api/v1/auth/key"
                val authRequest = Request.Builder()
                    .url(authKeyUrl)
                    .addHeader("Authorization", "Bearer $trimmedKey")
                    .addHeader("HTTP-Referer", "https://deklination.app")
                    .addHeader("X-Title", "Deklo")
                    .get()
                    .build()

                client.newCall(authRequest).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        val successMessage = try {
                            val root = JSONObject(body)
                            val data = root.optJSONObject("data")
                            val usage = data?.optDouble("usage", -1.0) ?: -1.0
                            val limit = if (data != null && !data.isNull("limit")) data.optDouble("limit", -1.0) else -1.0
                            val isFreeTier = data?.optBoolean("is_free_tier", false) ?: false

                            buildString {
                                append("✓ Schlüssel gültig (OpenRouter)")
                                if (usage >= 0.0) {
                                    append(" • $${String.format(java.util.Locale.US, "%.3f", usage)}")
                                }
                                if (limit > 0.0) {
                                    append(" / $${String.format(java.util.Locale.US, "%.2f", limit)}")
                                }
                                if (isFreeTier) {
                                    append(" (Free Tier)")
                                }
                            }
                        } catch (e: Exception) {
                            "✓ Schlüssel gültig (OpenRouter)"
                        }
                        Result.success(successMessage)
                    } else if (response.code == 401) {
                        Result.failure(Exception("Schlüssel ungültig (401 Unauthorized)"))
                    } else if (response.code == 403) {
                        Result.failure(Exception("Zugriff verweigert (403 Forbidden)"))
                    } else if (response.code == 429) {
                        Result.failure(Exception("Ratenlimit erreicht (429 Rate Limit)"))
                    } else {
                        // Fallback ping via chat/completions if auth/key is unavailable
                        testOpenRouterViaChat(trimmedKey, modelId)
                    }
                }
            }
        } catch (e: Exception) {
            Result.failure(Exception(e.message ?: "Verbindungstest fehlgeschlagen."))
        }
    }

    private fun testOpenRouterViaChat(apiKey: String, modelId: String): Result<String> {
        return try {
            val url = "https://openrouter.ai/api/v1/chat/completions"
            val targetModel = sanitizeModelId(ModelProvider.OPENROUTER, modelId)
            val pingJson = JSONObject().apply {
                put("model", targetModel)
                val messages = JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "user")
                        put("content", "ping")
                    })
                }
                put("messages", messages)
                put("max_tokens", 5)
            }

            val request = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer $apiKey")
                .addHeader("Content-Type", "application/json")
                .addHeader("HTTP-Referer", "https://deklination.app")
                .addHeader("X-Title", "Deklo")
                .post(pingJson.toString().toRequestBody(jsonMediaType))
                .build()

            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    Result.success("✓ Schlüssel gültig (OpenRouter)")
                } else {
                    Result.failure(Exception(parseOpenAiErrorMessage(ModelProvider.OPENROUTER, response.code, body)))
                }
            }
        } catch (e: Exception) {
            Result.failure(Exception(e.message ?: "Verbindungstest fehlgeschlagen."))
        }
    }

    /**
     * Fetches the full paginated list of Gemini models from `v1beta/models` (`nextPageToken` loop).
     * All pages must succeed before returning Success; a failure on page 2+ aborts cleanly so callers
     * never overwrite a valid prior cache with partial pagination results.
     */
    suspend fun fetchGeminiModelsPaginated(
        apiKey: String,
        keySource: KeySource = KeySource.USER
    ): GeminiCatalogHttpResult = withContext(ioDispatcher) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty() || keySource == KeySource.NONE) {
            return@withContext GeminiCatalogHttpResult.Error(
                reason = CatalogFallbackReason.MISSING_KEY,
                keySource = KeySource.NONE,
                message = "API key required"
            )
        }

        if (!checkNetworkAvailable()) {
            return@withContext GeminiCatalogHttpResult.Error(
                reason = CatalogFallbackReason.OFFLINE,
                keySource = keySource,
                message = "Offline"
            )
        }

        val aggregatedModels = JSONArray()
        var nextPageToken: String? = null
        val visitedTokens = mutableSetOf<String>()
        var pageCount = 0

        try {
            while (pageCount < MAX_CATALOG_PAGES) {
                pageCount++
                val url = buildString {
                    append("$geminiBaseUrl/v1beta/models?pageSize=100")
                    val token = nextPageToken
                    if (!token.isNullOrBlank()) {
                        append("&pageToken=${URLEncoder.encode(token, "UTF-8")}")
                    }
                }

                val request = Request.Builder()
                    .url(url)
                    .addHeader("x-goog-api-key", trimmedKey)
                    .get()
                    .build()

                var pageTokenFromResponse: String? = null
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful || body.isBlank()) {
                        val code = response.code
                        val isAuth = code == 401 || code == 403 ||
                            (code == 400 && (
                                body.contains("API_KEY_INVALID", ignoreCase = true) ||
                                    body.contains("API key not valid", ignoreCase = true)
                                ))
                        val reason = if (isAuth) CatalogFallbackReason.AUTH_ERROR else CatalogFallbackReason.SERVER_ERROR
                        val errorMsg = parseGeminiErrorMessage(code, body)
                        return@withContext GeminiCatalogHttpResult.Error(
                            reason = reason,
                            keySource = keySource,
                            statusCode = code,
                            message = errorMsg
                        )
                    }

                    val root = JSONObject(body)
                    val pageModels = root.optJSONArray("models")
                    if (pageModels != null) {
                        for (i in 0 until pageModels.length()) {
                            val obj = pageModels.optJSONObject(i) ?: continue
                            aggregatedModels.put(obj)
                        }
                    }

                    val rawNext = root.optString("nextPageToken", "").trim()
                    if (rawNext.isNotEmpty() && visitedTokens.add(rawNext)) {
                        pageTokenFromResponse = rawNext
                    }
                }

                if (pageTokenFromResponse == null) {
                    break
                }
                nextPageToken = pageTokenFromResponse
            }

            val combined = JSONObject().put("models", aggregatedModels).toString()
            GeminiCatalogHttpResult.Success(combined)
        } catch (e: IOException) {
            GeminiCatalogHttpResult.Error(
                reason = CatalogFallbackReason.OFFLINE,
                keySource = keySource,
                message = e.message ?: "Offline"
            )
        } catch (e: Exception) {
            GeminiCatalogHttpResult.Error(
                reason = CatalogFallbackReason.SERVER_ERROR,
                keySource = keySource,
                message = e.message ?: "Failed to parse models response"
            )
        }
    }

    /**
     * Dynamically fetches the list of available models from Google Generative Language API
     */
    suspend fun fetchGeminiModelsFromApi(apiKey: String): Result<String> {
        return when (val res = fetchGeminiModelsPaginated(apiKey, if (apiKey.isBlank()) KeySource.NONE else KeySource.USER)) {
            is GeminiCatalogHttpResult.Success -> Result.success(res.aggregatedModelsJson)
            is GeminiCatalogHttpResult.Error -> Result.failure(IOException(res.message ?: res.reason.name))
        }
    }

    /**
     * Dynamically fetches the list of available models from OpenRouter API
     */
    suspend fun fetchOpenRouterModelsFromApi(apiKey: String = ""): Result<String> = withContext(Dispatchers.IO) {
        if (context != null && !NetworkUtils.isNetworkAvailable(context)) {
            return@withContext Result.failure(IOException("Keine Internetverbindung"))
        }

        try {
            val url = "https://openrouter.ai/api/v1/models"
            val requestBuilder = Request.Builder()
                .url(url)
                .addHeader("HTTP-Referer", "https://deklination.app")
                .addHeader("X-Title", "Deklo")
                .get()

            val trimmedKey = apiKey.trim()
            if (trimmedKey.isNotEmpty()) {
                requestBuilder.addHeader("Authorization", "Bearer $trimmedKey")
            }

            client.newCall(requestBuilder.build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful && body.isNotBlank()) {
                    Result.success(body)
                } else {
                    Result.failure(IOException("Modelle konnten nicht geladen werden (Code: ${response.code})"))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun buildNomenListPrompt(words: String, translationLang: String = "en"): String {
        val isArabic = translationLang.equals("ar", ignoreCase = true)
        val transInstruction = if (isArabic) {
            "Translate each German word directly into ARABIC SCRIPT in \"meaningEnglish\" separated by slashes \"/\" or commas (e.g. \"بيت / شقة / سيارة\"). Do NOT output English words."
        } else {
            "Translate each German word directly to English in \"meaningEnglish\" separated by slashes \"/\" or commas (e.g. \"House / Apartment / Car\")."
        }
        val exampleMeaning = if (isArabic) "بيت / شقة / سيارة" else "House / Apartment / Car"

        return """
            You are an authoritative German linguistic dictionary and translator.
            Translate the following German word or list of German words: "$words".

            IMPORTANT INSTRUCTIONS:
            1. Treat the input strictly as word(s) or a list of words, NEVER as a sentence, regardless of whether the words are separated by commas (, or ،), semicolons (;), slashes (/), dashes (-), or spaces.
            2. SILENTLY correct any spelling or typo errors for each German word.
            3. Clean up the German words into a clean comma-separated list in "word" (e.g. "Haus, Wohnung, Auto").
            4. Provide standard International Phonetic Alphabet (IPA) pronunciation enclosed in square brackets [ ] with stress marks (ˈ) and length (ː) in "ipa" (e.g. "[haʊ̯s], [ˈvoːnʊŋ], [ˈaʊ̯to]").
            5. $transInstruction
            6. For EACH German word, generate a natural, clear German example sentence demonstrating its typical usage in the "examples" array.
            7. Do NOT provide any declension tables, sentences, or grammatical case inflections.
            8. Set "type" to "Wörter" and "gender" to "Wörter".
            9. Provide "–" for genderArticle, pluralNoun, and all singular/plural case forms.

            Return strictly valid JSON matching this schema:
            {
              "type": "Wörter",
              "word": "Haus, Wohnung, Auto",
              "ipa": "[haʊ̯s], [ˈvoːnʊŋ], [ˈaʊ̯to]",
              "gender": "Wörter",
              "genderArticle": "",
              "pluralNoun": "–",
              "meaningEnglish": "$exampleMeaning",
              "examples": [
                { "word": "Haus", "sentence": "Das schöne Haus hat einen großen Garten." },
                { "word": "Wohnung", "sentence": "Die moderne Wohnung liegt im Zentrum der Stadt." },
                { "word": "Auto", "sentence": "Das neue Auto fährt sehr leise und sparsam." }
              ],
              "singular": {
                "nominativ": { "definite": "–", "indefinite": "–", "noArticle": "–" },
                "akkusativ": { "definite": "–", "indefinite": "–", "noArticle": "–" },
                "dativ": { "definite": "–", "indefinite": "–", "noArticle": "–" },
                "genitiv": { "definite": "–", "indefinite": "–", "noArticle": "–" }
              },
              "plural": {
                "nominativ": { "definite": "–", "indefinite": "–", "noArticle": "–" },
                "akkusativ": { "definite": "–", "indefinite": "–", "noArticle": "–" },
                "dativ": { "definite": "–", "indefinite": "–", "noArticle": "–" },
                "genitiv": { "definite": "–", "indefinite": "–", "noArticle": "–" }
              }
            }
        """.trimIndent()
    }

    private fun buildAdjektivPrompt(word: String, translationLang: String = "en"): String {
        val isArabic = translationLang.equals("ar", ignoreCase = true)
        val transInstruction = if (isArabic) {
            "Translate the adjective directly into clear ARABIC SCRIPT in \"meaningEnglish\" (e.g. \"جميل / أنيق\" or \"سريع\"). Do NOT output English words."
        } else {
            "Translate the adjective directly into clear English in \"meaningEnglish\" (e.g. \"beautiful / pretty\" or \"fast / quick\")."
        }
        val exampleMeaning = if (isArabic) "جميل / أنيق" else "beautiful / pretty"

        return """
            You are an authoritative German linguistic dictionary.
            Analyze the German adjective: "$word".

            IMPORTANT INSTRUCTIONS:
            1. SILENTLY correct any typos, misspellings, accent errors, or casing issues in the German adjective (e.g. "schoen" -> "schön", "schnel" -> "schnell").
            2. Base form in "word" (standard lowercase German adjective spelling, e.g. "schön", "schnell", "gut", "groß").
            3. Standard IPA pronunciation enclosed in square brackets [ ] with stress marks and vowel lengths in "ipa" (e.g. "[ʃøːn]", "[ˈʃnɛl]").
            4. Comparative form in "komparativ" (e.g. "schöner", "schneller", "besser", "größer", "höher").
            5. Superlative form with "am" in "superlativ" (e.g. "am schönsten", "am schnellsten", "am besten", "am größten", "am höchsten").
            6. $transInstruction
            7. Provide 2-3 clear, natural German example sentences showing the adjective in use in the "examples" array.
            8. Set "type" to "Adjektiv" and "gender" to "Adjektiv".

            Return strictly valid JSON matching this schema:
            {
              "type": "Adjektiv",
              "word": "schön",
              "ipa": "[ʃøːn]",
              "gender": "Adjektiv",
              "komparativ": "schöner",
              "superlativ": "am schönsten",
              "meaningEnglish": "$exampleMeaning",
              "examples": [
                {
                  "word": "schön",
                  "sentence": "Das Wetter ist heute besonders schön."
                },
                {
                  "word": "schöner",
                  "sentence": "Dieses Bild ist noch schöner als das andere."
                }
              ]
            }
        """.trimIndent()
    }

    private fun buildSentencePrompt(sentence: String, translationLang: String = "en"): String {
        val isArabic = translationLang.equals("ar", ignoreCase = true)
        val transInstruction = if (isArabic) {
            "3. Natural, accurate Arabic translation in ARABIC SCRIPT in \"meaningEnglish\" (e.g. \"هوايتي هي الطبخ في الواقع\"). Do NOT output English words."
        } else {
            "3. Natural, accurate English translation in \"meaningEnglish\"."
        }
        val exampleMeaning = if (isArabic) "هوايتي هي الطبخ في الواقع" else "My hobby is cooking, you see."

        return """
            You are an authoritative German linguistic dictionary and translator.
            Analyze and translate the German sentence or expression: "$sentence".

            IMPORTANT SPELLING & TYPO RULE: If the input sentence contains typos, misspellings, accent/umlaut errors, punctuation issues, or incorrect casing (e.g. "gutn morgn" instead of "Guten Morgen", "wie get es dir" instead of "Wie geht es dir"), SILENTLY correct it to the correct intended German sentence and return the translation for the corrected sentence. Do not ask questions, do not add comments, and do not say "Did you mean?". Return the result as if the user had typed the sentence correctly from the beginning, without showing any indication that a correction occurred.

            Include:
            1. Corrected German sentence in "word" (capitalized correctly, natural German punctuation).
            2. Standard IPA pronunciation of the sentence enclosed in square brackets [ ] with stress marks and vowel lengths in "ipa" (e.g. "[ˈmaɪ̯n ˈhɔbi ɪst ˈnɛːmlɪç ˈkɔxn̩]" or "[viː ɡeːt ɛs diːɐ̯]").
            3. Type: "Satz".
            $transInstruction
            4. Generate 2 to 3 short, natural German example sentences related to the original sentence in the "examples" array. For each example, provide the key differing/highlighted word or topic in "word" and the complete German example sentence in "sentence".
               For example, if the input is "Mein Hobby ist nämlich Kochen.", examples could be:
               [
                 { "word": "Lesen", "sentence": "Mein Hobby ist Lesen." },
                 { "word": "Schwimmen", "sentence": "Mein Hobby ist Schwimmen." },
                 { "word": "Musik hören", "sentence": "Mein Hobby ist Musik hören." }
               ]
            5. For gender and pluralNoun, provide "–".
            6. For all grammatical cases (nominativ, akkusativ, dativ, genitiv, ablativ), provide "–".

            Return strictly valid JSON only matching this schema:
            {
              "type": "Satz",
              "word": "Mein Hobby ist nämlich Kochen.",
              "ipa": "[ˈmaɪ̯n ˈhɔbi ɪst ˈnɛːmlɪç ˈkɔxn̩]",
              "gender": "–",
              "genderArticle": "",
              "pluralNoun": "–",
              "meaningEnglish": "$exampleMeaning",
              "examples": [
                { "word": "Lesen", "sentence": "Mein Hobby ist Lesen." },
                { "word": "Schwimmen", "sentence": "Mein Hobby ist Schwimmen." },
                { "word": "Musik hören", "sentence": "Mein Hobby ist Musik hören." }
              ],
              "singular": {
                "nominativ": { "definite": "–", "indefinite": "–", "noArticle": "–" },
                "akkusativ": { "definite": "–", "indefinite": "–", "noArticle": "–" },
                "dativ": { "definite": "–", "indefinite": "–", "noArticle": "–" },
                "genitiv": { "definite": "–", "indefinite": "–", "noArticle": "–" },
                "ablativ": { "definite": "–", "indefinite": "–", "noArticle": "–" }
              },
              "plural": {
                "nominativ": { "definite": "–", "indefinite": "–", "noArticle": "–" },
                "akkusativ": { "definite": "–", "indefinite": "–", "noArticle": "–" },
                "dativ": { "definite": "–", "indefinite": "–", "noArticle": "–" },
                "genitiv": { "definite": "–", "indefinite": "–", "noArticle": "–" },
                "ablativ": { "definite": "–", "indefinite": "–", "noArticle": "–" }
              }
            }
        """.trimIndent()
    }

    private fun buildNounPrompt(word: String, translationLang: String = "en"): String {
        val isArabic = translationLang.equals("ar", ignoreCase = true)
        val transInstruction = if (isArabic) {
            "5. Clear Arabic translation / meaning in ARABIC SCRIPT in \"meaningEnglish\" (e.g. \"طاولة / مكتب\", \"كتاب\", \"سيارة\", \"امرأة\"). Do NOT output English words."
        } else {
            "5. Clear English translation / meaning (e.g. \"table / desk\", \"book\", \"car\", \"woman\")."
        }
        val exampleMeaning = if (isArabic) "طاولة / مكتب" else "table / desk"

        return """
            You are an authoritative German linguistic dictionary.
            Analyze the German noun: "$word".
            IMPORTANT SPELLING & TYPO RULE: If the input word contains typos, misspellings, accent errors, or incorrect casing (e.g. "tifcht" instead of "Tisch", "abfel" instead of "Apfel", "frau" instead of "Frau"), SILENTLY correct it to the correct intended German noun and return the full declension table for the corrected word. Do not ask questions, do not add comments, and do not say "Did you mean?". Return the JSON directly for the corrected word.
            Provide the complete declension table for SINGULAR and PLURAL across all 4 German grammatical cases: Nominativ, Akkusativ, Dativ, and Genitiv.
            Include:
            1. Base noun (capitalized correctly in German).
            2. Gender ("Maskulin", "Feminin", "Neutrum", or "Pluralwort").
            3. Base definite article ("der", "die", or "das").
            4. Plural noun form with article (e.g. "die Tische", "die Bücher", "die Frauen").
            5. Standard IPA (International Phonetic Alphabet) pronunciation enclosed in square brackets [ ] with stress marks (ˈ) and length (ː) in "ipa" (e.g. "[ˈkɛʁtçən]" or "[tɪʃ]").
            $transInstruction
            6. For Singular and Plural, provide the 4 cases (nominativ, akkusativ, dativ, genitiv) with:
               - definite: with definite article (der/die/das/des/dem/den etc. and inflected noun, e.g. "des Mannes", "dem Mann", "den Männern")
               - indefinite: with indefinite article (ein/eine/einen/einem/eines for singular; keine/keinen/keiner for plural)
               - noArticle: with zero article (e.g. "Mann", "Mannes", "Männer", "Männern")
            Ensure grammatical precision (weak masculine n-deklination if applicable like "des Studenten", genitive -(e)s, dativ plural -(e)n).

            Return strictly valid JSON only matching this schema:
            {
              "type": "Nomen",
              "word": "Tisch",
              "ipa": "[tɪʃ]",
              "gender": "Maskulin",
              "genderArticle": "der",
              "pluralNoun": "die Tische",
              "meaningEnglish": "$exampleMeaning",
              "singular": {
                "nominativ": { "definite": "der Tisch", "indefinite": "ein Tisch", "noArticle": "Tisch" },
                "akkusativ": { "definite": "den Tisch", "indefinite": "einen Tisch", "noArticle": "Tisch" },
                "dativ": { "definite": "dem Tisch", "indefinite": "einem Tisch", "noArticle": "Tisch" },
                "genitiv": { "definite": "des Tisches", "indefinite": "eines Tisches", "noArticle": "Tisches" }
              },
              "plural": {
                "nominativ": { "definite": "die Tische", "indefinite": "keine Tische", "noArticle": "Tische" },
                "akkusativ": { "definite": "die Tische", "indefinite": "keine Tische", "noArticle": "Tische" },
                "dativ": { "definite": "den Tischen", "indefinite": "keinen Tischen", "noArticle": "Tischen" },
                "genitiv": { "definite": "der Tische", "indefinite": "keiner Tische", "noArticle": "Tische" }
              }
            }
        """.trimIndent()
    }

    private fun buildVerbPrompt(word: String, translationLang: String = "en"): String {
        val isArabic = translationLang.equals("ar", ignoreCase = true)
        val transInstruction = if (isArabic) {
            "10. Clear Arabic translation / meaning in ARABIC SCRIPT in \"meaningEnglish\" and \"english\" (e.g. \"يعمل\", \"يذهب\", \"يشكّل، يعلّم، يبني\"). Do NOT output English words."
        } else {
            "10. Clear English translation / meaning (e.g. \"to work\", \"to go\", \"to form, to educate, to build\")."
        }
        val exampleMeaning = if (isArabic) "يعمل" else "to work"

        return """
            You are an authoritative German linguistic dictionary.
            Analyze the German verb: "$word".
            IMPORTANT SPELLING & TYPO RULE: If the input word contains typos, misspellings, accent errors, or incorrect casing (e.g. "arbeiteb" instead of "arbeiten", "gehn" instead of "gehen", "schlafn" instead of "schlafen"), SILENTLY correct it to the correct intended German verb and return the full conjugation table for the corrected verb. Do not ask questions, do not add comments, and do not say "Did you mean?". Return the JSON directly for the corrected word.
            Provide the complete conjugation across all 6 German tenses (Präsens, Präteritum, Perfekt, Plusquamperfekt, Futur I, Futur II) for the active indicative (Indikativ Aktiv), the Imperativ (du, ihr, Sie), and the fundamental forms (Infinitiv, Hilfsverb haben/sein, Partizip I, Partizip II).
            Include:
            1. Infinitiv (base verb in lowercase/correct German spelling, e.g. "arbeiten", "gehen", "sehen").
            2. Standard IPA (International Phonetic Alphabet) pronunciation enclosed in square brackets [ ] with stress marks (ˈ) and length (ː) in "ipa" (e.g. "[ˈaʁbaɪ̯tn̩]").
            3. Hilfsverb ("haben" or "sein").
            4. Auxiliary ("hat" or "ist").
            5. Präteritum 3rd person singular form (e.g. "arbeitete", "nahm", "ging").
            6. Partizip I (e.g. "arbeitend", "gehend").
            7. Partizip II (e.g. "gearbeitet", "gegangen").
            8. Verb Type ("stark", "schwach", or "gemischt").
            9. Separability ("trennbar" or "untrennbar", or empty string "" if not a compound prefix verb).
            10. Case object ("Akk.", "Dat.", "Gen.", "Akk. / Dat." or empty string "" if intransitive).
            $transInstruction
            11. Imperativ:
               - du (e.g. "arbeite", "geh")
               - ihr (e.g. "arbeitet", "geht")
               - sie (e.g. "arbeiten Sie", "gehen Sie")
            12. All 6 tenses with all 6 grammatical persons:
               - ich
               - du
               - erSieEs (er/sie/es)
               - wir
               - ihr
               - sieSie (sie/Sie)
            Tenses required:
            - praesens (Präsens)
            - praeteritum (Präteritum)
            - perfekt (Perfekt)
            - plusquamperfekt (Plusquamperfekt)
            - futur1 (Futur I)
            - futur2 (Futur II)

            Return strictly valid JSON only matching this exact schema:
            {
              "type": "Verb",
              "word": "arbeiten",
              "infinitiv": "arbeiten",
              "ipa": "[ˈaʁbaɪ̯tn̩]",
              "hilfsverb": "haben",
              "auxiliary": "hat",
              "praeteritum": "arbeitete",
              "partizip1": "arbeitend",
              "partizip2": "gearbeitet",
              "verb_type": "schwach",
              "separable": "untrennbar",
              "case_object": "Akk.",
              "meaningEnglish": "$exampleMeaning",
              "english": "$exampleMeaning",
              "imperativ": {
                "du": "arbeite",
                "ihr": "arbeitet",
                "sie": "arbeiten Sie"
              },
              "tenses": {
                "praesens": { "ich": "arbeite", "du": "arbeitest", "erSieEs": "arbeitet", "wir": "arbeiten", "ihr": "arbeitet", "sieSie": "arbeiten" },
                "praeteritum": { "ich": "arbeitete", "du": "arbeitetest", "erSieEs": "arbeitete", "wir": "arbeiteten", "ihr": "arbeitetet", "sieSie": "arbeiteten" },
                "perfekt": { "ich": "habe gearbeitet", "du": "hast gearbeitet", "erSieEs": "hat gearbeitet", "wir": "haben gearbeitet", "ihr": "habt gearbeitet", "sieSie": "haben gearbeitet" },
                "plusquamperfekt": { "ich": "hatte gearbeitet", "du": "hattest gearbeitet", "erSieEs": "hatte gearbeitet", "wir": "hatten gearbeitet", "ihr": "hattet gearbeitet", "sieSie": "hatten gearbeitet" },
                "futur1": { "ich": "werde arbeiten", "du": "wirst arbeiten", "erSieEs": "wird arbeiten", "wir": "werden arbeiten", "ihr": "werdet arbeiten", "sieSie": "werden arbeiten" },
                "futur2": { "ich": "werde gearbeitet haben", "du": "wirst gearbeitet haben", "erSieEs": "wird gearbeitet haben", "wir": "werden gearbeitet haben", "ihr": "werdet gearbeitet haben", "sieSie": "werden gearbeitet haben" }
              }
            }
        """.trimIndent()
    }

    private fun extractGeminiContentText(responseJson: String): String {
        val root = JSONObject(responseJson)
        val candidates = root.optJSONArray("candidates")
            ?: throw IOException("Keine Antwort von Gemini API erhalten.")
        if (candidates.length() == 0) {
            throw IOException("Keine Antwort von Gemini API erhalten.")
        }
        val firstCandidate = candidates.getJSONObject(0)
        val content = firstCandidate.optJSONObject("content")
            ?: throw IOException("Antwortinhalt fehlt.")
        val parts = content.optJSONArray("parts")
            ?: throw IOException("Antwortteile fehlen.")
        val firstPart = parts.getJSONObject(0)
        return cleanJsonText(firstPart.optString("text", ""))
    }

    private fun extractOpenAiContentText(responseJson: String): String {
        val root = JSONObject(responseJson)
        val choices = root.optJSONArray("choices")
            ?: throw IOException("Keine Antwortauswahl von ${root.optString("model", "Modell")} erhalten.")
        if (choices.length() == 0) {
            throw IOException("Leere Antwort vom Modellanbieter erhalten.")
        }
        val firstChoice = choices.getJSONObject(0)
        val message = firstChoice.optJSONObject("message")
            ?: throw IOException("Nachrichtenobjekt fehlt in der Antwort.")
        val content = message.optString("content", "")
            .ifBlank { message.optString("reasoning_content", "") }
            .ifBlank { message.optString("reasoning", "") }
            .ifBlank { firstChoice.optString("text", "") }
        return cleanJsonText(content)
    }

    private fun cleanJsonText(raw: String): String = ResponseValidator.cleanJsonText(raw)

    private fun parseGeminiErrorStatus(responseBody: String): String? {
        return runCatching {
            val root = JSONObject(responseBody)
            root.optJSONObject("error")?.optString("status", "")?.trim()?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun parseGeminiErrorMessage(code: Int, responseBody: String): String {
        return try {
            val root = JSONObject(responseBody)
            val errorObj = root.optJSONObject("error")
            val message = errorObj?.optString("message", "")
            val status = errorObj?.optString("status", "")
            when {
                status.equals("API_KEY_INVALID", ignoreCase = true) ||
                code == 401 ||
                (code in listOf(400, 403) && (message?.contains("API key", ignoreCase = true) == true || message?.contains("API_KEY", ignoreCase = true) == true)) ->
                    "Invalid Gemini API Key. Please check your key at ai.google.dev."
                code == 404 ->
                    "Ausgewähltes Gemini-Modell wurde nicht gefunden. Bitte wählen Sie ein anderes Modell (z. B. gemini-3.8-flash)."
                code == 429 || status.equals("RESOURCE_EXHAUSTED", ignoreCase = true) ->
                    "Gemini API Kontingent erreicht (429). Bitte warten Sie einen Moment oder wählen Sie ein anderes Modell."
                !message.isNullOrBlank() ->
                    "Gemini Fehler: ${ErrorClassifierAndHealer.redactSensitiveText(message)}"
                else ->
                    "Verbindungsfehler zu Google Gemini (Code $code)"
            }
        } catch (e: Exception) {
            "Verbindungsfehler zu Google Gemini (Code $code)"
        }
    }

    private fun parseOpenAiErrorMessage(provider: ModelProvider, code: Int, responseBody: String): String {
        return try {
            val root = JSONObject(responseBody)
            val errorObj = root.optJSONObject("error")
            val message = errorObj?.optString("message", "")
            when {
                code == 401 ->
                    "Ungültiger API-Schlüssel für ${provider.displayName}. Bitte überprüfen Sie Ihren Schlüssel."
                code == 403 ->
                    "Zugriff verweigert für ${provider.displayName} (403). Überprüfen Sie Berechtigungen oder Kontoguthaben."
                code == 429 ->
                    "Ratenlimit für ${provider.displayName} erreicht (429). Bitte warten Sie kurz."
                !message.isNullOrBlank() ->
                    "${provider.displayName} Fehler: $message"
                else ->
                    "Fehler bei ${provider.displayName} (Code $code)"
            }
        } catch (e: Exception) {
            "Fehler bei ${provider.displayName} (Code $code)"
        }
    }
}
