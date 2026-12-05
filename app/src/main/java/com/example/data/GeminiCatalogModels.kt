package com.example.data

import com.example.data.model.GrammarResult

/**
 * Clock abstraction enabling deterministic unit tests for TTL, backoff, invalidation expiry, and cache age.
 */
interface GeminiClock {
    fun nowMillis(): Long
}

object SystemGeminiClock : GeminiClock {
    override fun nowMillis(): Long = System.currentTimeMillis()
}

/**
 * Identifies which Gemini credential source was attempted for catalog or generation requests.
 */
enum class KeySource {
    USER,
    BUILT_IN,
    NONE
}

/**
 * Failure / fallback reasons specific to Gemini model catalog discovery (Failure Domain A).
 */
enum class CatalogFallbackReason {
    OFFLINE,
    SERVER_ERROR,
    AUTH_ERROR,
    MISSING_KEY,
    EMPTY_COMPATIBLE,
    KEY_CHANGED
}

/**
 * Separated UI state for Gemini Model Catalog Discovery (Failure Domain A).
 * Kept strictly distinct from [GenerationErrorState] so showing a cached model list offline
 * never implies offline text generation.
 */
sealed interface CatalogUiState {
    data class Saved(val fetchedAtMillis: Long) : CatalogUiState
    data object Loading : CatalogUiState

    data class Fresh(
        val count: Int,
        val fetchedAtMillis: Long
    ) : CatalogUiState

    data class CachedFallback(
        val reason: CatalogFallbackReason,
        val cachedAtMillis: Long,
        val isStale: Boolean,
        val keySource: KeySource = KeySource.NONE,
        val detailMessage: String? = null
    ) : CatalogUiState

    data object MissingKey : CatalogUiState

    data class AuthError(
        val keySource: KeySource,
        val message: String? = null
    ) : CatalogUiState

    data object Offline : CatalogUiState

    data class ServerError(
        val statusCode: Int? = null,
        val message: String? = null
    ) : CatalogUiState

    data class EmptyCompatible(
        val hasPreviousCache: Boolean
    ) : CatalogUiState

    data object CorruptCache : CatalogUiState
}

data class AttemptRecord(
    val modelId: String,
    val resolvedModelVersion: String? = null,
    val httpCode: Int? = null,
    val errorStatus: String? = null,
    val classification: String = "",
    val durationMs: Long = 0L,
    val strippedFields: List<String> = emptyList(),
    val actionTaken: String,
    val outcome: String
)

data class AttemptReport(
    val records: List<AttemptRecord> = emptyList(),
    val summaryReason: String = ""
) {
    fun formatDiagnostics(activeKey: String = ""): String {
        val raw = buildString {
            if (summaryReason.isNotBlank()) {
                appendLine(summaryReason)
            }
            records.forEachIndexed { index, r ->
                append("${index + 1}. ${r.modelId}")
                if (!r.resolvedModelVersion.isNullOrBlank()) {
                    append(" [version=${r.resolvedModelVersion}]")
                }
                if (r.httpCode != null) {
                    append(" -> HTTP ${r.httpCode}")
                }
                if (!r.errorStatus.isNullOrBlank()) {
                    append(" (${r.errorStatus})")
                }
                if (r.classification.isNotBlank()) {
                    append(" [${r.classification}]")
                }
                if (r.durationMs > 0L) {
                    append(" ${r.durationMs}ms")
                }
                if (r.strippedFields.isNotEmpty()) {
                    append(" stripped=${r.strippedFields.joinToString(",")}")
                }
                append(" | ${r.actionTaken}: ${r.outcome}")
                if (index < records.lastIndex) appendLine()
            }
        }.trim()
        return com.example.data.remote.ErrorClassifierAndHealer.redactSensitiveText(raw, activeKey)
    }
}

/**
 * Separated UI state for Gemini `:generateContent` execution failures (Failure Domain B).
 */
sealed interface GenerationErrorState {
    data object MissingKey : GenerationErrorState

    data object Offline : GenerationErrorState

    data class AuthError(
        val keySource: KeySource,
        val message: String? = null,
        val attemptReport: AttemptReport? = null
    ) : GenerationErrorState

    data class QuotaExceeded(
        val retryAfterSeconds: Long? = null,
        val message: String? = null,
        val attemptReport: AttemptReport? = null
    ) : GenerationErrorState

    data class ModelNotFound(
        val modelId: String,
        val message: String? = null,
        val attemptReport: AttemptReport? = null
    ) : GenerationErrorState

    data class BadRequest(
        val detail: String? = null,
        val attemptReport: AttemptReport? = null
    ) : GenerationErrorState

    data class FormatRejected(
        val detail: String? = null,
        val attemptReport: AttemptReport? = null
    ) : GenerationErrorState

    data class SafetyBlocked(
        val finishReason: String? = null,
        val attemptReport: AttemptReport? = null
    ) : GenerationErrorState

    data class ServerError(
        val statusCode: Int? = null,
        val message: String? = null,
        val attemptReport: AttemptReport? = null
    ) : GenerationErrorState

    data class ServerOverloaded(
        val attemptedModels: List<String>,
        val lastErrorMessage: String? = null,
        val attemptReport: AttemptReport? = null
    ) : GenerationErrorState

    data class Timeout(
        val attemptReport: AttemptReport? = null
    ) : GenerationErrorState

    data class AllCandidatesFailed(
        val attemptedModels: List<String>,
        val lastErrorMessage: String? = null,
        val attemptReport: AttemptReport? = null
    ) : GenerationErrorState
}

fun GenerationErrorState.extractAttemptReport(): AttemptReport? = when (this) {
    is GenerationErrorState.AuthError -> attemptReport
    is GenerationErrorState.QuotaExceeded -> attemptReport
    is GenerationErrorState.ModelNotFound -> attemptReport
    is GenerationErrorState.BadRequest -> attemptReport
    is GenerationErrorState.FormatRejected -> attemptReport
    is GenerationErrorState.SafetyBlocked -> attemptReport
    is GenerationErrorState.ServerError -> attemptReport
    is GenerationErrorState.ServerOverloaded -> attemptReport
    is GenerationErrorState.Timeout -> attemptReport
    is GenerationErrorState.AllCandidatesFailed -> attemptReport
    is GenerationErrorState.MissingKey,
    is GenerationErrorState.Offline -> null
}

/**
 * Notification emitted when failover switches cleanly from a retired/failing model to a healthy one.
 */
data class FailoverSwitchNotice(
    val requestedModel: String,
    val activeModel: String,
    val isAutoPersisted: Boolean = false
)

/**
 * Snapshot read from the schema-versioned persistent Gemini model cache envelope.
 */
data class CachedGeminiCatalogSnapshot(
    val models: List<AiModelInfo>,
    val validModels: List<AiModelInfo>,
    val fetchedAtMillis: Long,
    val apiKeyFingerprint: String,
    val invalidatedModels: Map<String, Long>,
    val isCorrupt: Boolean,
    val hasEnvelope: Boolean,
    val isStale: Boolean
)

/**
 * Repository-level outcome returned from live Gemini catalog synchronization.
 */
data class GeminiCatalogSyncResult(
    val models: List<AiModelInfo>,
    val catalogState: CatalogUiState,
    val repairedSelectedModel: String?,
    val isUnsavedKey: Boolean,
    val showSaveKeyHint: Boolean,
    val isKeyChangedFallback: Boolean,
    val keySource: KeySource,
    val isFromLiveServer: Boolean
)

/**
 * Outcome returned from grammar generation including actual executed model and failover telemetry.
 */
data class GrammarSearchOutcome(
    val result: GrammarResult,
    val requestedModelId: String,
    val usedModelId: String,
    val failoverNotice: FailoverSwitchNotice? = null,
    val isAutoPersisted: Boolean = false,
    val healedInPlace: Boolean = false
)
