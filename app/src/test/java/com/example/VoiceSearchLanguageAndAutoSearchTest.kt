package com.example

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.data.AiModelInfo
import com.example.data.ModelProvider
import com.example.ui.MainViewModel
import com.example.ui.buildVoiceSearchIntent
import com.example.ui.components.ApiKeyDialog
import com.example.ui.handleVoiceRecognitionResult
import com.example.ui.i18n.AppStrings
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.theme.ThemePreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceSearchLanguageAndAutoSearchTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Application

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("app_settings", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("api_key_preferences", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun themePreferences_defaultsVoiceSearchLanguageToGerman_andRestrictsToDeOrEn() {
        val prefs = ThemePreferences(context)
        assertEquals("de", prefs.getVoiceSearchLanguage())

        prefs.saveVoiceSearchLanguage("en")
        assertEquals("en", prefs.getVoiceSearchLanguage())

        prefs.saveVoiceSearchLanguage("EN-US")
        assertEquals("en", prefs.getVoiceSearchLanguage())

        prefs.saveVoiceSearchLanguage("ar")
        assertEquals("de", prefs.getVoiceSearchLanguage())

        prefs.saveVoiceSearchLanguage("")
        assertEquals("de", prefs.getVoiceSearchLanguage())
    }

    @Test
    fun mainViewModel_decouplesVoiceSearchLanguageFromAppAndTranslationLanguages() {
        val viewModel = MainViewModel(context)
        assertEquals("de", viewModel.uiState.value.voiceSearchLanguage)

        // Switching app UI and translation language to Arabic must NOT change voice search language
        viewModel.onAppLanguageSelected("ar")
        viewModel.onTranslationLanguageSelected("ar")
        assertEquals("ar", viewModel.uiState.value.appLanguage)
        assertEquals("ar", viewModel.uiState.value.translationLanguage)
        assertEquals("de", viewModel.uiState.value.voiceSearchLanguage)

        // Switching voice search language to English must NOT change app or translation language
        viewModel.onVoiceSearchLanguageSelected("en")
        assertEquals("en", viewModel.uiState.value.voiceSearchLanguage)
        assertEquals("ar", viewModel.uiState.value.appLanguage)
        assertEquals("ar", viewModel.uiState.value.translationLanguage)

        // Persists cleanly across ViewModel recreation
        val reloaded = MainViewModel(context)
        assertEquals("en", reloaded.uiState.value.voiceSearchLanguage)
        assertEquals("ar", reloaded.uiState.value.appLanguage)
    }

    @Test
    fun buildVoiceSearchIntent_usesVoiceSearchLanguageIndependentlyOfAppLanguage() {
        val arabicStrings = AppStrings.get("ar")
        val germanWhileArabicUiIntent = buildVoiceSearchIntent(
            voiceSearchLanguage = "de",
            strings = arabicStrings
        )
        assertEquals(
            "de-DE",
            germanWhileArabicUiIntent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE)
        )
        assertEquals(
            "de-DE",
            germanWhileArabicUiIntent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE)
        )
        assertEquals(
            "de-DE",
            germanWhileArabicUiIntent.getStringExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE)
        )
        assertEquals(
            arabicStrings.voiceSearchPromptGerman,
            germanWhileArabicUiIntent.getStringExtra(RecognizerIntent.EXTRA_PROMPT)
        )

        val germanStrings = AppStrings.get("de")
        val englishWhileGermanUiIntent = buildVoiceSearchIntent(
            voiceSearchLanguage = "en",
            strings = germanStrings
        )
        assertEquals(
            "en-US",
            englishWhileGermanUiIntent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE)
        )
        assertEquals(
            germanStrings.voiceSearchPromptEnglish,
            englishWhileGermanUiIntent.getStringExtra(RecognizerIntent.EXTRA_PROMPT)
        )
    }

    @Test
    fun handleVoiceRecognitionResult_autoTriggersMainAndHistorySearchesAndIgnoresBlankOrCanceled() {
        var mainQuery: String? = null
        var historyQuery: String? = null

        val mainHandled = handleVoiceRecognitionResult(
            resultCode = Activity.RESULT_OK,
            data = Intent().apply {
                putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf("  der Tisch  "))
            },
            target = "main",
            onMainVoiceResult = { mainQuery = it },
            onHistoryVoiceResult = { historyQuery = it }
        )
        assertTrue(mainHandled)
        assertEquals("der Tisch", mainQuery)
        assertNull(historyQuery)

        mainQuery = null
        val historyHandled = handleVoiceRecognitionResult(
            resultCode = Activity.RESULT_OK,
            data = Intent().apply {
                putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf("  arbeiten "))
            },
            target = "history",
            onMainVoiceResult = { mainQuery = it },
            onHistoryVoiceResult = { historyQuery = it }
        )
        assertTrue(historyHandled)
        assertEquals("arbeiten", historyQuery)
        assertNull(mainQuery)

        mainQuery = null
        historyQuery = null
        val blankHandled = handleVoiceRecognitionResult(
            resultCode = Activity.RESULT_OK,
            data = Intent().apply {
                putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf("   "))
            },
            target = "main",
            onMainVoiceResult = { mainQuery = it },
            onHistoryVoiceResult = { historyQuery = it }
        )
        assertFalse(blankHandled)
        assertNull(mainQuery)
        assertNull(historyQuery)

        val canceledHandled = handleVoiceRecognitionResult(
            resultCode = Activity.RESULT_CANCELED,
            data = Intent().apply {
                putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf("Haus"))
            },
            target = "main",
            onMainVoiceResult = { mainQuery = it },
            onHistoryVoiceResult = { historyQuery = it }
        )
        assertFalse(canceledHandled)
        assertNull(mainQuery)
    }

    @Test
    fun apiKeyDialog_rendersAndUpdatesVoiceSearchLanguageInSettingsCard_acrossLocales() {
        var appLang by mutableStateOf("ar")
        var transLang by mutableStateOf("ar")
        var voiceLang by mutableStateOf("de")

        composeTestRule.setContent {
            MyApplicationTheme(darkTheme = false) {
                ApiKeyDialog(
                    selectedProvider = ModelProvider.GEMINI,
                    geminiKey = "",
                    openRouterKey = "",
                    selectedModel = "gemini-2.5-flash",
                    availableModels = listOf(
                        AiModelInfo(
                            id = "gemini-2.5-flash",
                            name = "Gemini 2.5 Flash",
                            provider = ModelProvider.GEMINI,
                            tier = "Flash",
                            isFreeTier = true
                        )
                    ),
                    isTestingKey = false,
                    testKeyResult = null,
                    remainingDailyRequests = 20,
                    totalDailyQuota = 20,
                    onDismiss = {},
                    onSelectProvider = {},
                    onGeminiKeyChange = {},
                    onOpenRouterKeyChange = {},
                    onSelectModel = {},
                    onTestKey = {},
                    onSaveAll = {},
                    onClearKey = {},
                    appLanguage = appLang,
                    onAppLanguageSelected = { appLang = it },
                    translationLanguage = transLang,
                    onTranslationLanguageSelected = { transLang = it },
                    voiceSearchLanguage = voiceLang,
                    onVoiceSearchLanguageSelected = { voiceLang = it }
                )
            }
        }

        composeTestRule.waitForIdle()
        val voiceTrigger = composeTestRule.onNodeWithTag("voice_lang_dropdown_button")
        voiceTrigger.performScrollTo()
        voiceTrigger.assertIsDisplayed()
        voiceTrigger.assertTextContains("الألمانية")

        voiceTrigger.performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("voice_lang_de_button", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("voice_lang_en_button", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("voice_lang_en_button", useUnmergedTree = true).performClick()
        composeTestRule.waitForIdle()

        assertEquals("en", voiceLang)
        assertEquals("ar", appLang)
        assertEquals("ar", transLang)
        voiceTrigger.assertTextContains("الإنجليزية")

        // Verify English UI labels as well
        appLang = "en"
        composeTestRule.waitForIdle()
        voiceTrigger.assertTextContains("English")
    }
}
