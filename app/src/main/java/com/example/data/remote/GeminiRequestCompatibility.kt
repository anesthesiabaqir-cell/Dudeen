package com.example.data.remote

import com.example.data.AttemptRecord
import com.example.data.AttemptReport
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class ModelFamily {
    FLASH,
    FLASH_LITE,
    PRO,
    OTHER
}

enum class ModelStability(val rank: Int) {
    STABLE(0),
    PREVIEW(1),
    EXPERIMENTAL(2),
    ALIAS(3)
}

data class ModelGeneration(
    val major: Int,
    val minor: Int
) : Comparable<ModelGeneration> {
    override fun compareTo(other: ModelGeneration): Int {
        val majorCmp = major.compareTo(other.major)
        return if (majorCmp != 0) majorCmp else minor.compareTo(other.minor)
    }

    val isUnknown: Boolean get() = major < 0

    companion object {
        val UNKNOWN = ModelGeneration(-1, -1)
    }
}

data class ParsedModelDescriptor(
    val normalizedId: String,
    val family: ModelFamily,
    val generation: ModelGeneration,
    val stability: ModelStability,
    val isTextGeneration: Boolean,
    val isAlias: Boolean,
    val isPreview: Boolean
) {
    fun generationKey(): String = when {
        isAlias -> "alias"
        generation.isUnknown -> "unknown"
        else -> "${generation.major}.${generation.minor}"
    }
}

/**
 * Rule-based parser for live Gemini model IDs (no hardcoded model lists).
 */
object ModelDescriptorParser {

    private val GENERATION_REGEX = Regex("gemini-([0-9]+)(?:\\.([0-9]+))?")

    private val RETIRED_MAJOR_GENERATIONS = setOf(1)
    private val RETIRED_EXACT_GENERATIONS = setOf(ModelGeneration(2, 0))

    private val NON_TEXT_BLOCKED_TOKENS = setOf(
        "embedding",
        "embed",
        "aqa",
        "imagen",
        "veo",
        "lyria",
        "tts",
        "image",
        "live",
        "audio",
        "robotics",
        "computer",
        "omni",
        "nano",
        "banana",
        "research",
        "antigravity",
        "decision",
        "bisheng"
    )

    fun normalizeModelId(rawModelId: String): String {
        var normalized = rawModelId.trim().lowercase(Locale.ROOT)
        while (normalized.startsWith("models/")) {
            normalized = normalized.removePrefix("models/").trim()
        }
        return normalized
    }

    fun parse(
        rawModelId: String,
        supportedGenerationMethods: List<String>? = null
    ): ParsedModelDescriptor {
        val normalized = normalizeModelId(rawModelId)
        val isAlias = normalized.endsWith("-latest")
        val isPreview = normalized.contains("preview")
        val isExperimental = normalized.contains("exp")

        val stability = when {
            isAlias -> ModelStability.ALIAS
            isPreview -> ModelStability.PREVIEW
            isExperimental -> ModelStability.EXPERIMENTAL
            else -> ModelStability.STABLE
        }

        val family = when {
            normalized.contains("flash-lite") || normalized.contains("lite") -> ModelFamily.FLASH_LITE
            normalized.contains("flash") -> ModelFamily.FLASH
            normalized.contains("pro") -> ModelFamily.PRO
            else -> ModelFamily.OTHER
        }

        val generation = if (isAlias) {
            // Hot-swapped -latest aliases do not pin a fixed generation; treat conservatively
            ModelGeneration.UNKNOWN
        } else {
            val match = GENERATION_REGEX.find(normalized)
            if (match != null) {
                val major = match.groupValues[1].toIntOrNull() ?: -1
                val minor = match.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() }?.toIntOrNull() ?: 0
                if (major >= 0) ModelGeneration(major, minor) else ModelGeneration.UNKNOWN
            } else {
                ModelGeneration.UNKNOWN
            }
        }

        val supportsGenMethod = supportedGenerationMethods?.any {
            it.equals("generateContent", ignoreCase = true)
        } ?: true

        val tokens = normalized.split('-').filter { it.isNotBlank() }.toSet()
        val hasBlockedToken = tokens.any { it in NON_TEXT_BLOCKED_TOKENS }

        val isTextGeneration = normalized.startsWith("gemini-") &&
            supportsGenMethod &&
            !hasBlockedToken

        return ParsedModelDescriptor(
            normalizedId = normalized,
            family = family,
            generation = generation,
            stability = stability,
            isTextGeneration = isTextGeneration,
            isAlias = isAlias,
            isPreview = isPreview
        )
    }

    /**
     * Hard shut-down / retired models (1.x and 2.0, plus omni previews).
     */
    fun isShutDownModel(rawModelId: String): Boolean {
        val desc = parse(rawModelId)
        if (!GeminiRetirements.hasFreeTier(desc.normalizedId)) return true
        if (GeminiRetirements.excludes(desc.normalizedId)) return true
        val gen = desc.generation
        val tokens = desc.normalizedId.split('-').filter { it.isNotBlank() }.toSet()
        if (tokens.contains("omni")) return true
        if (gen.isUnknown) return false
        return gen.major in RETIRED_MAJOR_GENERATIONS || gen in RETIRED_EXACT_GENERATIONS
    }

    /**
     * Legacy/deprecated generations (< 3.0, e.g. 2.5 series). Kept eligible in active catalog & pool.
     */
    fun isLegacyDeprecatedGeneration(descriptor: ParsedModelDescriptor): Boolean {
        return !descriptor.generation.isUnknown && descriptor.generation.major < 3
    }

    /**
     * Checks live `v1beta/models` metadata (`description` / `displayName`) for explicit deprecation notices.
     */
    fun isDeprecatedByMetadata(description: String, displayName: String = ""): Boolean {
        val corpus = "$displayName $description".lowercase(Locale.ROOT)
        return corpus.contains("deprecated") ||
            corpus.contains("discontinued") ||
            corpus.contains("shut down") ||
            corpus.contains("shutdown") ||
            corpus.contains("end of life") ||
            corpus.contains("end-of-life") ||
            corpus.contains("will be retired") ||
            corpus.contains("retired") ||
            corpus.contains("sunset")
    }
}

enum class ThinkingConfigMode {
    LEVEL_LOW,
    BUDGET_ZERO,
    OMIT
}

/**
 * Per-model capability overrides learned from HTTP 400 validation feedback.
 * Persisted in the cache envelope and invalidated when catalog `version` changes or after 7 days.
 */
data class CapabilityOverride(
    val modelId: String,
    val stripThinkingConfig: Boolean = false,
    val stripSampling: Boolean = false,
    val stripCandidateCount: Boolean = false,
    val stripPenalties: Boolean = false,
    val stripPrefill: Boolean = false,
    val stripResponseSchema: Boolean = false,
    val safeMinimalOnly: Boolean = false,
    val catalogVersion: String = "",
    val updatedAtMillis: Long = 0L
) {
    fun isExpired(nowMillis: Long, currentCatalogVersion: String = ""): Boolean {
        if (updatedAtMillis > 0L && (nowMillis - updatedAtMillis) > OVERRIDE_TTL_MS) return true
        if (catalogVersion.isNotBlank() &&
            currentCatalogVersion.isNotBlank() &&
            !catalogVersion.equals(currentCatalogVersion, ignoreCase = true)
        ) {
            return true
        }
        return false
    }

    fun toStrippedFieldNames(): List<String> = buildList {
        if (safeMinimalOnly) add("safeMinimal")
        if (stripThinkingConfig) add("thinkingConfig")
        if (stripSampling) add("sampling")
        if (stripCandidateCount) add("candidateCount")
        if (stripPenalties) add("penalties")
        if (stripPrefill) add("prefill")
        if (stripResponseSchema) add("responseSchema/mime")
    }

    fun merge(other: CapabilityOverride): CapabilityOverride = copy(
        stripThinkingConfig = stripThinkingConfig || other.stripThinkingConfig,
        stripSampling = stripSampling || other.stripSampling,
        stripCandidateCount = stripCandidateCount || other.stripCandidateCount,
        stripPenalties = stripPenalties || other.stripPenalties,
        stripPrefill = stripPrefill || other.stripPrefill,
        stripResponseSchema = stripResponseSchema || other.stripResponseSchema,
        safeMinimalOnly = safeMinimalOnly || other.safeMinimalOnly,
        catalogVersion = other.catalogVersion.ifBlank { catalogVersion },
        updatedAtMillis = maxOf(updatedAtMillis, other.updatedAtMillis)
    )

    companion object {
        const val OVERRIDE_TTL_MS = 7L * 24L * 60L * 60L * 1000L
    }
}

data class CapabilityProfile(
    val allowSampling: Boolean,
    val thinkingMode: ThinkingConfigMode,
    val allowResponseMimeType: Boolean,
    val allowResponseSchema: Boolean,
    val maxOutputTokens: Int = 8192
)

/**
 * Resolves model capabilities and builds minimal, generation-compatible Gemini `:generateContent` payloads.
 */
object PayloadBuilder {

    const val DEFAULT_SYSTEM_INSTRUCTION =
        "You are an authoritative German linguistic dictionary and translator. Always respond with valid JSON matching the requested schema."

    fun resolveCapabilityProfile(
        descriptor: ParsedModelDescriptor,
        override: CapabilityOverride? = null,
        forceOmitThinking: Boolean = false,
        maxOutputTokensOverride: Int? = null
    ): CapabilityProfile {
        var allowSampling: Boolean
        var thinkingMode: ThinkingConfigMode

        when {
            descriptor.stability == ModelStability.ALIAS || descriptor.generation.isUnknown -> {
                // Conservative baseline for -latest aliases or unknown future generations
                allowSampling = false
                thinkingMode = ThinkingConfigMode.OMIT
            }

            descriptor.generation.major >= 3 -> {
                // Gemini 3.0+: never send sampling params, never send thinkingBudget or MINIMAL; use LOW
                allowSampling = false
                thinkingMode = ThinkingConfigMode.LEVEL_LOW
            }

            descriptor.generation == ModelGeneration(2, 5) -> {
                allowSampling = true
                thinkingMode = if (descriptor.family == ModelFamily.FLASH || descriptor.family == ModelFamily.FLASH_LITE) {
                    ThinkingConfigMode.BUDGET_ZERO
                } else {
                    ThinkingConfigMode.OMIT
                }
            }

            else -> {
                // Gemini 2.0 / 1.5 / earlier known stable models
                allowSampling = true
                thinkingMode = ThinkingConfigMode.OMIT
            }
        }

        var allowResponseMimeType = true
        var allowResponseSchema = false // App uses prompt-level JSON schema + responseMimeType

        if (override != null) {
            if (override.safeMinimalOnly) {
                allowSampling = false
                thinkingMode = ThinkingConfigMode.OMIT
            }
            if (override.stripSampling) {
                allowSampling = false
            }
            if (override.stripThinkingConfig) {
                thinkingMode = ThinkingConfigMode.OMIT
            }
            if (override.stripResponseSchema) {
                allowResponseSchema = false
                allowResponseMimeType = false
            }
        }

        if (forceOmitThinking) {
            thinkingMode = ThinkingConfigMode.OMIT
        }

        return CapabilityProfile(
            allowSampling = allowSampling,
            thinkingMode = thinkingMode,
            allowResponseMimeType = allowResponseMimeType,
            allowResponseSchema = allowResponseSchema,
            maxOutputTokens = maxOutputTokensOverride ?: 8192
        )
    }

    /**
     * Builds minimal Gemini `:generateContent` JSON adhering to Section 4.2 & 4.3:
     * - User turn last (never trailing model prefill turn)
     * - Top-level `systemInstruction`
     * - No `candidateCount`, `frequencyPenalty`, `presencePenalty`
     * - Generation-specific thinking and sampling rules
     */
    fun buildGenerateContentJson(
        prompt: String,
        descriptor: ParsedModelDescriptor,
        override: CapabilityOverride? = null,
        forceOmitThinking: Boolean = false,
        maxOutputTokensOverride: Int? = null,
        strictJsonInstruction: Boolean = false
    ): JSONObject {
        val profile = resolveCapabilityProfile(
            descriptor = descriptor,
            override = override,
            forceOmitThinking = forceOmitThinking,
            maxOutputTokensOverride = maxOutputTokensOverride
        )

        val effectivePrompt = if (strictJsonInstruction) {
            "$prompt\n\nCRITICAL: Output ONLY a single valid JSON object starting with '{' and ending with '}'. No markdown, no prose."
        } else {
            prompt
        }

        val effectiveSystemInstruction = if (!profile.allowResponseMimeType) {
            "$DEFAULT_SYSTEM_INSTRUCTION Return strictly raw valid JSON with no markdown backticks or commentary."
        } else {
            DEFAULT_SYSTEM_INSTRUCTION
        }

        return JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().apply {
                    put(JSONObject().put("text", effectiveSystemInstruction))
                })
            })

            // Contents ends with user turn (never trailing model turn prefill)
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", effectivePrompt))
                    })
                })
            })

            put("generationConfig", JSONObject().apply {
                if (profile.allowResponseMimeType) {
                    put("responseMimeType", "application/json")
                }
                put("maxOutputTokens", profile.maxOutputTokens)
                if (profile.allowSampling) {
                    put("temperature", 0.1)
                }
                when (profile.thinkingMode) {
                    ThinkingConfigMode.LEVEL_LOW -> {
                        put("thinkingConfig", JSONObject().apply {
                            put("thinkingLevel", "LOW")
                        })
                    }
                    ThinkingConfigMode.BUDGET_ZERO -> {
                        put("thinkingConfig", JSONObject().apply {
                            put("thinkingBudget", 0)
                        })
                    }
                    ThinkingConfigMode.OMIT -> Unit
                }
            })
        }
    }
}

data class HealMatchResult(
    val matchedSpecificField: Boolean,
    val updatedOverride: CapabilityOverride,
    val newlyStrippedFields: List<String>
)

/**
 * Error classifier & self-healing mapper for HTTP 400 and 429 RetryInfo.
 */
object ErrorClassifierAndHealer {

    private val GOOGLE_API_KEY_REGEX = Regex("AIza[A-Za-z0-9_\\-]{10,}")
    private val URL_KEY_PARAM_REGEX = Regex("([?&]key=)[^&\\s]+", RegexOption.IGNORE_CASE)
    private val RETRY_DELAY_SECONDS_REGEX = Regex("([0-9]+(?:\\.[0-9]+)?)s", RegexOption.IGNORE_CASE)

    fun redactSensitiveText(input: String, activeKey: String = ""): String {
        var text = input
        val trimmedKey = activeKey.trim()
        if (trimmedKey.length >= 6) {
            text = text.replace(trimmedKey, "[REDACTED_KEY]")
        }
        text = GOOGLE_API_KEY_REGEX.replace(text, "[REDACTED_KEY]")
        text = URL_KEY_PARAM_REGEX.replace(text, "$1[REDACTED_KEY]")
        return text
    }

    fun isAuthFailure(code: Int, responseBody: String): Boolean {
        if (code == 401 || code == 403) return true
        if (code == 400) {
            return responseBody.contains("API_KEY_INVALID", ignoreCase = true) ||
                responseBody.contains("API key not valid", ignoreCase = true) ||
                responseBody.contains("API key expired", ignoreCase = true)
        }
        return false
    }

    fun isOverloadFailure(code: Int, apiStatus: String?, responseBody: String): Boolean {
        if (code == 503) return true
        if (apiStatus.equals("UNAVAILABLE", ignoreCase = true)) return true
        if (code in 500..599) {
            return responseBody.contains("high demand", ignoreCase = true) ||
                responseBody.contains("overloaded", ignoreCase = true) ||
                responseBody.contains("temporarily unavailable", ignoreCase = true)
        }
        return false
    }

    fun healFrom400(
        modelId: String,
        responseBody: String,
        currentOverride: CapabilityOverride?,
        catalogVersion: String = "",
        nowMillis: Long = System.currentTimeMillis()
    ): HealMatchResult {
        val searchCorpus = buildErrorSearchCorpus(responseBody).lowercase(Locale.ROOT)
        val base = currentOverride ?: CapabilityOverride(
            modelId = ModelDescriptorParser.normalizeModelId(modelId),
            catalogVersion = catalogVersion,
            updatedAtMillis = nowMillis
        )

        var stripThinking = false
        var stripSampling = false
        var stripCandidateCount = false
        var stripPenalties = false
        var stripPrefill = false
        var stripResponseSchema = false

        val stripped = mutableListOf<String>()

        if (searchCorpus.contains("thinking") ||
            searchCorpus.contains("thinkinglevel") ||
            searchCorpus.contains("thinkingbudget")
        ) {
            stripThinking = true
            stripped.add("thinkingConfig")
        }

        if (searchCorpus.contains("temperature") ||
            searchCorpus.contains("top_p") ||
            searchCorpus.contains("topp") ||
            searchCorpus.contains("top_k") ||
            searchCorpus.contains("topk")
        ) {
            stripSampling = true
            stripped.add("sampling")
        }

        if (searchCorpus.contains("candidate")) {
            stripCandidateCount = true
            stripped.add("candidateCount")
        }

        if (searchCorpus.contains("penalty")) {
            stripPenalties = true
            stripped.add("penalties")
        }

        if (searchCorpus.contains("model turn") ||
            searchCorpus.contains("prefill") ||
            searchCorpus.contains("last turn")
        ) {
            stripPrefill = true
            stripped.add("prefill")
        }

        if (searchCorpus.contains("schema") ||
            searchCorpus.contains("responseschema") ||
            searchCorpus.contains("mime")
        ) {
            stripResponseSchema = true
            stripped.add("responseSchema/mime")
        }

        val matchedSpecific = stripped.isNotEmpty()
        val safeMinimal = if (!matchedSpecific) {
            stripped.add("safeMinimal")
            true
        } else {
            false
        }

        val delta = CapabilityOverride(
            modelId = ModelDescriptorParser.normalizeModelId(modelId),
            stripThinkingConfig = stripThinking,
            stripSampling = stripSampling,
            stripCandidateCount = stripCandidateCount,
            stripPenalties = stripPenalties,
            stripPrefill = stripPrefill,
            stripResponseSchema = stripResponseSchema,
            safeMinimalOnly = safeMinimal,
            catalogVersion = catalogVersion,
            updatedAtMillis = nowMillis
        )

        return HealMatchResult(
            matchedSpecificField = matchedSpecific,
            updatedOverride = base.merge(delta),
            newlyStrippedFields = stripped
        )
    }

    fun parseRetryDelaySeconds(responseBody: String, retryAfterHeaderSeconds: Long?): Long? {
        if (retryAfterHeaderSeconds != null && retryAfterHeaderSeconds >= 0L) {
            return retryAfterHeaderSeconds
        }
        return runCatching {
            val root = JSONObject(responseBody)
            val details = root.optJSONObject("error")?.optJSONArray("details") ?: return@runCatching null
            for (i in 0 until details.length()) {
                val obj = details.optJSONObject(i) ?: continue
                val retryDelay = obj.optString("retryDelay", "").trim()
                if (retryDelay.isNotBlank()) {
                    val match = RETRY_DELAY_SECONDS_REGEX.find(retryDelay)
                    val secondsFloat = match?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                    if (secondsFloat != null) {
                        return@runCatching kotlin.math.ceil(secondsFloat).toLong().coerceAtLeast(1L)
                    }
                }
            }
            null
        }.getOrNull()
    }

    fun extract400Signature(responseBody: String, errorStatus: String? = null): String {
        val corpus = buildErrorSearchCorpus(responseBody)
            .lowercase(Locale.ROOT)
            .replace(Regex("gemini-[a-z0-9._-]+"), "<model>")
            .replace(Regex("\\s+"), " ")
            .trim()
        val status = errorStatus?.trim()?.uppercase(Locale.ROOT).orEmpty().ifBlank { "INVALID_ARGUMENT" }
        return "$status:${corpus.take(180)}"
    }

    private fun buildErrorSearchCorpus(responseBody: String): String {
        return runCatching {
            val root = JSONObject(responseBody)
            val err = root.optJSONObject("error") ?: return@runCatching responseBody
            val sb = StringBuilder()
            sb.append(err.optString("message", "")).append(' ')
            sb.append(err.optString("status", "")).append(' ')
            val details = err.optJSONArray("details")
            if (details != null) {
                for (i in 0 until details.length()) {
                    val detailObj = details.optJSONObject(i) ?: continue
                    val violations = detailObj.optJSONArray("fieldViolations")
                    if (violations != null) {
                        for (v in 0 until violations.length()) {
                            val violation = violations.optJSONObject(v) ?: continue
                            sb.append(violation.optString("field", "")).append(' ')
                            sb.append(violation.optString("description", "")).append(' ')
                        }
                    } else {
                        sb.append(detailObj.toString()).append(' ')
                    }
                }
            }
            sb.toString()
        }.getOrDefault(responseBody)
    }
}

sealed interface ValidatedGeminiResponse {
    data class Valid(
        val cleanedJsonText: String,
        val modelVersion: String?
    ) : ValidatedGeminiResponse

    data class EmptyOrTruncated(
        val finishReason: String,
        val modelVersion: String?,
        val detail: String
    ) : ValidatedGeminiResponse

    data class SafetyBlocked(
        val finishReason: String,
        val modelVersion: String?
    ) : ValidatedGeminiResponse

    data class InvalidJson(
        val rawText: String,
        val modelVersion: String?
    ) : ValidatedGeminiResponse
}

/**
 * Validates HTTP 200 responses from Gemini `:generateContent`:
 * - Strips thought parts (`thought == true`) and ignores thought signatures
 * - Detects safety blocks, MAX_TOKENS truncation, empty bodies, and unparseable JSON
 * - Captures `modelVersion` for alias resolution diagnostics
 */
object ResponseValidator {

    private val SAFETY_BLOCK_REASONS = setOf(
        "SAFETY",
        "RECITATION",
        "PROHIBITED_CONTENT",
        "BLOCKLIST",
        "SPII",
        "IMAGE_SAFETY",
        "LANGUAGE"
    )

    fun validate(responseBody: String): ValidatedGeminiResponse {
        val root = try {
            JSONObject(responseBody)
        } catch (e: Exception) {
            return ValidatedGeminiResponse.InvalidJson(responseBody, null)
        }

        val modelVersion = root.optString("modelVersion", "").trim().takeIf { it.isNotBlank() }

        val promptBlockReason = root.optJSONObject("promptFeedback")
            ?.optString("blockReason", "")
            ?.trim()
            .orEmpty()
        if (promptBlockReason.isNotBlank()) {
            return ValidatedGeminiResponse.SafetyBlocked(promptBlockReason, modelVersion)
        }

        val candidates = root.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            return ValidatedGeminiResponse.EmptyOrTruncated(
                finishReason = "NO_CANDIDATES",
                modelVersion = modelVersion,
                detail = "Gemini returned no candidates."
            )
        }

        val firstCandidate = candidates.optJSONObject(0)
            ?: return ValidatedGeminiResponse.EmptyOrTruncated(
                finishReason = "NO_CANDIDATES",
                modelVersion = modelVersion,
                detail = "Gemini first candidate missing."
            )

        val finishReason = firstCandidate.optString("finishReason", "").trim().uppercase(Locale.ROOT)
        if (SAFETY_BLOCK_REASONS.contains(finishReason)) {
            return ValidatedGeminiResponse.SafetyBlocked(finishReason, modelVersion)
        }

        val parts = firstCandidate.optJSONObject("content")?.optJSONArray("parts")
        if (parts == null || parts.length() == 0) {
            return ValidatedGeminiResponse.EmptyOrTruncated(
                finishReason = finishReason.ifBlank { "EMPTY_PARTS" },
                modelVersion = modelVersion,
                detail = "Response content had no parts (finishReason=$finishReason)."
            )
        }

        val nonThoughtBuilder = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            // Skip thinking parts (`thought == true`) and thoughtSignature metadata
            if (part.optBoolean("thought", false)) continue
            val text = part.optString("text", "")
            if (text.isNotEmpty()) {
                nonThoughtBuilder.append(text)
            }
        }

        val cleaned = cleanJsonText(nonThoughtBuilder.toString())
        if (cleaned.isBlank()) {
            return ValidatedGeminiResponse.EmptyOrTruncated(
                finishReason = finishReason.ifBlank { "EMPTY_TEXT" },
                modelVersion = modelVersion,
                detail = "Response contained no non-thought text (finishReason=$finishReason)."
            )
        }

        val parsedJson = try {
            JSONObject(cleaned)
        } catch (e: Exception) {
            null
        }

        if (parsedJson == null) {
            return if (finishReason == "MAX_TOKENS") {
                ValidatedGeminiResponse.EmptyOrTruncated(
                    finishReason = "MAX_TOKENS",
                    modelVersion = modelVersion,
                    detail = "Output was truncated at MAX_TOKENS before JSON completed."
                )
            } else {
                ValidatedGeminiResponse.InvalidJson(
                    rawText = cleaned,
                    modelVersion = modelVersion
                )
            }
        }

        return ValidatedGeminiResponse.Valid(
            cleanedJsonText = cleaned,
            modelVersion = modelVersion
        )
    }

    fun cleanJsonText(raw: String): String {
        var text = raw.trim()
        text = text.replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "").trim()
        text = text.replace(Regex("```json\\s*", RegexOption.IGNORE_CASE), "")
        text = text.replace(Regex("```\\s*"), "")

        val firstBrace = text.indexOf('{')
        val lastBrace = text.lastIndexOf('}')
        if (firstBrace != -1 && lastBrace != -1 && lastBrace > firstBrace) {
            text = text.substring(firstBrace, lastBrace + 1)
        }
        return text.trim()
    }
}
