package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.ApiKeyManager
import com.example.data.ModelProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ApiKeyManagerTest {

    private lateinit var context: Context
    private lateinit var apiKeyManager: ApiKeyManager

    @Test
    fun excludesScheduledModelFromCatalogAndFallback() {
        val json = """{"models":[{"name":"models/gemini-2.5-pro","supportedGenerationMethods":["generateContent"]},
            {"name":"models/gemini-3.8-flash","supportedGenerationMethods":["generateContent"]}]}"""
        assertEquals(listOf("gemini-3.8-flash"), apiKeyManager.parseGeminiModelsJson(json).map { it.id })
        assertTrue(com.example.data.remote.ModelDescriptorParser.isShutDownModel("models/gemini-2.5-flash-001"))
    }

    @Test
    fun publishedDatesApplyToTheModelColumnOnly() {
        val schedule = """
            * Shutdown date
            ---
              * `gemini-retiring`
              * January 3, 2026
              * March 4, 2027
              * `gemini-replacement`
            ---
              * `gemini-replacement`
              * January 5, 2026
              * No shutdown date announced
              *
        """.trimIndent()
        assertEquals(setOf("gemini-retiring"), com.example.data.remote.GeminiRetirements.parse(schedule))
        assertEquals(null, com.example.data.remote.GeminiRetirements.parse("<html>Error</html>"))
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        apiKeyManager = ApiKeyManager(context)
        apiKeyManager.clearGeminiApiKey()
        apiKeyManager.clearOpenRouterApiKey()
    }

    @Test
    fun testOnlyTwoProvidersSupported() {
        val providers = ModelProvider.entries
        assertEquals(2, providers.size)
        assertTrue(providers.contains(ModelProvider.GEMINI))
        assertTrue(providers.contains(ModelProvider.OPENROUTER))
    }

    @Test
    fun testSeparateKeyStorage() {
        apiKeyManager.saveGeminiApiKey("AIzaSy-gemini-test-key")
        apiKeyManager.saveOpenRouterApiKey("sk-or-v1-openrouter-test-key")

        assertEquals("AIzaSy-gemini-test-key", apiKeyManager.getGeminiApiKey())
        assertEquals("sk-or-v1-openrouter-test-key", apiKeyManager.getOpenRouterApiKey())

        // Active key depends on provider
        apiKeyManager.saveSelectedProvider(ModelProvider.GEMINI)
        assertEquals("AIzaSy-gemini-test-key", apiKeyManager.getActiveApiKey())

        apiKeyManager.saveSelectedProvider(ModelProvider.OPENROUTER)
        assertEquals("sk-or-v1-openrouter-test-key", apiKeyManager.getActiveApiKey())
    }

    @Test
    fun testGeminiJsonParsingAndFiltering() {
        val sampleJson = """
            {
              "models": [
                {
                  "name": "models/gemini-3.8-flash",
                  "displayName": "Gemini 2.5 Flash",
                  "description": "Fast and versatile model",
                  "supportedGenerationMethods": ["generateContent", "countTokens"]
                },
                {
                  "name": "models/gemini-4-hydrogen",
                  "displayName": "Gemini 2.5 Pro",
                  "description": "Complex reasoning model",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/text-embedding-004",
                  "displayName": "Text Embedding 004",
                  "description": "Embedding model",
                  "supportedGenerationMethods": ["embedContent"]
                }
              ]
            }
        """.trimIndent()

        val parsed = apiKeyManager.parseGeminiModelsJson(sampleJson)
        // Only generateContent text models are included (embedding is filtered out)
        assertEquals(2, parsed.size)
        assertEquals("gemini-3.8-flash", parsed[0].id)
        assertEquals("Gemini 2.5 Flash", parsed[0].name)
        assertEquals("", parsed[0].functionalDescription)
        assertTrue(parsed[0].isFreeTier)
        assertEquals("gemini-4-hydrogen", parsed[1].id)
        assertEquals("Gemini 2.5 Pro", parsed[1].name)
        assertTrue(parsed[1].isFreeTier)
    }

    @Test
    fun testGeminiHasNoHardcodedFallbackAndPreservesUnknownLiveIds() {
        assertTrue(ApiKeyManager.getModelsForProvider(ModelProvider.GEMINI).isEmpty())
        assertTrue(apiKeyManager.getCachedGeminiModels().isEmpty())
        assertEquals("", apiKeyManager.getSelectedModel(ModelProvider.GEMINI))

        apiKeyManager.saveSelectedModel("gemini-9.0-experimental-flash", ModelProvider.GEMINI)
        assertEquals("", apiKeyManager.getSelectedModel(ModelProvider.GEMINI))
    }

    @Test
    fun testGeminiCaching() {
        val sampleJson = """
            {
              "models": [
                {
                  "name": "models/gemini-3.8-flash",
                  "displayName": "Gemini 2.5 Flash",
                  "supportedGenerationMethods": ["generateContent"]
                }
              ]
            }
        """.trimIndent()

        apiKeyManager.saveCachedGeminiModels(sampleJson)
        val cached = apiKeyManager.getCachedGeminiModels()
        assertNotNull(cached)
        assertTrue(cached.isNotEmpty())
        assertEquals("gemini-3.8-flash", cached[0].id)
    }

    @Test
    fun testOpenRouterJsonParsingAndSorting() {
        val sampleJson = """
            {
              "data": [
                {
                  "id": "anthropic/claude-3.5-sonnet",
                  "name": "Anthropic: Claude 3.5 Sonnet",
                  "description": "Smart model",
                  "pricing": {"prompt": "0.000003", "completion": "0.000015"}
                },
                {
                  "id": "meta-llama/llama-3.3-70b-instruct:free",
                  "name": "Meta: Llama 3.3 70B Instruct (free)",
                  "description": "Powerful open weights",
                  "pricing": {"prompt": "0", "completion": "0"}
                },
                {
                  "id": "google/gemini-2.0-flash-exp:free",
                  "name": "Google: Gemini 2.0 Flash Experimental (free)",
                  "description": "Fast multimodal free",
                  "pricing": {"prompt": "0", "completion": "0"}
                }
              ]
            }
        """.trimIndent()

        val parsed = apiKeyManager.parseOpenRouterModelsJson(sampleJson)
        assertEquals(2, parsed.size)
        // Free models must come first and sorted alphabetically by name (Google before Meta)
        assertTrue(parsed[0].isFreeTier)
        assertTrue(parsed[1].isFreeTier)
        assertEquals("google/gemini-2.0-flash-exp:free", parsed[0].id)
        assertEquals("meta-llama/llama-3.3-70b-instruct:free", parsed[1].id)
        assertFalse(parsed.any { it.id == "anthropic/claude-3.5-sonnet" })
    }

    @Test
    fun testOpenRouterFunctionalDescriptionExtraction() {
        val sampleJson = """
            {
              "data": [
                {
                  "id": "openai/gpt-4o",
                  "name": "GPT-4o",
                  "architecture": {
                    "input_modalities": ["text", "image"],
                    "output_modalities": ["text"]
                  },
                  "pricing": {"prompt": "0", "completion": "0"}
                },
                {
                  "id": "qwen/qwen-coder",
                  "name": "Qwen Coder",
                  "architecture": {
                    "input_modalities": ["text"],
                    "output_modalities": ["text"]
                  },
                  "pricing": {"prompt": "0", "completion": "0"}
                },
                {
                  "id": "qwq/qwq-32b-preview",
                  "name": "QwQ Reasoning",
                  "architecture": {
                    "input_modalities": ["text"],
                    "output_modalities": ["text"]
                  },
                  "pricing": {"prompt": "0", "completion": "0"}
                },
                {
                  "id": "meta-llama/llama-3.1-8b-instruct",
                  "name": "Llama 3.1 8B",
                  "architecture": {
                    "input_modalities": ["text"],
                    "output_modalities": ["text"]
                  },
                  "pricing": {"prompt": "0", "completion": "0"}
                },
                {
                  "id": "baai/bge-m3",
                  "name": "BGE M3",
                  "architecture": {
                    "input_modalities": ["text"],
                    "output_modalities": ["embedding"]
                  },
                  "pricing": {"prompt": "0", "completion": "0"}
                },
                {
                  "id": "cohere/rerank-v3",
                  "name": "Cohere Rerank",
                  "architecture": {
                    "input_modalities": ["text"],
                    "output_modalities": ["text"]
                  },
                  "pricing": {"prompt": "0", "completion": "0"}
                }
              ]
            }
        """.trimIndent()

        val parsed = apiKeyManager.parseOpenRouterModelsJson(sampleJson)
        val gpt4o = parsed.first { it.id == "openai/gpt-4o" }
        assertEquals("Multimodales Modell (Text, Bild)", gpt4o.functionalDescription)

        val coder = parsed.first { it.id == "qwen/qwen-coder" }
        assertEquals("Code-Generierung", coder.functionalDescription)

        val r1 = parsed.first { it.id == "qwq/qwq-32b-preview" }
        assertEquals("Reasoning & Logik", r1.functionalDescription)

        val llama = parsed.first { it.id == "meta-llama/llama-3.1-8b-instruct" }
        assertEquals("Text-Konversation", llama.functionalDescription)

        assertFalse(parsed.any { it.id == "baai/bge-m3" })

        val rerank = parsed.first { it.id == "cohere/rerank-v3" }
        assertEquals("Ergebnis-Neuordnung", rerank.functionalDescription)
    }

    @Test
    fun testOpenRouterCaching() {
        val sampleJson = """
            {
              "data": [
                {
                  "id": "openrouter/free",
                  "name": "OpenRouter Free Router",
                  "pricing": {"prompt": "0", "completion": "0"}
                }
              ]
            }
        """.trimIndent()

        apiKeyManager.saveCachedOpenRouterModels(sampleJson)
        val cached = apiKeyManager.getCachedOpenRouterModels()
        assertNotNull(cached)
        assertTrue(cached.isNotEmpty())
        assertEquals("openrouter/free", cached[0].id)
    }
}
