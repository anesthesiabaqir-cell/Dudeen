package com.example.data

import android.content.Context
import android.content.SharedPreferences
import com.example.BuildConfig
import com.example.data.remote.CapabilityOverride
import com.example.data.remote.ModelDescriptorParser
import com.example.data.remote.ModelFamily
import com.example.data.remote.ModelStability
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Supported AI Model Providers (Gemini & OpenRouter only)
 */
enum class ModelProvider(
    val id: String,
    val displayName: String,
    val baseUrl: String,
    val defaultModel: String,
    val defaultDailyQuota: Int,
    val isOpenAiCompatible: Boolean,
    val arabicName: String = ""
) {
    GEMINI(
        id = "gemini",
        displayName = "Google Gemini",
        baseUrl = "https://generativelanguage.googleapis.com",
        defaultModel = "gemini-3.8-flash",
        defaultDailyQuota = 1500, // Free tier daily limit (1500 requests/day)
        isOpenAiCompatible = false,
        arabicName = ""
    ),
    OPENROUTER(
        id = "openrouter",
        displayName = "OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "openrouter/auto",
        defaultDailyQuota = 50,
        isOpenAiCompatible = true,
        arabicName = ""
    );

    companion object {
        fun fromId(id: String?): ModelProvider =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: GEMINI
    }
}

/**
 * Detailed Information on AI Models
 */
data class AiModelInfo(
    val id: String,
    val name: String,
    val provider: ModelProvider,
    val tier: String = "",
    val description: String = "",
    val functionalDescription: String = "",
    val isPro: Boolean = false,
    val isFreeTier: Boolean = false,
    val dailyQuota: Int = 0,
    val version: String = "",
    val isAlias: Boolean = false,
    val isPreview: Boolean = false
)

typealias GeminiModelInfo = AiModelInfo

class ApiKeyManager(
    context: Context,
    private val clock: GeminiClock = SystemGeminiClock
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("api_key_preferences", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_GEMINI_API_KEY = "user_gemini_api_key"
        private const val KEY_OPENROUTER_API_KEY = "user_openrouter_api_key"
        private const val KEY_OTHER_API_KEY = "user_other_api_key" // Legacy compatibility
        private const val KEY_SELECTED_PROVIDER = "selected_model_provider"
        private const val KEY_SELECTED_MODEL_PREFIX = "selected_model_for_"
        private const val KEY_DEFAULT_MODEL_PREFIX = "default_model_for_"
        private const val KEY_ACTIVE_MODEL_PREFIX = "active_model_for_"
        private const val KEY_LEGACY_MODEL_MIGRATED_PREFIX = "legacy_model_migrated_v1_"

        // Schema-versioned envelope for live-discovered Gemini models
        const val CURRENT_GEMINI_CACHE_SCHEMA_VERSION = 3
        private const val KEY_CACHED_GEMINI_ENVELOPE_V3 = "cached_gemini_catalog_envelope_v3"
        private const val KEY_CACHED_GEMINI_MODELS_JSON_LEGACY = "cached_gemini_models_v2_json"
        private const val KEY_CACHED_GEMINI_TIMESTAMP_LEGACY = "cached_gemini_models_v2_timestamp"

        // Cache for dynamically fetched OpenRouter models - v2 invalidates non-free cached models
        private const val KEY_CACHED_OPENROUTER_MODELS_JSON = "cached_openrouter_models_v2_json"
        private const val KEY_CACHED_OPENROUTER_TIMESTAMP = "cached_openrouter_models_v2_timestamp"
        const val CACHE_EXPIRATION_MS = 24 * 60 * 60 * 1000L // 24 hours
        const val INVALIDATION_TTL_MS = 24 * 60 * 60 * 1000L // 24 hours

        // Daily usage tracking keys
        private const val KEY_USAGE_DATE = "daily_usage_date"
        private const val KEY_USAGE_PREFIX = "daily_usage_count_"

        // v49+ reliability metadata keys
        private const val KEY_CAPABILITY_OVERRIDES = "gemini_capability_overrides_v1"
        private const val KEY_LAST_KNOWN_GOOD_MAP = "gemini_last_known_good_v1"
        private const val KEY_FALLBACK_STREAK_MAP = "gemini_fallback_streak_v1"
        const val FALLBACK_AUTO_PERSIST_THRESHOLD = 3

        const val DEFAULT_MODEL = "gemini-3.8-flash"

        /**
         * Derives Flash / Free-tier speed classification from model ID (`flash` or `lite`, case-insensitive).
         */
        fun isFlashOrLiteModelId(modelId: String): Boolean {
            val lower = modelId.lowercase(Locale.ROOT)
            return lower.contains("flash") || lower.contains("lite")
        }

        /**
         * Computes a non-reversible truncated SHA-256 hex fingerprint (first 8 bytes = 16 hex chars)
         * of the normalized API key. Never stores raw key prefixes.
         */
        fun computeKeyFingerprint(apiKey: String): String {
            val trimmed = apiKey.trim()
            if (trimmed.isEmpty()) return ""
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(trimmed.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        internal fun modelFamilyKey(modelId: String): String {
            val lower = modelId.lowercase(Locale.ROOT)
            return when {
                lower.contains("flash") -> "flash"
                lower.contains("pro") -> "pro"
                lower.contains("ultra") -> "ultra"
                lower.contains("nano") -> "nano"
                else -> "other"
            }
        }

        internal fun modelTierKey(modelId: String): String {
            val lower = modelId.lowercase(Locale.ROOT)
            return when {
                lower.contains("lite") -> "Lite"
                lower.contains("flash") -> "Flash"
                lower.contains("pro") -> "Pro"
                else -> ""
            }
        }

        private val VERSION_REGEX = Regex("gemini-([0-9]+(?:\\.[0-9]+)*)")

        internal fun parseModelVersionSegments(modelId: String): List<Int> {
            val match = VERSION_REGEX.find(modelId.lowercase(Locale.ROOT)) ?: return listOf(0, 0, 0)
            val parts = match.groupValues[1].split('.').mapNotNull { it.toIntOrNull() }
            return listOf(
                parts.getOrElse(0) { 0 },
                parts.getOrElse(1) { 0 },
                parts.getOrElse(2) { 0 }
            )
        }

        internal fun compareVersionsDesc(firstId: String, secondId: String): Int {
            val v1 = parseModelVersionSegments(firstId)
            val v2 = parseModelVersionSegments(secondId)
            for (i in 0 until maxOf(v1.size, v2.size)) {
                val n1 = v1.getOrElse(i) { 0 }
                val n2 = v2.getOrElse(i) { 0 }
                if (n1 != n2) return n2.compareTo(n1)
            }
            val firstExp = firstId.contains("exp", ignoreCase = true) || firstId.contains("preview", ignoreCase = true)
            val secondExp = secondId.contains("exp", ignoreCase = true) || secondId.contains("preview", ignoreCase = true)
            if (firstExp != secondExp) {
                return if (firstExp) 1 else -1
            }
            return firstId.compareTo(secondId, ignoreCase = true)
        }

        /**
         * Deterministic Section 4 candidate ordering:
         * - Excludes non-text models, retired 1.x/2.0 models, and already-attempted models.
         * - Keeps active 2.5 / 3.x / 4.x text models eligible.
         * - Ranks by:
         *   1) [activeWorkingModelId] (if provided and differs from primary/default)
         *   2) Stability (STABLE > PREVIEW > EXPERIMENTAL > ALIAS)
         *   3) Tier (FLASH > FLASH_LITE > PRO > OTHER; or FLASH_LITE first on 429 quota)
         *   4) Generation different from the one that just failed
         *   5) Newest version descending
         */
        fun buildDeterministicFailoverCandidates(
            failedOrPrimaryModelId: String,
            availableModels: List<AiModelInfo>,
            invalidatedModelIds: Set<String> = emptySet(),
            attemptedModelIds: Set<String> = emptySet(),
            lastKnownGoodModelId: String? = null,
            failureWasPayloadClass: Boolean = false,
            preferLighterTierForQuota: Boolean = false,
            preferAlternateGenerationOrLiteForOverload: Boolean = false,
            activeWorkingModelId: String? = null
        ): List<String> {
            val normalizedPrimary = ModelDescriptorParser.normalizeModelId(failedOrPrimaryModelId)
            val failedDescriptor = if (normalizedPrimary.isNotBlank()) ModelDescriptorParser.parse(normalizedPrimary) else null
            val normalizedInvalidated = invalidatedModelIds.map { ModelDescriptorParser.normalizeModelId(it) }.toSet()
            val normalizedAttempted = attemptedModelIds.map { ModelDescriptorParser.normalizeModelId(it) }.toSet()
            val normalizedActive = activeWorkingModelId?.let { ModelDescriptorParser.normalizeModelId(it) }.orEmpty()
            val normalizedLkg = lastKnownGoodModelId?.let { ModelDescriptorParser.normalizeModelId(it) }.orEmpty()

            val eligible = availableModels
                .map { ModelDescriptorParser.normalizeModelId(it.id) }
                .distinct()
                .filter { candidate ->
                    if (candidate.isBlank()) return@filter false
                    if (candidate == normalizedPrimary) return@filter false
                    if (normalizedInvalidated.contains(candidate)) return@filter false
                    if (normalizedAttempted.contains(candidate)) return@filter false
                    val desc = ModelDescriptorParser.parse(candidate)
                    if (!desc.isTextGeneration) return@filter false
                    if (ModelDescriptorParser.isShutDownModel(candidate)) return@filter false
                    true
                }

            return eligible.sortedWith(Comparator { a, b ->
                val descA = ModelDescriptorParser.parse(a)
                val descB = ModelDescriptorParser.parse(b)

                // Active working model (that worked last) comes right after Default
                if (normalizedActive.isNotBlank()) {
                    val aIsActive = a == normalizedActive
                    val bIsActive = b == normalizedActive
                    if (aIsActive != bIsActive) return@Comparator if (aIsActive) -1 else 1
                } else if (normalizedLkg.isNotBlank()) {
                    val aIsLkg = a == normalizedLkg
                    val bIsLkg = b == normalizedLkg
                    if (aIsLkg != bIsLkg) return@Comparator if (aIsLkg) -1 else 1
                }

                // Stability ranking: STABLE < PREVIEW < EXPERIMENTAL < ALIAS
                if (descA.stability.rank != descB.stability.rank) {
                    return@Comparator descA.stability.rank.compareTo(descB.stability.rank)
                }

                // Tier ranking: Flash, Flash-Lite, Pro, others (or Flash-Lite first on 429 quota)
                fun tierScore(desc: com.example.data.remote.ParsedModelDescriptor): Int {
                    return if (preferLighterTierForQuota) {
                        when (desc.family) {
                            ModelFamily.FLASH_LITE -> 0
                            ModelFamily.FLASH -> 1
                            ModelFamily.PRO -> 2
                            ModelFamily.OTHER -> 3
                        }
                    } else {
                        when (desc.family) {
                            ModelFamily.FLASH -> 0
                            ModelFamily.FLASH_LITE -> 1
                            ModelFamily.PRO -> 2
                            ModelFamily.OTHER -> 3
                        }
                    }
                }

                val aTier = tierScore(descA)
                val bTier = tierScore(descB)
                if (aTier != bTier) return@Comparator aTier.compareTo(bTier)

                // Prefer a generation different from the one that just failed
                if (failedDescriptor != null && (!failedDescriptor.generation.isUnknown || failedDescriptor.isAlias)) {
                    val aDifferentGen = if (descA.generationKey() != failedDescriptor.generationKey()) 0 else 1
                    val bDifferentGen = if (descB.generationKey() != failedDescriptor.generationKey()) 0 else 1
                    if (aDifferentGen != bDifferentGen) return@Comparator aDifferentGen.compareTo(bDifferentGen)
                }

                // Newest version descending
                compareVersionsDesc(a, b)
            })
        }

        private fun isNonTextGenerationGeminiModel(modelId: String): Boolean {
            return !ModelDescriptorParser.parse(modelId).isTextGeneration
        }

        // Curated Free-Tier OpenRouter Models
        val DEFAULT_OPENROUTER_MODELS = listOf(
            AiModelInfo(
                id = "openrouter/auto",
                name = "OpenRouter Auto (Empfohlen)",
                provider = ModelProvider.OPENROUTER,
                tier = "Auto Router",
                description = "Automatisches Routing zum besten verfügbaren Modell",
                functionalDescription = "Automatisches Routing",
                isFreeTier = true,
                dailyQuota = 50
            ),
            AiModelInfo(
                id = "openrouter/free",
                name = "OpenRouter Free Router",
                provider = ModelProvider.OPENROUTER,
                tier = "Free Router",
                description = "Automatisches Routing zu kostenlosen Endpunkten",
                functionalDescription = "Kostenloses Routing",
                isFreeTier = true,
                dailyQuota = 50
            ),
            AiModelInfo(
                id = "meta-llama/llama-3.3-70b-instruct:free",
                name = "Meta: Llama 3.3 70B Instruct (Free)",
                provider = ModelProvider.OPENROUTER,
                tier = "70B Free",
                description = "Leistungsstarkes Meta Open-Source-Modell",
                functionalDescription = "Text-Konversation",
                isFreeTier = true,
                dailyQuota = 50
            ),
            AiModelInfo(
                id = "qwen/qwen-2.5-72b-instruct:free",
                name = "Qwen: Qwen 2.5 72B Instruct (Free)",
                provider = ModelProvider.OPENROUTER,
                tier = "72B Free",
                description = "Sehr starkes mehrsprachiges Modell",
                functionalDescription = "Text-Konversation",
                isFreeTier = true,
                dailyQuota = 50
            ),
            AiModelInfo(
                id = "mistralai/mistral-7b-instruct:free",
                name = "Mistral: Mistral 7B Instruct (Free)",
                provider = ModelProvider.OPENROUTER,
                tier = "7B Free",
                description = "Kompaktes schnelles KI-Modell",
                functionalDescription = "Text-Konversation",
                isFreeTier = true,
                dailyQuota = 50
            ),
            AiModelInfo(
                id = "microsoft/phi-3-medium-128k-instruct:free",
                name = "Microsoft: Phi-3 Medium (Free)",
                provider = ModelProvider.OPENROUTER,
                tier = "14B Free",
                description = "Effizientes Microsoft Sprachmodell",
                functionalDescription = "Text-Konversation",
                isFreeTier = true,
                dailyQuota = 50
            )
        )

        fun getModelsForProvider(provider: ModelProvider): List<AiModelInfo> {
            return when (provider) {
                ModelProvider.GEMINI -> emptyList()
                ModelProvider.OPENROUTER -> DEFAULT_OPENROUTER_MODELS
            }
        }
    }

    // -------------------------------------------------------------
    // Provider Selection
    // -------------------------------------------------------------
    fun getSelectedProvider(): ModelProvider {
        val id = prefs.getString(KEY_SELECTED_PROVIDER, ModelProvider.GEMINI.id)
        return ModelProvider.fromId(id)
    }

    fun saveSelectedProvider(provider: ModelProvider) {
        prefs.edit().putString(KEY_SELECTED_PROVIDER, provider.id).apply()
    }

    // -------------------------------------------------------------
    // Live Gemini Models Schema-v3 Caching & Selection Integrity
    // -------------------------------------------------------------
    fun getCachedGeminiModelsSnapshot(
        activeKey: String = getGeminiApiKey()
    ): CachedGeminiCatalogSnapshot {
        val rawEnvelope = prefs.getString(KEY_CACHED_GEMINI_ENVELOPE_V3, null)
        if (rawEnvelope.isNullOrBlank()) {
            return CachedGeminiCatalogSnapshot(
                models = emptyList(),
                validModels = emptyList(),
                fetchedAtMillis = 0L,
                apiKeyFingerprint = "",
                invalidatedModels = emptyMap(),
                isCorrupt = false,
                hasEnvelope = false,
                isStale = true
            )
        }

        return try {
            val envelope = JSONObject(rawEnvelope)
            val schemaVersion = envelope.optInt("schemaVersion", -1)
            val modelsArray = envelope.optJSONArray("models")
            if (schemaVersion != CURRENT_GEMINI_CACHE_SCHEMA_VERSION || modelsArray == null) {
                clearCorruptGeminiCache()
                return CachedGeminiCatalogSnapshot(
                    models = emptyList(),
                    validModels = emptyList(),
                    fetchedAtMillis = 0L,
                    apiKeyFingerprint = "",
                    invalidatedModels = emptyMap(),
                    isCorrupt = true,
                    hasEnvelope = false,
                    isStale = true
                )
            }

            val fetchedAtMillis = envelope.optLong("fetchedAtMillis", 0L)
            val fingerprint = envelope.optString("apiKeyFingerprint", "")
            val now = clock.nowMillis()

            val invalidatedMap = mutableMapOf<String, Long>()
            val invalidatedObj = envelope.optJSONObject("invalidatedModels")
            if (invalidatedObj != null) {
                val keys = invalidatedObj.keys()
                while (keys.hasNext()) {
                    val modelKey = keys.next().trim().lowercase(Locale.ROOT)
                    val markedAt = invalidatedObj.optLong(modelKey, 0L)
                    if (modelKey.isNotBlank() && markedAt > 0L && (now - markedAt) <= INVALIDATION_TTL_MS) {
                        invalidatedMap[modelKey] = markedAt
                    }
                }
            }

            val wrapperJson = JSONObject().put("models", modelsArray).toString()
            val allModels = parseGeminiModelsJson(wrapperJson)
            val validModels = allModels.filter { !invalidatedMap.containsKey(it.id.lowercase(Locale.ROOT)) }
            val isStale = fetchedAtMillis <= 0L || (now - fetchedAtMillis) >= CACHE_EXPIRATION_MS

            CachedGeminiCatalogSnapshot(
                models = allModels,
                validModels = validModels,
                fetchedAtMillis = fetchedAtMillis,
                apiKeyFingerprint = fingerprint,
                invalidatedModels = invalidatedMap,
                isCorrupt = false,
                hasEnvelope = true,
                isStale = isStale
            )
        } catch (e: Exception) {
            clearCorruptGeminiCache()
            CachedGeminiCatalogSnapshot(
                models = emptyList(),
                validModels = emptyList(),
                fetchedAtMillis = 0L,
                apiKeyFingerprint = "",
                invalidatedModels = emptyMap(),
                isCorrupt = true,
                hasEnvelope = false,
                isStale = true
            )
        }
    }

    fun getCachedGeminiModels(): List<AiModelInfo> {
        return getCachedGeminiModelsSnapshot().validModels
    }

    fun saveGeminiCatalogSnapshot(
        aggregatedModelsJson: String,
        apiKey: String = getGeminiApiKey(),
        fetchedAtMillis: Long = clock.nowMillis()
    ): Boolean {
        return try {
            val root = JSONObject(aggregatedModelsJson)
            val modelsArray = root.optJSONArray("models") ?: return false
            val parsedFreshModels = parseGeminiModelsJson(aggregatedModelsJson)
            val freshIds = parsedFreshModels.map { it.id.lowercase(Locale.ROOT) }.toSet()

            // Preserve existing active invalidations except expired ones and models confirmed alive in Fresh (B2)
            val now = clock.nowMillis()
            val updatedInvalidations = JSONObject()
            val existingRaw = prefs.getString(KEY_CACHED_GEMINI_ENVELOPE_V3, null)
            if (!existingRaw.isNullOrBlank()) {
                runCatching {
                    val oldEnvelope = JSONObject(existingRaw)
                    if (oldEnvelope.optInt("schemaVersion", -1) == CURRENT_GEMINI_CACHE_SCHEMA_VERSION) {
                        val oldInv = oldEnvelope.optJSONObject("invalidatedModels")
                        if (oldInv != null) {
                            val keys = oldInv.keys()
                            while (keys.hasNext()) {
                                val id = keys.next().trim().lowercase(Locale.ROOT)
                                val markedAt = oldInv.optLong(id, 0L)
                                val notExpired = markedAt > 0L && (now - markedAt) <= INVALIDATION_TTL_MS
                                if (id.isNotBlank() && notExpired && !freshIds.contains(id)) {
                                    updatedInvalidations.put(id, markedAt)
                                }
                            }
                        }
                    }
                }
            }

            // Prune capability overrides whose catalog version changed in this fresh catalog
            pruneCapabilityOverridesAgainstCatalog(parsedFreshModels)

            val envelope = JSONObject().apply {
                put("schemaVersion", CURRENT_GEMINI_CACHE_SCHEMA_VERSION)
                put("fetchedAtMillis", fetchedAtMillis)
                put("apiKeyFingerprint", computeKeyFingerprint(apiKey))
                put("invalidatedModels", updatedInvalidations)
                put("models", modelsArray)
            }

            prefs.edit()
                .putString(KEY_CACHED_GEMINI_ENVELOPE_V3, envelope.toString())
                .remove(KEY_CACHED_GEMINI_MODELS_JSON_LEGACY)
                .remove(KEY_CACHED_GEMINI_TIMESTAMP_LEGACY)
                .commit()
        } catch (e: Exception) {
            false
        }
    }

    // -------------------------------------------------------------
    // Per-Model & Per-Generation Capability Overrides, LastKnownGood
    // -------------------------------------------------------------

    private fun readCapabilityOverrideEntry(
        root: JSONObject,
        key: String,
        targetModelId: String,
        currentCatalogVersion: String
    ): CapabilityOverride? {
        val obj = root.optJSONObject(key) ?: return null
        val override = CapabilityOverride(
            modelId = targetModelId,
            stripThinkingConfig = obj.optBoolean("stripThinkingConfig", false),
            stripSampling = obj.optBoolean("stripSampling", false),
            stripCandidateCount = obj.optBoolean("stripCandidateCount", false),
            stripPenalties = obj.optBoolean("stripPenalties", false),
            stripPrefill = obj.optBoolean("stripPrefill", false),
            stripResponseSchema = obj.optBoolean("stripResponseSchema", false),
            safeMinimalOnly = obj.optBoolean("safeMinimalOnly", false),
            catalogVersion = obj.optString("catalogVersion", ""),
            updatedAtMillis = obj.optLong("updatedAtMillis", 0L)
        )
        return if (override.isExpired(clock.nowMillis(), currentCatalogVersion)) {
            root.remove(key)
            prefs.edit().putString(KEY_CAPABILITY_OVERRIDES, root.toString()).commit()
            null
        } else {
            override
        }
    }

    fun getCapabilityOverride(
        modelId: String,
        currentCatalogVersion: String = ""
    ): CapabilityOverride? {
        val normalizedId = ModelDescriptorParser.normalizeModelId(modelId)
        if (normalizedId.isBlank()) return null
        val raw = prefs.getString(KEY_CAPABILITY_OVERRIDES, null) ?: return null
        return runCatching {
            val root = JSONObject(raw)
            val modelOv = readCapabilityOverrideEntry(root, normalizedId, normalizedId, currentCatalogVersion)
            val desc = ModelDescriptorParser.parse(normalizedId)
            val genOv = if (!desc.isAlias && !desc.generation.isUnknown) {
                readCapabilityOverrideEntry(root, "gen:${desc.generationKey()}", normalizedId, currentCatalogVersion)
            } else {
                null
            }
            when {
                modelOv != null && genOv != null -> genOv.merge(modelOv)
                modelOv != null -> modelOv
                else -> genOv
            }
        }.getOrNull()
    }

    fun saveCapabilityOverride(override: CapabilityOverride) {
        val normalizedId = ModelDescriptorParser.normalizeModelId(override.modelId)
        if (normalizedId.isBlank()) return
        val existingRoot = runCatching {
            val raw = prefs.getString(KEY_CAPABILITY_OVERRIDES, null)
            if (raw.isNullOrBlank()) JSONObject() else JSONObject(raw)
        }.getOrElse { JSONObject() }

        val updatedAt = if (override.updatedAtMillis > 0L) override.updatedAtMillis else clock.nowMillis()
        fun encodeOverride(ov: CapabilityOverride): JSONObject = JSONObject().apply {
            put("stripThinkingConfig", ov.stripThinkingConfig)
            put("stripSampling", ov.stripSampling)
            put("stripCandidateCount", ov.stripCandidateCount)
            put("stripPenalties", ov.stripPenalties)
            put("stripPrefill", ov.stripPrefill)
            put("stripResponseSchema", ov.stripResponseSchema)
            put("safeMinimalOnly", ov.safeMinimalOnly)
            put("catalogVersion", ov.catalogVersion)
            put("updatedAtMillis", updatedAt)
        }

        existingRoot.put(normalizedId, encodeOverride(override))
        val desc = ModelDescriptorParser.parse(normalizedId)
        if (!desc.isAlias && !desc.generation.isUnknown) {
            val genKey = "gen:${desc.generationKey()}"
            val prevGen = readCapabilityOverrideEntry(existingRoot, genKey, normalizedId, override.catalogVersion)
            val mergedGen = prevGen?.merge(override) ?: override
            existingRoot.put(genKey, encodeOverride(mergedGen))
        }
        prefs.edit().putString(KEY_CAPABILITY_OVERRIDES, existingRoot.toString()).commit()
    }

    private fun pruneCapabilityOverridesAgainstCatalog(models: List<AiModelInfo>) {
        val raw = prefs.getString(KEY_CAPABILITY_OVERRIDES, null) ?: return
        runCatching {
            val root = JSONObject(raw)
            val versionById = models.associate { it.id.lowercase(Locale.ROOT) to it.version }
            val now = clock.nowMillis()
            val toRemove = mutableListOf<String>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val obj = root.optJSONObject(id) ?: continue
                val updated = obj.optLong("updatedAtMillis", 0L)
                val storedVer = obj.optString("catalogVersion", "")
                val freshVer = versionById[id.lowercase(Locale.ROOT)].orEmpty()
                val expiredByAge = updated > 0L && (now - updated) > CapabilityOverride.OVERRIDE_TTL_MS
                val expiredByVersion = storedVer.isNotBlank() && freshVer.isNotBlank() && !storedVer.equals(freshVer, ignoreCase = true)
                if (expiredByAge || expiredByVersion) {
                    toRemove.add(id)
                }
            }
            if (toRemove.isNotEmpty()) {
                toRemove.forEach { root.remove(it) }
                prefs.edit().putString(KEY_CAPABILITY_OVERRIDES, root.toString()).commit()
            }
        }
    }

    fun getLastKnownGoodModel(apiKey: String = getGeminiApiKey()): String? {
        val fp = computeKeyFingerprint(apiKey).ifBlank { "default" }
        val raw = prefs.getString(KEY_LAST_KNOWN_GOOD_MAP, null) ?: return null
        return runCatching {
            val root = JSONObject(raw)
            val model = root.optString(fp, "").trim()
            model.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun saveLastKnownGoodModel(modelId: String, apiKey: String) {
        val normalized = ModelDescriptorParser.normalizeModelId(modelId)
        if (normalized.isBlank()) return
        val fp = computeKeyFingerprint(apiKey).ifBlank { "default" }
        val root = runCatching {
            val raw = prefs.getString(KEY_LAST_KNOWN_GOOD_MAP, null)
            if (raw.isNullOrBlank()) JSONObject() else JSONObject(raw)
        }.getOrElse { JSONObject() }
        root.put(fp, normalized)
        prefs.edit().putString(KEY_LAST_KNOWN_GOOD_MAP, root.toString()).commit()
    }

    fun recordPrimaryModelSuccess(modelId: String, apiKey: String = getGeminiApiKey()) {
        saveLastKnownGoodModel(modelId, apiKey)
        saveActiveWorkingModel(modelId, ModelProvider.GEMINI)
        resetFallbackWinStreak(apiKey)
    }

    private fun resetFallbackWinStreak(apiKey: String) {
        val fp = computeKeyFingerprint(apiKey).ifBlank { "default" }
        val raw = prefs.getString(KEY_FALLBACK_STREAK_MAP, null) ?: return
        runCatching {
            val root = JSONObject(raw)
            if (root.has(fp)) {
                root.remove(fp)
                prefs.edit().putString(KEY_FALLBACK_STREAK_MAP, root.toString()).commit()
            }
        }
    }

    /**
     * Records a successful generation by a fallback model:
     * Updates active working model (✓) and lastKnownGood ONLY — NEVER overwrites user-pinned Default.
     */
    fun recordFallbackModelSuccess(
        modelId: String,
        apiKey: String = getGeminiApiKey(),
        immediatePersist: Boolean = false
    ): Boolean {
        val normalized = ModelDescriptorParser.normalizeModelId(modelId)
        if (normalized.isBlank()) return false
        saveLastKnownGoodModel(normalized, apiKey)
        saveActiveWorkingModel(normalized, ModelProvider.GEMINI)
        return false
    }

    fun saveCachedGeminiModels(jsonString: String) {
        saveGeminiCatalogSnapshot(jsonString, getGeminiApiKey(), clock.nowMillis())
    }

    fun markGeminiModelInvalid(modelId: String, invalidatedAtMillis: Long = clock.nowMillis()) {
        val normalizedId = modelId.trim().removePrefix("models/").lowercase(Locale.ROOT)
        if (normalizedId.isBlank()) return
        val existingRaw = prefs.getString(KEY_CACHED_GEMINI_ENVELOPE_V3, null) ?: return
        runCatching {
            val envelope = JSONObject(existingRaw)
            if (envelope.optInt("schemaVersion", -1) != CURRENT_GEMINI_CACHE_SCHEMA_VERSION) return
            val existingInv = envelope.optJSONObject("invalidatedModels") ?: JSONObject()
            val cleanedInv = JSONObject()
            val keys = existingInv.keys()
            while (keys.hasNext()) {
                val id = keys.next().trim().lowercase(Locale.ROOT)
                val markedAt = existingInv.optLong(id, 0L)
                if (id.isNotBlank() && markedAt > 0L && (invalidatedAtMillis - markedAt) <= INVALIDATION_TTL_MS) {
                    cleanedInv.put(id, markedAt)
                }
            }
            cleanedInv.put(normalizedId, invalidatedAtMillis)
            envelope.put("invalidatedModels", cleanedInv)
            prefs.edit()
                .putString(KEY_CACHED_GEMINI_ENVELOPE_V3, envelope.toString())
                .commit()
        }
    }

    fun clearCorruptGeminiCache() {
        prefs.edit()
            .remove(KEY_CACHED_GEMINI_ENVELOPE_V3)
            .remove(KEY_CACHED_GEMINI_MODELS_JSON_LEGACY)
            .remove(KEY_CACHED_GEMINI_TIMESTAMP_LEGACY)
            .commit()
    }

    fun clearCachedGeminiModels() {
        clearCorruptGeminiCache()
    }

    fun isGeminiCacheValid(): Boolean {
        val snapshot = getCachedGeminiModelsSnapshot()
        return !snapshot.isCorrupt && snapshot.validModels.isNotEmpty() && !snapshot.isStale
    }

    fun parseGeminiModelsJson(jsonString: String): List<AiModelInfo> {
        val root = JSONObject(jsonString)
        val modelsArray = root.optJSONArray("models") ?: return emptyList()
        val parsed = LinkedHashMap<String, AiModelInfo>()

        for (i in 0 until modelsArray.length()) {
            val item = modelsArray.optJSONObject(i) ?: continue
            val rawName = item.optString("name", "").trim()
            if (rawName.isBlank()) continue

            // Filter: Only display models that support generateContent
            val methods = item.optJSONArray("supportedGenerationMethods")
            val methodList = mutableListOf<String>()
            var supportsGenerateContent = false
            if (methods != null) {
                for (m in 0 until methods.length()) {
                    val method = methods.optString(m)
                    if (method.isNotBlank()) methodList.add(method)
                    if (method.equals("generateContent", ignoreCase = true)) {
                        supportsGenerateContent = true
                    }
                }
            }
            if (!supportsGenerateContent) continue

            val desc = ModelDescriptorParser.parse(rawName, methodList)
            if (!desc.isTextGeneration) continue

            val modelId = desc.normalizedId
            val displayName = item.optString("displayName", "").trim().ifBlank { modelId }
            val rawDescription = item.optString("description", "").trim()

            // Exclude hard shut-down models (1.x, 2.0, omni) and explicitly deprecated models by metadata
            if (ModelDescriptorParser.isShutDownModel(modelId)) continue
            if (ModelDescriptorParser.isDeprecatedByMetadata(rawDescription, displayName)) continue

            val modelVersion = item.optString("version", "").trim()
            val isFreeOrFast = isFlashOrLiteModelId(modelId)
            val tier = modelTierKey(modelId)
            val isPro = desc.family == ModelFamily.PRO

            parsed[modelId] = AiModelInfo(
                id = modelId,
                name = displayName,
                provider = ModelProvider.GEMINI,
                tier = tier,
                description = "",
                functionalDescription = "",
                isPro = isPro,
                isFreeTier = isFreeOrFast,
                dailyQuota = if (isFreeOrFast) 1500 else 1000,
                version = modelVersion,
                isAlias = desc.isAlias,
                isPreview = desc.isPreview
            )
        }

        // Keep ALL active Gemini text models (including 2.5, 3.x, 4.x) eligible in catalog & failover pool
        val activePool = parsed.values.toList()

        // Order: STABLE < PREVIEW < EXPERIMENTAL < ALIAS, Flash -> Flash-Lite -> Pro -> Other, newest version first
        return activePool.sortedWith(Comparator { a, b ->
            val descA = ModelDescriptorParser.parse(a.id)
            val descB = ModelDescriptorParser.parse(b.id)
            if (descA.stability.rank != descB.stability.rank) {
                return@Comparator descA.stability.rank.compareTo(descB.stability.rank)
            }

            fun familyPriority(family: ModelFamily): Int = when (family) {
                ModelFamily.FLASH -> 0
                ModelFamily.FLASH_LITE -> 1
                ModelFamily.PRO -> 2
                ModelFamily.OTHER -> 3
            }

            val famA = familyPriority(descA.family)
            val famB = familyPriority(descB.family)
            if (famA != famB) return@Comparator famA.compareTo(famB)

            compareVersionsDesc(a.id, b.id)
        })
    }

    /**
     * Selection-Repair order (§7.4):
     * 1. Keep [currentSelected] if still present in [models] and NOT in [invalidatedIds].
     * 2. Else pick first non-invalidated STABLE Flash/Lite model (not preview, not exp, not alias).
     * 3. Else pick first non-invalidated STABLE model.
     * 4. Else pick first non-invalidated Flash/Lite model.
     * 5. Else pick first non-invalidated model of any tier.
     * 6. Else return "" (triggering EmptyCompatible state).
     */
    fun repairSelectedGeminiModel(
        models: List<AiModelInfo>,
        currentSelected: String?,
        invalidatedIds: Set<String> = emptySet()
    ): String {
        val normalizedInvalid = invalidatedIds.map { ModelDescriptorParser.normalizeModelId(it) }.toSet()
        val eligible = models.filter { !normalizedInvalid.contains(ModelDescriptorParser.normalizeModelId(it.id)) }
        if (eligible.isEmpty()) return ""

        val trimmedCurrent = currentSelected?.let { ModelDescriptorParser.normalizeModelId(it) }.orEmpty()
        if (trimmedCurrent.isNotBlank()) {
            val match = eligible.firstOrNull { ModelDescriptorParser.normalizeModelId(it.id) == trimmedCurrent }
            if (match != null) return match.id
        }

        val stableModels = eligible.filter {
            ModelDescriptorParser.parse(it.id).stability == ModelStability.STABLE
        }

        return stableModels.firstOrNull { it.isFreeTier || isFlashOrLiteModelId(it.id) }?.id
            ?: stableModels.firstOrNull()?.id
            ?: eligible.firstOrNull { it.isFreeTier || isFlashOrLiteModelId(it.id) }?.id
            ?: eligible.first().id
    }

    // -------------------------------------------------------------
    // Dynamic OpenRouter Models Caching (24-Hour Cache)
    // -------------------------------------------------------------
    fun getCachedOpenRouterModels(): List<AiModelInfo> {
        val json = prefs.getString(KEY_CACHED_OPENROUTER_MODELS_JSON, null)
        if (json.isNullOrBlank()) {
            return DEFAULT_OPENROUTER_MODELS
        }
        return try {
            parseOpenRouterModelsJson(json)
        } catch (e: Exception) {
            DEFAULT_OPENROUTER_MODELS
        }
    }

    fun saveCachedOpenRouterModels(jsonString: String) {
        prefs.edit()
            .putString(KEY_CACHED_OPENROUTER_MODELS_JSON, jsonString)
            .putLong(KEY_CACHED_OPENROUTER_TIMESTAMP, System.currentTimeMillis())
            .apply()
    }

    fun isOpenRouterCacheValid(): Boolean {
        val timestamp = prefs.getLong(KEY_CACHED_OPENROUTER_TIMESTAMP, 0L)
        val json = prefs.getString(KEY_CACHED_OPENROUTER_MODELS_JSON, null)
        return !json.isNullOrBlank() && (System.currentTimeMillis() - timestamp) < CACHE_EXPIRATION_MS
    }

    fun parseOpenRouterModelsJson(jsonString: String): List<AiModelInfo> {
        val result = mutableListOf<AiModelInfo>()
        val root = JSONObject(jsonString)
        val dataArray = root.optJSONArray("data") ?: return DEFAULT_OPENROUTER_MODELS

        for (i in 0 until dataArray.length()) {
            val item = dataArray.optJSONObject(i) ?: continue
            val id = item.optString("id", "")
            if (id.isBlank()) continue

            val name = item.optString("name", id)
            val description = item.optString("description", "")
            val pricing = item.optJSONObject("pricing")
            val promptPrice = pricing?.optString("prompt", "0") ?: "0"
            val completionPrice = pricing?.optString("completion", "0") ?: "0"

            val isFree = (promptPrice == "0" || promptPrice == "0.0") &&
                    (completionPrice == "0" || completionPrice == "0.0") ||
                    id.endsWith(":free", ignoreCase = true) ||
                    id.equals("openrouter/auto", ignoreCase = true) ||
                    id.equals("openrouter/free", ignoreCase = true)

            val tier = if (isFree) "Free" else "Paid"
            val functionalDesc = deriveOpenRouterFunctionalDescription(item, id, isFree = isFree)

            result.add(
                AiModelInfo(
                    id = id,
                    name = name,
                    provider = ModelProvider.OPENROUTER,
                    tier = tier,
                    description = if (description.isNotBlank()) description else "OpenRouter Modell",
                    functionalDescription = functionalDesc,
                    isPro = !isFree,
                    isFreeTier = isFree,
                    dailyQuota = if (isFree) 50 else 1000
                )
            )
        }

        // Sort: free models first, "openrouter/auto" and "openrouter/free" at top, then alphabetical by name
        result.sortWith(
            compareByDescending<AiModelInfo> { it.isFreeTier }
                .thenByDescending { it.id == "openrouter/auto" }
                .thenByDescending { it.id == "openrouter/free" }
                .thenBy { it.name }
        )

        return if (result.isNotEmpty()) result else DEFAULT_OPENROUTER_MODELS
    }

    /**
     * Derives a German functional description dynamically from OpenRouter model API fields:
     * architecture.modalities / architecture.input_modalities / architecture.output_modalities,
     * pricing, and model ID keywords.
     */
    fun deriveOpenRouterFunctionalDescription(item: JSONObject, id: String, isFree: Boolean): String {
        val architecture = item.optJSONObject("architecture")
        
        // Extract input and output modalities
        val inputModalities = mutableListOf<String>()
        val outputModalities = mutableListOf<String>()

        fun extractStringList(array: JSONArray?): List<String> {
            val list = mutableListOf<String>()
            if (array != null) {
                for (j in 0 until array.length()) {
                    val s = array.optString(j, "").lowercase(Locale.ROOT).trim()
                    if (s.isNotBlank()) list.add(s)
                }
            }
            return list
        }

        if (architecture != null) {
            inputModalities.addAll(extractStringList(architecture.optJSONArray("input_modalities")))
            outputModalities.addAll(extractStringList(architecture.optJSONArray("output_modalities")))

            // Fallback: general 'modalities' array
            val generalModalities = extractStringList(architecture.optJSONArray("modalities"))
            if (inputModalities.isEmpty() && generalModalities.isNotEmpty()) {
                inputModalities.addAll(generalModalities)
            }
        }

        val hasImage = inputModalities.contains("image")
        val hasAudio = inputModalities.contains("audio")
        val hasVideo = inputModalities.contains("video")
        val hasTextIn = inputModalities.contains("text")

        val isTextOnlyOut = outputModalities.isNotEmpty() && outputModalities.all { it == "text" }
        val isEmbeddingOut = outputModalities.contains("embedding") || outputModalities.contains("embeddings")

        val lowerId = id.lowercase(Locale.ROOT)
        val hasCodeKeyword = lowerId.contains("code") || lowerId.contains("coder")
        val hasReasoningKeyword = lowerId.contains("reasoning") || lowerId.contains("think") || lowerId.contains("qwq")
        val hasEmbeddingKeyword = lowerId.contains("embed")
        val hasRerankKeyword = lowerId.contains("rerank")

        // 1. If input modalities has more than one type -> Multimodales Modell (with details if available)
        if (inputModalities.size > 1) {
            val parts = mutableListOf<String>()
            if (hasTextIn) parts.add("Text")
            if (hasImage) parts.add("Bild")
            if (hasAudio) parts.add("Audio")
            if (hasVideo) parts.add("Video")
            return if (parts.size > 1) {
                "Multimodales Modell (${parts.joinToString(", ")})"
            } else {
                "Multimodales Modell"
            }
        }

        // Specific single-modality checks
        if (hasImage) {
            return "Bildverarbeitung & Text"
        }
        if (hasAudio) {
            return "Audioverarbeitung & Text"
        }
        if (hasVideo) {
            return "Videoverarbeitung & Text"
        }

        // 2. Otherwise if output_modalities contains only text -> Text-Konversation
        if (isTextOnlyOut && !hasCodeKeyword && !hasReasoningKeyword && !hasEmbeddingKeyword && !hasRerankKeyword) {
            return "Text-Konversation"
        }

        // 3. Otherwise if ID contains code or coder -> Code-Generierung
        if (hasCodeKeyword) {
            return "Code-Generierung"
        }

        // 4. Otherwise if ID contains reasoning / think -> Reasoning & Logik
        if (hasReasoningKeyword) {
            return "Reasoning & Logik"
        }

        // 5. Otherwise if output is embedding or ID contains embed -> Texteinbettung
        if (isEmbeddingOut || hasEmbeddingKeyword) {
            return "Texteinbettung"
        }

        // 6. Otherwise if ID contains rerank -> Ergebnis-Neuordnung
        if (hasRerankKeyword) {
            return "Ergebnis-Neuordnung"
        }

        // 7. Otherwise if free model -> Kostenloses Modell
        if (isFree) {
            return "Kostenloses Modell"
        }

        // 8. General fallback -> KI-Modell
        return "KI-Modell"
    }

    fun getModelsForActiveProvider(provider: ModelProvider = getSelectedProvider()): List<AiModelInfo> {
        return when (provider) {
            ModelProvider.GEMINI -> getCachedGeminiModels()
            ModelProvider.OPENROUTER -> getCachedOpenRouterModels()
        }
    }

    // -------------------------------------------------------------
    // Model Selection: User-pinned Default + Active Working Model (✓)
    // -------------------------------------------------------------
    private fun migrateLegacySelectedModelIfNeeded(provider: ModelProvider) {
        val migratedKey = KEY_LEGACY_MODEL_MIGRATED_PREFIX + provider.id
        if (prefs.getBoolean(migratedKey, false)) return

        val defaultKey = KEY_DEFAULT_MODEL_PREFIX + provider.id
        val activeKey = KEY_ACTIVE_MODEL_PREFIX + provider.id
        val hasDefault = !prefs.getString(defaultKey, null).isNullOrBlank()
        val hasActive = !prefs.getString(activeKey, null).isNullOrBlank()

        val editor = prefs.edit()
        if (!hasDefault && !hasActive) {
            val legacyRaw = prefs.getString(KEY_SELECTED_MODEL_PREFIX + provider.id, null)?.trim()
            if (!legacyRaw.isNullOrBlank()) {
                val sanitized = com.example.data.remote.GeminiDeclensionService.sanitizeModelId(provider, legacyRaw)
                if (sanitized.isNotBlank()) {
                    editor.putString(defaultKey, sanitized)
                    editor.putString(activeKey, sanitized)
                }
            }
        }
        editor.putBoolean(migratedKey, true)
        editor.commit()
    }

    fun getDefaultModel(provider: ModelProvider = getSelectedProvider()): String {
        migrateLegacySelectedModelIfNeeded(provider)
        val defaultKey = KEY_DEFAULT_MODEL_PREFIX + provider.id
        val rawStored = prefs.getString(defaultKey, null)?.trim()
        val stored = if (!rawStored.isNullOrBlank()) {
            com.example.data.remote.GeminiDeclensionService.sanitizeModelId(provider, rawStored)
        } else {
            null
        }
        if (provider == ModelProvider.GEMINI) {
            return stored.orEmpty()
        }
        return stored?.takeIf { it.isNotBlank() } ?: getActiveModel(provider)
    }

    fun isDefaultModelMissingInCatalog(
        models: List<AiModelInfo>,
        provider: ModelProvider = getSelectedProvider()
    ): Boolean {
        if (provider != ModelProvider.GEMINI || models.isEmpty()) return false
        val defaultId = getDefaultModel(provider)
        if (defaultId.isBlank()) return false
        val normDefault = ModelDescriptorParser.normalizeModelId(defaultId)
        return models.none { ModelDescriptorParser.normalizeModelId(it.id) == normDefault }
    }

    fun selectUserDefaultModel(modelId: String, provider: ModelProvider = getSelectedProvider()) {
        migrateLegacySelectedModelIfNeeded(provider)
        val defaultKey = KEY_DEFAULT_MODEL_PREFIX + provider.id
        val activeKey = KEY_ACTIVE_MODEL_PREFIX + provider.id
        val legacyKey = KEY_SELECTED_MODEL_PREFIX + provider.id
        val sanitized = com.example.data.remote.GeminiDeclensionService.sanitizeModelId(provider, modelId)
        if (sanitized.isBlank()) {
            prefs.edit()
                .remove(defaultKey)
                .remove(activeKey)
                .remove(legacyKey)
                .commit()
        } else {
            prefs.edit()
                .putString(defaultKey, sanitized)
                .putString(activeKey, sanitized)
                .putString(legacyKey, sanitized)
                .commit()
        }
    }

    fun getActiveModel(provider: ModelProvider = getSelectedProvider()): String {
        migrateLegacySelectedModelIfNeeded(provider)
        val activeKey = KEY_ACTIVE_MODEL_PREFIX + provider.id
        val defaultKey = KEY_DEFAULT_MODEL_PREFIX + provider.id
        val rawStored = prefs.getString(activeKey, null)?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: prefs.getString(defaultKey, null)?.trim()
        val stored = if (!rawStored.isNullOrBlank()) {
            com.example.data.remote.GeminiDeclensionService.sanitizeModelId(provider, rawStored)
        } else {
            null
        }

        if (provider == ModelProvider.GEMINI) {
            val snapshot = getCachedGeminiModelsSnapshot()
            val cachedValid = snapshot.validModels
            if (cachedValid.isNotEmpty()) {
                return if (!stored.isNullOrBlank() && cachedValid.any { it.id.equals(stored, ignoreCase = true) }) {
                    if (stored != rawStored) {
                        prefs.edit().putString(activeKey, stored).apply()
                    }
                    stored
                } else {
                    val repaired = repairSelectedGeminiModel(
                        models = cachedValid,
                        currentSelected = stored,
                        invalidatedIds = snapshot.invalidatedModels.keys
                    )
                    if (repaired.isNotBlank() && repaired != rawStored) {
                        prefs.edit().putString(activeKey, repaired).apply()
                    }
                    repaired
                }
            }
            return stored.orEmpty()
        }

        val providerModels = getModelsForActiveProvider(provider)
        return if (!stored.isNullOrBlank() && providerModels.any { it.id == stored }) {
            if (stored != rawStored) {
                prefs.edit().putString(activeKey, stored).apply()
            }
            stored
        } else if (providerModels.isNotEmpty()) {
            providerModels.first().id
        } else {
            provider.defaultModel
        }
    }

    fun saveActiveWorkingModel(modelId: String, provider: ModelProvider = getSelectedProvider()) {
        migrateLegacySelectedModelIfNeeded(provider)
        val activeKey = KEY_ACTIVE_MODEL_PREFIX + provider.id
        val sanitized = com.example.data.remote.GeminiDeclensionService.sanitizeModelId(provider, modelId)
        if (sanitized.isBlank()) {
            prefs.edit().remove(activeKey).commit()
        } else {
            prefs.edit().putString(activeKey, sanitized).commit()
        }
    }

    fun getSelectedModel(provider: ModelProvider = getSelectedProvider()): String =
        getActiveModel(provider)

    fun saveSelectedModel(modelId: String, provider: ModelProvider = getSelectedProvider()) {
        selectUserDefaultModel(modelId, provider)
    }

    fun clearSelectedModel(provider: ModelProvider = getSelectedProvider()) {
        migrateLegacySelectedModelIfNeeded(provider)
        prefs.edit()
            .remove(KEY_DEFAULT_MODEL_PREFIX + provider.id)
            .remove(KEY_ACTIVE_MODEL_PREFIX + provider.id)
            .remove(KEY_SELECTED_MODEL_PREFIX + provider.id)
            .commit()
    }

    // -------------------------------------------------------------
    // API Keys (1. Gemini Key & 2. OpenRouter Key)
    // -------------------------------------------------------------
    internal var builtInGeminiKeyOverride: String? = null

    fun getBuiltInGeminiKey(): String {
        val overrideKey = builtInGeminiKeyOverride?.trim()
        if (!overrideKey.isNullOrEmpty()) {
            return overrideKey
        }
        val buildConfigKey = try {
            BuildConfig.GEMINI_API_KEY.trim()
        } catch (e: Exception) {
            ""
        }
        return if (buildConfigKey.isNotEmpty() && buildConfigKey != "MY_GEMINI_API_KEY") {
            buildConfigKey
        } else {
            ""
        }
    }

    /**
     * Resolves the effective Gemini key and its source (USER -> BUILT_IN -> NONE).
     * Built-in keys satisfy configuration cleanly without emitting MissingKey.
     */
    fun getGeminiKeyWithSource(): Pair<String, KeySource> {
        val userKey = prefs.getString(KEY_GEMINI_API_KEY, "")?.trim().orEmpty()
        if (userKey.isNotEmpty()) {
            return userKey to KeySource.USER
        }
        val builtIn = getBuiltInGeminiKey()
        if (builtIn.isNotEmpty()) {
            return builtIn to KeySource.BUILT_IN
        }
        return "" to KeySource.NONE
    }

    fun getGeminiApiKey(): String = getGeminiKeyWithSource().first

    fun getUserEnteredGeminiKey(): String {
        return prefs.getString(KEY_GEMINI_API_KEY, "").orEmpty()
    }

    fun saveGeminiApiKey(apiKey: String) {
        prefs.edit().putString(KEY_GEMINI_API_KEY, apiKey.trim()).apply()
    }

    fun clearGeminiApiKey() {
        prefs.edit().remove(KEY_GEMINI_API_KEY).apply()
    }

    fun getOpenRouterApiKey(): String {
        val key = prefs.getString(KEY_OPENROUTER_API_KEY, "")?.trim().orEmpty()
        if (key.isNotEmpty()) return key

        // Migrate legacy other key if it was OpenRouter
        val legacyKey = prefs.getString(KEY_OTHER_API_KEY, "")?.trim().orEmpty()
        if (legacyKey.isNotEmpty()) {
            saveOpenRouterApiKey(legacyKey)
            return legacyKey
        }
        return ""
    }

    fun saveOpenRouterApiKey(apiKey: String) {
        prefs.edit().putString(KEY_OPENROUTER_API_KEY, apiKey.trim()).apply()
    }

    fun clearOpenRouterApiKey() {
        prefs.edit().remove(KEY_OPENROUTER_API_KEY).apply()
        prefs.edit().remove(KEY_OTHER_API_KEY).apply()
    }

    // Legacy aliases
    fun getOtherApiKey(): String = getOpenRouterApiKey()
    fun saveOtherApiKey(apiKey: String) = saveOpenRouterApiKey(apiKey)
    fun clearOtherApiKey() = clearOpenRouterApiKey()

    fun getApiKey(): String = getActiveApiKey()
    fun getUserEnteredKey(): String = getUserEnteredGeminiKey()
    fun saveApiKey(apiKey: String) = saveGeminiApiKey(apiKey)
    fun clearApiKey() {
        clearGeminiApiKey()
        clearOpenRouterApiKey()
    }

    /**
     * Retrieves the active API key corresponding to the currently selected provider.
     */
    fun getActiveApiKey(): String {
        return when (getSelectedProvider()) {
            ModelProvider.GEMINI -> getGeminiApiKey()
            ModelProvider.OPENROUTER -> getOpenRouterApiKey()
        }
    }

    /**
     * Checks if the active provider has a valid key configured.
     */
    fun isKeyConfigured(): Boolean {
        val key = getActiveApiKey()
        return key.isNotEmpty() && key != "MY_GEMINI_API_KEY"
    }

    // -------------------------------------------------------------
    // Daily Usage Quota Tracking
    // -------------------------------------------------------------
    private fun getTodayDateString(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        return sdf.format(Date())
    }

    private fun checkAndResetDailyUsage() {
        val today = getTodayDateString()
        val storedDate = prefs.getString(KEY_USAGE_DATE, "")
        if (storedDate != today) {
            val editor = prefs.edit()
            editor.putString(KEY_USAGE_DATE, today)
            ModelProvider.entries.forEach { provider ->
                editor.putInt(KEY_USAGE_PREFIX + provider.id, 0)
            }
            editor.apply()
        }
    }

    fun incrementDailyUsage(provider: ModelProvider = getSelectedProvider()) {
        checkAndResetDailyUsage()
        val key = KEY_USAGE_PREFIX + provider.id
        val current = prefs.getInt(key, 0)
        prefs.edit().putInt(key, current + 1).apply()
    }

    fun getDailyUsage(
        provider: ModelProvider = getSelectedProvider(),
        modelId: String = getSelectedModel(provider)
    ): Pair<Int, Int> {
        checkAndResetDailyUsage()
        val used = prefs.getInt(KEY_USAGE_PREFIX + provider.id, 0)
        val models = getModelsForActiveProvider(provider)
        val modelInfo = models.find { it.id == modelId }
        val quota = if (modelInfo != null && modelInfo.dailyQuota > 0) {
            modelInfo.dailyQuota
        } else {
            provider.defaultDailyQuota
        }
        val remaining = maxOf(0, quota - used)
        return Pair(remaining, quota)
    }
}

