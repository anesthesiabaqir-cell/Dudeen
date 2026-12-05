package com.example

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.data.AiModelInfo
import com.example.data.ModelProvider
import com.example.ui.components.ApiKeyDialog
import com.example.ui.components.PrintExportDialog
import com.example.ui.i18n.AppStrings
import com.example.ui.theme.MyApplicationTheme
import com.example.util.CustomColorManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AiSettingsAndExportPreviewTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun alternateTranslationAppearsOnceAndCanBeRemoved() {
        var saved by mutableStateOf("outside")
        composeTestRule.setContent {
            MyApplicationTheme {
                com.example.ui.components.ManualTranslationInputRow(saved, { saved = it })
            }
        }
        assertEquals(1, composeTestRule.onAllNodesWithText("outside").fetchSemanticsNodes().size)
        composeTestRule.onNodeWithTag("delete_manual_translation_0").performClick()
        composeTestRule.runOnIdle { assertEquals("", saved) }
        composeTestRule.onNodeWithTag("manual_translation_input").performTextInput("exterior")
        composeTestRule.onNodeWithTag("save_manual_translation_button").performClick()
        assertEquals(1, composeTestRule.onAllNodesWithText("exterior").fetchSemanticsNodes().size)
    }

    @Test
    fun exportDialog_rendersBodyAndHeaderTypographyPreviewsInDarkAndLightMode() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("custom_colors_preferences", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        CustomColorManager.setExportBodyFontColor(context, "#1E293B")
        CustomColorManager.setExportHeaderFontColor(context, "#2979FF")

        composeTestRule.setContent {
            MyApplicationTheme(darkTheme = true) {
                PrintExportDialog(onDismiss = {})
            }
        }

        composeTestRule.waitForIdle()
        val bodyPreviewNode = composeTestRule.onNodeWithTag("body_typography_preview").performScrollTo().assertIsDisplayed()
        val headerPreviewNode = composeTestRule.onNodeWithTag("header_typography_preview").performScrollTo().assertIsDisplayed()
        assertEquals(2, composeTestRule.onAllNodesWithText("Aa Bb Ää العربية").fetchSemanticsNodes().size)

        // Verify white preview containers wrap their content rather than stretching full width of the card
        val colorSelectorWidth = composeTestRule.onNodeWithTag("body_color_selector").fetchSemanticsNode().size.width
        val bodyPreviewWidth = bodyPreviewNode.fetchSemanticsNode().size.width
        val headerPreviewWidth = headerPreviewNode.fetchSemanticsNode().size.width
        assertTrue("Body preview should wrap content width", bodyPreviewWidth < colorSelectorWidth)
        assertTrue("Header preview should wrap content width", headerPreviewWidth < colorSelectorWidth)

        // Verify Kopfzeile text is removed above the 4-tier table color strip
        composeTestRule.onNodeWithTag("export_table_color_strip", useUnmergedTree = true).assertExists()
        assertEquals(0, composeTestRule.onAllNodesWithText("Kopfzeile", useUnmergedTree = true).fetchSemanticsNodes().size)

        // Open Color Wheel and verify collapsible Harmonie-Vorschläge and Gespeicherte Farben dropdowns
        CustomColorManager.addCustomColor(context, "#10B981")
        composeTestRule.onNodeWithTag("body_color_selector").performScrollTo().performClick()
        composeTestRule.waitForIdle()

        val harmonyButton = composeTestRule.onNodeWithTag("harmony_section_button").performScrollTo().assertIsDisplayed()
        val savedButton = composeTestRule.onNodeWithTag("saved_colors_section_button").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("harmony_section_arrow", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("saved_colors_section_arrow", useUnmergedTree = true).assertIsDisplayed()

        // Verify titles are centered horizontally within their dropdown header bars
        val harmonyBounds = harmonyButton.fetchSemanticsNode().boundsInRoot
        val harmonyTitleBounds = composeTestRule.onNodeWithText("Harmonie-Vorschläge", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Harmony dropdown title should be centered horizontally",
            kotlin.math.abs(harmonyTitleBounds.center.x - harmonyBounds.center.x) < 35f
        )

        val savedBounds = savedButton.fetchSemanticsNode().boundsInRoot
        val savedTitleBounds = composeTestRule.onNodeWithText("Gespeicherte Farben", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Saved colors dropdown title should be centered horizontally",
            kotlin.math.abs(savedTitleBounds.center.x - savedBounds.center.x) < 35f
        )

        // Expand Harmonie-Vorschläge, verify uniform 28.dp swatches, and verify clicking a swatch auto-closes the dropdown
        harmonyButton.performClick()
        composeTestRule.waitForIdle()
        val presetSwatchNode = composeTestRule.onNodeWithTag("preset_swatch_#000000", useUnmergedTree = true)
            .performScrollTo()
            .assertIsDisplayed()
        val presetSwatchSize = presetSwatchNode.fetchSemanticsNode().size
        assertEquals("Preset swatch should be uniform square circle", presetSwatchSize.width, presetSwatchSize.height)
        presetSwatchNode.performClick()
        composeTestRule.waitForIdle()
        assertEquals(
            "Harmony dropdown should auto-close after selecting a swatch",
            0,
            composeTestRule.onAllNodesWithTag("preset_swatch_#000000", useUnmergedTree = true).fetchSemanticsNodes().size
        )

        // Expand Gespeicherte Farben, verify saved swatch size & no count badge, and verify clicking auto-closes the dropdown
        savedButton.performScrollTo().performClick()
        composeTestRule.waitForIdle()
        val savedSwatchNode = composeTestRule.onNodeWithTag("saved_swatch_#10B981", useUnmergedTree = true)
            .performScrollTo()
            .assertIsDisplayed()
        val savedSwatchSize = savedSwatchNode.fetchSemanticsNode().size
        assertEquals("Saved swatch should match preset swatch size", presetSwatchSize.width, savedSwatchSize.width)
        assertEquals(0, composeTestRule.onAllNodesWithText("(0)").fetchSemanticsNodes().size)
        savedSwatchNode.performClick()
        composeTestRule.waitForIdle()
        assertEquals(
            "Saved colors dropdown should auto-close after selecting a swatch",
            0,
            composeTestRule.onAllNodesWithTag("saved_swatch_#10B981", useUnmergedTree = true).fetchSemanticsNodes().size
        )
    }

    @Test
    fun apiKeyDialog_bottomSheetDropdowns_searchFilterAndActionsWork() {
        var provider by mutableStateOf(ModelProvider.GEMINI)
        var selectedModel by mutableStateOf("gemini-2.5-flash")
        var geminiKey by mutableStateOf("")
        var openRouterKey by mutableStateOf("")
        var appLang by mutableStateOf("de")
        var transLang by mutableStateOf("en")
        var testedCount = 0
        var savedCount = 0
        var dismissedCount = 0
        var dropdownOpenedCount = 0
        var refreshGeminiCount = 0

        val sampleModels = listOf(
            AiModelInfo(
                id = "gemini-2.5-flash",
                name = "Gemini 2.5 Flash",
                provider = ModelProvider.GEMINI,
                isFreeTier = true,
                tier = "Flash",
                functionalDescription = ""
            ),
            AiModelInfo(
                id = "gemini-2.5-pro",
                name = "Gemini 2.5 Pro",
                provider = ModelProvider.GEMINI,
                isFreeTier = false,
                tier = "Pro",
                functionalDescription = ""
            ),
            AiModelInfo(
                id = "openrouter/free",
                name = "OpenRouter Free Auto",
                provider = ModelProvider.OPENROUTER,
                isFreeTier = true,
                tier = "Free",
                functionalDescription = "Automatische kostenlose Route"
            )
        )

        composeTestRule.setContent {
            MyApplicationTheme(darkTheme = true) {
                ApiKeyDialog(
                    selectedProvider = provider,
                    geminiKey = geminiKey,
                    openRouterKey = openRouterKey,
                    selectedModel = selectedModel,
                    availableModels = sampleModels.filter { it.provider == provider },
                    isTestingKey = false,
                    testKeyResult = null,
                    remainingDailyRequests = 18,
                    totalDailyQuota = 20,
                    onDismiss = { dismissedCount++ },
                    onSelectProvider = { newProvider ->
                        provider = newProvider
                        selectedModel = if (newProvider == ModelProvider.OPENROUTER) "openrouter/free" else "gemini-2.5-flash"
                    },
                    onGeminiKeyChange = { geminiKey = it },
                    onOpenRouterKeyChange = { openRouterKey = it },
                    onSelectModel = { selectedModel = it },
                    onModelDropdownOpened = { dropdownOpenedCount++ },
                    onRefreshGeminiModels = { refreshGeminiCount++ },
                    onTestKey = { testedCount++ },
                    onSaveAll = { savedCount++ },
                    onClearKey = {
                        if (provider == ModelProvider.GEMINI) geminiKey = "" else openRouterKey = ""
                    },
                    appLanguage = appLang,
                    onAppLanguageSelected = { appLang = it },
                    translationLanguage = transLang,
                    onTranslationLanguageSelected = { transLang = it }
                )
            }
        }

        val stringsDe = AppStrings.get("de")
        val stringsAr = AppStrings.get("ar")
        composeTestRule.waitForIdle()

        // 1. Sheet container & concise 2-word header
        composeTestRule.onNodeWithTag("api_key_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithText(stringsDe.settingsTitle).assertIsDisplayed()
        composeTestRule.onNodeWithTag("settings_back_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("active_model_details_box").assertIsDisplayed()
        composeTestRule.onNodeWithTag("api_key_hint_text").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("daily_quota_badge").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("18 / 20").assertIsDisplayed()
        assertEquals(0, composeTestRule.onAllNodesWithText("Free").fetchSemanticsNodes().size)
        assertEquals(0, composeTestRule.onAllNodesWithTag("refresh_models_button").fetchSemanticsNodes().size)

        val providerDropdownWidth = composeTestRule.onNodeWithTag("provider_dropdown_button").fetchSemanticsNode().size.width
        val modelDropdownWidth = composeTestRule.onNodeWithTag("model_dropdown_button").fetchSemanticsNode().size.width
        assertTrue(modelDropdownWidth < providerDropdownWidth)
        val refresh = composeTestRule.onNodeWithTag("dropdown_refresh_models_button").performScrollTo()
        assertEquals(composeTestRule.onNodeWithTag("model_dropdown_button").fetchSemanticsNode().size.height,
            refresh.fetchSemanticsNode().size.height)
        refresh.performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, refreshGeminiCount)
        composeTestRule.onNodeWithTag("model_dropdown_button").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, dropdownOpenedCount)
        composeTestRule.onNodeWithTag("model_search_input").assertIsDisplayed()
        composeTestRule.onNodeWithTag("model_filter_chip").assertIsDisplayed()

        // All models are visible initially. Toggle the optional Flash filter on and off.
        composeTestRule.onNodeWithTag("model_filter_chip").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Gemini 2.5 Pro").assertDoesNotExist()
        composeTestRule.onNodeWithTag("model_filter_chip").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("model_search_input").performTextInput("Pro")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Gemini 2.5 Pro").performClick()
        composeTestRule.waitForIdle()
        assertEquals("gemini-2.5-pro", selectedModel)

        // 3. Provider dropdown selects OpenRouter cleanly
        composeTestRule.onNodeWithTag("provider_dropdown_button").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("provider_openrouter_button").performClick()
        composeTestRule.waitForIdle()
        assertEquals(ModelProvider.OPENROUTER, provider)

        // 4. OpenRouter key input & test button
        composeTestRule.onNodeWithTag("openrouter_key_input").performScrollTo().performTextInput("sk-or-test-123")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("test_openrouter_key_button").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, testedCount)

        // 5. Language dropdowns (App Language -> Arabic, verifies concise 2-word Arabic title)
        composeTestRule.onNodeWithTag("app_lang_dropdown_button").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("app_lang_ar_button").performClick()
        composeTestRule.waitForIdle()
        assertEquals("ar", appLang)
        composeTestRule.onNodeWithText(stringsAr.settingsTitle).assertIsDisplayed()

        composeTestRule.onNodeWithTag("trans_lang_dropdown_button").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("trans_lang_ar_button").performClick()
        composeTestRule.waitForIdle()
        assertEquals("ar", transLang)

        // 6. Confirm & Cancel footer buttons
        composeTestRule.onNodeWithTag("save_api_key_button").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, savedCount)

        composeTestRule.onNodeWithTag("close_api_key_dialog").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assertTrue(dismissedCount >= 1)
    }

    @Test
    fun apiKeyDialog_rendersCatalogStatusAndUnsavedKeyBanners_localizedEnAndAr() {
        var appLang by mutableStateOf("en")
        var catalogState by mutableStateOf<com.example.data.CatalogUiState>(
            com.example.data.CatalogUiState.CachedFallback(
                reason = com.example.data.CatalogFallbackReason.OFFLINE,
                cachedAtMillis = 1_000_000L,
                isStale = true,
                keySource = com.example.data.KeySource.USER
            )
        )
        var showUnsavedHint by mutableStateOf(true)

        composeTestRule.setContent {
            MyApplicationTheme(darkTheme = false) {
                ApiKeyDialog(
                    selectedProvider = ModelProvider.GEMINI,
                    geminiKey = "AIzaSy-unsaved-preview",
                    openRouterKey = "",
                    selectedModel = "gemini-2.5-flash",
                    availableModels = listOf(
                        AiModelInfo(
                            id = "gemini-2.5-flash",
                            name = "Gemini 2.5 Flash",
                            provider = ModelProvider.GEMINI,
                            isFreeTier = true,
                            tier = "Flash"
                        )
                    ),
                    catalogUiState = catalogState,
                    showSaveUnsavedKeyHint = showUnsavedHint,
                    currentClockMillis = 100_000_000L,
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
                    appLanguage = appLang
                )
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("catalog_status_banner").assertIsDisplayed()
        composeTestRule.onNodeWithTag("catalog_status_banner").assertTextContains("Text generation requires an internet connection", substring = true)
        composeTestRule.onNodeWithTag("unsaved_key_hint_banner").assertIsDisplayed()

        // Switch to Arabic + EmptyCompatible(hasPreviousCache = false)
        appLang = "ar"
        showUnsavedHint = false
        catalogState = com.example.data.CatalogUiState.EmptyCompatible(hasPreviousCache = false)
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("catalog_status_banner").assertTextContains("لا توجد نماذج متاحة", substring = true)
    }
}
