package com.example

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.data.AiModelInfo
import com.example.data.ApiKeyManager
import com.example.data.GeminiClock
import com.example.data.GenerationErrorState
import com.example.data.ModelProvider
import com.example.data.local.AppDatabase
import com.example.data.model.GrammarType
import com.example.data.remote.ErrorClassifierAndHealer
import com.example.data.remote.GeminiDeclensionService
import com.example.data.remote.GeminiExecutionException
import com.example.data.remote.ModelDescriptorParser
import com.example.data.remote.PayloadBuilder
import com.example.data.repository.WordRepository
import com.example.ui.MainViewModel
import com.example.ui.components.ApiKeyDialog
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.CancellationException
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
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GeminiRevisedPlanTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var application: Application
    private lateinit var context: Context

    private class FakeClock(var now: Long = 1_750_000_000_000L) : GeminiClock {
        override fun nowMillis(): Long = now
    }

    private data class CapturedCall(
        val url: String,
        val apiKeyHeader: String?,
        val bodyJson: JSONObject?,
        val readTimeoutMs: Int
    )

    private fun awaitMainViewModelSearchIdle(
        vm: MainViewModel,
        testScheduler: kotlinx.coroutines.test.TestCoroutineScheduler
    ) {
        val deadline = System.currentTimeMillis() + 5_000L
        do {
            testScheduler.advanceUntilIdle()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (vm.uiState.value.isStartupSettingsLoaded && !vm.uiState.value.isSearching) {
                break
            }
            Thread.sleep(15)
        } while (System.currentTimeMillis() < deadline)
        testScheduler.advanceUntilIdle()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private fun buildService(
        clock: GeminiClock = FakeClock(),
        ioDispatcher: CoroutineDispatcher = UnconfinedTestDispatcher(),
        handler: (index: Int, call: CapturedCall, request: okhttp3.Request) -> Response
    ): Pair<GeminiDeclensionService, MutableList<CapturedCall>> {
        val captured = mutableListOf<CapturedCall>()
        val client = OkHttpClient.Builder()
            .connectTimeout(10_000, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(30_000, java.util.concurrent.TimeUnit.MILLISECONDS)
            .writeTimeout(15_000, java.util.concurrent.TimeUnit.MILLISECONDS)
            .callTimeout(30_000, java.util.concurrent.TimeUnit.MILLISECONDS)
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
                val call = CapturedCall(
                    url = req.url.toString(),
                    apiKeyHeader = req.header("x-goog-api-key"),
                    bodyJson = json,
                    readTimeoutMs = chain.readTimeoutMillis()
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

    private fun validNounJson(word: String = "Haus"): String {
        val innerJson = """
            {
              "word": "$word",
              "gender": "Neutrum",
              "genderArticle": "das",
              "pluralNoun": "die Häuser",
              "meaningEnglish": "house",
              "singular": [
                {"caseName":"Nominativ","question":"Wer/Was?","definiteArticleForm":"das $word","indefiniteArticleForm":"ein $word","noArticleForm":"$word"}
              ],
              "plural": [
                {"caseName":"Nominativ","question":"Wer/Was?","definiteArticleForm":"die Häuser","indefiniteArticleForm":"Häuser","noArticleForm":"Häuser"}
              ]
            }
        """.trimIndent()
        return JSONObject().apply {
            put("modelVersion", "resolved-v1")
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

    private fun crossGenCatalog(): List<AiModelInfo> = listOf(
        AiModelInfo(id = "gemini-3.8-flash", name = "Gemini 3.8 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
        AiModelInfo(id = "gemini-4-flash", name = "Gemini 4 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
        AiModelInfo(id = "gemini-3.8-flash", name = "Gemini 2.5 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
        AiModelInfo(id = "gemini-3.5-flash-lite", name = "Gemini 3.5 Flash-Lite", provider = ModelProvider.GEMINI, isFreeTier = true),
        AiModelInfo(id = "gemini-4-hydrogen", name = "Gemini 2.5 Pro", provider = ModelProvider.GEMINI, isFreeTier = false)
    )

    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()
        context = application
        context.getSharedPreferences("api_key_preferences", Context.MODE_PRIVATE).edit().clear().commit()
    }

    // -------------------------------------------------------------------------
    // Verification Item 1: Timeout, 503, 429, 404, 5xx, Empty, InvalidJson quick failover across 2.5 / 3.x / 4.x
    // -------------------------------------------------------------------------
    @Test
    fun verification1_all_transient_failures_trigger_quick_failover_across_25_3x_4x() = runTest {
        val catalog = listOf(
            AiModelInfo(id = "gemini-4-flash", name = "4 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-3.8-flash", name = "3.8 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-3.8-flash", name = "2.5 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-3.5-flash-lite", name = "3.5 Flash-Lite", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-2.5-flash-lite", name = "2.5 Flash-Lite", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-4-hydrogen", name = "2.5 Pro", provider = ModelProvider.GEMINI, isFreeTier = false)
        )

        val scenarios = listOf<(okhttp3.Request) -> Response>(
            { _ -> throw SocketTimeoutException("Read timed out") },
            { req -> httpResponse(req, 503, """{"error":{"code":503,"status":"UNAVAILABLE","message":"High demand"}}""") },
            { req -> httpResponse(req, 429, """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","details":[{"retryDelay":"45s"}]}}""") },
            { req -> httpResponse(req, 404, """{"error":{"code":404,"status":"NOT_FOUND","message":"Missing"}}""") },
            { req -> httpResponse(req, 502, """{"error":{"code":502,"message":"Bad Gateway"}}""") },
            { req -> httpResponse(req, 200, """{"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"thought":true,"text":"..."}]}}]}""") },
            { req -> httpResponse(req, 200, """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"not json"}]}}]}""") }
        )

        for (failureResponder in scenarios) {
            val (service, calls) = buildService { idx, _, req ->
                if (idx == 0) failureResponder(req) else httpResponse(req, 200, validNounJson("Tisch"))
            }
            val result = service.fetchGrammarWithMetadata(
                word = "Tisch",
                type = GrammarType.NOMEN,
                apiKey = "AIzaSyVerify1Key123",
                selectedModelId = "gemini-4-flash",
                failoverCatalogModels = catalog
            )
            assertEquals(2, calls.size)
            assertTrue(result.usedModelId != "gemini-4-flash")
            assertEquals("Tisch", result.grammarResult.word)
        }
    }

    // -------------------------------------------------------------------------
    // Verification Item 2: OkHttp timeouts (10/30/15/30), 30s timeout handoff, & remaining budget clamping
    // -------------------------------------------------------------------------
    @Test
    fun verification2_okhttp_timeouts_and_dynamic_deadline_clamping() = runTest {
        val defaultClient = GeminiDeclensionService.createDefaultClient()
        assertEquals(10_000, defaultClient.connectTimeoutMillis)
        assertEquals(30_000, defaultClient.readTimeoutMillis)
        assertEquals(15_000, defaultClient.writeTimeoutMillis)
        assertEquals(30_000, defaultClient.callTimeoutMillis)

        // Hung model throwing InterruptedIOException("timeout") at 30s hands off to backup,
        // and final attempt receives min(30s, remaining) dynamically clamped timeout.
        val clock = FakeClock(1_000_000L)
        val catalog = listOf(
            AiModelInfo(id = "gemini-3.8-flash", name = "3.8 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-3.8-flash", name = "2.5 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-4-flash", name = "4 Flash", provider = ModelProvider.GEMINI, isFreeTier = true)
        )
        val (service, calls) = buildService(clock = clock) { idx, _, req ->
            when (idx) {
                0 -> {
                    // Simulate 30s spent on first model (leaving 45s)
                    clock.now += 30_000L
                    throw InterruptedIOException("timeout")
                }
                1 -> {
                    // Simulate another 25s spent returning 503 (leaving 20s < 30s!)
                    clock.now += 25_000L
                    httpResponse(req, 503, """{"error":{"code":503,"status":"UNAVAILABLE","message":"Busy"}}""")
                }
                else -> httpResponse(req, 200, validNounJson("Buch"))
            }
        }
        val outcome = service.fetchGrammarWithMetadata(
            word = "Buch",
            type = GrammarType.NOMEN,
            apiKey = "AIzaSyDeadlineClamp123",
            selectedModelId = "gemini-3.8-flash",
            failoverCatalogModels = catalog
        )
        assertEquals(3, calls.size)
        // Call 3 started with 20_000ms remaining -> clamped below 30_000ms
        assertEquals(20_000, calls[2].readTimeoutMs)
        assertEquals("Buch", outcome.grammarResult.word)
    }

    // -------------------------------------------------------------------------
    // Verification Item 3: 6 models / 75s budget / >= 8s start guard / Retry sweeps untried models
    // -------------------------------------------------------------------------
    @Test
    fun verification3_budget_75s_8s_guard_and_retry_sweeps_untried_models() = runTest {
        val clock = FakeClock(5_000_000L)
        val catalog = (1..8).map { i ->
            AiModelInfo(id = "gemini-3.$i-flash", name = "3.$i Flash", provider = ModelProvider.GEMINI, isFreeTier = true)
        }

        // First lookup: 3 calls each consume 23s -> 69s elapsed (6s remaining < 8s guard -> stops!)
        // Fourth untried model (gemini-3.3-flash) succeeds when Retry is triggered!
        val (service, calls) = buildService(clock = clock) { _, call, req ->
            if (call.url.contains("gemini-3.3-flash") || call.url.contains("gemini-3.2-flash") || call.url.contains("gemini-3.1-flash")) {
                httpResponse(req, 200, validNounJson("Sonne"))
            } else {
                clock.now += 23_000L
                httpResponse(req, 503, """{"error":{"code":503,"status":"UNAVAILABLE","message":"Busy"}}""")
            }
        }
        var thrown: GeminiExecutionException? = null
        try {
            service.fetchGrammarWithMetadata(
                word = "Sonne",
                type = GrammarType.NOMEN,
                apiKey = "AIzaSyBudgetKey123",
                selectedModelId = "gemini-3.8-flash",
                failoverCatalogModels = catalog
            )
        } catch (e: GeminiExecutionException) {
            thrown = e
        }
        assertNotNull(thrown)
        assertEquals(3, calls.size)
        val firstLookupModels = calls.map { it.url.substringAfter("/models/").substringBefore(":") }.toSet()

        // Pressing Retry immediately picks untried models (first 3 are in 2-min cooldown!)
        val retryOutcome = service.fetchGrammarWithMetadata(
            word = "Sonne",
            type = GrammarType.NOMEN,
            apiKey = "AIzaSyBudgetKey123",
            selectedModelId = "gemini-3.8-flash",
            failoverCatalogModels = catalog
        )
        assertFalse(firstLookupModels.contains(retryOutcome.usedModelId))
        assertEquals("Sonne", retryOutcome.grammarResult.word)
    }

    // -------------------------------------------------------------------------
    // Verification Item 4: Cooldowns (skip failed Default, clear on success, soonest-expiring when all cooling)
    // -------------------------------------------------------------------------
    @Test
    fun verification4_cooldown_skips_failed_default_clears_on_success_and_picks_soonest_when_all_cooling() = runTest {
        val clock = FakeClock(10_000_000L)
        val catalog = listOf(
            AiModelInfo(id = "gemini-3.8-flash", name = "3.8 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-3.8-flash", name = "2.5 Flash", provider = ModelProvider.GEMINI, isFreeTier = true)
        )
        var fail38 = true
        val (service, calls) = buildService(clock = clock) { _, call, req ->
            if (call.url.contains("gemini-3.8-flash") && fail38) {
                httpResponse(req, 503, """{"error":{"code":503,"message":"Overloaded"}}""")
            } else {
                httpResponse(req, 200, validNounJson("Baum"))
            }
        }

        // Lookup 1: 3.8 fails with 503 -> goes in 2-min cooldown, 2.5 succeeds
        val r1 = service.fetchGrammarWithMetadata(
            word = "Baum",
            type = GrammarType.NOMEN,
            apiKey = "AIzaSyCooldownKey1",
            selectedModelId = "gemini-3.8-flash",
            failoverCatalogModels = catalog
        )
        assertEquals("gemini-3.8-flash", r1.usedModelId)
        assertEquals(2, calls.size)

        // Lookup 2 (10s later): Default 3.8 is skipped immediately -> starts straight on 2.5 (1 HTTP call!)
        clock.now += 10_000L
        calls.clear()
        val r2 = service.fetchGrammarWithMetadata(
            word = "Baum",
            type = GrammarType.NOMEN,
            apiKey = "AIzaSyCooldownKey1",
            selectedModelId = "gemini-3.8-flash",
            failoverCatalogModels = catalog
        )
        assertEquals("gemini-3.8-flash", r2.usedModelId)
        assertEquals(1, calls.size)

        // Cooldown expires after > 2 min -> Default 3.8 runs again and success clears its cooldown
        clock.now += GeminiDeclensionService.COOLDOWN_5XX_MS + 1_000L
        fail38 = false
        calls.clear()
        val r3 = service.fetchGrammarWithMetadata(
            word = "Baum",
            type = GrammarType.NOMEN,
            apiKey = "AIzaSyCooldownKey1",
            selectedModelId = "gemini-3.8-flash",
            failoverCatalogModels = catalog
        )
        assertEquals("gemini-3.8-flash", r3.usedModelId)
        assertFalse(service.isInCooldown("gemini-3.8-flash"))

        // When EVERY candidate is in cooldown, soonest-expiring candidate is tried first
        val smallCatalog = listOf(
            AiModelInfo(id = "gemini-3.8-flash", name = "3.8 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-3.8-flash", name = "2.5 Flash", provider = ModelProvider.GEMINI, isFreeTier = true)
        )
        // Put 3.8 in cooldown (2 min) then advance 50s and put 2.5 in cooldown (5 min) -> 3.8 expires much sooner!
        val (cooldownService, cooldownCalls) = buildService(clock = clock) { _, call, req ->
            if (call.url.contains("gemini-3.8-flash")) {
                httpResponse(req, 503, """{"error":{"code":503,"message":"503"}}""")
            } else {
                httpResponse(req, 429, """{"error":{"code":429,"details":[{"retryDelay":"300s"}]}}""")
            }
        }
        runCatching {
            cooldownService.fetchGrammarWithMetadata(
                word = "Baum",
                type = GrammarType.NOMEN,
                apiKey = "AIzaSyAllCooling1",
                selectedModelId = "gemini-3.8-flash",
                failoverCatalogModels = smallCatalog
            )
        }
        assertEquals(2, cooldownCalls.size)
        // Now BOTH models are cooling down; 3.8 expires in 2 min while 2.5 expires in 5 min
        assertTrue(cooldownService.getCooldownUntil("gemini-3.8-flash")!! < cooldownService.getCooldownUntil("gemini-3.8-flash")!!)
        cooldownCalls.clear()
        runCatching {
            cooldownService.fetchGrammarWithMetadata(
                word = "Baum",
                type = GrammarType.NOMEN,
                apiKey = "AIzaSyAllCooling1",
                selectedModelId = "gemini-3.8-flash",
                failoverCatalogModels = smallCatalog
            )
        }
        // First tried must be the soonest-expiring (3.8-flash)
        assertTrue(cooldownCalls.first().url.contains("gemini-3.8-flash"))
    }

    // -------------------------------------------------------------------------
    // Verification Item 5: NetworkDown immediate stop, 2 consecutive timeouts stop, UserCancelled silent
    // -------------------------------------------------------------------------
    @Test
    fun verification5_networkDown_twoTimeouts_and_userCancel_classification() = runTest {
        val catalog = crossGenCatalog()

        // A) UnknownHostException & ConnectException stop immediately (1 call, Offline, zero cooldown)
        for (netEx in listOf(UnknownHostException("dns fail"), ConnectException("refused"))) {
            val (netService, netCalls) = buildService { _, _, _ -> throw netEx }
            var thrown: GeminiExecutionException? = null
            try {
                netService.fetchGrammarWithMetadata(
                    word = "Baum",
                    type = GrammarType.NOMEN,
                    apiKey = "AIzaSyNetKey123",
                    selectedModelId = "gemini-3.8-flash",
                    failoverCatalogModels = catalog
                )
            } catch (e: GeminiExecutionException) {
                thrown = e
            }
            assertEquals(1, netCalls.size)
            assertTrue(thrown?.errorState is GenerationErrorState.Offline)
            assertFalse(netService.isInCooldown("gemini-3.8-flash"))
        }

        // B) Two consecutive timeouts on 2 different models stop sweep and surface Timeout
        val (timeoutService, timeoutCalls) = buildService { _, _, _ ->
            throw SocketTimeoutException("Read timed out")
        }
        var timeoutEx: GeminiExecutionException? = null
        try {
            timeoutService.fetchGrammarWithMetadata(
                word = "Baum",
                type = GrammarType.NOMEN,
                apiKey = "AIzaSyTimeoutKey123",
                selectedModelId = "gemini-3.8-flash",
                failoverCatalogModels = catalog
            )
        } catch (e: GeminiExecutionException) {
            timeoutEx = e
        }
        assertEquals(2, timeoutCalls.size)
        assertTrue(timeoutEx?.errorState is GenerationErrorState.Timeout)

        // C) User cancel via IOException("Canceled") throws CancellationException, zero cooldown, zero error banner in ViewModel
        val (cancelService, _) = buildService { _, _, _ -> throw IOException("Canceled") }
        var caughtCancel: Throwable? = null
        try {
            cancelService.fetchGrammarWithMetadata(
                word = "Baum",
                type = GrammarType.NOMEN,
                apiKey = "AIzaSyCancelKey123",
                selectedModelId = "gemini-3.8-flash",
                failoverCatalogModels = catalog
            )
        } catch (t: Throwable) {
            caughtCancel = t
        }
        assertTrue(caughtCancel is CancellationException)
        assertFalse(cancelService.isInCooldown("gemini-3.8-flash"))

        ApiKeyManager(context).saveGeminiApiKey("AIzaSyCancelKey123")
        val vm = MainViewModel(
            application = application,
            customGeminiService = cancelService,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        awaitMainViewModelSearchIdle(vm, testScheduler)
        vm.onSearch("Haus")
        awaitMainViewModelSearchIdle(vm, testScheduler)
        assertFalse(vm.uiState.value.isSearching)
        assertNull(vm.uiState.value.generationErrorState)
        assertNull(vm.uiState.value.errorMessage)
    }

    // -------------------------------------------------------------------------
    // Verification Item 6: Payload golden tests for 3.x, 4.x, 2.5, -latest, unknown IDs, header & redaction
    // -------------------------------------------------------------------------
    @Test
    fun verification6_payload_golden_tests_across_generations_and_unknown_ids() {
        // 4.x without minor version
        val p4 = PayloadBuilder.buildGenerateContentJson("Test", ModelDescriptorParser.parse("gemini-4-flash"))
        val gc4 = p4.getJSONObject("generationConfig")
        assertFalse(gc4.has("temperature"))
        assertFalse(gc4.has("topP"))
        assertFalse(gc4.has("topK"))
        assertFalse(gc4.has("candidateCount"))
        assertEquals("LOW", gc4.getJSONObject("thinkingConfig").getString("thinkingLevel"))
        assertFalse(gc4.getJSONObject("thinkingConfig").has("thinkingBudget"))
        val contents4 = p4.getJSONArray("contents")
        assertEquals("user", contents4.getJSONObject(contents4.length() - 1).getString("role"))

        // Unknown ID -> conservative: no sampling, no candidateCount, no thinkingConfig
        val pUnknown = PayloadBuilder.buildGenerateContentJson("Test", ModelDescriptorParser.parse("gemini-custom-preview-xyz"))
        val gcUnk = pUnknown.getJSONObject("generationConfig")
        assertFalse(gcUnk.has("temperature"))
        assertFalse(gcUnk.has("candidateCount"))
        assertFalse(gcUnk.has("thinkingConfig"))

        // Alias & 2.5
        val pAlias = PayloadBuilder.buildGenerateContentJson("Test", ModelDescriptorParser.parse("gemini-flash-latest"))
        assertFalse(pAlias.getJSONObject("generationConfig").has("thinkingConfig"))
        val p25 = PayloadBuilder.buildGenerateContentJson("Test", ModelDescriptorParser.parse("gemini-2.5-flash"))
        assertEquals(0, p25.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getInt("thinkingBudget"))

        // Secret redaction
        val key = "AIzaSyVerySecretTestKeyXYZ"
        val redacted = ErrorClassifierAndHealer.redactSensitiveText("URL ?key=$key failed", key)
        assertFalse(redacted.contains(key))
        assertTrue(redacted.contains("[REDACTED_KEY]"))
    }

    // -------------------------------------------------------------------------
    // Verification Item 7: Recorded 400 healed retry, per-generation override reuse, & R4 2-gen stop
    // -------------------------------------------------------------------------
    @Test
    fun verification7_400_heal_per_gen_sharing_and_r4_two_generation_stop() = runTest {
        val catalog = listOf(
            AiModelInfo(id = "gemini-3.8-flash", name = "3.8 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-3.8-flash", name = "2.5 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-4-flash", name = "4 Flash", provider = ModelProvider.GEMINI, isFreeTier = true)
        )
        val same400Body = """{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"Unknown name 'responseSchema'"}}"""

        val (r4Service, r4Calls) = buildService { _, _, req ->
            httpResponse(req, 400, same400Body)
        }
        var thrown: GeminiExecutionException? = null
        try {
            r4Service.fetchGrammarWithMetadata(
                word = "Haus",
                type = GrammarType.NOMEN,
                apiKey = "AIzaSyR4Key123",
                selectedModelId = "gemini-3.8-flash",
                failoverCatalogModels = catalog
            )
        } catch (e: GeminiExecutionException) {
            thrown = e
        }
        // Attempted 2 generations: 3.8-flash (attempt + 1 heal retry = 2 calls), then 2.5-flash (attempt + 1 heal retry = 2 calls) -> STOP before 4-flash!
        assertEquals(4, r4Calls.size)
        assertTrue(thrown?.errorState is GenerationErrorState.FormatRejected)
        assertEquals(2, thrown?.errorState?.let { (it as GenerationErrorState.FormatRejected).attemptReport?.records?.map { r -> r.modelId }?.distinct()?.size })
    }

    // -------------------------------------------------------------------------
    // Verification Items 8, 9, 10: Default/Active split, unavailable Default, legacy migration, banner clearing, silent success
    // -------------------------------------------------------------------------
    @Test
    fun verification8_9_10_default_active_split_migration_unavailable_and_banner_clearing() = runTest {
        // Legacy selectedModel migration happens once into BOTH default and active
        val prefs = context.getSharedPreferences("api_key_preferences", Context.MODE_PRIVATE)
        prefs.edit().clear().putString("selected_model_for_gemini", "gemini-3.8-flash").commit()
        val mgr = ApiKeyManager(context)
        assertEquals("gemini-3.8-flash", mgr.getDefaultModel(ModelProvider.GEMINI))
        assertEquals("gemini-3.8-flash", mgr.getActiveModel(ModelProvider.GEMINI))
        prefs.edit().clear().commit()

        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        val catalogJson = """
            {
              "models": [
                {"name":"models/gemini-3.8-flash","displayName":"Gemini 3.8 Flash","supportedGenerationMethods":["generateContent"]},
                {"name":"models/gemini-3.8-flash","displayName":"Gemini 2.5 Flash","supportedGenerationMethods":["generateContent"]}
              ]
            }
        """.trimIndent()

        var failPrimary = true
        var failEverything = false
        val (service, _) = buildService(ioDispatcher = testDispatcher) { _, call, req ->
            if (call.url.contains(":generateContent")) {
                when {
                    failEverything -> httpResponse(req, 503, """{"error":{"code":503,"status":"UNAVAILABLE","message":"All down"}}""")
                    failPrimary && call.url.contains("gemini-3.8-flash") ->
                        httpResponse(req, 503, """{"error":{"code":503,"status":"UNAVAILABLE","message":"Default down"}}""")
                    else -> httpResponse(req, 200, validNounJson("Tisch"))
                }
            } else {
                httpResponse(req, 200, catalogJson)
            }
        }

        val apiMgr = ApiKeyManager(context)
        apiMgr.saveGeminiApiKey("AIzaSySplitKey123")
        apiMgr.saveCachedGeminiModels(catalogJson)
        apiMgr.selectUserDefaultModel("gemini-3.8-flash", ModelProvider.GEMINI)

        val vm = MainViewModel(
            application = application,
            customGeminiService = service,
            ioDispatcher = testDispatcher
        )
        awaitMainViewModelSearchIdle(vm, testScheduler)

        // Trigger lookup that fails everything first -> error banner appears
        failEverything = true
        vm.onSearch("Haus")
        awaitMainViewModelSearchIdle(vm, testScheduler)
        assertNotNull(vm.uiState.value.generationErrorState)
        assertNotNull(vm.uiState.value.errorMessage)

        // New lookup with failover succeeds -> clears banner, NO failoverNotice, active switches to 2.5, Default stays 3.8
        failEverything = false
        failPrimary = true
        vm.onSearch("Tisch")
        awaitMainViewModelSearchIdle(vm, testScheduler)
        assertNull(vm.uiState.value.generationErrorState)
        assertNull(vm.uiState.value.errorMessage)
        assertNull(vm.uiState.value.failoverNotice)
        assertEquals("gemini-3.8-flash", vm.uiState.value.defaultModel)
        assertEquals("gemini-3.8-flash", apiMgr.getDefaultModel(ModelProvider.GEMINI))
        assertEquals("gemini-3.8-flash", vm.uiState.value.selectedModel)
        assertEquals("gemini-3.8-flash", apiMgr.getActiveModel(ModelProvider.GEMINI))

        // Saving API settings must NEVER overwrite Default with backup active model
        vm.onSaveApiKey()
        awaitMainViewModelSearchIdle(vm, testScheduler)
        assertEquals("gemini-3.8-flash", apiMgr.getDefaultModel(ModelProvider.GEMINI))
        assertEquals("gemini-3.8-flash", vm.uiState.value.defaultModel)

        // Default succeeds again -> checkmark (selectedModel) returns to Default!
        service.clearAllCooldowns()
        failPrimary = false
        vm.onSearch("Stuhl")
        awaitMainViewModelSearchIdle(vm, testScheduler)
        assertEquals("gemini-3.8-flash", vm.uiState.value.selectedModel)
        assertEquals("gemini-3.8-flash", vm.uiState.value.defaultModel)

        // Default missing from live list is NOT overwritten and sets isDefaultModelUnavailable = true
        apiMgr.selectUserDefaultModel("gemini-retired-custom", ModelProvider.GEMINI)
        val db = AppDatabase.getDatabase(application)
        val repo = WordRepository(db.wordHistoryDao(), service, apiMgr, ioDispatcher = testDispatcher)
        val syncResult = repo.refreshGeminiModelsWithState("AIzaSySplitKey123")
        assertTrue(syncResult.isFromLiveServer)
        assertEquals("gemini-retired-custom", apiMgr.getDefaultModel(ModelProvider.GEMINI))
        assertTrue(apiMgr.isDefaultModelMissingInCatalog(syncResult.models, ModelProvider.GEMINI))
    }

    // -------------------------------------------------------------------------
    // Verification Item 11: ApiKeyDialog Compose UI tests in DE, EN, AR (RTL)
    // -------------------------------------------------------------------------
    @Test
    fun verification11_apiKeyDialog_default_badge_and_active_checkmark_in_de_en_ar_rtl() {
        val models = listOf(
            AiModelInfo(id = "gemini-3.8-flash", name = "Gemini 3.8 Flash", provider = ModelProvider.GEMINI, isFreeTier = true),
            AiModelInfo(id = "gemini-3.8-flash", name = "Gemini 2.5 Flash", provider = ModelProvider.GEMINI, isFreeTier = true)
        )

        val currentLang = androidx.compose.runtime.mutableStateOf("de")
        val currentSelected = androidx.compose.runtime.mutableStateOf("gemini-3.8-flash")
        val currentDefaultUnavailable = androidx.compose.runtime.mutableStateOf(true)

        composeTestRule.setContent {
            MyApplicationTheme(darkTheme = false) {
                ApiKeyDialog(
                    selectedProvider = ModelProvider.GEMINI,
                    geminiKey = "AIzaSyUiKey123",
                    openRouterKey = "",
                    selectedModel = currentSelected.value,
                    defaultModel = "gemini-3.8-flash",
                    isDefaultModelUnavailable = currentDefaultUnavailable.value,
                    availableModels = models,
                    isTestingKey = false,
                    testKeyResult = null,
                    remainingDailyRequests = 1500,
                    totalDailyQuota = 1500,
                    onDismiss = {},
                    onSelectProvider = {},
                    onGeminiKeyChange = {},
                    onOpenRouterKeyChange = {},
                    onSelectModel = {},
                    onTestKey = {},
                    onSaveAll = {},
                    onClearKey = {},
                    appLanguage = currentLang.value
                )
            }
        }

        val languages = listOf(
            Triple("de", "Standard", "Standardmodell nicht verfügbar"),
            Triple("en", "Default", "Default model unavailable"),
            Triple("ar", "افتراضي", "النموذج الافتراضي غير متاح")
        )

        for ((lang, expectedBadge, expectedUnavailable) in languages) {
            currentLang.value = lang
            currentSelected.value = "gemini-3.8-flash"
            currentDefaultUnavailable.value = true
            composeTestRule.waitForIdle()

            // Unavailable notice strip displayed in active language
            composeTestRule.onNodeWithTag("default_model_unavailable_notice")
                .assertIsDisplayed()
                .assertTextContains(expectedUnavailable, substring = true)

            // Open model dropdown on first iteration
            if (lang == "de") {
                composeTestRule.onNodeWithTag("model_dropdown_button").performScrollTo().performClick()
                composeTestRule.waitForIdle()
            }

            composeTestRule.onNodeWithTag("model_row_gemini-3.8-flash").assertIsDisplayed()
            composeTestRule.onNodeWithTag("model_row_gemini-3.8-flash").assertIsDisplayed()
            composeTestRule.onNodeWithTag("model_default_badge", useUnmergedTree = true).assertIsDisplayed()
            composeTestRule.onNodeWithText(expectedBadge, useUnmergedTree = true).assertIsDisplayed()
            composeTestRule.onNodeWithTag("model_active_checkmark", useUnmergedTree = true).assertIsDisplayed()
            assertEquals(1, composeTestRule.onAllNodesWithTag("model_default_badge", useUnmergedTree = true).fetchSemanticsNodes().size)
            assertEquals(1, composeTestRule.onAllNodesWithTag("model_active_checkmark", useUnmergedTree = true).fetchSemanticsNodes().size)
        }

        // When Default succeeds again and matches active model, both badge and checkmark remain visible
        currentLang.value = "en"
        currentSelected.value = "gemini-3.8-flash"
        currentDefaultUnavailable.value = false
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("model_default_badge", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("model_active_checkmark", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(0, composeTestRule.onAllNodesWithTag("default_model_unavailable_notice").fetchSemanticsNodes().size)
    }
}
