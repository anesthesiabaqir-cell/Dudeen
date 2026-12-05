package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.data.AiModelInfo
import com.example.data.ApiKeyManager
import com.example.data.AttemptRecord
import com.example.data.AttemptReport
import com.example.data.GeminiClock
import com.example.data.GenerationErrorState
import com.example.data.KeySource
import com.example.data.ModelProvider
import com.example.data.extractAttemptReport
import com.example.data.model.GrammarType
import com.example.data.remote.CapabilityOverride
import com.example.data.remote.ErrorClassifierAndHealer
import com.example.data.remote.GeminiDeclensionService
import com.example.data.remote.GeminiExecutionException
import com.example.data.remote.ModelDescriptorParser
import com.example.data.remote.ModelStability
import com.example.data.remote.PayloadBuilder
import com.example.data.remote.ResponseValidator
import com.example.data.remote.ThinkingConfigMode
import com.example.data.remote.ValidatedGeminiResponse
import com.example.ui.components.GenerationErrorBanner
import com.example.ui.i18n.AppStrings
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GeminiV49ReliabilityTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context

    private class FakeClock(var now: Long = 1_700_000_000_000L) : GeminiClock {
        override fun nowMillis(): Long = now
    }

    private data class CapturedHttpCall(
        val url: String,
        val apiKeyHeader: String?,
        val bodyJson: JSONObject?
    )

    private fun buildMockService(
        clock: GeminiClock = FakeClock(),
        ioDispatcher: CoroutineDispatcher = UnconfinedTestDispatcher(),
        handler: (index: Int, call: CapturedHttpCall, request: okhttp3.Request) -> Response
    ): Pair<GeminiDeclensionService, MutableList<CapturedHttpCall>> {
        val captured = mutableListOf<CapturedHttpCall>()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val rawBody = req.body?.let { body ->
                    val buf = Buffer()
                    body.writeTo(buf)
                    buf.readUtf8()
                }
                val json = rawBody?.takeIf { it.isNotBlank() }?.let {
                    runCatching { JSONObject(it) }.getOrNull()
                }
                val call = CapturedHttpCall(
                    url = req.url.toString(),
                    apiKeyHeader = req.header("x-goog-api-key"),
                    bodyJson = json
                )
                val idx = captured.size
                captured.add(call)
                handler(idx, call, req)
            })
            .build()

        val service = GeminiDeclensionService(
            context = context,
            client = client,
            clock = clock,
            geminiBaseUrl = "https://generativelanguage.googleapis.com",
            ioDispatcher = ioDispatcher,
            networkCheckOverride = { true }
        )
        return service to captured
    }

    private fun httpResponse(
        request: okhttp3.Request,
        code: Int,
        bodyJson: String
    ): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("HTTP $code")
            .body(bodyJson.toResponseBody("application/json; charset=utf-8".toMediaType()))
            .build()
    }

    private fun validNounResponseJson(word: String = "Tisch", modelVersion: String? = null): String {
        val innerJson = """
            {
              "word": "$word",
              "gender": "Maskulin",
              "genderArticle": "der",
              "pluralNoun": "die Tische",
              "meaningEnglish": "table",
              "singular": [
                {"caseName":"Nominativ","question":"Wer/Was?","definiteArticleForm":"der Tisch","indefiniteArticleForm":"ein Tisch","noArticleForm":"Tisch"}
              ],
              "plural": [
                {"caseName":"Nominativ","question":"Wer/Was?","definiteArticleForm":"die Tische","indefiniteArticleForm":"Tische","noArticleForm":"Tische"}
              ]
            }
        """.trimIndent()
        return JSONObject().apply {
            if (modelVersion != null) put("modelVersion", modelVersion)
            put("candidates", JSONArray().apply {
                put(JSONObject().apply {
                    put("finishReason", "STOP")
                    put("content", JSONObject().apply {
                        put("role", "model")
                        put("parts", JSONArray().apply {
                            put(JSONObject().put("text", innerJson))
                        })
                    })
                })
            })
        }.toString()
    }

    @Test
    fun keyChecksAreIndependentOfModelAndDoNotGenerateText() = kotlinx.coroutines.runBlocking {
        val (service, calls) = buildMockService { _, _, req ->
            val json = if (req.url.host == "openrouter.ai") {
                assertEquals("/api/v1/key", req.url.encodedPath)
                assertEquals("Bearer demo", req.header("Authorization"))
                """{"data":{"usage":0}}"""
            } else {
                assertEquals("1", req.url.queryParameter("pageSize"))
                assertEquals("demo", req.header("x-goog-api-key"))
                assertEquals(context.packageName, req.header("X-Android-Package"))
                """{"models":[{"name":"models/future"}]}"""
            }
            httpResponse(req, 200, json)
        }
        for (provider in ModelProvider.entries) {
            assertTrue(service.testApiKey(provider, " demo ", "removed-model").isSuccess)
        }
        assertEquals(2, calls.size)
    }

    @Test
    fun restrictedKeyIsDistinguishedFromInvalidKey() = kotlinx.coroutines.runBlocking {
        val (service, _) = buildMockService { _, _, req ->
            httpResponse(req, 403, """{"error":{"message":"API key blocked for this Android application"}}""")
        }
        val message = service.testApiKey(ModelProvider.GEMINI, "demo", "").exceptionOrNull()?.message.orEmpty()
        assertTrue(message.contains("403"))
        assertFalse(message.contains("Invalid Gemini API Key", ignoreCase = true))
    }

    @Test
    fun paginatedCatalogPublishesPreviewAndRejectsFailedFinalPage() = runTest {
        val (service, _) = buildMockService { i, _, req ->
            if (i == 0) httpResponse(req, 200, """{"models":[{"name":"models/new"}],"nextPageToken":"next"}""")
            else httpResponse(req, 429, """{"error":{"message":"Quota exceeded"}}""")
        }
        val pages = mutableListOf<String>()
        val final = service.fetchGeminiModelsPaginated("demo") { pages.add(it) }
        assertEquals(1, pages.size)
        assertEquals("models/new", JSONObject(pages.single()).getJSONArray("models").getJSONObject(0).getString("name"))
        assertEquals(429, (final as com.example.data.remote.GeminiCatalogHttpResult.Error).statusCode)
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ApiKeyManager(context).apply {
            clearGeminiApiKey()
            clearOpenRouterApiKey()
            clearCachedGeminiModels()
            context.getSharedPreferences("deklo_ai_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    // -------------------------------------------------------------------------
    // 1. Payload golden tests & URL/Header normalization (§4.1, §4.2, §4.3)
    // -------------------------------------------------------------------------
    @Test
    fun payloadBuilder_and_httpRequest_follow_v49_generation_rules() = runTest {
        // 3.8-flash: omits sampling, uses thinkingLevel LOW
        val p38 = PayloadBuilder.buildGenerateContentJson("Test", ModelDescriptorParser.parse("gemini-3.8-flash"))
        val gc38 = p38.getJSONObject("generationConfig")
        assertFalse(gc38.has("temperature"))
        assertFalse(gc38.has("topP"))
        assertFalse(gc38.has("topK"))
        assertFalse(gc38.has("candidateCount"))
        assertFalse(gc38.has("frequencyPenalty"))
        assertFalse(gc38.has("presencePenalty"))
        assertEquals("LOW", gc38.getJSONObject("thinkingConfig").getString("thinkingLevel"))
        assertFalse(gc38.getJSONObject("thinkingConfig").has("thinkingBudget"))
        val contents38 = p38.getJSONArray("contents")
        assertEquals("user", contents38.getJSONObject(contents38.length() - 1).getString("role"))

        // 2.5-flash: thinkingBudget = 0, sampling allowed
        val p25Flash = PayloadBuilder.buildGenerateContentJson("Test", ModelDescriptorParser.parse("gemini-2.5-flash"))
        val gc25F = p25Flash.getJSONObject("generationConfig")
        assertTrue(gc25F.has("temperature"))
        assertEquals(0, gc25F.getJSONObject("thinkingConfig").getInt("thinkingBudget"))

        // 2.5-pro: omits thinkingConfig (does not disable)
        val p25Pro = PayloadBuilder.buildGenerateContentJson("Test", ModelDescriptorParser.parse("gemini-2.5-pro"))
        assertFalse(p25Pro.getJSONObject("generationConfig").has("thinkingConfig"))

        // gemini-flash-latest alias: omits both sampling and thinkingConfig
        val pLatest = PayloadBuilder.buildGenerateContentJson("Test", ModelDescriptorParser.parse("gemini-flash-latest"))
        val gcLatest = pLatest.getJSONObject("generationConfig")
        assertFalse(gcLatest.has("temperature"))
        assertFalse(gcLatest.has("thinkingConfig"))

        // URL normalization (models/models/ prevention) & x-goog-api-key header (never in URL)
        val (service, calls) = buildMockService { _, _, req ->
            httpResponse(req, 200, validNounResponseJson())
        }
        service.fetchGrammarWithMetadata(
            word = "Tisch",
            type = GrammarType.NOMEN,
            apiKey = "AIzaSyHeaderOnlyKey999",
            provider = ModelProvider.GEMINI,
            selectedModelId = "models/gemini-3.8-flash",
            translationLang = "en"
        )
        assertEquals(1, calls.size)
        assertTrue(calls[0].url.endsWith("/v1beta/models/gemini-3.8-flash:generateContent"))
        assertFalse(calls[0].url.contains("models/models/"))
        assertFalse(calls[0].url.contains("key="))
        assertEquals("AIzaSyHeaderOnlyKey999", calls[0].apiKeyHeader)
    }

    // -------------------------------------------------------------------------
    // 2. HTTP 400 error-driven heal + persisted CapabilityOverride + TTL/version expiry
    // -------------------------------------------------------------------------
    @Test
    fun http400_fixtures_heal_in_place_and_capabilityOverride_expires_by_ttl_and_version() = runTest {
        val fixtures = listOf(
            """{"error":{"code":400,"message":"Unknown name 'thinkingLevel' at generationConfig.thinkingConfig"}}""" to "thinkingConfig",
            """{"error":{"code":400,"message":"temperature is unsupported for this model"}}""" to "sampling",
            """{"error":{"code":400,"message":"candidateCount is unsupported"}}""" to "candidateCount",
            """{"error":{"code":400,"message":"frequencyPenalty is invalid"}}""" to "penalties",
            """{"error":{"code":400,"message":"last turn cannot be model turn prefill"}}""" to "prefill",
            """{"error":{"code":400,"message":"responseSchema / responseMimeType unsupported"}}""" to "responseSchema/mime",
            """{"error":{"code":400,"message":"invalid argument"}}""" to "safeMinimal"
        )
        for ((body, expectedToken) in fixtures) {
            val heal = ErrorClassifierAndHealer.healFrom400("gemini-3.8-flash", body, null, "1.0", 1000L)
            assertTrue("Expected $expectedToken in ${heal.newlyStrippedFields}", heal.newlyStrippedFields.contains(expectedToken))
        }

        // End-to-end 400 heal retry stays on same model and saves CapabilityOverride
        val clock = FakeClock(5_000_000L)
        val savedOverrides = mutableListOf<CapabilityOverride>()
        val (service, calls) = buildMockService(clock) { idx, _, req ->
            if (idx == 0) {
                httpResponse(
                    req,
                    400,
                    """{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"thinkingConfig.thinkingLevel is not supported"}}"""
                )
            } else {
                httpResponse(req, 200, validNounResponseJson("Tisch"))
            }
        }
        val outcome = service.fetchGrammarWithMetadata(
            word = "Tisch",
            type = GrammarType.NOMEN,
            apiKey = "AIzaSyHealTestKey123",
            provider = ModelProvider.GEMINI,
            selectedModelId = "gemini-3.8-flash",
            translationLang = "en",
            onCapabilityOverrideSaved = { savedOverrides.add(it) },
            catalogVersionLookup = { "v2" }
        )
        assertEquals(2, calls.size)
        assertEquals("gemini-3.8-flash", outcome.usedModelId)
        assertTrue(outcome.healedInPlace)
        assertFalse(calls[1].bodyJson!!.getJSONObject("generationConfig").has("thinkingConfig"))
        assertEquals(1, savedOverrides.size)
        assertTrue(savedOverrides[0].stripThinkingConfig)

        // Persisted CapabilityOverride expiry in ApiKeyManager: 7-day TTL & version change
        val keyMgr = ApiKeyManager(context, clock)
        keyMgr.saveCapabilityOverride(
            CapabilityOverride(
                modelId = "gemini-3.8-flash",
                stripThinkingConfig = true,
                catalogVersion = "v2",
                updatedAtMillis = clock.now
            )
        )
        assertNotNull(keyMgr.getCapabilityOverride("gemini-3.8-flash", "v2"))
        // Version change invalidates immediately
        assertNull(keyMgr.getCapabilityOverride("gemini-3.8-flash", "v3"))
        // Re-save and expire via 7-day + 1ms TTL
        keyMgr.saveCapabilityOverride(
            CapabilityOverride(
                modelId = "gemini-3.8-flash",
                stripThinkingConfig = true,
                catalogVersion = "v2",
                updatedAtMillis = clock.now
            )
        )
        clock.now += CapabilityOverride.OVERRIDE_TTL_MS + 1L
        assertNull(keyMgr.getCapabilityOverride("gemini-3.8-flash", "v2"))
    }

    // -------------------------------------------------------------------------
    // 3. Cross-gen failover prioritizes different-generation STABLE before same-gen sibling & alias
    // -------------------------------------------------------------------------
    @Test
    fun payload400_failover_prioritizes_different_generation_while_keeping_active_pool() {
        val catalog = listOf(
            AiModelInfo(id = "gemini-3.8-flash", name = "3.8 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-3.8-flash-lite", name = "3.8 Flash-Lite", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-flash-latest", name = "Flash Latest", provider = ModelProvider.GEMINI, isFreeTier = true, isAlias = true),
            AiModelInfo(id = "gemini-3.8-flash", name = "2.5 Flash", provider = ModelProvider.GEMINI, isFreeTier = true)
        )
        val candidates = ApiKeyManager.buildDeterministicFailoverCandidates(
            failedOrPrimaryModelId = "gemini-3.8-flash",
            availableModels = catalog,
            invalidatedModelIds = emptySet(),
            attemptedModelIds = setOf("gemini-3.8-flash"),
            failureWasPayloadClass = true
        )
        // Different generation (2.5-flash) ranks first among STABLE Flash, then same-gen Flash-Lite, then alias
        assertEquals(
            listOf("gemini-3.8-flash", "gemini-3.8-flash-lite", "gemini-flash-latest"),
            candidates
        )
    }

    // -------------------------------------------------------------------------
    // 4. Failover ordering & R1 6-model lookup budget
    // -------------------------------------------------------------------------
    @Test
    fun execution_enforces_hard_cap_of_6_distinct_models_per_lookup() = runTest {
        val catalog = (1..9).map { idx ->
            AiModelInfo(
                id = "gemini-3.$idx-flash",
                name = "3.$idx Flash",
                provider = ModelProvider.GEMINI,
                isFreeTier = true
            )
        }
        val (service, calls) = buildMockService { _, _, req ->
            httpResponse(req, 404, """{"error":{"code":404,"status":"NOT_FOUND","message":"Model missing"}}""")
        }
        var thrown: GeminiExecutionException? = null
        try {
            service.fetchGrammarWithMetadata(
                word = "Tisch",
                type = GrammarType.NOMEN,
                apiKey = "AIzaSyCapKey123",
                provider = ModelProvider.GEMINI,
                selectedModelId = "gemini-3.9-flash",
                translationLang = "en",
                failoverCatalogModels = catalog
            )
        } catch (e: GeminiExecutionException) {
            thrown = e
        }
        assertNotNull(thrown)
        assertEquals(6, calls.size)
        assertTrue(thrown!!.errorState is GenerationErrorState.AllCandidatesFailed)
        assertNotNull(thrown.errorState.extractAttemptReport())
        assertEquals(6, thrown.errorState.extractAttemptReport()!!.records.size)
    }

    // -------------------------------------------------------------------------
    // 5. ResponseValidator: thought filtering, SAFETY stop, MAX_TOKENS retry, invalid JSON retry
    // -------------------------------------------------------------------------
    @Test
    fun responseValidator_and_retries_handle_thoughts_safety_maxTokens_and_invalidJson() = runTest {
        // Ignore thought == true and extract modelVersion
        val withThoughts = JSONObject().apply {
            put("modelVersion", "gemini-3.8-flash-001")
            put("candidates", JSONArray().apply {
                put(JSONObject().apply {
                    put("finishReason", "STOP")
                    put("content", JSONObject().apply {
                        put("parts", JSONArray().apply {
                            put(JSONObject().put("thought", true).put("text", "internal reasoning {broken}"))
                            put(JSONObject().put("thoughtSignature", "sig-abc"))
                            put(JSONObject().put("text", """{"word":"Haus","gender":"Neutrum"}"""))
                        })
                    })
                })
            })
        }.toString()
        val validated = ResponseValidator.validate(withThoughts)
        assertTrue(validated is ValidatedGeminiResponse.Valid)
        val valid = validated as ValidatedGeminiResponse.Valid
        assertEquals("gemini-3.8-flash-001", valid.modelVersion)
        assertFalse(valid.cleanedJsonText.contains("internal reasoning"))

        // SAFETY stops immediately with 1 HTTP call (no retry/failover)
        val safetyJson = """{"candidates":[{"finishReason":"SAFETY"}]}"""
        val (safetyService, safetyCalls) = buildMockService { _, _, req ->
            httpResponse(req, 200, safetyJson)
        }
        var safetyEx: GeminiExecutionException? = null
        try {
            safetyService.fetchGrammarWithMetadata("Tisch", GrammarType.NOMEN, "AIzaSySafeKey123", selectedModelId = "gemini-3.8-flash")
        } catch (e: GeminiExecutionException) {
            safetyEx = e
        }
        assertTrue(safetyEx?.errorState is GenerationErrorState.SafetyBlocked)
        assertEquals(1, safetyCalls.size)

        // MAX_TOKENS / empty -> no same-model retry; fails over immediately and marks 2 min cooldown
        val backupCatalog = listOf(
            AiModelInfo(id = "gemini-3.8-flash", name = "3.8 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-3.8-flash", name = "2.5 Flash", provider = ModelProvider.GEMINI, isFreeTier = true)
        )
        val maxTokensJson = """{"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"thought":true,"text":"thinking..."}]}}]}"""
        val (maxTokenService, maxTokenCalls) = buildMockService { _, call, req ->
            if (call.url.contains("gemini-3.8-flash")) httpResponse(req, 200, maxTokensJson) else httpResponse(req, 200, validNounResponseJson())
        }
        val maxTokenOutcome = maxTokenService.fetchGrammarWithMetadata(
            word = "Tisch",
            type = GrammarType.NOMEN,
            apiKey = "AIzaSyMaxKey123",
            selectedModelId = "gemini-3.8-flash",
            failoverCatalogModels = backupCatalog
        )
        assertEquals(2, maxTokenCalls.size)
        assertEquals("gemini-3.8-flash", maxTokenOutcome.usedModelId)
        assertTrue(maxTokenService.isInCooldown("gemini-3.8-flash"))

        // Invalid JSON -> no same-model retry; fails over immediately and marks 2 min cooldown
        val invalidJsonResp = """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"Sure! Here is the answer: not json"}]}}]}"""
        val (jsonRetryService, jsonRetryCalls) = buildMockService { _, call, req ->
            if (call.url.contains("gemini-3.8-flash")) httpResponse(req, 200, invalidJsonResp) else httpResponse(req, 200, validNounResponseJson())
        }
        val jsonRetryOutcome = jsonRetryService.fetchGrammarWithMetadata(
            word = "Tisch",
            type = GrammarType.NOMEN,
            apiKey = "AIzaSyJsonKey123",
            selectedModelId = "gemini-3.8-flash",
            failoverCatalogModels = backupCatalog
        )
        assertEquals(2, jsonRetryCalls.size)
        assertEquals("gemini-3.8-flash", jsonRetryOutcome.usedModelId)
        assertTrue(jsonRetryService.isInCooldown("gemini-3.8-flash"))
    }

    // -------------------------------------------------------------------------
    // 6. 429 Quota handling: immediate failover to FLASH_LITE + 5–30 min cooldown
    // -------------------------------------------------------------------------
    @Test
    fun quota429_immediately_fails_over_to_flashLite_and_applies_cooldown() = runTest {
        val clock = FakeClock(2_000_000_000L)
        val catalog = listOf(
            AiModelInfo(id = "gemini-3.8-flash", name = "2.5 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-4-hydrogen", name = "2.5 Pro", provider = ModelProvider.GEMINI, isFreeTier = false),
            AiModelInfo(id = "gemini-2.5-flash-lite", name = "2.5 Flash-Lite", provider = ModelProvider.GEMINI, isFreeTier = true)
        )
        val (service, calls) = buildMockService(clock = clock) { idx, _, req ->
            if (idx == 0) {
                httpResponse(req, 429, """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","details":[{"retryDelay":"120s"}]}}""")
            } else {
                httpResponse(req, 200, validNounResponseJson())
            }
        }
        val outcome = service.fetchGrammarWithMetadata(
            word = "Tisch",
            type = GrammarType.NOMEN,
            apiKey = "AIzaSyQuotaLong123",
            selectedModelId = "gemini-3.8-flash",
            failoverCatalogModels = catalog
        )
        assertEquals(2, calls.size)
        assertEquals("gemini-2.5-flash-lite", outcome.usedModelId)
        // Minimum 5 min cooldown even when retryDelay was 120s
        val cooldownUntil = service.getCooldownUntil("gemini-3.8-flash")
        assertNotNull(cooldownUntil)
        assertEquals(clock.now + GeminiDeclensionService.COOLDOWN_429_MIN_MS, cooldownUntil!!)
    }

    // -------------------------------------------------------------------------
    // 7. Default stays pinned while active working model (✓) updates on backup success
    // -------------------------------------------------------------------------
    @Test
    fun failover_success_updates_active_model_while_preserving_user_default() {
        val mgr = ApiKeyManager(context)
        val key = "AIzaSyPersistKey123"
        mgr.saveGeminiApiKey(key)
        mgr.selectUserDefaultModel("gemini-3.8-flash", ModelProvider.GEMINI)

        assertEquals("gemini-3.8-flash", mgr.getDefaultModel(ModelProvider.GEMINI))
        assertEquals("gemini-3.8-flash", mgr.getActiveModel(ModelProvider.GEMINI))

        // Backup succeeds -> active working model switches to backup, Default stays untouched
        mgr.recordFallbackModelSuccess("gemini-3.8-flash", key, immediatePersist = false)
        assertEquals("gemini-3.8-flash", mgr.getDefaultModel(ModelProvider.GEMINI))
        assertEquals("gemini-3.8-flash", mgr.getActiveModel(ModelProvider.GEMINI))
        assertEquals("gemini-3.8-flash", mgr.getSelectedModel(ModelProvider.GEMINI))

        // Default recovers -> active working checkmark returns to Default
        mgr.recordPrimaryModelSuccess("gemini-3.8-flash", key)
        assertEquals("gemini-3.8-flash", mgr.getDefaultModel(ModelProvider.GEMINI))
        assertEquals("gemini-3.8-flash", mgr.getActiveModel(ModelProvider.GEMINI))
    }

    // -------------------------------------------------------------------------
    // 8. Catalog §7.1 sorting & §7.4 repair skipping aliases and previews
    // -------------------------------------------------------------------------
    @Test
    fun catalog_sorts_stable_first_and_repairs_selection_to_stable_over_alias_or_preview() {
        val json = """
            {
              "models": [
                {"name":"models/gemini-flash-latest","displayName":"Flash Latest","supportedGenerationMethods":["generateContent"]},
                {"name":"models/gemini-3.8-flash-preview","displayName":"3.8 Flash Preview","supportedGenerationMethods":["generateContent"]},
                {"name":"models/gemini-4-hydrogen","displayName":"2.5 Pro","supportedGenerationMethods":["generateContent"]},
                {"name":"models/gemini-3.8-flash","displayName":"2.5 Flash","supportedGenerationMethods":["generateContent"]},
                {"name":"models/gemini-2.5-flash-tts","displayName":"2.5 Flash TTS","supportedGenerationMethods":["generateContent"]}
              ]
            }
        """.trimIndent()
        val mgr = ApiKeyManager(context)
        val parsed = mgr.parseGeminiModelsJson(json)
        // TTS filtered out
        assertEquals(4, parsed.size)
        // Stable sorted before preview, alias sorted last
        assertEquals("gemini-3.8-flash", parsed[0].id)
        assertEquals(ModelStability.STABLE, ModelDescriptorParser.parse(parsed[0].id).stability)
        assertEquals("gemini-4-hydrogen", parsed[1].id)
        assertEquals("gemini-3.8-flash-preview", parsed[2].id)
        assertTrue(parsed[2].isPreview)
        assertEquals("gemini-flash-latest", parsed[3].id)
        assertTrue(parsed[3].isAlias)

        // Selection repair skips preview/alias when stable exists
        val previewAndStable = listOf(
            AiModelInfo(id = "gemini-flash-latest", name = "Latest", provider = ModelProvider.GEMINI, isFreeTier = true, isAlias = true),
            AiModelInfo(id = "gemini-3.8-flash-preview", name = "Preview", provider = ModelProvider.GEMINI, isFreeTier = true, isPreview = true),
            AiModelInfo(id = "gemini-3.8-flash", name = "2.5 Flash", provider = ModelProvider.GEMINI, isFreeTier = true)
        )
        assertEquals("gemini-3.8-flash", mgr.repairSelectedGeminiModel(previewAndStable, null, emptySet()))
    }

    // -------------------------------------------------------------------------
    // 9. GenerationErrorBanner Compose UI test: plain headline + hidden redacted details
    // -------------------------------------------------------------------------
    @Test
    fun generationErrorBanner_shows_plain_headline_and_hides_redacted_details_until_tapped() {
        val secretKey = "AIzaSySecretUnitKey987654321"
        val report = AttemptReport(
            records = listOf(
                AttemptRecord(
                    modelId = "gemini-3.8-flash",
                    httpCode = 400,
                    errorStatus = "INVALID_ARGUMENT",
                    strippedFields = listOf("thinkingConfig"),
                    actionTaken = "heal_retry",
                    outcome = "Error for ?key=$secretKey"
                )
            ),
            summaryReason = "Failed with key $secretKey"
        )
        val redacted = report.formatDiagnostics(secretKey)
        assertFalse("Raw key must be redacted", redacted.contains(secretKey))
        assertTrue(redacted.contains("[REDACTED_KEY]"))

        val errorState = GenerationErrorState.AllCandidatesFailed(
            attemptedModels = listOf("gemini-3.8-flash", "gemini-3.8-flash"),
            lastErrorMessage = "HTTP 400",
            attemptReport = report
        )
        val stringsEn = AppStrings.get("en")

        composeTestRule.setContent {
            MyApplicationTheme(darkTheme = false) {
                GenerationErrorBanner(
                    errorState = errorState,
                    strings = stringsEn,
                    redactedDiagnosticsText = redacted,
                    onRetry = {},
                    onOpenSettings = {},
                    onDismiss = {}
                )
            }
        }

        composeTestRule.waitForIdle()
        // Headline is plain language (no HTTP code or model IDs)
        composeTestRule.onNodeWithTag("generation_error_headline")
            .assertIsDisplayed()
            .assertTextContains("Generation failed. Please try again.")
        // Details box hidden by default
        assertEquals(0, composeTestRule.onAllNodesWithTag("generation_error_details_box").fetchSemanticsNodes().size)

        // Tap details toggle to expand redacted diagnostics
        composeTestRule.onNodeWithTag("generation_error_details_toggle").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("generation_error_details_box").assertIsDisplayed()
        composeTestRule.onNodeWithTag("copy_diagnostics_button").assertIsDisplayed()
        composeTestRule.onNodeWithText(redacted).assertIsDisplayed()
    }

    // -------------------------------------------------------------------------
    // 10. Active model lifecycle filter: drops shut-down & deprecated models while keeping active 2.5 / 3.x / 4.x
    // -------------------------------------------------------------------------
    @Test
    fun catalog_excludes_ended_and_deprecated_models_and_keeps_active_25_3x_4x_pool() {
        val json = """
            {
              "models": [
                {"name":"models/gemini-flash-latest","displayName":"Flash Latest","supportedGenerationMethods":["generateContent"]},
                {"name":"models/gemini-1.5-flash","displayName":"1.5 Flash","supportedGenerationMethods":["generateContent"]},
                {"name":"models/gemini-2.0-flash","displayName":"2.0 Flash","supportedGenerationMethods":["generateContent"]},
                {"name":"models/gemini-3.8-flash","displayName":"2.5 Flash","supportedGenerationMethods":["generateContent"]},
                {"name":"models/gemini-4-hydrogen","displayName":"2.5 Pro","supportedGenerationMethods":["generateContent"]},
                {"name":"models/gemini-3.5-flash-lite","displayName":"3.5 Flash-Lite","supportedGenerationMethods":["generateContent"]},
                {"name":"models/gemini-3.6-flash","displayName":"3.6 Flash","supportedGenerationMethods":["generateContent"]},
                {"name":"models/gemini-3.8-flash","displayName":"3.8 Flash","supportedGenerationMethods":["generateContent"]},
                {"name":"models/gemini-3.7-flash","displayName":"3.7 Flash","description":"Deprecated legacy model","supportedGenerationMethods":["generateContent"]},
                {"name":"models/gemini-4-argon","displayName":"Gemini 4 Argon","supportedGenerationMethods":["generateContent"]},
                {"name":"models/gemini-3.9-flash-preview","displayName":"3.9 Preview","supportedGenerationMethods":["generateContent"]}
              ]
            }
        """.trimIndent()
        val mgr = ApiKeyManager(context)
        val parsed = mgr.parseGeminiModelsJson(json)
        val ids = parsed.map { it.id }

        // Shut-down (1.5, 2.0) and deprecated metadata (3.7-flash) are excluded; active 2.5 / 3.x / 4.x are kept
        assertFalse(ids.contains("gemini-1.5-flash"))
        assertFalse(ids.contains("gemini-2.0-flash"))
        assertFalse(ids.contains("gemini-3.7-flash"))
        assertTrue(ids.contains("gemini-3.8-flash"))
        assertTrue(ids.contains("gemini-4-hydrogen"))

        // Order: STABLE (Flash -> Flash-Lite -> Pro -> Other), then PREVIEW, then ALIAS
        assertEquals(
            listOf(
                "gemini-3.8-flash",
                "gemini-3.6-flash",
                "gemini-3.8-flash",
                "gemini-3.5-flash-lite",
                "gemini-4-hydrogen",
                "gemini-4-argon",
                "gemini-3.9-flash-preview",
                "gemini-flash-latest"
            ),
            ids
        )

        // Active 2.5-flash is preserved; shut-down 2.0-flash repairs to top stable model (3.8-flash)
        assertEquals("gemini-3.8-flash", mgr.repairSelectedGeminiModel(parsed, "gemini-3.8-flash", emptySet()))
        assertEquals("gemini-3.8-flash", mgr.repairSelectedGeminiModel(parsed, "gemini-2.0-flash", emptySet()))
    }

    // -------------------------------------------------------------------------
    // 11. HTTP 503 high demand: quick failover without same-model sleep + 2 min cooldown
    // -------------------------------------------------------------------------
    @Test
    fun overload503_fails_over_quickly_without_same_model_sleep_and_marks_cooldown() = runTest {
        val catalog = listOf(
            AiModelInfo(id = "gemini-3.6-flash", name = "3.6 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-3.8-flash", name = "3.8 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-3.5-flash-lite", name = "3.5 Flash-Lite", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-4-argon", name = "Gemini 4 Argon", provider = ModelProvider.GEMINI, isFreeTier = false)
        )
        val overloadBody = """{"error":{"code":503,"status":"UNAVAILABLE","message":"This model is currently experiencing high demand."}}"""

        // Case A: First 3 models fail with 503, 4th model succeeds quickly with 4 total calls (no retry sleep)
        val (recoverService, recoverCalls) = buildMockService { _, call, req ->
            if (call.url.contains("gemini-4-argon")) {
                httpResponse(req, 200, validNounResponseJson("Baum"))
            } else {
                httpResponse(req, 503, overloadBody)
            }
        }
        val recovered = recoverService.fetchGrammarWithMetadata(
            word = "Baum",
            type = GrammarType.NOMEN,
            apiKey = "AIzaSyOverloadRecover123",
            selectedModelId = "gemini-3.6-flash",
            failoverCatalogModels = catalog
        )
        assertEquals("gemini-4-argon", recovered.usedModelId)
        assertEquals(listOf("gemini-3.6-flash", "gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-4-argon"), recovered.attemptedModels)
        assertEquals(4, recoverCalls.size)
        assertTrue(recoverService.isInCooldown("gemini-3.6-flash"))
        assertFalse(recoverService.isInCooldown("gemini-4-argon"))

        // Case B: All 4 models return 503 -> sweeps all 4 models in 4 calls and throws ServerOverloaded
        val (failService, failCalls) = buildMockService { _, _, req ->
            httpResponse(req, 503, overloadBody)
        }
        var thrown: GeminiExecutionException? = null
        try {
            failService.fetchGrammarWithMetadata(
                word = "Baum",
                type = GrammarType.NOMEN,
                apiKey = "AIzaSyOverloadFailAll123",
                selectedModelId = "gemini-3.6-flash",
                failoverCatalogModels = catalog
            )
        } catch (e: GeminiExecutionException) {
            thrown = e
        }
        assertNotNull(thrown)
        assertTrue(thrown!!.errorState is GenerationErrorState.ServerOverloaded)
        val overloadedState = thrown.errorState as GenerationErrorState.ServerOverloaded
        assertEquals(4, overloadedState.attemptedModels.size)
        assertEquals(4, failCalls.size)
    }

    // -------------------------------------------------------------------------
    // 12. ServerOverloaded UI headline localized cleanly (EN/AR/DE)
    // -------------------------------------------------------------------------
    @Test
    fun serverOverloaded_shows_clear_localized_temporary_demand_headline() {
        val report = AttemptReport(summaryReason = "All models overloaded")
        val state = GenerationErrorState.ServerOverloaded(
            attemptedModels = listOf("gemini-3.8-flash", "gemini-3.5-flash-lite"),
            lastErrorMessage = "HTTP 503 UNAVAILABLE",
            attemptReport = report
        )
        val stringsAr = AppStrings.get("ar")
        assertTrue(stringsAr.generationErrorMessage(state).contains("مزدحم مؤقتاً"))
        assertTrue(AppStrings.get("de").generationErrorMessage(state).contains("überlastet"))

        composeTestRule.setContent {
            MyApplicationTheme(darkTheme = false) {
                GenerationErrorBanner(
                    errorState = state,
                    strings = stringsAr,
                    redactedDiagnosticsText = report.formatDiagnostics(),
                    onRetry = {},
                    onOpenSettings = {},
                    onDismiss = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("generation_error_headline")
            .assertIsDisplayed()
            .assertTextContains("مزدحم مؤقتاً", substring = true)
        composeTestRule.onNodeWithTag("generation_retry_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("generation_settings_button").assertIsDisplayed()
    }
}
