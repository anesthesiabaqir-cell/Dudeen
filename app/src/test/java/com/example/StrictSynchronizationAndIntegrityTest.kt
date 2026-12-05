package com.example

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.data.ApiKeyManager
import com.example.data.GeminiClock
import com.example.data.ModelProvider
import com.example.data.local.AppDatabase
import com.example.data.local.ExternalHistoryStorage
import com.example.data.local.WordHistoryEntity
import com.example.data.model.GrammarType
import com.example.data.notebook.BackupFolder
import com.example.data.notebook.FullSyncReport
import com.example.data.notebook.ImportedJsonResult
import com.example.data.notebook.Notebook
import com.example.data.notebook.NotebookBackupManager
import com.example.data.notebook.NotebookRepository
import com.example.data.notebook.NotebookSettings
import com.example.data.notebook.SyncTargetResult
import com.example.data.notebook.SyncTargetType
import com.example.data.remote.GeminiDeclensionService
import com.example.data.repository.WordRepository
import com.example.ui.components.HistoryHeaderRow
import com.example.ui.components.NotebookManagerDialog
import com.example.ui.components.SyncSummaryDialog
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class StrictSynchronizationAndIntegrityTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var application: Application
    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var notebookRepository: NotebookRepository
    private lateinit var backupManager: NotebookBackupManager
    private lateinit var externalStorage: ExternalHistoryStorage

    private class FakeClock(var now: Long = 1_760_000_000_000L) : GeminiClock {
        override fun nowMillis(): Long = now
    }

    @Before
    fun setup() {
        application = ApplicationProvider.getApplicationContext()
        context = application
        database = AppDatabase.getDatabase(application)
        notebookRepository = NotebookRepository(application)
        backupManager = NotebookBackupManager(application, notebookRepository)
        notebookRepository.backupManager = backupManager
        externalStorage = ExternalHistoryStorage(application)
        runBlocking {
            database.wordHistoryDao().clearAll()
        }
        application.getSharedPreferences("notebook_backup_folders_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @After
    fun tearDown() {
        runBlocking {
            database.wordHistoryDao().clearAll()
        }
        externalStorage.clearHistory()
    }

    private fun buildMockService(
        clock: GeminiClock = FakeClock(),
        responder: (url: String, body: String) -> String
    ): Pair<GeminiDeclensionService, MutableList<String>> {
        val urls = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req: Request = chain.request()
                val url = req.url.toString()
                urls.add(url)
                val buf = Buffer()
                req.body?.writeTo(buf)
                val body = buf.readUtf8()
                val payload = responder(url, body)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(payload.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            })
            .build()

        val service = GeminiDeclensionService(
            context = context,
            client = client,
            clock = clock,
            geminiBaseUrl = "https://generativelanguage.googleapis.com",
            ioDispatcher = UnconfinedTestDispatcher(),
            networkCheckOverride = { true }
        )
        return service to urls
    }

    private fun wrapGeminiResponse(innerJson: String): String {
        return JSONObject().apply {
            put(
                "candidates",
                JSONArray().put(
                    JSONObject().apply {
                        put(
                            "content",
                            JSONObject().apply {
                                put("parts", JSONArray().put(JSONObject().put("text", innerJson)))
                            }
                        )
                    }
                )
            )
        }.toString()
    }

    private fun modelsCatalogJson(): String = """
        {
          "models": [
            {
              "name": "models/gemini-3.8-flash",
              "displayName": "Gemini 3.8 Flash",
              "supportedGenerationMethods": ["generateContent"]
            }
          ]
        }
    """.trimIndent()

    @Test
    fun immediateHistorySaveWorksAcrossAllCategoriesAndTranslationLanguageSwitch() = runBlocking {
        val apiKeyManager = ApiKeyManager(application, FakeClock())
        apiKeyManager.saveApiKey("AIzaSyTestKey123456")
        apiKeyManager.saveSelectedProvider(ModelProvider.GEMINI)
        apiKeyManager.selectUserDefaultModel("gemini-3.8-flash", ModelProvider.GEMINI)

        val (service, capturedUrls) = buildMockService { url, body ->
            if (url.contains("/models?")) return@buildMockService modelsCatalogJson()

            val inner = when {
                body.contains("Regenschirm") -> """
                    {
                      "word": "Regenschirm",
                      "gender": "Maskulin",
                      "genderArticle": "der",
                      "meaningEnglish": "${if (body.contains("Arabic", ignoreCase = true) || body.contains("Arabisch", ignoreCase = true)) "مظلة" else "umbrella"}",
                      "singular": { "nominativ": { "definite": "der Regenschirm" } },
                      "plural": { "nominativ": { "definite": "die Regenschirme" } }
                    }
                """.trimIndent()
                body.contains("schreiben") -> """
                    {
                      "word": "schreiben",
                      "infinitiv": "schreiben",
                      "hilfsverb": "haben",
                      "partizip2": "geschrieben",
                      "meaningEnglish": "to write"
                    }
                """.trimIndent()
                body.contains("wunderbar") -> """
                    {
                      "word": "wunderbar",
                      "positiv": "wunderbar",
                      "komparativ": "wunderbarer",
                      "superlativ": "am wunderbarsten",
                      "meaningEnglish": "wonderful"
                    }
                """.trimIndent()
                body.contains("Gute Nacht") -> """
                    {
                      "word": "Gute Nacht",
                      "gender": "Wörter",
                      "meaningEnglish": "good night"
                    }
                """.trimIndent()
                body.contains("Katze") -> """
                    {
                      "word": "Katze",
                      "gender": "Wort",
                      "meaningEnglish": "cat"
                    }
                """.trimIndent()
                else -> """
                    {
                      "word": "Heute scheint die Sonne",
                      "gender": "Satz",
                      "meaningEnglish": "The sun is shining today"
                    }
                """.trimIndent()
            }
            wrapGeminiResponse(inner)
        }

        val repo = WordRepository(
            historyDao = database.wordHistoryDao(),
            geminiService = service,
            apiKeyManager = apiKeyManager,
            searchQueryDao = database.searchQueryDao(),
            externalHistoryStorage = externalStorage,
            notebookRepository = notebookRepository,
            ioDispatcher = UnconfinedTestDispatcher()
        )
        repo.refreshGeminiModelsWithState("AIzaSyTestKey123456")

        val r1 = repo.searchGrammarWithMetadata("Regenschirm", GrammarType.NOMEN, "en")
        val r2 = repo.searchGrammarWithMetadata("schreiben", GrammarType.VERB, "en")
        val r3 = repo.searchGrammarWithMetadata("wunderbar", GrammarType.ADJEKTIV, "en")
        val r4 = repo.searchGrammarWithMetadata("Katze", GrammarType.NOMEN_LIST, "en")
        val r5 = repo.searchGrammarWithMetadata("Gute Nacht", GrammarType.NOMEN_LIST, "en")
        val r6 = repo.searchGrammarWithMetadata("Heute scheint die Sonne", GrammarType.SENTENCE, "en")

        assertTrue(r1.isAutoPersisted)
        assertTrue(r2.isAutoPersisted)
        assertTrue(r3.isAutoPersisted)
        assertTrue(r4.isAutoPersisted)
        assertTrue(r5.isAutoPersisted)
        assertTrue(r6.isAutoPersisted)

        val roomItems = database.wordHistoryDao().getAllHistoryList()
        val notebookItems = notebookRepository.loadActiveHistory()
        val sysBackupItems = notebookRepository.loadSystemBackupHistory()

        assertEquals(6, roomItems.size)
        assertEquals(6, notebookItems.size)
        assertEquals(6, sysBackupItems.size)
        assertEquals(6, notebookRepository.getActiveNotebook()?.wordCount)

        // Searching same word with different translation language ("ar") bypasses English cache & updates in-place
        val callsBefore = capturedUrls.size
        val origTimestamp = notebookItems.first { it.word == "Regenschirm" }.timestamp
        repo.searchGrammarWithMetadata("Regenschirm", GrammarType.NOMEN, "ar")
        assertTrue("Language switch must trigger fresh lookup", capturedUrls.size > callsBefore)

        val updatedRoom = database.wordHistoryDao().getAllHistoryList()
        val updatedNotebook = notebookRepository.loadActiveHistory()
        assertEquals(6, updatedRoom.size)
        assertEquals(6, updatedNotebook.size)
        val updatedRegenschirm = updatedRoom.first { it.word == "Regenschirm" }
        assertEquals("ar", updatedRegenschirm.translationLanguage)
        assertEquals("مظلة", updatedRegenschirm.meaningEnglish)
        assertEquals(origTimestamp, updatedRegenschirm.timestamp)
    }

    @Test
    fun manualTranslationAndLiveRoomHistoryAreIncludedInLiveJsonExport() = runBlocking {
        val active = notebookRepository.getActiveNotebook() ?: notebookRepository.createNotebook("Deklo")
        val existing = WordHistoryEntity(
            id = 1L,
            word = "Tisch",
            type = "Nomen",
            data = "{}",
            timestamp = 1_000L,
            gender = "Maskulin",
            genderArticle = "der",
            meaningEnglish = "table",
            rawJsonResult = "{}"
        )
        database.wordHistoryDao().insert(existing)
        notebookRepository.appendOrUpdateItemInActiveHistory(existing)

        // Unsaved in-Room item (e.g. from fast lookup race) must still be reconciled at export time
        val liveOnlyRoomItem = WordHistoryEntity(
            id = 2L,
            word = "Stuhl",
            type = "Nomen",
            data = "{}",
            timestamp = 2_000L,
            gender = "Maskulin",
            genderArticle = "der",
            meaningEnglish = "chair",
            rawJsonResult = "{}"
        )
        database.wordHistoryDao().insert(liveOnlyRoomItem)

        val repo = WordRepository(
            historyDao = database.wordHistoryDao(),
            geminiService = GeminiDeclensionService(context),
            apiKeyManager = ApiKeyManager(application),
            searchQueryDao = database.searchQueryDao(),
            externalHistoryStorage = externalStorage,
            notebookRepository = notebookRepository,
            ioDispatcher = UnconfinedTestDispatcher()
        )
        repo.updateManualTranslation("Tisch", "طاولة خشبية", "Nomen")

        val exportedJson = notebookRepository.exportNotebookToJsonString(
            notebookId = active.id,
            liveRoomItems = repo.getLiveRoomHistory()
        )
        val parsed = notebookRepository.parseImportedJson(exportedJson) as ImportedJsonResult.SingleNotebook
        assertEquals(2, parsed.words.size)
        val tisch = parsed.words.first { it.word == "Tisch" }
        val stuhl = parsed.words.first { it.word == "Stuhl" }
        assertEquals("طاولة خشبية", tisch.manualTranslation)
        assertEquals("chair", stuhl.meaningEnglish)
        assertEquals(1_000L, tisch.timestamp)
        assertEquals(2_000L, stuhl.timestamp)
    }

    @Test
    fun losslessJsonExportAndImportRoundtripPlusNewestWinsMerge() = runBlocking {
        val sourceBook = notebookRepository.createNotebook("ExportSource")
        val itemA = WordHistoryEntity(
            id = 10L,
            word = "Fenster",
            type = "Nomen",
            data = """{"word":"Fenster","gender":"Neutrum","meaningEnglish":"window"}""",
            timestamp = 10_000L,
            gender = "Neutrum",
            genderArticle = "das",
            meaningEnglish = "window",
            rawJsonResult = """{"word":"Fenster","gender":"Neutrum","meaningEnglish":"window"}""",
            translationLanguage = "en",
            manualTranslation = "نافذة"
        )
        val itemB = WordHistoryEntity(
            id = 11L,
            word = "lesen",
            type = "Verb",
            data = """{"word":"lesen","infinitiv":"lesen","hilfsverb":"haben","partizip2":"gelesen","meaningEnglish":"to read"}""",
            timestamp = 20_000L,
            gender = "hat",
            genderArticle = "gelesen",
            meaningEnglish = "to read",
            rawJsonResult = """{"word":"lesen","infinitiv":"lesen","hilfsverb":"haben","partizip2":"gelesen","meaningEnglish":"to read"}""",
            translationLanguage = "en",
            manualTranslation = "يقرأ"
        )
        notebookRepository.appendOrUpdateItemInNotebook(sourceBook.id, itemA)
        notebookRepository.appendOrUpdateItemInNotebook(sourceBook.id, itemB)

        val snapshotJson = notebookRepository.exportNotebookToJsonString(sourceBook.id)

        // Wipe local notebooks and import cleanly as if on a fresh installation
        notebookRepository.deleteNotebook(sourceBook.id)
        val parsed = notebookRepository.parseImportedJson(snapshotJson) as ImportedJsonResult.SingleNotebook
        val importedBook = notebookRepository.importSingleNotebookAsNew(
            name = parsed.detectedName,
            words = parsed.words,
            importedSettings = parsed.settings
        )

        val importedItems = notebookRepository.loadNotebookHistory(importedBook.id)
        assertEquals(2, importedItems.size)
        assertEquals(2, importedBook.wordCount)
        assertEquals("نافذة", importedItems.first { it.word == "Fenster" }.manualTranslation)
        assertEquals("يقرأ", importedItems.first { it.word == "lesen" }.manualTranslation)

        // Merging a newer version of "Fenster" plus a new word updates without duplicating
        val newerFenster = itemA.copy(timestamp = 30_000L, meaningEnglish = "glass window")
        val itemC = WordHistoryEntity(id = 12L, word = "Tür", type = "Nomen", data = "{}", timestamp = 40_000L, rawJsonResult = "{}")
        notebookRepository.setActiveNotebookId(importedBook.id)
        val merged = notebookRepository.importSingleNotebookMergeActive(listOf(newerFenster, itemC))
        assertEquals(3, merged.size)
        assertEquals(1, merged.count { it.word == "Fenster" })
        assertEquals("glass window", merged.first { it.word == "Fenster" }.meaningEnglish)
        assertEquals("نافذة", merged.first { it.word == "Fenster" }.manualTranslation)
    }

    @Test
    fun timestampAwareDeletionTombstoneRespectsOfflineDeleteAndNewerReAdd() = runBlocking {
        val backupDir = File(application.cacheDir, "tombstone_backup_${System.nanoTime()}").apply { mkdirs() }
        val backupFolder = BackupFolder(Uri.fromFile(backupDir).toString(), "/TombBackup", isPrimary = false, isReachable = true)

        application.getSharedPreferences("notebook_backup_folders_prefs", Context.MODE_PRIVATE)
            .edit().putString(
                "registered_backup_folders_json",
                JSONArray().put(
                    JSONObject().put("uriString", backupFolder.uriString)
                        .put("displayName", backupFolder.displayName)
                        .put("isPrimary", false)
                        .put("isReachable", true)
                ).toString()
            ).commit()
        backupManager = NotebookBackupManager(application, notebookRepository)
        notebookRepository.backupManager = backupManager

        val apple = WordHistoryEntity(id = 1L, word = "Apfel", type = "Nomen", data = "{}", timestamp = 1_000L, rawJsonResult = "{}")
        val pear = WordHistoryEntity(id = 2L, word = "Birne", type = "Nomen", data = "{}", timestamp = 2_000L, rawJsonResult = "{}")
        notebookRepository.appendOrUpdateItemInActiveHistory(apple)
        notebookRepository.appendOrUpdateItemInActiveHistory(pear)

        val nb = notebookRepository.getActiveNotebook() ?: notebookRepository.createNotebook("Deklo")
        assertEquals(2, backupManager.readNotebookWordsFromFolder(backupFolder, nb.name)!!.size)

        // Take backup folder offline, then delete Apfel
        backupDir.deleteRecursively()
        assertTrue(notebookRepository.deleteItemInActiveHistory(apple.id, apple.word, apple.type))

        // Bring backup folder back online with stale pre-deletion snapshot containing both Apfel (ts=1000) & Birne
        backupDir.mkdirs()
        val extSub = File(backupDir, "Notebooks").apply { mkdirs() }
        File(extSub, "Notebook_${nb.name}.json").writeText(
            notebookRepository.buildNotebookJsonString(nb.id, listOf(apple, pear))
        )

        val report1 = backupManager.runFullSynchronization(
            liveRoomHistoryProvider = { notebookRepository.loadActiveHistory() },
            onRoomHistoryReconciled = { database.wordHistoryDao().replaceAllHistory(it) },
            externalHistoryStorage = externalStorage
        )
        assertTrue(report1.isOverallSuccess)

        // Deleted item must stay deleted in both backup folder & active history
        val afterSyncWords = backupManager.readNotebookWordsFromFolder(backupFolder, nb.name)!!
        assertEquals(listOf("Birne"), afterSyncWords.map { it.word })

        // Now explicitly re-add Apfel with newer timestamp -> clears tombstone & saves cleanly across all layers
        val newApple = apple.copy(timestamp = System.currentTimeMillis() + 5_000L, meaningEnglish = "fresh apple")
        assertTrue(notebookRepository.appendOrUpdateItemInActiveHistory(newApple))
        val afterReAdd = backupManager.readNotebookWordsFromFolder(backupFolder, nb.name)!!
        assertEquals(setOf("Apfel", "Birne"), afterReAdd.map { it.word }.toSet())
    }

    @Test
    fun clearAllPreservesBackupsAndFullSyncNeverReportsFalseSuccessOnUnreachableStorage() = runBlocking {
        val primaryDir = File(application.cacheDir, "sync_primary_${System.nanoTime()}").apply { mkdirs() }
        val reachableDir = File(application.cacheDir, "sync_ok_${System.nanoTime()}").apply { mkdirs() }
        val brokenDir = File(application.cacheDir, "sync_broken_${System.nanoTime()}/missing/child")

        application.getSharedPreferences("notebook_backup_folders_prefs", Context.MODE_PRIVATE)
            .edit().putString(
                "registered_backup_folders_json",
                JSONArray().apply {
                    put(
                        JSONObject().put("uriString", Uri.fromFile(primaryDir).toString())
                            .put("displayName", "/PrimaryStorage")
                            .put("isPrimary", true)
                            .put("isReachable", true)
                    )
                    put(
                        JSONObject().put("uriString", Uri.fromFile(reachableDir).toString())
                            .put("displayName", "/OkBackup")
                            .put("isPrimary", false)
                            .put("isReachable", true)
                    )
                    put(
                        JSONObject().put("uriString", Uri.fromFile(brokenDir).toString())
                            .put("displayName", "/MissingBackup")
                            .put("isPrimary", false)
                            .put("isReachable", true)
                    )
                }.toString()
            ).commit()
        backupManager = NotebookBackupManager(application, notebookRepository)
        notebookRepository.backupManager = backupManager

        val word = WordHistoryEntity(id = 1L, word = "Wolke", type = "Nomen", data = "{}", timestamp = 1_000L, rawJsonResult = "{}")
        notebookRepository.appendOrUpdateItemInActiveHistory(word)

        // Clear All clears Primary ONLY while keeping System_Backups & /OkBackup intact
        notebookRepository.clearActiveHistory()
        database.wordHistoryDao().clearAll()

        val nb = notebookRepository.getActiveNotebook() ?: notebookRepository.createNotebook("Deklo")
        assertEquals(0, notebookRepository.loadActiveHistory().size)
        assertEquals(0, backupManager.readNotebookWordsFromFolder(BackupFolder(Uri.fromFile(primaryDir).toString(), "/PrimaryStorage", isPrimary = true), nb.name)!!.size)
        assertEquals(1, notebookRepository.loadSystemBackupHistory(nb.id).size)

        val partialFailureReport = backupManager.runFullSynchronization(
            liveRoomHistoryProvider = { database.wordHistoryDao().getAllHistoryList() },
            onRoomHistoryReconciled = { database.wordHistoryDao().replaceAllHistory(it) },
            externalHistoryStorage = externalStorage
        )

        // Must report failure due to /MissingBackup and never mask it!
        assertFalse(partialFailureReport.isOverallSuccess)
        val brokenTarget = partialFailureReport.targets.firstOrNull { it.displayName == "/MissingBackup" }
        assertNotNull(brokenTarget)
        assertFalse(brokenTarget!!.succeeded)
        assertFalse(brokenTarget.errorMessage.isNullOrBlank())

        // /OkBackup & System_Backups must STILL retain "Wolke" while Primary stays cleared
        assertEquals(1, backupManager.readNotebookWordsFromFolder(BackupFolder(Uri.fromFile(reachableDir).toString(), "/OkBackup"), nb.name)!!.size)
        assertEquals(0, database.wordHistoryDao().getAllHistoryList().size)
    }

    @Test
    fun uiDisplaysDualManualSyncButtonsAndDetailedSyncSummaryDialog() {
        var historySyncClicks = 0
        var managerSyncClicks = 0
        var summaryDismissed = false

        val reportWithPartialFailure = FullSyncReport(
            isOverallSuccess = false,
            targets = listOf(
                SyncTargetResult(SyncTargetType.MAIN_DATABASE, "Deutsch A1", 12, 1, true, null),
                SyncTargetResult(SyncTargetType.SYSTEM_BACKUPS, "System_Backups", 25, 2, true, null),
                SyncTargetResult(SyncTargetType.EXTERNAL_BACKUP_FOLDER, "/SDCardBackup", 0, 0, false, "Ordner nicht erreichbar")
            ),
            totalSynchronizedItems = 25,
            completedAt = 1_760_000_000_000L
        )

        val stage = androidx.compose.runtime.mutableIntStateOf(0)

        composeTestRule.setContent {
            MyApplicationTheme {
                when (stage.intValue) {
                    0 -> HistoryHeaderRow(
                        filteredCount = 0,
                        hasItems = false,
                        onRequestClear = {},
                        isSyncing = false,
                        onManualSyncClick = { historySyncClicks++ },
                        appLanguage = "de"
                    )
                    1 -> NotebookManagerDialog(
                        notebooks = listOf(
                            Notebook(
                                id = "Deutsch A1",
                                name = "Deutsch A1",
                                lastModified = 1_760_000_000_000L,
                                wordCount = 3,
                                settings = NotebookSettings(notebookName = "Deutsch A1")
                            )
                        ),
                        activeNotebookId = "Deutsch A1",
                        onDismiss = {},
                        onSelectNotebook = {},
                        onCreateNotebook = {},
                        onRenameNotebook = { _, _ -> },
                        onDeleteNotebook = {},
                        onExportJson = {},
                        onImportJson = {},
                        onExportAllCombined = {},
                        onExportAllSeparate = {},
                        onExportSelectedClick = {},
                        isSyncing = false,
                        onManualSyncClick = { managerSyncClicks++ },
                        appLanguage = "de"
                    )
                    else -> SyncSummaryDialog(
                        report = reportWithPartialFailure,
                        onDismiss = { summaryDismissed = true },
                        appLanguage = "de"
                    )
                }
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("sync_all_history_button").assertIsDisplayed().performClick()
        assertEquals(1, historySyncClicks)

        stage.intValue = 1
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("sync_all_notebook_manager_button").assertIsDisplayed().performClick()
        assertEquals(1, managerSyncClicks)

        stage.intValue = 2
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("sync_summary_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithText("Synchronisierung unvollständig").assertIsDisplayed()
        composeTestRule.onNodeWithTag("sync_summary_target_0").assertIsDisplayed()
        composeTestRule.onNodeWithTag("sync_summary_target_2").assertIsDisplayed()
        composeTestRule.onNodeWithText("Ordner nicht erreichbar").assertIsDisplayed()
        composeTestRule.onNodeWithTag("close_sync_summary_button").performClick()
        assertTrue(summaryDismissed)
    }
}
