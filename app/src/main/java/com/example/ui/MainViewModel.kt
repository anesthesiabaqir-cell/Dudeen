package com.example.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AiModelInfo
import com.example.data.ApiKeyManager
import com.example.data.CatalogFallbackReason
import com.example.data.CatalogUiState
import com.example.data.FailoverSwitchNotice
import com.example.data.GeminiClock
import com.example.data.GeminiModelInfo
import com.example.data.GenerationErrorState
import com.example.data.KeySource
import com.example.data.ModelProvider
import com.example.data.SystemGeminiClock
import com.example.data.remote.GeminiExecutionException
import com.example.data.local.AppDatabase
import com.example.data.local.ExternalHistoryStorage
import com.example.data.local.SearchQueryEntity
import com.example.data.local.WordHistoryEntity
import com.example.data.model.GrammarResult
import com.example.data.model.GrammarType
import com.example.data.model.VerbConjugationResult
import com.example.data.model.WordDeclensionResult
import com.example.data.notebook.Notebook
import com.example.data.notebook.NotebookRepository
import com.example.data.notebook.NotebookSettings
import com.example.data.notebook.ImportedJsonResult
import com.example.data.notebook.ImportedNotebookPackage
import com.example.data.notebook.BackupFolder
import com.example.data.notebook.BackupNotebookEntry
import com.example.data.notebook.BackupNotebookSourceType
import com.example.data.notebook.BulkDeleteResult
import com.example.data.notebook.DeleteNotebookResult
import com.example.data.notebook.DeletionPermissionState
import com.example.data.notebook.ExternalBackupFolderScan
import com.example.data.notebook.NotebookBackupManager
import com.example.data.notebook.PrimaryNotebooksLoadState
import com.example.data.notebook.PrimaryNotebooksStartupSnapshot
import com.example.data.notebook.RenameNotebookResult
import com.example.data.notebook.SyncDiscoveryCandidate
import com.example.data.notebook.SyncDiscoveryResult
import com.example.data.GrammarSearchOutcome
import com.example.data.remote.GeminiDeclensionService
import com.example.data.repository.WordRepository
import com.example.ui.theme.AppThemePackage
import com.example.ui.theme.ThemePreferences
import com.example.util.HistorySortOption
import com.example.util.HistorySortField
import com.example.util.SortDirection
import com.example.util.ExportSharingManager
import com.example.util.GermanTtsManager
import com.example.ui.i18n.AppStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException

private val VIEWMODEL_WORD_SPLIT_REGEX = Regex("[\\s,;]+")

data class JsonExportTarget(
    val fileName: String,
    val jsonContent: String,
    val title: String
) {
    var readLatest: (suspend () -> String?)? = null
    suspend fun latest(): String? = readLatest?.let { it() } ?: if (readLatest == null) jsonContent else null
}

data class ImportSingleChoice(
    val detectedName: String,
    val words: List<WordHistoryEntity>,
    val settings: NotebookSettings? = null
)

data class ImportMultiChoice(
    val packages: List<ImportedNotebookPackage>,
    val fallbackName: String
) {
    val notebooksMap: Map<String, List<WordHistoryEntity>>
        get() = packages.associate { it.name to it.words }
}

data class PostImportApiKeyPrompt(
    val notebookName: String,
    val provider: String = "GEMINI",
    val modelId: String = ""
)

data class PendingFirstSearchResult(
    val query: String,
    val outcome: GrammarSearchOutcome,
    val manualTranslation: String = ""
)

data class MainUiState(
    val searchQuery: String = "",
    val isSearching: Boolean = false,
    val selectedGrammarType: GrammarType = GrammarType.NOMEN,
    val currentResult: WordDeclensionResult? = null,
    val currentGrammarResult: GrammarResult? = null,
    val errorMessage: String? = null,
    val isStartupSettingsLoaded: Boolean = false,
    val hasApiKey: Boolean = false,
    val isApiKeyDialogOpen: Boolean = false,
    val selectedProvider: ModelProvider = ModelProvider.GEMINI,
    val apiKeyInput: String = "", // Gemini key
    val geminiApiKeyInput: String = "",
    val openRouterApiKeyInput: String = "",
    val otherApiKeyInput: String = "",
    val selectedModel: String = "",
    val defaultModel: String = "",
    val isDefaultModelUnavailable: Boolean = false,
    val availableModels: List<AiModelInfo> = emptyList(),
    val isRefreshingModels: Boolean = false,
    val refreshModelsStatus: String? = null,
    val catalogUiState: CatalogUiState? = null,
    val showSaveUnsavedKeyHint: Boolean = false,
    val generationErrorState: GenerationErrorState? = null,
    val failoverNotice: FailoverSwitchNotice? = null,
    val selectedNumberTab: Int = 0, // 0: Singular, 1: Plural, 2: Both
    val selectedHistoryFilter: Int = 0, // 0: Alle, 1: Nomen, 2: Verben, 3: Sätze, 4: Wörter, 5: Adjektive
    val historySortOptions: Map<Int, HistorySortOption> = mapOf(
        0 to HistorySortOption(),
        1 to HistorySortOption(),
        2 to HistorySortOption(),
        3 to HistorySortOption(),
        4 to HistorySortOption(),
        5 to HistorySortOption()
    ),
    val isExportDialogOpen: Boolean = false,
    val exportOpenedFromSettings: Boolean = false,
    val isColorWindowOpen: Boolean = false,
    val selectedTheme: AppThemePackage = AppThemePackage.NAT_FERN,
    val isTestingKey: Boolean = false,
    val testKeyResult: Pair<Boolean, String>? = null, // Pair(isSuccess, message)
    val remainingDailyRequests: Int = 20,
    val totalDailyQuota: Int = 20,
    val selectedHistoryFolderName: String = "Kein Ordner ausgewählt",
    val replaceHistoryOnImport: Boolean = false,
    val importStatusMessage: String? = null,
    val allNotebooks: List<Notebook> = emptyList(),
    val activeNotebook: Notebook? = null,
    val themeMode: String = "auto", // "auto", "light", "dark"
    val appLanguage: String = "de", // "de", "en", "ar"
    val translationLanguage: String = "en", // "en", "ar"
    val voiceSearchLanguage: String = "de", // "de", "en" (independent of appLanguage)
    val isCreateNotebookDialogOpen: Boolean = false,
    val createNotebookError: String? = null,
    val isManageNotebooksDialogOpen: Boolean = false,
    val backupFolders: List<BackupFolder> = emptyList(),
    val backupNotebooks: List<BackupNotebookEntry> = emptyList(),
    val externalFolderScans: List<ExternalBackupFolderScan> = emptyList(),
    val deletionPermissionState: DeletionPermissionState = DeletionPermissionState(),
    val isLoadingBackupNotebooks: Boolean = false,
    val isBackingUp: Boolean = false,
    val activeJsonExportTarget: JsonExportTarget? = null,
    val isSelectNotebooksExportDialogOpen: Boolean = false,
    val pendingTreeExportNotebookIds: List<String>? = null,
    val isGrammarTablesOpen: Boolean = false,
    val grammarVerbResult: com.example.data.model.VerbConjugationResult? = null,
    val isGrammarVerbLoading: Boolean = false,
    val grammarVerbError: String? = null,
    val importSingleChoice: ImportSingleChoice? = null,
    val importMultiChoice: ImportMultiChoice? = null,
    val postImportApiKeyPrompt: PostImportApiKeyPrompt? = null,
    val currentManualTranslation: String = "",
    val isManualSyncing: Boolean = false,
    val syncDiscoveryResult: SyncDiscoveryResult? = null,
    val syncStatusMessage: String? = null,
    val primaryNotebooksLoadState: PrimaryNotebooksLoadState = PrimaryNotebooksLoadState.LOADING,
    val primaryStorageUnavailableReason: String? = null,
    val pendingFirstSearchResult: PendingFirstSearchResult? = null,
    val showFirstSearchNameDialog: Boolean = false,
    val firstSearchNameError: String? = null,
    val isSavingFirstNotebook: Boolean = false,
    val renameNotebookError: String? = null,
    val deleteNotebookError: String? = null,
    val pendingDeletePermissionNotebookName: String? = null,
    val pendingDeletePrimaryNotebookIds: List<String> = emptyList(),
    val manageNotebooksInitialSection: Int = 0,
    val searchQueriesPerType: Map<GrammarType, String> = mapOf(
        GrammarType.NOMEN to "",
        GrammarType.VERB to "",
        GrammarType.NOMEN_LIST to "",
        GrammarType.ADJEKTIV to ""
    )
)

class MainViewModel @JvmOverloads constructor(
    application: Application,
    private val clock: GeminiClock = SystemGeminiClock,
    private val customGeminiService: GeminiDeclensionService? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : AndroidViewModel(application) {

    val notebookRepository: NotebookRepository = NotebookRepository(application)
    val notebookBackupManager: NotebookBackupManager = NotebookBackupManager(application, notebookRepository)
    private val database: AppDatabase = AppDatabase.getDatabase(application)
    private val apiKeyManager: ApiKeyManager = ApiKeyManager(application, clock)
    private val geminiService: GeminiDeclensionService = customGeminiService ?: GeminiDeclensionService(
        context = application,
        clock = clock,
        ioDispatcher = ioDispatcher
    )
    private val externalStorage: ExternalHistoryStorage = ExternalHistoryStorage(application)
    private val repository: WordRepository = WordRepository(
        historyDao = database.wordHistoryDao(),
        geminiService = geminiService,
        apiKeyManager = apiKeyManager,
        searchQueryDao = database.searchQueryDao(),
        externalHistoryStorage = externalStorage,
        notebookRepository = notebookRepository,
        clock = clock,
        ioDispatcher = ioDispatcher
    )
    private val themePreferences: ThemePreferences = ThemePreferences(application)
    private val ttsManager: GermanTtsManager = GermanTtsManager(application)

    private companion object {
        const val AUTO_REFRESH_TTL_MS = 30_000L
        val AUTO_BACKOFF_SCHEDULE_MS = longArrayOf(10_000L, 30_000L, 60_000L)
    }

    private var keyCheckJob: Job? = null
    private var routerRefreshJob: Job? = null

    private fun cancelSettingsRequests() {
        keyCheckJob?.cancel()
        routerRefreshJob?.cancel()
        geminiRefreshJob?.cancel()
        latestGeminiRefreshSeq++
        _uiState.update { it.copy(isTestingKey = false, isRefreshingModels = false, testKeyResult = null) }
    }

    private var geminiRefreshJob: Job? = null
    private var geminiRefreshInFlightKeyFp: String? = null
    private var latestGeminiRefreshSeq: Long = 0L
    private var lastLiveRefreshAtMillis: Long = 0L
    private var lastLiveRefreshKeyFp: String = ""
    private var consecutiveAutoFailures: Int = 0
    private var nextAutoRetryAtMillis: Long = 0L
    private var lastAutoFailureKeyFp: String = ""
    private var lastAutoFailureWasOffline: Boolean = false

    val isSpeaking: StateFlow<Boolean> = ttsManager.isSpeaking
    val currentlySpokenText: StateFlow<String?> = ttsManager.currentlySpokenText
    val currentlySpokenId: StateFlow<String?> = ttsManager.currentlySpokenId
    val ttsSpeedRate: StateFlow<Float> = ttsManager.speechRate

    private var ttsSpeedSaveJob: Job? = null
    private var backupTickerJob: Job? = null
    private val startupLoadJob: Job

    fun setTtsSpeed(speed: Float) {
        ttsManager.setSpeedRate(speed)
        themePreferences.saveTtsSpeed(speed)
        ttsSpeedSaveJob?.cancel()
        ttsSpeedSaveJob = viewModelScope.launch(Dispatchers.IO) {
            delay(350)
            val currentSettings = _uiState.value.activeNotebook?.settings
            if (currentSettings != null && currentSettings.ttsSpeed != speed) {
                val updated = currentSettings.copy(ttsSpeed = speed)
                notebookRepository.saveActiveSettings(updated)
                _uiState.update { state ->
                    val active = state.activeNotebook
                    if (active != null) state.copy(activeNotebook = active.copy(settings = updated))
                    else state
                }
            }
        }
    }

    private fun resolveStartupTheme(notebook: Notebook?): AppThemePackage {
        val savedId = notebook?.settings?.themeColorId?.trim().orEmpty()
        return if (savedId.isNotBlank() && !savedId.equals("null", ignoreCase = true)) {
            AppThemePackage.fromId(savedId)
        } else {
            AppThemePackage.NAT_FERN
        }
    }

    private val initialProvider: ModelProvider = repository.getSelectedProvider()
    private val initialPrimarySnapshot = notebookRepository.getQuickInitialPrimarySnapshot()
    private val initialActiveNotebook: Notebook? = initialPrimarySnapshot.activeNotebook

    private val _uiState = MutableStateFlow(
        MainUiState(
            hasApiKey = repository.isApiKeyConfigured(),
            selectedProvider = initialProvider,
            selectedModel = repository.getActiveModel(initialProvider),
            defaultModel = repository.getDefaultModel(initialProvider),
            selectedTheme = resolveStartupTheme(initialActiveNotebook),
            allNotebooks = initialPrimarySnapshot.notebooks,
            activeNotebook = initialActiveNotebook,
            backupFolders = notebookBackupManager.backupFolders.value,
            primaryNotebooksLoadState = initialPrimarySnapshot.loadState,
            primaryStorageUnavailableReason = initialPrimarySnapshot.unavailableReason,
            themeMode = initialActiveNotebook?.settings?.themeMode?.ifBlank { themePreferences.getThemeMode() }
                ?: themePreferences.getThemeMode(),
            appLanguage = themePreferences.getAppLanguage(),
            translationLanguage = themePreferences.getTranslationLanguage(),
            voiceSearchLanguage = themePreferences.getVoiceSearchLanguage()
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    val historyList: StateFlow<List<WordHistoryEntity>> = repository.searchHistory.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = emptyList()
    )
    val recentQueries: StateFlow<List<SearchQueryEntity>> = repository.recentSearchQueries.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = emptyList()
    )

    init {
        // Wire up notebook backup manager for auto-mirroring
        notebookRepository.backupManager = notebookBackupManager

        viewModelScope.launch {
            notebookBackupManager.backupFolders.drop(1).collect { folders ->
                val permState = withContext(Dispatchers.IO) {
                    notebookBackupManager.getDeletionPermissionState()
                }
                _uiState.update {
                    it.copy(
                        backupFolders = folders,
                        deletionPermissionState = permState
                    )
                }
                refreshBackupNotebooks()
            }
        }

        viewModelScope.launch {
            notebookBackupManager.isBackingUp.collect { backingUp ->
                _uiState.update { it.copy(isBackingUp = backingUp) }
            }
        }

        // Pre-warm Grammar Tables in background RAM cache on app start for instant opening
        com.example.data.repository.GrammarTablesRepository.warmCache(viewModelScope)

        startupLoadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val startupSnapshot = notebookRepository.loadPrimaryNotebooksStartupSnapshot(notebookBackupManager)
                val allNotebooks = startupSnapshot.notebooks
                val activeNotebook = startupSnapshot.activeNotebook
                val backupSnapshot = runCatching {
                    notebookBackupManager.scanBackupSnapshot()
                }.getOrDefault(com.example.data.notebook.BackupScanSnapshot())
                val initialPermissionState = runCatching {
                    notebookBackupManager.getDeletionPermissionState()
                }.getOrDefault(DeletionPermissionState())

                val notebookSettings = activeNotebook?.settings

                val activeTheme = resolveStartupTheme(activeNotebook)
                val activeThemeMode = notebookSettings?.themeMode?.ifBlank { themePreferences.getThemeMode() }
                    ?: themePreferences.getThemeMode()
                val initialTtsSpeed = notebookSettings?.ttsSpeed ?: themePreferences.getTtsSpeed()
                ttsManager.setSpeedRate(initialTtsSpeed)

                val provider = if (notebookSettings != null && notebookSettings.selectedProvider.isNotBlank()) {
                    ModelProvider.fromId(notebookSettings.selectedProvider).also {
                        repository.saveSelectedProvider(it)
                    }
                } else {
                    repository.getSelectedProvider()
                }
                if (notebookSettings != null && notebookSettings.customApiKey.isNotBlank() && repository.getUserEnteredGeminiKey().isBlank()) {
                    repository.saveGeminiApiKey(notebookSettings.customApiKey)
                }
                if (notebookSettings != null && notebookSettings.openRouterApiKey.isNotBlank() && repository.getOpenRouterApiKey().isBlank()) {
                    repository.saveOpenRouterApiKey(notebookSettings.openRouterApiKey)
                }

                val isConfigured = repository.isApiKeyConfigured()
                val storedActiveForProvider = repository.getActiveModel(provider)
                val storedDefaultForProvider = repository.getDefaultModel(provider)
                val currentModel = if (notebookSettings == null || provider == ModelProvider.GEMINI) {
                    storedActiveForProvider.ifBlank { notebookSettings?.selectedModel.orEmpty() }
                } else {
                    notebookSettings.selectedModel.ifBlank { storedActiveForProvider }
                }
                val currentDefaultModel = if (notebookSettings == null || provider == ModelProvider.GEMINI) {
                    storedDefaultForProvider.ifBlank { notebookSettings?.selectedModel.orEmpty() }
                } else {
                    notebookSettings.selectedModel.ifBlank { storedDefaultForProvider }
                }
                val geminiKey = notebookSettings?.customApiKey?.ifBlank { repository.getUserEnteredGeminiKey() }
                    ?: repository.getUserEnteredGeminiKey()
                val openRouterKey = notebookSettings?.openRouterApiKey?.ifBlank { repository.getOpenRouterApiKey() }
                    ?: repository.getOpenRouterApiKey()
                val (remaining, total) = repository.getDailyUsage(provider, currentModel)
                val folderName = when {
                    notebookSettings != null && notebookSettings.storageFolderUri.isNotBlank() ->
                        notebookSettings.storageFolderUri
                    activeNotebook != null ->
                        "Standard (${activeNotebook.name})"
                    else ->
                        "Standard (${NotebookRepository.PLACEHOLDER_NOTEBOOK_NAME})"
                }

                val currentAppLanguage = themePreferences.getAppLanguage()
                val activeLanguage = currentAppLanguage.ifBlank { notebookSettings?.appLanguage?.ifBlank { "de" } ?: "de" }
                themePreferences.saveAppLanguage(activeLanguage)

                val currentTranslationLanguage = themePreferences.getTranslationLanguage()
                val activeTranslationLanguage = currentTranslationLanguage.ifBlank { notebookSettings?.translationLanguage?.ifBlank { "en" } ?: "en" }
                themePreferences.saveTranslationLanguage(activeTranslationLanguage)

                val initialGeminiSnapshot = if (provider == ModelProvider.GEMINI) {
                    repository.inspectInitialGeminiCatalogState()
                } else {
                    null
                }
                val initialModels = initialGeminiSnapshot?.models ?: repository.getAvailableModelsForProvider(provider)
                val initialCatalogState = initialGeminiSnapshot?.catalogState
                val initialStatus = initialCatalogState?.let {
                    AppStrings.get(activeLanguage).catalogStatusMessage(it, clock.nowMillis())
                }
                val isDefaultMissing = provider == ModelProvider.GEMINI &&
                    repository.isDefaultModelMissingInCatalog(initialModels, provider)

                val activeVoiceSearchLanguage = themePreferences.getVoiceSearchLanguage()

                _uiState.update { current ->
                    current.copy(
                        allNotebooks = allNotebooks,
                        activeNotebook = activeNotebook,
                        primaryNotebooksLoadState = startupSnapshot.loadState,
                        primaryStorageUnavailableReason = startupSnapshot.unavailableReason,
                        backupFolders = notebookBackupManager.backupFolders.value,
                        backupNotebooks = backupSnapshot.allEntries,
                        externalFolderScans = backupSnapshot.externalFolderScans,
                        deletionPermissionState = initialPermissionState,
                        themeMode = activeThemeMode,
                        appLanguage = activeLanguage,
                        translationLanguage = activeTranslationLanguage,
                        voiceSearchLanguage = activeVoiceSearchLanguage,
                        hasApiKey = isConfigured,
                        isStartupSettingsLoaded = true,
                        selectedProvider = provider,
                        apiKeyInput = geminiKey,
                        geminiApiKeyInput = geminiKey,
                        openRouterApiKeyInput = openRouterKey,
                        otherApiKeyInput = openRouterKey,
                        selectedModel = currentModel,
                        defaultModel = currentDefaultModel,
                        isDefaultModelUnavailable = isDefaultMissing,
                        availableModels = initialModels,
                        catalogUiState = initialCatalogState,
                        refreshModelsStatus = initialStatus,
                        selectedTheme = activeTheme,
                        remainingDailyRequests = remaining,
                        totalDailyQuota = total,
                        selectedHistoryFolderName = folderName
                    )
                }

                if (provider == ModelProvider.GEMINI && isConfigured && (
                        initialModels.isEmpty() || initialCatalogState is CatalogUiState.Saved ||
                            initialCatalogState is CatalogUiState.CorruptCache ||
                            initialGeminiSnapshot?.isKeyChangedFallback == true ||
                            (initialCatalogState is CatalogUiState.CachedFallback && initialCatalogState.isStale)
                        )
                ) {
                    withContext(Dispatchers.Main) {
                        requestGeminiModelRefresh(manual = false)
                    }
                }
            } catch (e: Throwable) {
                Log.e("MainViewModel", "Failed to load initial notebook settings", e)
                _uiState.update { current ->
                    val nextLoadState = if (current.primaryNotebooksLoadState == PrimaryNotebooksLoadState.LOADING) {
                        PrimaryNotebooksLoadState.UNAVAILABLE
                    } else {
                        current.primaryNotebooksLoadState
                    }
                    current.copy(
                        primaryNotebooksLoadState = nextLoadState,
                        primaryStorageUnavailableReason = current.primaryStorageUnavailableReason ?: e.localizedMessage
                    )
                }
            } finally {
                _uiState.update { current ->
                    if (current.isStartupSettingsLoaded) current
                    else current.copy(
                        isStartupSettingsLoaded = true,
                        hasApiKey = repository.isApiKeyConfigured()
                    )
                }
            }

            try {
                repository.syncHistoryOnStartup()
            } catch (e: Throwable) {
                _uiState.update { it.copy(errorMessage = e.localizedMessage) }
                Log.e("MainViewModel", "Failed to sync history on startup", e)
            }
        }
    }

    fun retryLoadPrimaryNotebooks() {
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update {
                it.copy(
                    primaryNotebooksLoadState = PrimaryNotebooksLoadState.LOADING,
                    primaryStorageUnavailableReason = null
                )
            }
            val snapshot = runCatching {
                notebookRepository.loadPrimaryNotebooksStartupSnapshot(notebookBackupManager)
            }.getOrElse { err ->
                PrimaryNotebooksStartupSnapshot(
                    loadState = PrimaryNotebooksLoadState.UNAVAILABLE,
                    notebooks = _uiState.value.allNotebooks,
                    activeNotebook = _uiState.value.activeNotebook,
                    unavailableReason = err.localizedMessage
                )
            }
            if (snapshot.loadState == PrimaryNotebooksLoadState.LOADED) {
                if (snapshot.activeNotebook != null) {
                    val activeHistory = notebookRepository.loadNotebookHistory(snapshot.activeNotebook.id)
                    repository.reloadRoomWithItems(activeHistory)
                } else {
                    repository.reloadRoomWithItems(emptyList())
                }
            }
            val backupSnapshot = runCatching { notebookBackupManager.scanBackupSnapshot() }.getOrNull()
            _uiState.update { current ->
                val resolvedActive = if (snapshot.loadState == PrimaryNotebooksLoadState.UNAVAILABLE) {
                    current.activeNotebook
                } else {
                    snapshot.activeNotebook
                }
                current.copy(
                    allNotebooks = if (snapshot.loadState == PrimaryNotebooksLoadState.UNAVAILABLE) current.allNotebooks else snapshot.notebooks,
                    activeNotebook = resolvedActive,
                    selectedTheme = if (snapshot.loadState == PrimaryNotebooksLoadState.LOADED) {
                        resolveStartupTheme(resolvedActive)
                    } else {
                        current.selectedTheme
                    },
                    primaryNotebooksLoadState = snapshot.loadState,
                    primaryStorageUnavailableReason = snapshot.unavailableReason,
                    backupNotebooks = backupSnapshot?.allEntries ?: current.backupNotebooks,
                    externalFolderScans = backupSnapshot?.externalFolderScans ?: current.externalFolderScans
                )
            }
        }
    }

    private fun refreshUsageQuota() {
        val provider = _uiState.value.selectedProvider
        val model = _uiState.value.selectedModel
        val (remaining, total) = repository.getDailyUsage(provider, model)
        _uiState.update {
            it.copy(
                remainingDailyRequests = remaining,
                totalDailyQuota = total
            )
        }
    }

    fun onOpenColorWindow() {
        _uiState.update { it.copy(isColorWindowOpen = true) }
    }

    fun onCloseColorWindow() {
        _uiState.update { it.copy(isColorWindowOpen = false) }
    }

    fun onApplyColorTheme(theme: AppThemePackage, mode: String) {
        themePreferences.saveSelectedTheme(theme)
        themePreferences.saveThemeMode(mode)
        _uiState.update {
            it.copy(
                selectedTheme = theme,
                themeMode = mode,
                isColorWindowOpen = false
            )
        }
        val currentSettings = _uiState.value.activeNotebook?.settings
        if (currentSettings != null) {
            saveActiveNotebookSettings(currentSettings.copy(themeColorId = theme.id, themeMode = mode))
        }
    }

    fun onThemeSelected(theme: AppThemePackage) {
        themePreferences.saveSelectedTheme(theme)
        _uiState.update { it.copy(selectedTheme = theme) }
        val currentSettings = _uiState.value.activeNotebook?.settings
        if (currentSettings != null) {
            saveActiveNotebookSettings(currentSettings.copy(themeColorId = theme.id))
        }
    }

    fun onThemeModeChange(mode: String) {
        themePreferences.saveThemeMode(mode)
        _uiState.update { it.copy(themeMode = mode) }
        val currentSettings = _uiState.value.activeNotebook?.settings
        if (currentSettings != null) {
            saveActiveNotebookSettings(currentSettings.copy(themeMode = mode))
        }
    }

    fun onGrammarTypeSelected(type: GrammarType) {
        _uiState.update { current ->
            if (current.selectedGrammarType != type) {
                val keyType = if (type == GrammarType.SENTENCE) GrammarType.NOMEN else type
                val savedQuery = current.searchQueriesPerType[keyType] ?: ""
                current.copy(
                    selectedGrammarType = type,
                    searchQuery = savedQuery,
                    errorMessage = null
                )
            } else {
                current
            }
        }
    }

    fun onQueryChange(newQuery: String) {
        _uiState.update { current ->
            val currentType = current.selectedGrammarType
            val keyType = if (currentType == GrammarType.SENTENCE) GrammarType.NOMEN else currentType
            val updatedQueries = current.searchQueriesPerType.toMutableMap()
            updatedQueries[keyType] = newQuery
            current.copy(
                searchQuery = newQuery,
                searchQueriesPerType = updatedQueries
            )
        }
    }

    private var activeSearchJob: Job? = null
    @Volatile
    private var inFlightSearchSignature: String? = null
    private var failoverDismissJob: Job? = null

    fun cancelSearch() {
        activeSearchJob?.cancel()
        activeSearchJob = null
        inFlightSearchSignature = null
        _uiState.update {
            it.copy(
                isSearching = false
            )
        }
    }

    fun getRedactedDiagnostics(report: com.example.data.AttemptReport?): String {
        val activeKey = repository.getActiveApiKey()
        return report?.formatDiagnostics(activeKey).orEmpty()
    }

    fun onSearch(specificQuery: String? = null) {
        val originalQuery = specificQuery ?: _uiState.value.searchQuery
        val trimmed = originalQuery.trim()
        val transLang = _uiState.value.translationLanguage
        val selectedTypeAtStart = _uiState.value.selectedGrammarType
        val requestSignature = "${trimmed.lowercase()}|${selectedTypeAtStart.name}|$transLang"

        if (_uiState.value.isSearching) {
            if (trimmed.isNotEmpty() && requestSignature == inFlightSearchSignature) {
                // Single-flight: ignore duplicate tap for the exact same in-flight query
                return
            }
            cancelSearch()
        }
        val isWörterTab = _uiState.value.selectedGrammarType == GrammarType.NOMEN_LIST
        val strings = AppStrings.get(_uiState.value.appLanguage)

        if (trimmed.isEmpty()) {
            val emptyMsg = when (_uiState.value.selectedGrammarType) {
                GrammarType.VERB -> "Bitte geben Sie ein deutsches Verb ein (z. B. 'arbeiten')."
                GrammarType.NOMEN_LIST -> "Bitte geben Sie ein oder mehrere deutsche Wörter ein."
                GrammarType.ADJEKTIV -> "Bitte geben Sie ein deutsches Adjektiv ein (z. B. 'schön')."
                else -> "Bitte geben Sie ein deutsches Wort oder einen Satz ein (z. B. 'Tisch')."
            }
            _uiState.update { it.copy(errorMessage = emptyMsg) }
            return
        }

        val hasKey = repository.isApiKeyConfigured()
        if (!hasKey) {
            val genError = GenerationErrorState.MissingKey
            _uiState.update {
                it.copy(
                    isApiKeyDialogOpen = true,
                    generationErrorState = genError,
                    errorMessage = strings.apiKeyRequiredTitle(it.selectedProvider)
                )
            }
            return
        }

        activeSearchJob?.cancel()
        inFlightSearchSignature = requestSignature
        activeSearchJob = viewModelScope.launch {
            val currentQueryToPreserve = _uiState.value.searchQuery
            val effectiveSearchInput = if (specificQuery != null) trimmed else currentQueryToPreserve.ifBlank { trimmed }

            _uiState.update {
                it.copy(
                    isSearching = true,
                    errorMessage = null,
                    generationErrorState = null,
                    failoverNotice = null,
                    searchQuery = effectiveSearchInput
                )
            }

            try {
                val targetGrammarType = when {
                    isWörterTab -> GrammarType.NOMEN_LIST
                    selectedTypeAtStart == GrammarType.ADJEKTIV -> GrammarType.ADJEKTIV
                    selectedTypeAtStart == GrammarType.VERB -> GrammarType.VERB
                    else -> {
                        val words = trimmed.split(VIEWMODEL_WORD_SPLIT_REGEX).filter { it.isNotBlank() }
                        if (words.size >= 2) GrammarType.SENTENCE else GrammarType.NOMEN
                    }
                }

                startupLoadJob.join()
                val hasSavedActive = withContext(ioDispatcher) {
                    notebookRepository.getActiveNotebookId().isNotBlank()
                }
                val outcome = repository.searchGrammarWithMetadata(
                    word = trimmed,
                    type = targetGrammarType,
                    translationLang = transLang,
                    persistToStorage = hasSavedActive
                )
                val grammarResult = outcome.result
                val activeUsedModel = outcome.usedModelId

                val updatedProvider = _uiState.value.selectedProvider
                val updatedSelectedModel = if (activeUsedModel.isNotBlank()) {
                    activeUsedModel
                } else {
                    _uiState.value.selectedModel
                }
                val updatedDefaultModel = repository.getDefaultModel(updatedProvider)
                    .ifBlank { _uiState.value.defaultModel }
                val (remaining, total) = repository.getDailyUsage(updatedProvider, updatedSelectedModel)

                failoverDismissJob?.cancel()
                val notice: FailoverSwitchNotice? = null
                val lookupTypeName = when (grammarResult) {
                    is GrammarResult.NomenList -> GrammarType.NOMEN_LIST.displayName
                    is GrammarResult.Adjektiv -> GrammarType.ADJEKTIV.displayName
                    is GrammarResult.Verb -> GrammarType.VERB.displayName
                    is GrammarResult.Sentence -> GrammarType.SENTENCE.displayName
                    is GrammarResult.Noun -> GrammarType.NOMEN.displayName
                }
                val (notebooks, activeNotebook, initialManual) = withContext(ioDispatcher) {
                    val list = notebookRepository.listAllNotebooks()
                    val active = notebookRepository.getActiveNotebook()
                    val manual = if (active != null) findExistingManualTranslation(trimmed, lookupTypeName) else ""
                    Triple(list, active, manual)
                }

                val shouldHoldForFirstNotebook = activeNotebook == null && !outcome.isAutoPersisted
                val heldSearch = if (shouldHoldForFirstNotebook) {
                    PendingFirstSearchResult(query = trimmed, outcome = outcome)
                } else null

                _uiState.update { state ->
                    val current = state.copy(
                        allNotebooks = notebooks,
                        activeNotebook = activeNotebook,
                        pendingFirstSearchResult = heldSearch,
                        showFirstSearchNameDialog = shouldHoldForFirstNotebook,
                        firstSearchNameError = null
                    )
                    when (grammarResult) {
                        is GrammarResult.NomenList -> current.copy(
                            isSearching = false,
                            currentResult = grammarResult.declension,
                            currentGrammarResult = grammarResult,
                            currentManualTranslation = initialManual,
                            selectedModel = updatedSelectedModel,
                            defaultModel = updatedDefaultModel,
                            remainingDailyRequests = remaining,
                            totalDailyQuota = total,
                            failoverNotice = notice,
                            errorMessage = null,
                            generationErrorState = null
                        )
                        is GrammarResult.Adjektiv -> current.copy(
                            isSearching = false,
                            currentGrammarResult = grammarResult,
                            currentResult = null,
                            currentManualTranslation = initialManual,
                            selectedModel = updatedSelectedModel,
                            defaultModel = updatedDefaultModel,
                            remainingDailyRequests = remaining,
                            totalDailyQuota = total,
                            failoverNotice = notice,
                            errorMessage = null,
                            generationErrorState = null
                        )
                        is GrammarResult.Verb -> current.copy(
                            isSearching = false,
                            currentGrammarResult = grammarResult,
                            currentResult = null,
                            currentManualTranslation = initialManual,
                            selectedModel = updatedSelectedModel,
                            defaultModel = updatedDefaultModel,
                            remainingDailyRequests = remaining,
                            totalDailyQuota = total,
                            failoverNotice = notice,
                            errorMessage = null,
                            generationErrorState = null
                        )
                        is GrammarResult.Sentence -> current.copy(
                            isSearching = false,
                            currentResult = grammarResult.declension,
                            currentGrammarResult = grammarResult,
                            currentManualTranslation = initialManual,
                            selectedModel = updatedSelectedModel,
                            defaultModel = updatedDefaultModel,
                            remainingDailyRequests = remaining,
                            totalDailyQuota = total,
                            failoverNotice = notice,
                            errorMessage = null,
                            generationErrorState = null
                        )
                        is GrammarResult.Noun -> current.copy(
                            isSearching = false,
                            currentResult = grammarResult.declension,
                            currentGrammarResult = grammarResult,
                            currentManualTranslation = initialManual,
                            selectedModel = updatedSelectedModel,
                            defaultModel = updatedDefaultModel,
                            remainingDailyRequests = remaining,
                            totalDailyQuota = total,
                            failoverNotice = notice,
                            errorMessage = null,
                            generationErrorState = null
                        )
                    }
                }
            } catch (e: CancellationException) {
                _uiState.update {
                    it.copy(
                        isSearching = false
                    )
                }
            } catch (e: GeminiExecutionException) {
                val activeProvider = _uiState.value.selectedProvider
                val refreshedCatalog = if (activeProvider == ModelProvider.GEMINI) {
                    repository.getAvailableModelsForProvider(ModelProvider.GEMINI)
                } else {
                    _uiState.value.availableModels
                }
                val repairedModel = if (activeProvider == ModelProvider.GEMINI) {
                    repository.getActiveModel(ModelProvider.GEMINI)
                } else {
                    _uiState.value.selectedModel
                }
                val preservedDefault = if (activeProvider == ModelProvider.GEMINI) {
                    repository.getDefaultModel(ModelProvider.GEMINI).ifBlank { _uiState.value.defaultModel }
                } else {
                    _uiState.value.defaultModel
                }
                val defaultMissing = activeProvider == ModelProvider.GEMINI &&
                    repository.isDefaultModelMissingInCatalog(refreshedCatalog, ModelProvider.GEMINI)
                _uiState.update { current ->
                    val currentStrings = AppStrings.get(current.appLanguage)
                    current.copy(
                        isSearching = false,
                        availableModels = refreshedCatalog,
                        selectedModel = repairedModel,
                        defaultModel = preservedDefault,
                        isDefaultModelUnavailable = defaultMissing,
                        generationErrorState = e.errorState,
                        errorMessage = currentStrings.generationErrorMessage(e.errorState, current.selectedProvider)
                    )
                }
            } catch (e: SocketTimeoutException) {
                _uiState.update { current ->
                    val err = GenerationErrorState.Timeout()
                    current.copy(
                        isSearching = false,
                        generationErrorState = err,
                        errorMessage = AppStrings.get(current.appLanguage).generationErrorMessage(err, current.selectedProvider)
                    )
                }
            } catch (e: IOException) {
                _uiState.update { current ->
                    val err = if (!repository.isNetworkAvailable()) GenerationErrorState.Offline else GenerationErrorState.ServerError(message = e.message)
                    current.copy(
                        isSearching = false,
                        generationErrorState = err,
                        errorMessage = AppStrings.get(current.appLanguage).generationErrorMessage(err, current.selectedProvider)
                    )
                }
            } catch (e: Exception) {
                _uiState.update { current ->
                    val err = GenerationErrorState.ServerError(message = e.message)
                    current.copy(
                        isSearching = false,
                        generationErrorState = err,
                        errorMessage = AppStrings.get(current.appLanguage).generationErrorMessage(err, current.selectedProvider)
                    )
                }
            } finally {
                if (activeSearchJob == coroutineContext[Job]) {
                    activeSearchJob = null
                    inFlightSearchSignature = null
                }
            }
        }
    }

    fun onSelectHistoryItem(entity: WordHistoryEntity) {
        viewModelScope.launch {
            try {
                val isAdjektiv = com.example.util.HistoryFilterHelper.isAdjektivItem(entity)
                val isVerb = com.example.util.HistoryFilterHelper.isVerbItem(entity)
                val isNomenList = com.example.util.HistoryFilterHelper.isNomenListItem(entity)
                val isSentence = com.example.util.HistoryFilterHelper.isSentenceItem(entity)

                if (isAdjektiv) {
                    val cachedAdjektiv = withContext(Dispatchers.Default) {
                        com.example.data.model.AdjektivResult.fromJson(entity.rawJsonResult, fallbackWord = entity.word)
                    }
                    _uiState.update {
                        it.copy(
                            selectedGrammarType = GrammarType.ADJEKTIV,
                            currentGrammarResult = GrammarResult.Adjektiv(cachedAdjektiv),
                            currentResult = null,
                            currentManualTranslation = entity.manualTranslation,
                            searchQuery = entity.word,
                            errorMessage = null
                        )
                    }
                } else if (isVerb) {
                    val cachedVerb = withContext(Dispatchers.Default) {
                        VerbConjugationResult.fromJson(entity.rawJsonResult, fallbackWord = entity.word)
                    }
                    _uiState.update {
                        it.copy(
                            selectedGrammarType = GrammarType.VERB,
                            currentGrammarResult = GrammarResult.Verb(cachedVerb),
                            currentResult = null,
                            currentManualTranslation = entity.manualTranslation,
                            searchQuery = entity.word,
                            errorMessage = null
                        )
                    }
                } else if (isNomenList) {
                    val cachedResult = withContext(Dispatchers.Default) {
                        WordDeclensionResult.fromJson(entity.rawJsonResult, fallbackWord = entity.word)
                    }
                    _uiState.update {
                        it.copy(
                            selectedGrammarType = GrammarType.NOMEN_LIST,
                            currentResult = cachedResult,
                            currentGrammarResult = GrammarResult.NomenList(cachedResult),
                            currentManualTranslation = entity.manualTranslation,
                            searchQuery = entity.word,
                            errorMessage = null
                        )
                    }
                } else if (isSentence) {
                    val cachedResult = withContext(Dispatchers.Default) {
                        WordDeclensionResult.fromJson(entity.rawJsonResult, fallbackWord = entity.word)
                    }
                    _uiState.update {
                        it.copy(
                            selectedGrammarType = GrammarType.NOMEN,
                            currentResult = cachedResult,
                            currentGrammarResult = GrammarResult.Sentence(cachedResult),
                            currentManualTranslation = entity.manualTranslation,
                            searchQuery = entity.word,
                            errorMessage = null
                        )
                    }
                } else {
                    val cachedResult = withContext(Dispatchers.Default) {
                        WordDeclensionResult.fromJson(entity.rawJsonResult, fallbackWord = entity.word)
                    }
                    _uiState.update {
                        it.copy(
                            selectedGrammarType = GrammarType.NOMEN,
                            currentResult = cachedResult,
                            currentGrammarResult = GrammarResult.Noun(cachedResult),
                            currentManualTranslation = entity.manualTranslation,
                            searchQuery = entity.word,
                            errorMessage = null
                        )
                    }
                }
            } catch (e: Exception) {
                onSearch(entity.word)
            }
        }
    }

    fun onDeleteHistoryItem(id: Long) {
        viewModelScope.launch {
            try {
                repository.deleteHistoryItem(id)
                val (updatedAll, active) = withContext(ioDispatcher) {
                    notebookRepository.listAllNotebooks() to notebookRepository.getActiveNotebook()
                }
                _uiState.update {
                    it.copy(
                        allNotebooks = updatedAll,
                        activeNotebook = active
                    )
                }
                refreshBackupNotebooks()
            } catch (error: Exception) {
                _uiState.update { it.copy(errorMessage = error.localizedMessage) }
            }
        }
    }

    fun onClearHistory() {
        if (_uiState.value.activeNotebook == null) return
        viewModelScope.launch {
            try {
                repository.clearAllHistory()
                val (updatedAll, active) = withContext(ioDispatcher) {
                    notebookRepository.listAllNotebooks() to notebookRepository.getActiveNotebook()
                }
                _uiState.update {
                    it.copy(
                        allNotebooks = updatedAll,
                        activeNotebook = active
                    )
                }
                refreshBackupNotebooks()
            } catch (error: Exception) {
                _uiState.update { it.copy(errorMessage = error.localizedMessage) }
            }
        }
    }

    suspend fun syncExternalHistory() {
        repository.syncHistoryOnStartup()
    }

    fun getWordRepository(): WordRepository = repository

    fun onOpenApiKeyDialog() {
        cancelSettingsRequests()
        val provider = repository.getSelectedProvider()
        val currentModel = repository.getActiveModel(provider)
        val defaultModel = repository.getDefaultModel(provider)
        val geminiKey = repository.getUserEnteredGeminiKey()
        val openRouterKey = repository.getOpenRouterApiKey()
        val (remaining, total) = repository.getDailyUsage(provider, currentModel)
        val currentLanguage = themePreferences.getAppLanguage()

        val initialSync = if (provider == ModelProvider.GEMINI) {
            repository.inspectInitialGeminiCatalogState()
        } else {
            null
        }
        val models = initialSync?.models ?: repository.getAvailableModelsForProvider(provider)
        val initialStatus = initialSync?.catalogState?.let {
            AppStrings.get(currentLanguage).catalogStatusMessage(it, clock.nowMillis())
        }
        val isDefaultMissing = provider == ModelProvider.GEMINI &&
            repository.isDefaultModelMissingInCatalog(models, provider)

        _uiState.update {
            it.copy(
                isApiKeyDialogOpen = true,
                appLanguage = currentLanguage,
                selectedProvider = provider,
                apiKeyInput = geminiKey,
                geminiApiKeyInput = geminiKey,
                openRouterApiKeyInput = openRouterKey,
                otherApiKeyInput = openRouterKey,
                selectedModel = currentModel,
                defaultModel = defaultModel,
                isDefaultModelUnavailable = isDefaultMissing,
                availableModels = models,
                testKeyResult = null,
                isTestingKey = false,
                catalogUiState = initialSync?.catalogState,
                showSaveUnsavedKeyHint = false,
                refreshModelsStatus = initialStatus,
                remainingDailyRequests = remaining,
                totalDailyQuota = total
            )
        }

        onModelDropdownOpened()
    }

    fun onCloseApiKeyDialog() {
        cancelSettingsRequests()
        _uiState.update {
            it.copy(
                isApiKeyDialogOpen = false,
                exportOpenedFromSettings = false,
                testKeyResult = null,
                isTestingKey = false,
                refreshModelsStatus = null
            )
        }
    }

    fun onSelectProvider(provider: ModelProvider) {
        cancelSettingsRequests()
        repository.clearSessionModelOverride()
        repository.saveSelectedProvider(provider)
        val modelForProvider = repository.getActiveModel(provider)
        val defaultForProvider = repository.getDefaultModel(provider)
        val initialSync = if (provider == ModelProvider.GEMINI) {
            repository.inspectInitialGeminiCatalogState()
        } else {
            null
        }
        val models = initialSync?.models ?: repository.getAvailableModelsForProvider(provider)
        val (remaining, total) = repository.getDailyUsage(provider, modelForProvider)
        val isDefaultMissing = provider == ModelProvider.GEMINI &&
            repository.isDefaultModelMissingInCatalog(models, provider)

        _uiState.update { current ->
            val strings = AppStrings.get(current.appLanguage)
            current.copy(
                selectedProvider = provider,
                selectedModel = modelForProvider,
                defaultModel = defaultForProvider,
                isDefaultModelUnavailable = isDefaultMissing,
                availableModels = models,
                testKeyResult = null,
                errorMessage = null,
                generationErrorState = null,
                catalogUiState = initialSync?.catalogState,
                showSaveUnsavedKeyHint = false,
                refreshModelsStatus = initialSync?.catalogState?.let { strings.catalogStatusMessage(it, clock.nowMillis()) },
                remainingDailyRequests = remaining,
                totalDailyQuota = total,
                hasApiKey = repository.isApiKeyConfigured()
            )
        }

        if (provider == ModelProvider.OPENROUTER) {
            onRefreshOpenRouterModels()
        } else if (provider == ModelProvider.GEMINI) {
            requestGeminiModelRefresh(manual = false)
        }
    }

    fun onModelDropdownOpened() {
        if (_uiState.value.selectedProvider == ModelProvider.GEMINI) {
            requestGeminiModelRefresh(manual = false)
        } else onRefreshOpenRouterModels()
    }

    fun onSelectModel(modelId: String) {
        val provider = _uiState.value.selectedProvider
        repository.clearSessionModelOverride()
        repository.selectUserDefaultModel(modelId, provider)
        val (remaining, total) = repository.getDailyUsage(provider, modelId)
        _uiState.update {
            it.copy(
                selectedModel = modelId,
                defaultModel = modelId,
                isDefaultModelUnavailable = false,
                remainingDailyRequests = remaining,
                totalDailyQuota = total
            )
        }
    }

    fun onGeminiApiKeyInputChange(input: String) {
        cancelSettingsRequests()
        val trimmedInput = input.trim()
        val savedKey = repository.getUserEnteredGeminiKey().trim()
        val effectiveKey = trimmedInput.ifBlank { repository.getGeminiApiKey() }
        val activeFp = ApiKeyManager.computeKeyFingerprint(effectiveKey)

        _uiState.update { current ->
            val strings = AppStrings.get(current.appLanguage)
            val snapshot = apiKeyManager.getCachedGeminiModelsSnapshot(effectiveKey)
            val updatedCatalogState = if (current.selectedProvider == ModelProvider.GEMINI &&
                snapshot.validModels.isNotEmpty() &&
                activeFp.isNotBlank() &&
                snapshot.apiKeyFingerprint.isNotBlank() &&
                snapshot.apiKeyFingerprint != activeFp
            ) {
                CatalogUiState.CachedFallback(
                    reason = CatalogFallbackReason.KEY_CHANGED,
                    cachedAtMillis = snapshot.fetchedAtMillis,
                    isStale = snapshot.isStale,
                    keySource = if (trimmedInput.isNotBlank()) KeySource.USER else repository.getGeminiKeyWithSource().second
                )
            } else {
                current.catalogUiState
            }
            current.copy(
                apiKeyInput = input,
                geminiApiKeyInput = input,
                testKeyResult = null,
                showSaveUnsavedKeyHint = if (trimmedInput == savedKey) false else current.showSaveUnsavedKeyHint,
                catalogUiState = updatedCatalogState,
                refreshModelsStatus = updatedCatalogState?.let { strings.catalogStatusMessage(it, clock.nowMillis()) }
            )
        }
    }

    fun onOpenRouterApiKeyInputChange(input: String) {
        keyCheckJob?.cancel()
        _uiState.update {
            it.copy(
                isTestingKey = false,
                openRouterApiKeyInput = input,
                otherApiKeyInput = input,
                testKeyResult = null
            )
        }
    }

    fun onOtherApiKeyInputChange(input: String) {
        onOpenRouterApiKeyInputChange(input)
    }

    fun onApiKeyInputChange(input: String) {
        onGeminiApiKeyInputChange(input)
    }

    /**
     * Dynamically fetches OpenRouter models and updates the available list
     */
    fun onRefreshOpenRouterModels() {
        if (_uiState.value.selectedProvider != ModelProvider.OPENROUTER || routerRefreshJob?.isActive == true) return
        routerRefreshJob = viewModelScope.launch {
            _uiState.update { it.copy(isRefreshingModels = true) }
            try {
                val result = repository.refreshOpenRouterModels()
                _uiState.update { current ->
                    val strings = AppStrings.get(current.appLanguage)
                    val models = result.getOrNull()
                    if (models == null) {
                        val reason = result.exceptionOrNull()?.localizedMessage.orEmpty()
                        val label = when (current.appLanguage) {
                            "ar" -> "تعذّر تحديث قائمة OpenRouter"
                            "en" -> "OpenRouter list refresh failed"
                            else -> "OpenRouter-Liste konnte nicht aktualisiert werden"
                        }
                        current.copy(refreshModelsStatus = "$label • $reason")
                    } else {
                        val selected = models.firstOrNull { it.id == current.selectedModel }?.id ?: models.firstOrNull()?.id.orEmpty()
                        if (selected != current.selectedModel) repository.saveActiveWorkingModel(selected, ModelProvider.OPENROUTER)
                        current.copy(availableModels = models, selectedModel = selected,
                            refreshModelsStatus = strings.catalogStatusMessage(CatalogUiState.Fresh(models.size, clock.nowMillis())))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { current ->
                    current.copy(refreshModelsStatus = AppStrings.get(current.appLanguage)
                        .catalogStatusMessage(CatalogUiState.ServerError()))
                }
            } finally {
                if (kotlinx.coroutines.currentCoroutineContext()[Job]?.isActive == true)
                    _uiState.update { it.copy(isRefreshingModels = false) }
            }
        }
    }

    /**
     * Live Gemini model catalog discovery with:
     * - Single-flight deduplication per key fingerprint & cross-key cancellation
     * - Latest-wins sequence guard
     * - ConnectivityManager offline short-circuit (B5)
     * - 30s auto-refresh TTL & 10s -> 30s -> 60s exponential backoff (bypassed by manual Refresh)
     */
    fun requestGeminiModelRefresh(manual: Boolean) {
        val draftInput = _uiState.value.geminiApiKeyInput.trim()
        val effectiveKey = draftInput.ifEmpty { repository.getGeminiApiKey().trim() }
        val keyFp = ApiKeyManager.computeKeyFingerprint(effectiveKey)
        val now = clock.nowMillis()

        if (effectiveKey.isEmpty()) {
            geminiRefreshJob?.cancel()
            latestGeminiRefreshSeq++
            geminiRefreshInFlightKeyFp = null
            val initial = repository.inspectInitialGeminiCatalogState()
            _uiState.update { current ->
                val strings = AppStrings.get(current.appLanguage)
                current.copy(
                    isRefreshingModels = false,
                    availableModels = initial.models,
                    catalogUiState = initial.catalogState,
                    showSaveUnsavedKeyHint = false,
                    refreshModelsStatus = strings.catalogStatusMessage(initial.catalogState, now)
                )
            }
            return
        }

        val isNetworkOnline = repository.isNetworkAvailable()
        if (lastAutoFailureWasOffline && isNetworkOnline) {
            consecutiveAutoFailures = 0
            nextAutoRetryAtMillis = 0L
            lastAutoFailureWasOffline = false
        }

        val activeJob = geminiRefreshJob
        if (activeJob?.isActive == true) {
            if (geminiRefreshInFlightKeyFp == keyFp) {
                // Single-flight: share existing in-flight request for the same key (even on manual double-tap)
                return
            } else {
                // Cross-key exclusivity: cancel superseded request under previous key
                activeJob.cancel()
            }
        }

        if (!manual) {
            if (lastLiveRefreshAtMillis > 0L &&
                lastLiveRefreshKeyFp == keyFp &&
                (now - lastLiveRefreshAtMillis) < AUTO_REFRESH_TTL_MS &&
                _uiState.value.availableModels.isNotEmpty() &&
                _uiState.value.catalogUiState is CatalogUiState.Fresh
            ) {
                return
            }

            if (lastAutoFailureKeyFp == keyFp && consecutiveAutoFailures > 0 && now < nextAutoRetryAtMillis) {
                return
            }
        }

        val requestSeq = ++latestGeminiRefreshSeq
        geminiRefreshInFlightKeyFp = keyFp

        _uiState.update { current ->
            val strings = AppStrings.get(current.appLanguage)
            current.copy(
                isRefreshingModels = true,
                catalogUiState = CatalogUiState.Loading,
                refreshModelsStatus = strings.loadingModelsStatus
            )
        }

        geminiRefreshJob = viewModelScope.launch {
            try {
                val syncResult = repository.refreshGeminiModelsWithState(
                    apiKeyOverride = draftInput.ifEmpty { null },
                    onPartial = { models ->
                        withContext(Dispatchers.Main.immediate) {
                            if (requestSeq == latestGeminiRefreshSeq && models.isNotEmpty())
                                _uiState.update { it.copy(availableModels = models) }
                        }
                    }
                )
                if (requestSeq != latestGeminiRefreshSeq) return@launch

                val completionNow = clock.nowMillis()
                if (syncResult.isFromLiveServer && syncResult.catalogState is CatalogUiState.Fresh) {
                    lastLiveRefreshAtMillis = completionNow
                    lastLiveRefreshKeyFp = keyFp
                    consecutiveAutoFailures = 0
                    nextAutoRetryAtMillis = 0L
                    lastAutoFailureKeyFp = ""
                    lastAutoFailureWasOffline = false
                } else if (!syncResult.isFromLiveServer && !manual) {
                    val failureIdx = consecutiveAutoFailures.coerceAtMost(AUTO_BACKOFF_SCHEDULE_MS.lastIndex)
                    val backoffMs = AUTO_BACKOFF_SCHEDULE_MS[failureIdx]
                    consecutiveAutoFailures++
                    lastAutoFailureKeyFp = keyFp
                    nextAutoRetryAtMillis = completionNow + backoffMs
                    lastAutoFailureWasOffline = syncResult.catalogState is CatalogUiState.Offline ||
                        (syncResult.catalogState as? CatalogUiState.CachedFallback)?.reason == CatalogFallbackReason.OFFLINE
                }

                _uiState.update { current ->
                    val nextModel = syncResult.repairedSelectedModel ?: current.selectedModel
                    val nextDefault = repository.getDefaultModel(ModelProvider.GEMINI).ifBlank { current.defaultModel }
                    val defaultMissing = repository.isDefaultModelMissingInCatalog(syncResult.models, ModelProvider.GEMINI)
                    val (remaining, total) = repository.getDailyUsage(ModelProvider.GEMINI, nextModel)
                    val strings = AppStrings.get(current.appLanguage)
                    current.copy(
                        isRefreshingModels = false,
                        availableModels = syncResult.models,
                        selectedModel = nextModel,
                        defaultModel = nextDefault,
                        isDefaultModelUnavailable = defaultMissing,
                        catalogUiState = syncResult.catalogState,
                        showSaveUnsavedKeyHint = syncResult.showSaveKeyHint,
                        refreshModelsStatus = strings.catalogStatusMessage(syncResult.catalogState, completionNow),
                        remainingDailyRequests = remaining,
                        totalDailyQuota = total
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (requestSeq == latestGeminiRefreshSeq) {
                    val state = CatalogUiState.ServerError()
                    _uiState.update { current ->
                        current.copy(catalogUiState = state, refreshModelsStatus =
                            AppStrings.get(current.appLanguage).catalogStatusMessage(state))
                    }
                }
            } finally {
                if (requestSeq == latestGeminiRefreshSeq) {
                    geminiRefreshInFlightKeyFp = null
                    _uiState.update { it.copy(isRefreshingModels = false) }
                }
            }
        }
    }

    /**
     * Manual Gemini catalog refresh triggered from inside the model dropdown.
     * Bypasses auto TTL and backoff while preserving single-flight concurrency.
     */
    fun onRefreshGeminiModels() {
        requestGeminiModelRefresh(manual = true)
    }

    fun onDismissFailoverNotice() {
        _uiState.update { it.copy(failoverNotice = null) }
    }

    fun onDismissGenerationError() {
        _uiState.update { it.copy(generationErrorState = null, errorMessage = null) }
    }

    fun onRetryLastSearch() {
        val lastQuery = _uiState.value.searchQuery
        _uiState.update { it.copy(generationErrorState = null, errorMessage = null) }
        if (lastQuery.isNotBlank()) {
            onSearch(lastQuery)
        }
    }

    /**
     * Tests the API key of the selected provider with an actual network ping
     */
    fun onTestApiKey() {
        val provider = _uiState.value.selectedProvider
        val keyToTest = when (provider) {
            ModelProvider.GEMINI -> _uiState.value.geminiApiKeyInput.trim().ifEmpty { repository.getGeminiApiKey() }
            ModelProvider.OPENROUTER -> _uiState.value.openRouterApiKeyInput.trim().ifEmpty { repository.getOpenRouterApiKey() }
        }

        if (keyToTest.isEmpty()) {
            _uiState.update {
                it.copy(
                    testKeyResult = Pair(false, AppStrings.get(it.appLanguage).apiKeyRequiredTitle(provider))
                )
            }
            return
        }

        keyCheckJob?.cancel()
        keyCheckJob = viewModelScope.launch {
            _uiState.update { it.copy(isTestingKey = true, testKeyResult = null) }
            try {
                val result = repository.testApiKey(provider, keyToTest, _uiState.value.selectedModel)
                val strings = AppStrings.get(_uiState.value.appLanguage)
                val message = result.fold(
                    onSuccess = { strings.testKeySuccess + " • " + provider.displayName },
                    onFailure = { strings.testKeyFailure + " • " + (it.localizedMessage ?: "Network error") }
                )
                _uiState.update { it.copy(testKeyResult = result.isSuccess to message) }
                if (result.isSuccess) {
                    if (provider == ModelProvider.GEMINI) requestGeminiModelRefresh(manual = true)
                    else onRefreshOpenRouterModels()
                }
            } finally {
                if (kotlinx.coroutines.currentCoroutineContext()[Job]?.isActive == true)
                    _uiState.update { it.copy(isTestingKey = false) }
            }
        }
    }

    fun onSaveApiKey() {
        cancelSettingsRequests()
        val geminiKey = _uiState.value.geminiApiKeyInput.trim()
        val openRouterKey = _uiState.value.openRouterApiKeyInput.trim()
        val providerNow = _uiState.value.selectedProvider
        val selectedModelNow = _uiState.value.selectedModel
        val defaultModelNow = _uiState.value.defaultModel.ifBlank { selectedModelNow }
        repository.clearSessionModelOverride()

        if (geminiKey.isNotEmpty()) {
            repository.saveGeminiApiKey(geminiKey)
        } else {
            repository.clearGeminiApiKey()
        }

        if (openRouterKey.isNotEmpty()) {
            repository.saveOpenRouterApiKey(openRouterKey)
        } else {
            repository.clearOpenRouterApiKey()
        }

        if (defaultModelNow.isNotBlank() && !defaultModelNow.equals(repository.getDefaultModel(providerNow), ignoreCase = true)) {
            repository.selectUserDefaultModel(defaultModelNow, providerNow)
        }
        if (selectedModelNow.isNotBlank() && !selectedModelNow.equals(defaultModelNow, ignoreCase = true)) {
            repository.saveActiveWorkingModel(selectedModelNow, providerNow)
        }

        val isConfigured = repository.isApiKeyConfigured()
        _uiState.update {
            it.copy(
                hasApiKey = isConfigured,
                isApiKeyDialogOpen = false,
                showSaveUnsavedKeyHint = false,
                errorMessage = if (isConfigured) null else it.errorMessage,
                generationErrorState = if (isConfigured && it.generationErrorState is GenerationErrorState.MissingKey) null else it.generationErrorState
            )
        }

        val currentSettings = _uiState.value.activeNotebook?.settings
        if (currentSettings != null) {
            saveActiveNotebookSettings(
                currentSettings.copy(
                    customApiKey = geminiKey,
                    openRouterApiKey = openRouterKey,
                    selectedProvider = providerNow.name,
                    selectedModel = defaultModelNow
                )
            )
        }

        if (repository.getSelectedProvider() == ModelProvider.GEMINI && repository.getGeminiApiKey().isNotBlank()) {
            requestGeminiModelRefresh(manual = false)
        }
    }

    fun onClearApiKey() {
        cancelSettingsRequests()
        repository.clearSessionModelOverride()
        val provider = _uiState.value.selectedProvider
        when (provider) {
            ModelProvider.GEMINI -> {
                repository.clearGeminiApiKey()
                val postClearState = repository.inspectInitialGeminiCatalogState()
                _uiState.update { current ->
                    val strings = AppStrings.get(current.appLanguage)
                    current.copy(
                        geminiApiKeyInput = "",
                        apiKeyInput = "",
                        showSaveUnsavedKeyHint = false,
                        availableModels = postClearState.models,
                        catalogUiState = postClearState.catalogState,
                        refreshModelsStatus = strings.catalogStatusMessage(postClearState.catalogState, clock.nowMillis())
                    )
                }
            }
            ModelProvider.OPENROUTER -> {
                repository.clearOpenRouterApiKey()
                _uiState.update {
                    it.copy(
                        openRouterApiKeyInput = "",
                        otherApiKeyInput = ""
                    )
                }
            }
        }
        _uiState.update {
            it.copy(
                hasApiKey = repository.isApiKeyConfigured(),
                testKeyResult = null
            )
        }
    }

    fun onSelectTab(tabIndex: Int) {
        _uiState.update { it.copy(selectedNumberTab = tabIndex) }
    }

    fun onSelectHistoryFilter(filterIndex: Int) {
        _uiState.update { it.copy(selectedHistoryFilter = filterIndex) }
    }

    fun onUpdateHistorySort(filterIndex: Int, sortOption: HistorySortOption) {
        _uiState.update { current ->
            val currentMap = current.historySortOptions.toMutableMap()
            currentMap[filterIndex] = sortOption
            current.copy(historySortOptions = currentMap)
        }
    }

    fun onOpenExportDialog(fromSettings: Boolean = false) {
        _uiState.update {
            it.copy(
                isExportDialogOpen = true,
                exportOpenedFromSettings = fromSettings
            )
        }
    }

    fun onCloseExportDialog() {
        _uiState.update { current ->
            val fromSettings = current.exportOpenedFromSettings
            current.copy(
                isExportDialogOpen = false,
                exportOpenedFromSettings = false,
                isApiKeyDialogOpen = fromSettings || current.isApiKeyDialogOpen
            )
        }
    }

    fun onDismissExportDialog() {
        onCloseExportDialog()
    }

    fun onOpenGrammarTables() {
        _uiState.update { it.copy(isGrammarTablesOpen = true) }
    }

    fun onCloseGrammarTables() {
        _uiState.update {
            it.copy(
                isGrammarTablesOpen = false,
                grammarVerbResult = null,
                isGrammarVerbLoading = false,
                grammarVerbError = null
            )
        }
    }

    fun searchGrammarVerb(verb: String) {
        val trimmed = verb.trim().lowercase()
        if (trimmed.isBlank()) {
            clearGrammarVerb()
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isGrammarVerbLoading = true,
                grammarVerbError = null
            )

            // First check built-in dictionary for instant offline response
            val localMatch = com.example.data.VerbFallbackDictionary.lookup(trimmed)
            if (localMatch != null && !repository.isApiKeyConfigured()) {
                _uiState.value = _uiState.value.copy(
                    grammarVerbResult = localMatch,
                    isGrammarVerbLoading = false,
                    grammarVerbError = null
                )
                return@launch
            }

            try {
                val transLang = _uiState.value.appLanguage.ifBlank { "en" }
                val result = repository.searchVerb(trimmed, transLang)
                _uiState.value = _uiState.value.copy(
                    grammarVerbResult = result,
                    isGrammarVerbLoading = false,
                    grammarVerbError = null
                )
            } catch (e: Exception) {
                // If API failed or quota reached, fallback to local dictionary if available
                if (localMatch != null) {
                    _uiState.value = _uiState.value.copy(
                        grammarVerbResult = localMatch,
                        isGrammarVerbLoading = false,
                        grammarVerbError = null
                    )
                } else {
                    _uiState.value = _uiState.value.copy(
                        grammarVerbResult = null,
                        isGrammarVerbLoading = false,
                        grammarVerbError = e.message ?: "Verb '$verb' konnte nicht geladen werden."
                    )
                }
            }
        }
    }

    fun clearGrammarVerb() {
        _uiState.value = _uiState.value.copy(
            grammarVerbResult = null,
            isGrammarVerbLoading = false,
            grammarVerbError = null
        )
    }

    /**
     * Handles the Back action in accordance with the application's strict back-stack rules:
     * 1. If Grammar Tables Sheet is open:
     *    - Closes Grammar Tables.
     * 2. If Print/Export dialog is open:
     *    - Closes Export dialog. If opened from Settings, returns to Settings. Otherwise returns to previous view.
     * 3. If Settings (ApiKeyDialog) is open:
     *    - Closes Settings dialog and returns to the previous screen (Word Detail View or Main Screen).
     * 4. If Word Detail View is active (currentGrammarResult != null || currentResult != null):
     *    - Clears the active word result and returns to the Main Screen.
     * 5. If a History sub-tab is active (selectedHistoryFilter != 0, e.g. Nomen or Verben filter):
     *    - Returns to the base "Alle" (all history) tab on the Main Screen.
     * 6. If on the Main Screen (root of the app, no sub-screens or dialogs active):
     *    - Returns false so the caller can move the task to the back (exit immediately to home screen).
     *
     * Returns true if the back event was consumed/handled within the app.
     */
    fun confirmFirstNotebookFromSearch(rawName: String) {
        val state = _uiState.value
        if (state.isSavingFirstNotebook) return
        val strings = AppStrings.get(state.appLanguage)
        val trimmed = rawName.trim()
        if (trimmed.isBlank()) {
            _uiState.update { it.copy(firstSearchNameError = strings.firstSearchNotebookNameEmptyError) }
            return
        }
        if (notebookRepository.isReservedPlaceholderName(trimmed)) {
            _uiState.update { it.copy(firstSearchNameError = strings.reservedDekloPlaceholderError) }
            return
        }
        val held = state.pendingFirstSearchResult ?: run {
            _uiState.update { it.copy(showFirstSearchNameDialog = false, firstSearchNameError = null) }
            return
        }

        _uiState.update { it.copy(isSavingFirstNotebook = true, firstSearchNameError = null) }

        viewModelScope.launch(ioDispatcher) {
            var createdNotebookId: String? = null
            try {
                val baseSettings = NotebookSettings(
                    themeColorId = state.selectedTheme.id,
                    themeMode = state.themeMode,
                    appLanguage = state.appLanguage,
                    translationLanguage = state.translationLanguage,
                    ttsSpeed = ttsSpeedRate.value,
                    selectedProvider = state.selectedProvider.name,
                    selectedModel = state.defaultModel.ifBlank { state.selectedModel },
                    customApiKey = repository.getUserEnteredGeminiKey(),
                    openRouterApiKey = repository.getOpenRouterApiKey()
                )
                val created = notebookRepository.createNotebook(
                    name = trimmed,
                    initialThemeColorId = state.selectedTheme.id,
                    themeMode = state.themeMode,
                    baseSettings = baseSettings,
                    writeInitialBackup = false
                )
                createdNotebookId = created.id

                val saved = repository.persistHeldSearchResult(
                    query = held.query,
                    outcome = held.outcome,
                    translationLang = state.translationLanguage,
                    manualTranslation = held.manualTranslation
                )
                check(saved) { strings.firstSearchNotebookSaveFailed }

                notebookBackupManager.backupSingleNotebookNow(created.id)
                activateNotebookInternal(created.id, closeCreateDialog = false, keepCurrentResult = true)
                _uiState.update {
                    it.copy(
                        pendingFirstSearchResult = null,
                        showFirstSearchNameDialog = false,
                        firstSearchNameError = null,
                        isSavingFirstNotebook = false
                    )
                }
            } catch (e: Throwable) {
                createdNotebookId?.let { createdId ->
                    runCatching { notebookRepository.rollbackAbortedCreatedNotebook(createdId) }
                }
                val msg = e.localizedMessage?.takeIf { it.isNotBlank() } ?: strings.firstSearchNotebookSaveFailed
                _uiState.update {
                    it.copy(
                        isSavingFirstNotebook = false,
                        firstSearchNameError = msg
                    )
                }
            }
        }
    }

    fun cancelFirstNotebookFromSearch() {
        if (_uiState.value.isSavingFirstNotebook) return
        _uiState.update {
            it.copy(
                pendingFirstSearchResult = null,
                showFirstSearchNameDialog = false,
                firstSearchNameError = null,
                isSavingFirstNotebook = false,
                currentResult = null,
                currentGrammarResult = null,
                currentManualTranslation = "",
                errorMessage = null
            )
        }
    }

    fun handleBackPress(): Boolean {
        val state = _uiState.value
        return when {
            state.showFirstSearchNameDialog -> {
                cancelFirstNotebookFromSearch()
                true
            }
            state.isGrammarTablesOpen -> {
                onCloseGrammarTables()
                true
            }
            state.isCreateNotebookDialogOpen -> {
                closeCreateNotebookDialog()
                true
            }
            state.isManageNotebooksDialogOpen -> {
                closeManageNotebooksDialog()
                true
            }
            state.isExportDialogOpen -> {
                onCloseExportDialog()
                true
            }
            state.isColorWindowOpen -> {
                onCloseColorWindow()
                true
            }
            state.isApiKeyDialogOpen -> {
                onCloseApiKeyDialog()
                true
            }
            state.currentGrammarResult != null || state.currentResult != null -> {
                onClearResult()
                true
            }
            state.selectedHistoryFilter != 0 -> {
                onSelectHistoryFilter(0)
                true
            }
            else -> {
                false
            }
        }
    }

    private fun combineTranslations(aiTranslation: String, manualTranslation: String): String {
        val cleanAi = aiTranslation.trim()
        val items = com.example.util.parseManualTranslations(manualTranslation)
        if (items.isEmpty()) return cleanAi
        val manualBlock = if (items.size == 1) {
            "Alt.: ${items[0]}"
        } else {
            "Alt.: " + items.joinToString("\n      ")
        }
        return if (cleanAi.isNotBlank()) {
            "$cleanAi\n$manualBlock"
        } else {
            manualBlock
        }
    }

    /**
     * Retrieves all history items deduplicated by base word, ordered chronologically
     * by the earliest search timestamp (oldest first).
     */
    fun getHistoryForExport(): List<WordDeclensionResult> {
        val history = historyList.value
        if (history.isEmpty()) {
            return _uiState.value.currentResult?.let { listOf(it) } ?: emptyList()
        }

        val grouped = history.groupBy { it.word.trim().lowercase(java.util.Locale.GERMAN) }
        val earliestEntries = grouped.values.mapNotNull { list ->
            list.minByOrNull { it.timestamp }
        }.sortedBy { it.timestamp }

        val results = earliestEntries.mapNotNull { entity ->
            try {
                val parsed = WordDeclensionResult.fromJson(entity.rawJsonResult, fallbackWord = entity.word)
                val aiTranslation = entity.meaningEnglish.ifBlank { parsed.meaningEnglish }
                val translation = combineTranslations(aiTranslation, entity.manualTranslation)
                parsed.copy(meaningEnglish = translation)
            } catch (e: Exception) {
                null
            }
        }

        val current = _uiState.value.currentResult
        if (current != null && results.none { it.word.equals(current.word, ignoreCase = true) }) {
            return results + current
        }

        return results
    }

    fun getHistoryAsDeclensionResults(): List<WordDeclensionResult> {
        return getHistoryForExport()
    }

    data class UnifiedExportData(
        val nouns: List<WordDeclensionResult>,
        val verbs: List<VerbConjugationResult>,
        val adjectives: List<com.example.data.model.AdjektivResult>
    )

    /**
     * Retrieves deduplicated lists of Nouns, Verbs, and Adjectives for unified export (PDF / Excel).
     */
    fun getUnifiedHistoryForExport(): UnifiedExportData {
        val history = notebookRepository.loadActiveHistory().sortedBy { it.timestamp }
        val nouns = mutableListOf<WordDeclensionResult>()
        val verbs = mutableListOf<VerbConjugationResult>()
        val adjectives = mutableListOf<com.example.data.model.AdjektivResult>()

        val seenNouns = mutableSetOf<String>()
        val seenVerbs = mutableSetOf<String>()
        val seenAdjectives = mutableSetOf<String>()

        history.forEach { entity ->
            val isAdjektiv = entity.type.equals("Adjektiv", ignoreCase = true) ||
                    entity.gender.equals("Adjektiv", ignoreCase = true)
            val isVerb = entity.type.equals("Verb", ignoreCase = true)
            val key = entity.word.trim().lowercase(java.util.Locale.GERMAN)
            if (isAdjektiv) {
                if (seenAdjectives.add(key)) {
                    try {
                        val parsed = com.example.data.model.AdjektivResult.fromJson(entity.rawJsonResult, fallbackWord = entity.word)
                        val translation = combineTranslations(parsed.meaningEnglish, entity.manualTranslation)
                        adjectives.add(parsed.copy(meaningEnglish = translation))
                    } catch (_: Exception) {}
                }
            } else if (isVerb) {
                if (seenVerbs.add(key)) {
                    try {
                        val parsed = VerbConjugationResult.fromJson(entity.rawJsonResult, fallbackWord = entity.word)
                        val translation = combineTranslations(parsed.meaningEnglish, entity.manualTranslation)
                        verbs.add(parsed.copy(meaningEnglish = translation))
                    } catch (_: Exception) {}
                }
            } else {
                if (seenNouns.add(key)) {
                    try {
                        val parsed = WordDeclensionResult.fromJson(entity.rawJsonResult, fallbackWord = entity.word)
                        val isWordsItem = entity.type.equals("Wörter", ignoreCase = true) ||
                                entity.type.equals("NomenList", ignoreCase = true) ||
                                entity.type.equals("Nomen (Liste)", ignoreCase = true) ||
                                entity.gender.equals("Wort", ignoreCase = true) ||
                                entity.gender.equals("Wörter", ignoreCase = true) ||
                                entity.gender.equals("Woerter", ignoreCase = true) ||
                                parsed.gender.equals("Wort", ignoreCase = true) ||
                                parsed.gender.equals("Wörter", ignoreCase = true) ||
                                parsed.gender.equals("Woerter", ignoreCase = true) ||
                                parsed.rawJson.contains("\"Wörter\"") ||
                                parsed.rawJson.contains("\"NomenList\"")

                        val effectiveGender = if (isWordsItem) {
                            if (com.example.data.model.isMultipleWordsInput(entity.word)) "Wörter" else "Wort"
                        } else if (entity.type.equals("Satz", ignoreCase = true) ||
                            entity.type.equals("Sentence", ignoreCase = true) ||
                            entity.gender.equals("Satz", ignoreCase = true) ||
                            entity.gender == "–" ||
                            parsed.gender.equals("Satz", ignoreCase = true) ||
                            parsed.gender == "–"
                        ) {
                            "Satz"
                        } else {
                            entity.gender.ifBlank { parsed.gender }
                        }

                        val aiTranslation = entity.meaningEnglish.ifBlank { parsed.meaningEnglish }
                        val translation = combineTranslations(aiTranslation, entity.manualTranslation)
                        nouns.add(
                            parsed.copy(
                                gender = effectiveGender,
                                meaningEnglish = translation
                            )
                        )
                    } catch (_: Exception) {}
                }
            }
        }

        // Also include currently displayed result if not in list
        when (val curr = _uiState.value.currentGrammarResult) {
            is GrammarResult.Noun -> {
                val k = curr.declension.word.trim().lowercase(java.util.Locale.GERMAN)
                if (seenNouns.add(k)) {
                    val currentTrans = combineTranslations(curr.declension.meaningEnglish, _uiState.value.currentManualTranslation)
                    nouns.add(curr.declension.copy(meaningEnglish = currentTrans))
                }
            }
            is GrammarResult.Sentence -> {
                val k = curr.declension.word.trim().lowercase(java.util.Locale.GERMAN)
                if (seenNouns.add(k)) {
                    val currentTrans = combineTranslations(curr.declension.meaningEnglish, _uiState.value.currentManualTranslation)
                    nouns.add(curr.declension.copy(meaningEnglish = currentTrans))
                }
            }
            is GrammarResult.NomenList -> {
                val k = curr.declension.word.trim().lowercase(java.util.Locale.GERMAN)
                if (seenNouns.add(k)) {
                    val g = if (com.example.data.model.isMultipleWordsInput(curr.declension.word)) "Wörter" else "Wort"
                    val currentTrans = combineTranslations(curr.declension.meaningEnglish, _uiState.value.currentManualTranslation)
                    nouns.add(curr.declension.copy(gender = g, meaningEnglish = currentTrans))
                }
            }
            is GrammarResult.Verb -> {
                val k = curr.conjugation.infinitiv.trim().lowercase(java.util.Locale.GERMAN)
                if (seenVerbs.add(k)) {
                    val currentTrans = combineTranslations(curr.conjugation.meaningEnglish, _uiState.value.currentManualTranslation)
                    verbs.add(curr.conjugation.copy(meaningEnglish = currentTrans))
                }
            }
            is GrammarResult.Adjektiv -> {
                val k = curr.result.word.trim().lowercase(java.util.Locale.GERMAN)
                if (seenAdjectives.add(k)) {
                    val currentTrans = combineTranslations(curr.result.meaningEnglish, _uiState.value.currentManualTranslation)
                    adjectives.add(curr.result.copy(meaningEnglish = currentTrans))
                }
            }
            null -> {
                _uiState.value.currentResult?.let { res ->
                    val k = res.word.trim().lowercase(java.util.Locale.GERMAN)
                    if (seenNouns.add(k)) {
                        val isWordsItem = _uiState.value.selectedGrammarType == GrammarType.NOMEN_LIST ||
                                res.gender.equals("Wort", ignoreCase = true) ||
                                res.gender.equals("Wörter", ignoreCase = true) ||
                                res.rawJson.contains("\"Wörter\"") ||
                                res.rawJson.contains("\"NomenList\"")
                        val g = if (isWordsItem) {
                            if (com.example.data.model.isMultipleWordsInput(res.word)) "Wörter" else "Wort"
                        } else {
                            res.gender
                        }
                        val currentTrans = combineTranslations(res.meaningEnglish, _uiState.value.currentManualTranslation)
                        nouns.add(res.copy(gender = g, meaningEnglish = currentTrans))
                    }
                }
            }
        }

        return UnifiedExportData(nouns, verbs, adjectives)
    }

    fun onClearResult() {
        _uiState.update {
            it.copy(
                currentResult = null,
                currentGrammarResult = null,
                currentManualTranslation = "",
                searchQuery = "",
                errorMessage = null
            )
        }
    }

    private suspend fun findExistingManualTranslation(word: String, type: String? = null): String {
        return withContext(Dispatchers.IO) {
            val fromRoom = if (!type.isNullOrBlank()) {
                database.wordHistoryDao().findByWordAndType(word, type)?.manualTranslation
            } else null
            if (!fromRoom.isNullOrBlank()) return@withContext fromRoom

            val fromRoomByWord = database.wordHistoryDao().findByWord(word)?.manualTranslation
            if (!fromRoomByWord.isNullOrBlank()) return@withContext fromRoomByWord

            val fromNotebook = notebookRepository.loadActiveHistory()
                .find { it.word.equals(word, ignoreCase = true) && (type == null || it.type.equals(type, ignoreCase = true)) }
                ?.manualTranslation
            if (!fromNotebook.isNullOrBlank()) return@withContext fromNotebook

            val fromExternal = externalStorage.loadHistory()
                .find { it.word.equals(word, ignoreCase = true) && (type == null || it.type.equals(type, ignoreCase = true)) }
                ?.manualTranslation
            fromExternal.orEmpty()
        }
    }

    fun saveManualTranslation(manualTranslation: String, targetType: String? = null, targetWord: String? = null) {
        val currResult = _uiState.value.currentGrammarResult
        val (word, type) = if (!targetWord.isNullOrBlank() && !targetType.isNullOrBlank()) {
            Pair(targetWord, targetType)
        } else {
            when (currResult) {
                is GrammarResult.Noun -> Pair(currResult.declension.word, GrammarType.NOMEN.displayName)
                is GrammarResult.Verb -> Pair(currResult.conjugation.word, GrammarType.VERB.displayName)
                is GrammarResult.Adjektiv -> Pair(currResult.result.word, GrammarType.ADJEKTIV.displayName)
                is GrammarResult.Sentence -> Pair(currResult.declension.word, GrammarType.SENTENCE.displayName)
                is GrammarResult.NomenList -> Pair(currResult.declension.word, GrammarType.NOMEN_LIST.displayName)
                null -> Pair(_uiState.value.currentResult?.word ?: return, _uiState.value.selectedGrammarType.displayName)
            }
        }

        val clean = manualTranslation.trim()
        val displayedEntry = currResult?.takeIf { it.word.equals(word, ignoreCase = true) && it.type.displayName == type }
        val currentState = _uiState.value
        if (currentState.activeNotebook == null && currentState.pendingFirstSearchResult != null) {
            _uiState.update { state ->
                state.copy(
                    currentManualTranslation = clean,
                    pendingFirstSearchResult = state.pendingFirstSearchResult?.copy(manualTranslation = clean)
                )
            }
            return
        }

        if (targetWord == null || displayedEntry != null) {
            _uiState.value = _uiState.value.copy(currentManualTranslation = clean)
        }
        viewModelScope.launch {
            repository.updateManualTranslation(word, clean, type, displayedEntry)
            val (updatedAll, active) = withContext(ioDispatcher) {
                notebookRepository.listAllNotebooks() to notebookRepository.getActiveNotebook()
            }
            _uiState.update {
                it.copy(
                    allNotebooks = updatedAll,
                    activeNotebook = active
                )
            }
            refreshBackupNotebooks()
        }
    }

    fun setGrammarResultForTest(result: GrammarResult?) {
        _uiState.value = _uiState.value.copy(
            currentGrammarResult = result,
            currentResult = (result as? GrammarResult.Noun)?.declension
        )
    }

    fun onDismissError() {
        _uiState.value = _uiState.value.copy(errorMessage = null)
    }

    /**
     * Pronounces the given phrase or word in [languageCode] ("de", "en", or "ar") using TextToSpeech.
     * Ensures only the specific [speakerId] icon is active, preventing any
     * other icons with identical or similar words/verbs from triggering or animating.
     * Toggles play/stop if the exact same [speakerId] is already speaking.
     */
    fun speakText(text: String, speakerId: String? = null, languageCode: String = "de") {
        val clean = text.trim()
        if (clean.isBlank()) return
        val targetId = speakerId ?: clean
        val currentId = ttsManager.currentlySpokenId.value
        if (ttsManager.isSpeaking.value && currentId == targetId) {
            ttsManager.stop()
        } else {
            ttsManager.speak(clean, targetId, languageCode)
        }
    }

    fun speakGerman(text: String, speakerId: String? = null) {
        speakText(text, speakerId, "de")
    }

    fun stopSpeaking() {
        ttsManager.stop()
    }

    fun onSelectHistoryFolder(uri: android.net.Uri) {
        viewModelScope.launch {
            repository.onFolderSelected(uri)
            val newName = repository.getHistoryFolderName()
            _uiState.value = _uiState.value.copy(
                selectedHistoryFolderName = newName,
                importStatusMessage = "Speicherort festgelegt: $newName"
            )
        }
    }

    fun setReplaceHistoryOnImport(replace: Boolean) {
        _uiState.value = _uiState.value.copy(replaceHistoryOnImport = replace)
    }

    fun onImportHistoryFile(fileUri: android.net.Uri) {
        viewModelScope.launch {
            val replace = _uiState.value.replaceHistoryOnImport
            val count = repository.importHistoryFromFile(fileUri, replace)
            val modeText = if (replace) "Ersetzt" else "Zusammengeführt"
            val message = if (count > 0) {
                "$count Einträge erfolgreich importiert ($modeText)"
            } else {
                "Keine gültigen Einträge in der Datei gefunden"
            }
            _uiState.value = _uiState.value.copy(importStatusMessage = message)
        }
    }

    fun clearImportStatusMessage() {
        _uiState.value = _uiState.value.copy(importStatusMessage = null)
    }

    // ==============================================================
    // Notebooks (Notizbücher) Management
    // ==============================================================

    private suspend fun resetToEmptyPlaceholderState() {
        repository.clearSessionModelOverride()
        repository.reloadRoomWithItems(emptyList())
        repository.clearAllSearchQueries()
        val readableAll = notebookRepository.readAllPrimaryNotebooksOrNull()
        val updatedAll = readableAll ?: emptyList()
        val loadState = if (readableAll == null) {
            PrimaryNotebooksLoadState.UNAVAILABLE
        } else {
            PrimaryNotebooksLoadState.LOADED
        }
        val backupSnapshot = runCatching { notebookBackupManager.scanBackupSnapshot() }
            .getOrDefault(com.example.data.notebook.BackupScanSnapshot())
        val permState = runCatching { notebookBackupManager.getDeletionPermissionState() }
            .getOrDefault(DeletionPermissionState())

        _uiState.update { current ->
            current.copy(
                allNotebooks = updatedAll,
                activeNotebook = null,
                selectedTheme = AppThemePackage.NAT_FERN,
                primaryNotebooksLoadState = loadState,
                primaryStorageUnavailableReason = if (loadState == PrimaryNotebooksLoadState.UNAVAILABLE) {
                    notebookRepository.getRootDirectoryReadOnly().absolutePath
                } else null,
                backupNotebooks = backupSnapshot.allEntries,
                externalFolderScans = backupSnapshot.externalFolderScans,
                deletionPermissionState = permState,
                isLoadingBackupNotebooks = false,
                pendingFirstSearchResult = null,
                showFirstSearchNameDialog = false,
                firstSearchNameError = null,
                currentResult = null,
                currentGrammarResult = null,
                currentManualTranslation = "",
                searchQuery = "",
                selectedHistoryFolderName = "Standard (${NotebookRepository.PLACEHOLDER_NOTEBOOK_NAME})"
            )
        }
    }

    private suspend fun activateNotebookInternal(
        notebookId: String,
        closeCreateDialog: Boolean = false,
        keepCurrentResult: Boolean = false
    ) {
        repository.clearSessionModelOverride()
        val historyItems = notebookRepository.loadNotebookHistory(notebookId)
        notebookRepository.setActiveNotebookId(notebookId)
        val updatedAll = notebookRepository.listAllNotebooks()
        val newActive = notebookRepository.getActiveNotebook()
        if (newActive == null) {
            resetToEmptyPlaceholderState()
            return
        }
        val settings = newActive.settings

        // Hydrate Room with the selected notebook's history
        repository.reloadRoomWithItems(historyItems)

        // Update TTS speed rate
        ttsManager.setSpeedRate(settings.ttsSpeed)
        themePreferences.saveTtsSpeed(settings.ttsSpeed)

        // Update theme
        val theme = AppThemePackage.fromId(settings.themeColorId)
        themePreferences.saveSelectedTheme(theme)
        themePreferences.saveThemeMode(settings.themeMode)
        val globalLanguage = themePreferences.getAppLanguage()
        val effectiveLanguage = if (globalLanguage.isNotBlank()) globalLanguage else settings.appLanguage.ifBlank { "de" }
        themePreferences.saveAppLanguage(effectiveLanguage)
        val globalTranslationLanguage = themePreferences.getTranslationLanguage()
        val effectiveTranslationLanguage = if (globalTranslationLanguage.isNotBlank()) globalTranslationLanguage else settings.translationLanguage.ifBlank { "en" }
        themePreferences.saveTranslationLanguage(effectiveTranslationLanguage)

        // Sync provider & API key state to repository
        val provider = ModelProvider.fromId(settings.selectedProvider)
        repository.saveSelectedProvider(provider)
        if (settings.customApiKey.isNotBlank()) {
            repository.saveGeminiApiKey(settings.customApiKey)
        }
        if (settings.openRouterApiKey.isNotBlank()) {
            repository.saveOpenRouterApiKey(settings.openRouterApiKey)
        }
        val effectiveGeminiKey = settings.customApiKey.ifBlank { repository.getUserEnteredGeminiKey() }
        val effectiveOpenRouterKey = settings.openRouterApiKey.ifBlank { repository.getOpenRouterApiKey() }
        val effectiveModel = settings.selectedModel.ifBlank { repository.getActiveModel(provider) }
        val effectiveDefaultModel = repository.getDefaultModel(provider).ifBlank { effectiveModel }
        val modelsForProvider = repository.getAvailableModelsForProvider(provider)
        val isDefaultMissing = provider == ModelProvider.GEMINI &&
            repository.isDefaultModelMissingInCatalog(modelsForProvider, provider)
        val isConfigured = settings.customApiKey.isNotBlank() ||
            settings.openRouterApiKey.isNotBlank() ||
            repository.isApiKeyConfigured()
        val (remaining, total) = repository.getDailyUsage(provider, effectiveModel)
        val backupSnapshot = runCatching { notebookBackupManager.scanBackupSnapshot() }
            .getOrElse { null }
        val permState = runCatching { notebookBackupManager.getDeletionPermissionState() }
            .getOrDefault(_uiState.value.deletionPermissionState)

        _uiState.update { current ->
            current.copy(
                allNotebooks = updatedAll,
                activeNotebook = newActive,
                primaryNotebooksLoadState = PrimaryNotebooksLoadState.LOADED,
                primaryStorageUnavailableReason = null,
                backupNotebooks = backupSnapshot?.allEntries ?: current.backupNotebooks,
                externalFolderScans = backupSnapshot?.externalFolderScans ?: current.externalFolderScans,
                deletionPermissionState = permState,
                isLoadingBackupNotebooks = false,
                isCreateNotebookDialogOpen = if (closeCreateDialog) false else current.isCreateNotebookDialogOpen,
                createNotebookError = if (closeCreateDialog) null else current.createNotebookError,
                pendingFirstSearchResult = if (keepCurrentResult) current.pendingFirstSearchResult else null,
                showFirstSearchNameDialog = if (keepCurrentResult) current.showFirstSearchNameDialog else false,
                selectedTheme = theme,
                themeMode = settings.themeMode,
                appLanguage = effectiveLanguage,
                translationLanguage = effectiveTranslationLanguage,
                selectedProvider = provider,
                selectedModel = effectiveModel,
                defaultModel = effectiveDefaultModel,
                isDefaultModelUnavailable = isDefaultMissing,
                availableModels = modelsForProvider,
                hasApiKey = isConfigured,
                isStartupSettingsLoaded = true,
                remainingDailyRequests = remaining,
                totalDailyQuota = total,
                apiKeyInput = effectiveGeminiKey,
                geminiApiKeyInput = effectiveGeminiKey,
                openRouterApiKeyInput = effectiveOpenRouterKey,
                otherApiKeyInput = effectiveOpenRouterKey,
                currentResult = if (keepCurrentResult) current.currentResult else null,
                currentGrammarResult = if (keepCurrentResult) current.currentGrammarResult else null,
                currentManualTranslation = if (keepCurrentResult) current.currentManualTranslation else "",
                searchQuery = if (keepCurrentResult) current.searchQuery else "",
                selectedHistoryFolderName = if (settings.storageFolderUri.isNotBlank()) settings.storageFolderUri else "Standard (${newActive.name})"
            )
        }
    }

    fun selectNotebook(notebookId: String) {
        cancelSearch()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                activateNotebookInternal(notebookId)
            } catch (e: Throwable) {
                _uiState.update { it.copy(errorMessage = e.localizedMessage) }
                Log.e("MainViewModel", "Error selecting notebook $notebookId", e)
            }
        }
    }

    fun createNotebook(name: String, themeColorId: String = AppThemePackage.NAT_FERN.id, themeMode: String = "auto") {
        val trimmed = name.trim()
        val strings = AppStrings.get(_uiState.value.appLanguage)
        if (trimmed.isBlank()) {
            _uiState.update { it.copy(createNotebookError = strings.firstSearchNotebookNameEmptyError) }
            return
        }
        if (notebookRepository.isReservedPlaceholderName(trimmed)) {
            _uiState.update { it.copy(createNotebookError = strings.reservedDekloPlaceholderError) }
            return
        }
        _uiState.update { it.copy(createNotebookError = null) }
        cancelSearch()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val state = _uiState.value
                val currentSettings = state.activeNotebook?.settings ?: NotebookSettings(
                    themeColorId = themeColorId,
                    themeMode = themeMode,
                    appLanguage = state.appLanguage,
                    translationLanguage = state.translationLanguage,
                    ttsSpeed = ttsSpeedRate.value,
                    selectedProvider = state.selectedProvider.name,
                    selectedModel = state.defaultModel.ifBlank { state.selectedModel },
                    customApiKey = repository.getUserEnteredGeminiKey(),
                    openRouterApiKey = repository.getOpenRouterApiKey()
                )
                val notebook = notebookRepository.createNotebook(
                    name = trimmed,
                    initialThemeColorId = themeColorId,
                    themeMode = themeMode,
                    baseSettings = currentSettings
                )
                activateNotebookInternal(notebook.id, closeCreateDialog = true)
            } catch (e: Throwable) {
                Log.e("MainViewModel", "Error creating notebook '$trimmed'", e)
                _uiState.update {
                    it.copy(
                        createNotebookError = e.localizedMessage ?: strings.firstSearchNotebookSaveFailed
                    )
                }
            }
        }
    }

    fun renameNotebook(notebookId: String, newName: String) {
        val trimmed = newName.trim()
        val strings = AppStrings.get(_uiState.value.appLanguage)
        if (trimmed.isBlank()) {
            _uiState.update { it.copy(renameNotebookError = strings.firstSearchNotebookNameEmptyError) }
            return
        }
        if (notebookRepository.isReservedPlaceholderName(trimmed)) {
            _uiState.update { it.copy(renameNotebookError = strings.reservedDekloPlaceholderError) }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                when (val result = notebookRepository.renameNotebookWithResult(notebookId, trimmed)) {
                    is RenameNotebookResult.Success -> {
                        val updatedAll = notebookRepository.listAllNotebooks()
                        val active = notebookRepository.getActiveNotebook()
                        val backupSnapshot = runCatching { notebookBackupManager.scanBackupSnapshot() }.getOrNull()
                        _uiState.update {
                            it.copy(
                                allNotebooks = updatedAll,
                                activeNotebook = active,
                                backupNotebooks = backupSnapshot?.allEntries ?: it.backupNotebooks,
                                externalFolderScans = backupSnapshot?.externalFolderScans ?: it.externalFolderScans,
                                renameNotebookError = null
                            )
                        }
                    }
                    is RenameNotebookResult.DuplicateNameConflict -> {
                        _uiState.update {
                            it.copy(renameNotebookError = strings.duplicateNotebookRenameError(result.existingName))
                        }
                    }
                    is RenameNotebookResult.InvalidName -> {
                        _uiState.update {
                            it.copy(renameNotebookError = strings.firstSearchNotebookNameEmptyError)
                        }
                    }
                    is RenameNotebookResult.ReservedPlaceholderName -> {
                        _uiState.update {
                            it.copy(renameNotebookError = strings.reservedDekloPlaceholderError)
                        }
                    }
                    is RenameNotebookResult.Failure -> {
                        _uiState.update {
                            it.copy(renameNotebookError = result.reason)
                        }
                    }
                }
            } catch (e: Throwable) {
                Log.e("MainViewModel", "Error renaming notebook $notebookId to '$newName'", e)
                _uiState.update { it.copy(renameNotebookError = e.localizedMessage ?: "Rename failed") }
            }
        }
    }

    fun dismissRenameNotebookError() {
        _uiState.update { it.copy(renameNotebookError = null) }
    }

    fun deleteNotebook(notebookId: String) {
        requestDeleteNotebook(notebookId)
    }

    fun requestDeleteNotebook(notebookId: String) {
        cancelSearch()
        viewModelScope.launch(Dispatchers.IO) {
            val strings = AppStrings.get(_uiState.value.appLanguage)
            try {
                val previousActiveId = _uiState.value.activeNotebook?.id
                val targetName = _uiState.value.allNotebooks.find { it.id == notebookId }?.name
                    ?: notebookRepository.listAllNotebooks().find { it.id == notebookId }?.name
                    ?: NotebookRepository.PLACEHOLDER_NOTEBOOK_NAME

                when (val result = notebookRepository.deleteNotebookWithVerification(notebookId)) {
                    is DeleteNotebookResult.Success -> {
                        val active = notebookRepository.getActiveNotebook()
                        if (active != null) {
                            activateNotebookInternal(
                                notebookId = active.id,
                                keepCurrentResult = (active.id == previousActiveId)
                            )
                        } else {
                            resetToEmptyPlaceholderState()
                        }
                        _uiState.update {
                            it.copy(
                                pendingDeletePermissionNotebookName = null,
                                pendingDeletePrimaryNotebookIds = emptyList()
                            )
                        }
                    }
                    is DeleteNotebookResult.PermissionRequired -> {
                        _uiState.update {
                            it.copy(
                                deletionPermissionState = result.state,
                                pendingDeletePermissionNotebookName = targetName,
                                pendingDeletePrimaryNotebookIds = listOf(notebookId)
                            )
                        }
                    }
                    is DeleteNotebookResult.Failure -> {
                        val refreshedAll = notebookRepository.readAllPrimaryNotebooksOrNull()
                        val updatedPerm = runCatching { notebookBackupManager.getDeletionPermissionState() }
                            .getOrDefault(_uiState.value.deletionPermissionState)
                        _uiState.update {
                            it.copy(
                                allNotebooks = refreshedAll ?: it.allNotebooks,
                                deletionPermissionState = updatedPerm,
                                pendingDeletePermissionNotebookName = null,
                                pendingDeletePrimaryNotebookIds = emptyList(),
                                deleteNotebookError = strings.deleteNotebookVerificationFailed(result.reason)
                            )
                        }
                    }
                }
            } catch (e: Throwable) {
                Log.e("MainViewModel", "Error deleting notebook $notebookId", e)
                val refreshedAll = runCatching { notebookRepository.readAllPrimaryNotebooksOrNull() }.getOrNull()
                _uiState.update {
                    it.copy(
                        allNotebooks = refreshedAll ?: it.allNotebooks,
                        pendingDeletePermissionNotebookName = null,
                        pendingDeletePrimaryNotebookIds = emptyList(),
                        deleteNotebookError = strings.deleteNotebookVerificationFailed(
                            e.localizedMessage ?: "Unknown error"
                        )
                    )
                }
            }
        }
    }

    fun grantAppOwnedDeletionPermission() {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = notebookBackupManager.grantAppOwnedDeletionPermission()
            _uiState.update {
                it.copy(
                    deletionPermissionState = updated,
                    pendingDeletePermissionNotebookName = if (updated.isGranted) null else it.pendingDeletePermissionNotebookName
                )
            }
        }
    }

    fun onExternalPrimaryPermissionTreeResult(treeUri: Uri?) {
        if (treeUri == null) return
        viewModelScope.launch(Dispatchers.IO) {
            val ok = notebookBackupManager.grantExternalPrimaryDeletionPermission(treeUri)
            val updated = notebookBackupManager.getDeletionPermissionState()
            val strings = AppStrings.get(_uiState.value.appLanguage)
            val pendingIds = if (ok && updated.isGranted) {
                _uiState.value.pendingDeletePrimaryNotebookIds
            } else {
                emptyList()
            }
            _uiState.update {
                it.copy(
                    deletionPermissionState = updated,
                    pendingDeletePermissionNotebookName = null,
                    pendingDeletePrimaryNotebookIds = emptyList(),
                    deleteNotebookError = if (!ok) strings.deletePermissionWrongFolderError else null
                )
            }
            if (pendingIds.size == 1) {
                requestDeleteNotebook(pendingIds.first())
            } else if (pendingIds.size > 1) {
                deleteSelectedPrimaryNotebooks(pendingIds)
            }
        }
    }

    fun dismissDeletePermissionRequiredDialog() {
        _uiState.update {
            it.copy(
                pendingDeletePermissionNotebookName = null,
                pendingDeletePrimaryNotebookIds = emptyList()
            )
        }
    }

    fun dismissDeleteNotebookError() {
        _uiState.update { it.copy(deleteNotebookError = null) }
    }

    fun deleteSelectedPrimaryNotebooks(
        notebookIds: List<String>,
        onComplete: (BulkDeleteResult) -> Unit = {}
    ) {
        val uniqueIds = notebookIds.distinct().filter { it.isNotBlank() }
        if (uniqueIds.isEmpty()) {
            onComplete(BulkDeleteResult(0, 0))
            return
        }
        cancelSearch()
        viewModelScope.launch(Dispatchers.IO) {
            val strings = AppStrings.get(_uiState.value.appLanguage)
            val previousActiveId = _uiState.value.activeNotebook?.id
            val permState = notebookBackupManager.getDeletionPermissionState()
            if (!permState.isGranted) {
                val firstTarget = _uiState.value.allNotebooks.find { it.id == uniqueIds.first() }?.name
                    ?: NotebookRepository.PLACEHOLDER_NOTEBOOK_NAME
                _uiState.update {
                    it.copy(
                        deletionPermissionState = permState,
                        pendingDeletePermissionNotebookName = firstTarget,
                        pendingDeletePrimaryNotebookIds = uniqueIds
                    )
                }
                withContext(Dispatchers.Main) {
                    onComplete(
                        BulkDeleteResult(
                            requestedCount = uniqueIds.size,
                            deletedCount = 0,
                            permissionRequiredState = permState
                        )
                    )
                }
                return@launch
            }

            var deletedCount = 0
            val failedNames = mutableListOf<String>()
            var missingPermissionState: DeletionPermissionState? = null
            var permissionTargetName: String? = null
            var remainingPermissionIds: List<String> = emptyList()

            for ((index, id) in uniqueIds.withIndex()) {
                val nbName = _uiState.value.allNotebooks.find { it.id == id }?.name
                    ?: notebookRepository.listAllNotebooks().find { it.id == id }?.name
                    ?: id
                when (val result = notebookRepository.deleteNotebookWithVerification(id)) {
                    is DeleteNotebookResult.Success -> deletedCount++
                    is DeleteNotebookResult.PermissionRequired -> {
                        missingPermissionState = result.state
                        permissionTargetName = nbName
                        remainingPermissionIds = uniqueIds.drop(index)
                        break
                    }
                    is DeleteNotebookResult.Failure -> failedNames.add("$nbName (${result.reason})")
                }
            }

            if (deletedCount > 0) {
                val active = notebookRepository.getActiveNotebook()
                if (active != null) {
                    activateNotebookInternal(
                        notebookId = active.id,
                        keepCurrentResult = (active.id == previousActiveId)
                    )
                } else {
                    resetToEmptyPlaceholderState()
                }
            } else {
                val refreshedAll = notebookRepository.readAllPrimaryNotebooksOrNull()
                val updatedPerm = runCatching { notebookBackupManager.getDeletionPermissionState() }
                    .getOrDefault(_uiState.value.deletionPermissionState)
                _uiState.update {
                    it.copy(
                        allNotebooks = refreshedAll ?: it.allNotebooks,
                        deletionPermissionState = updatedPerm
                    )
                }
            }

            if (missingPermissionState != null) {
                _uiState.update {
                    it.copy(
                        deletionPermissionState = missingPermissionState,
                        pendingDeletePermissionNotebookName = permissionTargetName,
                        pendingDeletePrimaryNotebookIds = remainingPermissionIds
                    )
                }
            } else if (failedNames.isNotEmpty()) {
                _uiState.update {
                    it.copy(
                        pendingDeletePermissionNotebookName = null,
                        pendingDeletePrimaryNotebookIds = emptyList(),
                        deleteNotebookError = strings.deleteNotebookVerificationFailed(failedNames.joinToString("; "))
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        pendingDeletePermissionNotebookName = null,
                        pendingDeletePrimaryNotebookIds = emptyList()
                    )
                }
            }

            val bulkResult = BulkDeleteResult(
                requestedCount = uniqueIds.size,
                deletedCount = deletedCount,
                failedNames = failedNames,
                permissionRequiredState = missingPermissionState
            )
            withContext(Dispatchers.Main) {
                onComplete(bulkResult)
            }
        }
    }

    fun deleteSelectedExternalBackups(
        entries: List<BackupNotebookEntry>,
        onComplete: (BulkDeleteResult) -> Unit = {}
    ) {
        val externalOnly = entries.filter { it.sourceType == BackupNotebookSourceType.EXTERNAL_FOLDER }
        if (externalOnly.isEmpty()) {
            onComplete(BulkDeleteResult(0, 0))
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val result = notebookBackupManager.deleteExternalBackupEntries(externalOnly)
            val snapshot = runCatching { notebookBackupManager.scanBackupSnapshot() }.getOrNull()
            val strings = AppStrings.get(_uiState.value.appLanguage)
            _uiState.update { current ->
                current.copy(
                    backupNotebooks = snapshot?.allEntries ?: current.backupNotebooks,
                    externalFolderScans = snapshot?.externalFolderScans ?: current.externalFolderScans,
                    deleteNotebookError = if (result.failedNames.isNotEmpty()) {
                        strings.deleteExternalBackupFailed(result.failedNames.joinToString(", "))
                    } else {
                        current.deleteNotebookError
                    }
                )
            }
            withContext(Dispatchers.Main) {
                onComplete(result)
            }
        }
    }

    fun openBackupPermissionSectionInManager() {
        _uiState.update {
            it.copy(
                pendingDeletePermissionNotebookName = null,
                isManageNotebooksDialogOpen = true,
                manageNotebooksInitialSection = 1
            )
        }
        startBackupAutoRefreshTicker()
        refreshBackupsSilentReadOnly()
    }

    // =========================================================================
    // Direct JSON Export & Import Logic
    // =========================================================================

    fun prepareSingleNotebookExport(notebookId: String) {
        if (notebookId.isBlank()) return
        viewModelScope.launch(ioDispatcher) {
            val notebook = notebookRepository.listAllNotebooks().find { it.id == notebookId } ?: return@launch
            val json = notebookRepository.exportNotebookToJsonString(
                notebookId = notebookId,
                liveRoomItems = repository.getLiveRoomHistory()
            )
            val fileName = ExportSharingManager.buildNotebookFileName(notebook.name)
            withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(
                    activeJsonExportTarget = JsonExportTarget(
                        fileName = fileName,
                        jsonContent = json,
                        title = "Notizbuch exportieren: ${notebook.name}"
                    ).also { target ->
                        target.readLatest = {
                            withContext(ioDispatcher) {
                                if (notebookRepository.listAllNotebooks().none { it.id == notebookId }) {
                                    null
                                } else {
                                    notebookRepository.exportNotebookToJsonString(
                                        notebookId = notebookId,
                                        liveRoomItems = repository.getLiveRoomHistory()
                                    )
                                }
                            }
                        }
                    }
                )
            }
        }
    }

    fun prepareAllNotebooksCombinedExport() {
        viewModelScope.launch(ioDispatcher) {
            if (notebookRepository.listAllNotebooks().isEmpty()) return@launch
            val json = notebookRepository.exportNotebooksCombinedJsonString(
                activeLiveRoomItems = repository.getLiveRoomHistory()
            )
            withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(
                    activeJsonExportTarget = JsonExportTarget(
                        fileName = "Alle Notizbücher.json",
                        jsonContent = json,
                        title = "Alle Notizbücher exportieren"
                    ).also { target ->
                        target.readLatest = {
                            withContext(ioDispatcher) {
                                if (notebookRepository.listAllNotebooks().isEmpty()) {
                                    null
                                } else {
                                    notebookRepository.exportNotebooksCombinedJsonString(
                                        activeLiveRoomItems = repository.getLiveRoomHistory()
                                    )
                                }
                            }
                        }
                    }
                )
            }
        }
    }

    fun openSelectNotebooksExportDialog() {
        if (_uiState.value.allNotebooks.isEmpty()) return
        _uiState.value = _uiState.value.copy(isSelectNotebooksExportDialogOpen = true)
    }

    fun closeSelectNotebooksExportDialog() {
        _uiState.value = _uiState.value.copy(isSelectNotebooksExportDialogOpen = false)
    }

    fun dismissJsonExportDialog() {
        _uiState.value = _uiState.value.copy(activeJsonExportTarget = null)
    }

    fun executeSaveJsonToUri(uri: Uri, context: Context) {
        val target = _uiState.value.activeJsonExportTarget ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val success = target.latest()?.let { ExportSharingManager.saveJsonToUri(context, uri, it) } == true
            withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(activeJsonExportTarget = null)
                if (success) {
                    _uiState.value = _uiState.value.copy(
                        importStatusMessage = "Datei '${target.fileName}' erfolgreich gespeichert!"
                    )
                }
            }
        }
    }

    fun shareActiveJsonExport(context: Context) {
        val target = _uiState.value.activeJsonExportTarget ?: return
        viewModelScope.launch {
            val content = withContext(Dispatchers.IO) { target.latest() } ?: return@launch
            ExportSharingManager.shareJsonContent(context, target.fileName, content, target.title)
            _uiState.value = _uiState.value.copy(activeJsonExportTarget = null)
        }
    }

    fun setPendingTreeExport(notebookIds: List<String>?) {
        _uiState.value = _uiState.value.copy(pendingTreeExportNotebookIds = notebookIds)
    }

    fun executeTreeExport(folderUri: Uri, context: Context, notebookIds: List<String>? = null) {
        viewModelScope.launch(ioDispatcher) {
            val count = notebookRepository.exportNotebooksToTreeUri(
                context = context,
                treeUri = folderUri,
                notebookIds = notebookIds,
                activeLiveRoomItems = repository.getLiveRoomHistory()
            )
            withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(
                    pendingTreeExportNotebookIds = null,
                    isSelectNotebooksExportDialogOpen = false,
                    importStatusMessage = if (count > 0) {
                        "$count Notizbücher als separate JSON-Dateien exportiert!"
                    } else {
                        _uiState.value.importStatusMessage
                    }
                )
            }
        }
    }

    // ==============================================================
    // Backup Folders (Auto-Mirroring JSON to Multiple Folders)
    // ==============================================================

    fun addBackupFolder(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val added = notebookBackupManager.addFolder(uri)
            val permState = notebookBackupManager.getDeletionPermissionState()
            _uiState.update {
                it.copy(deletionPermissionState = permState)
            }
            if (added.isPrimary) {
                val startupSnapshot = notebookRepository.loadPrimaryNotebooksStartupSnapshot(notebookBackupManager)
                val primaryHistory = notebookRepository.loadActiveHistory()
                repository.reloadRoomWithItems(primaryHistory)
                _uiState.update {
                    it.copy(
                        allNotebooks = startupSnapshot.notebooks,
                        activeNotebook = startupSnapshot.activeNotebook,
                        primaryNotebooksLoadState = startupSnapshot.loadState,
                        primaryStorageUnavailableReason = startupSnapshot.unavailableReason
                    )
                }
            }
            refreshBackupNotebooks()
        }
    }

    fun setPrimaryBackupFolder(uriString: String) {
        viewModelScope.launch(Dispatchers.IO) {
            notebookBackupManager.setPrimaryFolder(uriString)
            val permState = notebookBackupManager.getDeletionPermissionState()
            val startupSnapshot = notebookRepository.loadPrimaryNotebooksStartupSnapshot(notebookBackupManager)
            val primaryHistory = notebookRepository.loadActiveHistory()
            repository.reloadRoomWithItems(primaryHistory)
            _uiState.update {
                it.copy(
                    allNotebooks = startupSnapshot.notebooks,
                    activeNotebook = startupSnapshot.activeNotebook,
                    primaryNotebooksLoadState = startupSnapshot.loadState,
                    primaryStorageUnavailableReason = startupSnapshot.unavailableReason,
                    deletionPermissionState = permState
                )
            }
            refreshBackupNotebooks()
        }
    }

    fun removeBackupFolder(uriString: String) {
        viewModelScope.launch(Dispatchers.IO) {
            notebookBackupManager.removeFolder(uriString)
            val permState = notebookBackupManager.getDeletionPermissionState()
            val primaryHistory = notebookRepository.loadActiveHistory()
            repository.reloadRoomWithItems(primaryHistory)
            val updatedAll = notebookRepository.readAllPrimaryNotebooksOrNull()
            val active = if (updatedAll != null) notebookRepository.getActiveNotebook() else _uiState.value.activeNotebook
            _uiState.update {
                it.copy(
                    allNotebooks = updatedAll ?: it.allNotebooks,
                    activeNotebook = active,
                    primaryNotebooksLoadState = if (updatedAll == null) PrimaryNotebooksLoadState.UNAVAILABLE else PrimaryNotebooksLoadState.LOADED,
                    deletionPermissionState = permState
                )
            }
            refreshBackupNotebooks()
        }
    }

    fun backupNow(onResult: ((Boolean, String) -> Unit)? = null) {
        viewModelScope.launch {
            val result = notebookBackupManager.backupAllNotebooks()
            refreshBackupNotebooks()
            val strings = AppStrings.get(_uiState.value.appLanguage)
            withContext(Dispatchers.Main) {
                if (!result.hasSavedNotebooks) {
                    onResult?.invoke(false, strings.backupNoSavedNotebooksError)
                } else {
                    val totalDestinations = 1 + result.totalFolders
                    val succeededDestinations =
                        (if (result.primarySucceeded) 1 else 0) + result.successfulFolders
                    if (succeededDestinations == totalDestinations && result.failedDestinationLabels.isEmpty()) {
                        onResult?.invoke(true, strings.backupCombinedSuccess(succeededDestinations))
                    } else {
                        val failedSummary = result.failedDestinationLabels.joinToString(", ")
                            .ifBlank { strings.sharedPrimaryLabel }
                        onResult?.invoke(
                            false,
                            strings.backupCombinedPartialFailure(
                                succeededCount = succeededDestinations,
                                totalCount = totalDestinations,
                                failedNames = failedSummary
                            )
                        )
                    }
                }
            }
        }
    }

    fun runManualFullSync() {
        runSyncDiscoveryScan()
    }

    /**
     * Strictly read-only Sync in Notebook Settings:
     * Scans Primary, External Backup folders, and System-Backup (Shield),
     * refreshes tabs from what exists on disk while preserving unreachable folder caches,
     * and presents newly discovered files in the grouped confirmation dialog.
     */
    fun runSyncDiscoveryScan() {
        if (_uiState.value.isManualSyncing) return
        viewModelScope.launch {
            _uiState.update { it.copy(isManualSyncing = true, syncStatusMessage = null) }
            try {
                val (snapshot, discovery, permState) = withContext(ioDispatcher) {
                    val snap = notebookBackupManager.scanBackupSnapshot()
                    val disc = notebookBackupManager.scanSyncDiscoveryCandidates()
                    val perm = notebookBackupManager.getDeletionPermissionState()
                    TripleSync(
                        snapshot = snap,
                        discovery = disc,
                        permState = perm
                    )
                }
                val strings = AppStrings.get(_uiState.value.appLanguage)
                val statusMsg = when {
                    !discovery.hasNewDiscoveries && discovery.inaccessibleFolderLabels.isNotEmpty() ->
                        "${strings.syncNothingNewMessage} • ${strings.syncUnavailableFoldersNote(discovery.inaccessibleFolderLabels.joinToString(", "))}"
                    !discovery.hasNewDiscoveries -> strings.syncNothingNewMessage
                    discovery.inaccessibleFolderLabels.isNotEmpty() ->
                        strings.syncUnavailableFoldersNote(discovery.inaccessibleFolderLabels.joinToString(", "))
                    else -> null
                }
                val primaryOrNull = withContext(ioDispatcher) { notebookRepository.readAllPrimaryNotebooksOrNull() }
                val active = withContext(ioDispatcher) {
                    if (primaryOrNull != null) notebookRepository.getActiveNotebook() else _uiState.value.activeNotebook
                }
                _uiState.update {
                    it.copy(
                        isManualSyncing = false,
                        allNotebooks = primaryOrNull ?: it.allNotebooks,
                        activeNotebook = active,
                        primaryNotebooksLoadState = if (primaryOrNull == null) {
                            PrimaryNotebooksLoadState.UNAVAILABLE
                        } else {
                            PrimaryNotebooksLoadState.LOADED
                        },
                        backupNotebooks = snapshot.allEntries,
                        externalFolderScans = snapshot.externalFolderScans,
                        deletionPermissionState = permState,
                        syncDiscoveryResult = if (discovery.hasNewDiscoveries) discovery else null,
                        syncStatusMessage = statusMsg
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w("MainViewModel", "Read-only discovery scan failed: ${e.message}")
                _uiState.update {
                    it.copy(
                        isManualSyncing = false,
                        syncStatusMessage = e.localizedMessage
                    )
                }
            }
        }
    }

    fun confirmSyncDiscovery(selected: List<SyncDiscoveryCandidate>) {
        viewModelScope.launch(ioDispatcher) {
            val wasEmpty = _uiState.value.activeNotebook == null
            val confirmed = notebookBackupManager.confirmSyncDiscoverySelection(selected)
            val all = notebookRepository.readAllPrimaryNotebooksOrNull()
            val active = if (all != null) notebookRepository.getActiveNotebook() else _uiState.value.activeNotebook
            if (wasEmpty && active != null) {
                val activeHistory = notebookRepository.loadNotebookHistory(active.id)
                repository.reloadRoomWithItems(activeHistory)
            }
            val snapshot = notebookBackupManager.scanBackupSnapshot()
            val permState = notebookBackupManager.getDeletionPermissionState()
            val strings = AppStrings.get(_uiState.value.appLanguage)
            _uiState.update {
                it.copy(
                    syncDiscoveryResult = null,
                    allNotebooks = all ?: it.allNotebooks,
                    activeNotebook = active,
                    primaryNotebooksLoadState = if (all == null) {
                        PrimaryNotebooksLoadState.UNAVAILABLE
                    } else {
                        PrimaryNotebooksLoadState.LOADED
                    },
                    backupNotebooks = snapshot.allEntries,
                    externalFolderScans = snapshot.externalFolderScans,
                    deletionPermissionState = permState,
                    syncStatusMessage = if (confirmed > 0) strings.syncDiscoveryConfirmedCount(confirmed) else null
                )
            }
        }
    }

    fun dismissSyncDiscovery() {
        _uiState.update { it.copy(syncDiscoveryResult = null) }
    }

    fun clearSyncStatusMessage() {
        _uiState.update { it.copy(syncStatusMessage = null) }
    }

    fun refreshBackupNotebooks() {
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isLoadingBackupNotebooks = true) }
            try {
                startupLoadJob.join()
                val updatedPrimary = notebookRepository.readAllPrimaryNotebooksOrNull()
                val snapshot = notebookBackupManager.scanBackupSnapshot()
                val permState = notebookBackupManager.getDeletionPermissionState()
                val primaryExt = notebookBackupManager.backupFolders.value.find { it.isPrimary }
                val primaryExtUnavailable = primaryExt != null && !notebookBackupManager.isFolderReachableReadOnly(primaryExt, requireWrite = true)
                val primaryUnavailable = updatedPrimary == null || (updatedPrimary.isEmpty() && primaryExtUnavailable)
                val resolvedActive = when {
                    primaryUnavailable -> _uiState.value.activeNotebook
                    updatedPrimary.isNullOrEmpty() -> null
                    else -> notebookRepository.getActiveNotebook()
                }
                _uiState.update {
                    it.copy(
                        allNotebooks = if (primaryUnavailable) it.allNotebooks else updatedPrimary.orEmpty(),
                        activeNotebook = resolvedActive,
                        primaryNotebooksLoadState = if (primaryUnavailable) PrimaryNotebooksLoadState.UNAVAILABLE else PrimaryNotebooksLoadState.LOADED,
                        backupFolders = notebookBackupManager.backupFolders.value,
                        backupNotebooks = snapshot.allEntries,
                        externalFolderScans = snapshot.externalFolderScans,
                        deletionPermissionState = permState,
                        isLoadingBackupNotebooks = false
                    )
                }
            } catch (e: Exception) {
                Log.w("MainViewModel", "Error refreshing backup notebooks: ${e.message}")
                _uiState.update { it.copy(isLoadingBackupNotebooks = false) }
            }
        }
    }

    /**
     * Silent read-only background check of Reserve & Backup storage + live folder/deletion permissions.
     */
    fun refreshBackupsSilentReadOnly() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                startupLoadJob.join()
                val updatedPrimary = notebookRepository.readAllPrimaryNotebooksOrNull()
                val snapshot = notebookBackupManager.scanBackupSnapshot()
                val permState = notebookBackupManager.getDeletionPermissionState()
                val primaryExt = notebookBackupManager.backupFolders.value.find { it.isPrimary }
                val primaryExtUnavailable = primaryExt != null && !notebookBackupManager.isFolderReachableReadOnly(primaryExt, requireWrite = true)
                val primaryUnavailable = updatedPrimary == null || (updatedPrimary.isEmpty() && primaryExtUnavailable)
                val resolvedActive = when {
                    primaryUnavailable -> _uiState.value.activeNotebook
                    updatedPrimary.isNullOrEmpty() -> null
                    else -> notebookRepository.getActiveNotebook()
                }
                _uiState.update {
                    it.copy(
                        allNotebooks = if (primaryUnavailable) it.allNotebooks else updatedPrimary.orEmpty(),
                        activeNotebook = resolvedActive,
                        primaryNotebooksLoadState = if (primaryUnavailable) PrimaryNotebooksLoadState.UNAVAILABLE else PrimaryNotebooksLoadState.LOADED,
                        backupFolders = notebookBackupManager.backupFolders.value,
                        backupNotebooks = snapshot.allEntries,
                        externalFolderScans = snapshot.externalFolderScans,
                        deletionPermissionState = permState
                    )
                }
            } catch (e: Exception) {
                Log.w("MainViewModel", "Error in silent backup refresh: ${e.message}")
            }
        }
    }

    fun onAppResumed() {
        refreshBackupsSilentReadOnly()
    }

    private fun startBackupAutoRefreshTicker() {
        backupTickerJob?.cancel()
        backupTickerJob = viewModelScope.launch {
            while (true) {
                delay(30_000L)
                if (_uiState.value.isManageNotebooksDialogOpen) {
                    refreshBackupsSilentReadOnly()
                } else {
                    break
                }
            }
        }
    }

    fun promoteBackupNotebook(entry: BackupNotebookEntry) {
        cancelSearch()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val (snapshotWords, snapshotSettings) = notebookBackupManager.readBackupNotebookSnapshot(entry)
                val promoted = notebookRepository.promoteBackupSnapshot(
                    displayName = entry.displayName,
                    words = snapshotWords,
                    importedSettings = snapshotSettings,
                    sourceNotebookId = entry.notebookId
                )
                val activeHistory = notebookRepository.loadNotebookHistoryLocalOnly(promoted.id)
                repository.reloadRoomWithItems(activeHistory)
                val updatedAll = notebookRepository.listAllNotebooks()
                val settings = promoted.settings
                val theme = AppThemePackage.fromId(settings.themeColorId)
                themePreferences.saveSelectedTheme(theme)
                themePreferences.saveThemeMode(settings.themeMode)
                val globalLanguage = themePreferences.getAppLanguage()
                val effectiveLanguage = if (globalLanguage.isNotBlank()) globalLanguage else settings.appLanguage.ifBlank { "de" }
                themePreferences.saveAppLanguage(effectiveLanguage)

                val provider = ModelProvider.fromId(settings.selectedProvider)
                repository.saveSelectedProvider(provider)
                val effectiveModel = settings.selectedModel.ifBlank { repository.getActiveModel(provider) }
                val effectiveDefaultModel = repository.getDefaultModel(provider).ifBlank { effectiveModel }
                val modelsForProvider = repository.getAvailableModelsForProvider(provider)
                val isDefaultMissing = provider == ModelProvider.GEMINI &&
                    repository.isDefaultModelMissingInCatalog(modelsForProvider, provider)
                val effectiveGeminiKey = settings.customApiKey.ifBlank { repository.getUserEnteredGeminiKey() }
                val effectiveOpenRouterKey = settings.openRouterApiKey.ifBlank { repository.getOpenRouterApiKey() }
                val isConfigured = settings.customApiKey.isNotBlank() ||
                    settings.openRouterApiKey.isNotBlank() ||
                    repository.isApiKeyConfigured()
                val (remaining, total) = repository.getDailyUsage(provider, effectiveModel)

                _uiState.update { current ->
                    current.copy(
                        allNotebooks = updatedAll,
                        activeNotebook = promoted,
                        primaryNotebooksLoadState = PrimaryNotebooksLoadState.LOADED,
                        primaryStorageUnavailableReason = null,
                        pendingFirstSearchResult = null,
                        showFirstSearchNameDialog = false,
                        firstSearchNameError = null,
                        selectedTheme = theme,
                        themeMode = settings.themeMode,
                        appLanguage = effectiveLanguage,
                        selectedProvider = provider,
                        selectedModel = effectiveModel,
                        defaultModel = effectiveDefaultModel,
                        isDefaultModelUnavailable = isDefaultMissing,
                        availableModels = modelsForProvider,
                        hasApiKey = isConfigured,
                        remainingDailyRequests = remaining,
                        totalDailyQuota = total,
                        apiKeyInput = effectiveGeminiKey,
                        geminiApiKeyInput = effectiveGeminiKey,
                        openRouterApiKeyInput = effectiveOpenRouterKey,
                        otherApiKeyInput = effectiveOpenRouterKey,
                        currentResult = null,
                        currentGrammarResult = null,
                        searchQuery = "",
                        importStatusMessage = "'${promoted.name}' (${snapshotWords.size}) -> Primär",
                        isManageNotebooksDialogOpen = false
                    )
                }
                refreshBackupNotebooks()
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed promoting backup notebook ${entry.displayName}", e)
                _uiState.update {
                    it.copy(errorMessage = e.localizedMessage ?: "Backup activation failed")
                }
            }
        }
    }

    fun prepareBackupNotebookExport(entry: BackupNotebookEntry) {
        viewModelScope.launch(ioDispatcher) {
            val rawJson = notebookBackupManager.exportLatestBackupNotebook(
                entry = entry,
                liveRoomItems = repository.getLiveRoomHistory()
            ) ?: return@launch
            val exportName = ExportSharingManager.buildNotebookFileName(entry.displayName)
            withContext(Dispatchers.Main) {
                _uiState.update {
                    it.copy(
                        activeJsonExportTarget = JsonExportTarget(
                            fileName = exportName,
                            jsonContent = rawJson,
                            title = "Notizbuch exportieren: ${entry.displayName}"
                        ).also { target ->
                            target.readLatest = {
                                withContext(ioDispatcher) {
                                    notebookBackupManager.exportLatestBackupNotebook(
                                        entry = entry,
                                        liveRoomItems = repository.getLiveRoomHistory()
                                    )
                                }
                            }
                        }
                    )
                }
            }
        }
    }

    fun deleteBackupNotebook(entry: BackupNotebookEntry) {
        if (entry.sourceType == BackupNotebookSourceType.SYSTEM_BACKUP) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val deleted = notebookBackupManager.deleteBackupNotebookEntry(entry)
                val snapshot = runCatching { notebookBackupManager.scanBackupSnapshot() }.getOrNull()
                val strings = AppStrings.get(_uiState.value.appLanguage)
                _uiState.update {
                    it.copy(
                        backupNotebooks = snapshot?.allEntries ?: it.backupNotebooks,
                        externalFolderScans = snapshot?.externalFolderScans ?: it.externalFolderScans,
                        deleteNotebookError = if (!deleted) {
                            strings.deleteExternalBackupFailed(entry.displayName)
                        } else {
                            it.deleteNotebookError
                        }
                    )
                }
            } catch (e: Exception) {
                Log.e("MainViewModel", "Error deleting backup notebook ${entry.fileName}", e)
            }
        }
    }

    fun handleImportJsonUri(uri: Uri, context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val fileName = getFileNameFromUri(uri, context) ?: "Importiertes_Notizbuch.json"
                val content = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                if (content.isNullOrBlank()) {
                    withContext(Dispatchers.Main) {
                        _uiState.value = _uiState.value.copy(
                            errorMessage = "Die ausgewählte Datei ist leer oder ungültig."
                        )
                    }
                    return@launch
                }

                when (val result = notebookRepository.parseImportedJson(content, fileName)) {
                    is ImportedJsonResult.SingleNotebook -> {
                        withContext(Dispatchers.Main) {
                            _uiState.value = _uiState.value.copy(
                                importSingleChoice = ImportSingleChoice(
                                    detectedName = ExportSharingManager.stripNotebookPrefix(result.detectedName)
                                        .ifBlank { result.detectedName },
                                    words = result.words,
                                    settings = result.settings
                                )
                            )
                        }
                    }
                    is ImportedJsonResult.MultipleNotebooks -> {
                        if (result.isShieldCombinedBackup) {
                            importSeparatePackages(result.packages)
                        } else {
                            withContext(Dispatchers.Main) {
                                _uiState.value = _uiState.value.copy(
                                    importMultiChoice = ImportMultiChoice(
                                        packages = result.packages,
                                        fallbackName = ExportSharingManager.stripNotebookPrefix(
                                            fileName.removeSuffix(".json").removeSuffix(".JSON")
                                        ).ifBlank { "Importiertes_Notizbuch" }
                                    )
                                )
                            }
                        }
                    }
                    is ImportedJsonResult.EmptyOrInvalid -> {
                        withContext(Dispatchers.Main) {
                            _uiState.value = _uiState.value.copy(
                                errorMessage = "Keine gültigen Wörter in der JSON-Datei gefunden."
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("MainViewModel", "Error reading imported JSON", e)
                withContext(Dispatchers.Main) {
                    _uiState.value = _uiState.value.copy(
                        errorMessage = "Fehler beim Lesen der Datei: ${e.localizedMessage}"
                    )
                }
            }
        }
    }

    fun dismissImportSingleChoice() {
        _uiState.value = _uiState.value.copy(importSingleChoice = null)
    }

    fun dismissImportMultiChoice() {
        _uiState.value = _uiState.value.copy(importMultiChoice = null)
    }

    fun dismissPostImportApiKeyPrompt() {
        _uiState.value = _uiState.value.copy(postImportApiKeyPrompt = null)
    }

    fun savePostImportApiKey(apiKey: String) {
        val trimmed = apiKey.trim()
        if (trimmed.isNotBlank()) {
            apiKeyManager.saveApiKey(trimmed)
            val currentSettings = _uiState.value.activeNotebook?.settings
            if (currentSettings != null) {
                val updated = currentSettings.copy(customApiKey = trimmed)
                saveActiveNotebookSettings(updated)
            }
        }
        _uiState.value = _uiState.value.copy(
            postImportApiKeyPrompt = null,
            hasApiKey = apiKeyManager.isKeyConfigured()
        )
    }

    fun openSettingsFromPostImport() {
        _uiState.value = _uiState.value.copy(
            postImportApiKeyPrompt = null,
            isApiKeyDialogOpen = true
        )
    }

    fun executeImportSingleMerge() {
        val choice = _uiState.value.importSingleChoice ?: return
        if (_uiState.value.activeNotebook == null) {
            _uiState.update { it.copy(errorMessage = "Kein aktives Notizbuch vorhanden.") }
            return
        }
        viewModelScope.launch(ioDispatcher) {
            val merged = try {
                notebookRepository.importSingleNotebookMergeActive(choice.words)
            } catch (e: IllegalStateException) {
                _uiState.update { it.copy(errorMessage = e.message) }
                return@launch
            }
            repository.reloadRoomWithItems(merged)
            if (externalStorage.hasFolderUri()) {
                externalStorage.saveHistory(merged)
            }
            val updatedAll = notebookRepository.listAllNotebooks()
            val active = notebookRepository.getActiveNotebook()
            val backupSnapshot = runCatching { notebookBackupManager.scanBackupSnapshot() }.getOrNull()
            withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(
                    importSingleChoice = null,
                    allNotebooks = updatedAll,
                    activeNotebook = active,
                    backupNotebooks = backupSnapshot?.allEntries ?: _uiState.value.backupNotebooks,
                    externalFolderScans = backupSnapshot?.externalFolderScans ?: _uiState.value.externalFolderScans,
                    importStatusMessage = "${merged.size} Wörter in '${active?.name ?: choice.detectedName}' zusammengeführt!"
                )
            }
        }
    }

    fun executeImportSingleAsNew(notebookName: String) {
        val choice = _uiState.value.importSingleChoice ?: return
        val nameToUse = notebookName.trim().ifBlank { choice.detectedName }
        viewModelScope.launch(ioDispatcher) {
            val newNotebook = notebookRepository.importSingleNotebookAsNew(
                name = nameToUse,
                words = choice.words,
                importedSettings = choice.settings
            )
            val activeHistory = notebookRepository.loadActiveHistory()
            repository.reloadRoomWithItems(activeHistory)
            if (externalStorage.hasFolderUri()) {
                externalStorage.saveHistory(activeHistory)
            }
            val updatedAll = notebookRepository.listAllNotebooks()
            val backupSnapshot = runCatching { notebookBackupManager.scanBackupSnapshot() }.getOrNull()

            // Apply theme/language from imported settings if present
            if (choice.settings != null) {
                themePreferences.saveSelectedTheme(AppThemePackage.fromId(choice.settings.themeColorId))
                themePreferences.saveThemeMode(choice.settings.themeMode)
                themePreferences.saveAppLanguage(choice.settings.appLanguage)
            }

            withContext(Dispatchers.Main) {
                val promptKey = if (!apiKeyManager.isKeyConfigured() || choice.settings != null) {
                    PostImportApiKeyPrompt(
                        notebookName = newNotebook.name,
                        provider = newNotebook.settings.selectedProvider,
                        modelId = newNotebook.settings.selectedModel
                    )
                } else null

                _uiState.value = _uiState.value.copy(
                    importSingleChoice = null,
                    allNotebooks = updatedAll,
                    activeNotebook = newNotebook,
                    primaryNotebooksLoadState = PrimaryNotebooksLoadState.LOADED,
                    primaryStorageUnavailableReason = null,
                    pendingFirstSearchResult = null,
                    showFirstSearchNameDialog = false,
                    firstSearchNameError = null,
                    backupNotebooks = backupSnapshot?.allEntries ?: _uiState.value.backupNotebooks,
                    externalFolderScans = backupSnapshot?.externalFolderScans ?: _uiState.value.externalFolderScans,
                    selectedTheme = AppThemePackage.fromId(newNotebook.settings.themeColorId),
                    themeMode = newNotebook.settings.themeMode,
                    appLanguage = newNotebook.settings.appLanguage,
                    importStatusMessage = "Notizbuch '${newNotebook.name}' mit ${activeHistory.size} Wörtern erstellt!",
                    postImportApiKeyPrompt = promptKey
                )
            }
        }
    }

    fun executeImportMultiSeparate() {
        val choice = _uiState.value.importMultiChoice ?: return
        viewModelScope.launch(ioDispatcher) {
            importSeparatePackages(choice.packages)
        }
    }

    private suspend fun importSeparatePackages(packages: List<ImportedNotebookPackage>) {
        val importedList = notebookRepository.importMultipleNotebooksSeparate(packages)
        val active = notebookRepository.getActiveNotebook() ?: importedList.firstOrNull()
        val activeHistory = notebookRepository.loadActiveHistory()
        repository.reloadRoomWithItems(activeHistory)
        if (externalStorage.hasFolderUri()) {
            externalStorage.saveHistory(activeHistory)
        }
        val updatedAll = notebookRepository.listAllNotebooks()
        val backupSnapshot = runCatching { notebookBackupManager.scanBackupSnapshot() }.getOrNull()
        withContext(Dispatchers.Main) {
            val promptKey = if (active != null && (!apiKeyManager.isKeyConfigured() || importedList.any { it.settings.selectedProvider.isNotBlank() })) {
                PostImportApiKeyPrompt(
                    notebookName = active.name,
                    provider = active.settings.selectedProvider,
                    modelId = active.settings.selectedModel
                )
            } else null

            _uiState.value = _uiState.value.copy(
                importMultiChoice = null,
                allNotebooks = updatedAll,
                activeNotebook = active,
                primaryNotebooksLoadState = PrimaryNotebooksLoadState.LOADED,
                primaryStorageUnavailableReason = null,
                pendingFirstSearchResult = null,
                showFirstSearchNameDialog = false,
                firstSearchNameError = null,
                backupNotebooks = backupSnapshot?.allEntries ?: _uiState.value.backupNotebooks,
                externalFolderScans = backupSnapshot?.externalFolderScans ?: _uiState.value.externalFolderScans,
                selectedTheme = active?.let { AppThemePackage.fromId(it.settings.themeColorId) } ?: _uiState.value.selectedTheme,
                themeMode = active?.settings?.themeMode ?: _uiState.value.themeMode,
                appLanguage = active?.settings?.appLanguage ?: _uiState.value.appLanguage,
                importStatusMessage = "${importedList.size} Notizbücher erfolgreich importiert!",
                postImportApiKeyPrompt = promptKey
            )
        }
    }

    fun executeImportMultiAsSingle(notebookName: String) {
        val choice = _uiState.value.importMultiChoice ?: return
        val nameToUse = notebookName.trim().ifBlank { choice.fallbackName }
        viewModelScope.launch(ioDispatcher) {
            val allWords = choice.packages.flatMap { it.words }
            val firstSettings = choice.packages.firstOrNull { it.settings != null }?.settings
            val newNotebook = notebookRepository.importMultipleNotebooksAsSingle(
                name = nameToUse,
                allWords = allWords,
                firstSettings = firstSettings
            )
            val activeHistory = notebookRepository.loadActiveHistory()
            repository.reloadRoomWithItems(activeHistory)
            if (externalStorage.hasFolderUri()) {
                externalStorage.saveHistory(activeHistory)
            }
            val updatedAll = notebookRepository.listAllNotebooks()
            val backupSnapshot = runCatching { notebookBackupManager.scanBackupSnapshot() }.getOrNull()

            if (firstSettings != null) {
                themePreferences.saveSelectedTheme(AppThemePackage.fromId(firstSettings.themeColorId))
                themePreferences.saveThemeMode(firstSettings.themeMode)
                themePreferences.saveAppLanguage(firstSettings.appLanguage)
            }

            withContext(Dispatchers.Main) {
                val promptKey = if (!apiKeyManager.isKeyConfigured() || firstSettings != null) {
                    PostImportApiKeyPrompt(
                        notebookName = newNotebook.name,
                        provider = newNotebook.settings.selectedProvider,
                        modelId = newNotebook.settings.selectedModel
                    )
                } else null

                _uiState.value = _uiState.value.copy(
                    importMultiChoice = null,
                    allNotebooks = updatedAll,
                    activeNotebook = newNotebook,
                    primaryNotebooksLoadState = PrimaryNotebooksLoadState.LOADED,
                    primaryStorageUnavailableReason = null,
                    pendingFirstSearchResult = null,
                    showFirstSearchNameDialog = false,
                    firstSearchNameError = null,
                    backupNotebooks = backupSnapshot?.allEntries ?: _uiState.value.backupNotebooks,
                    externalFolderScans = backupSnapshot?.externalFolderScans ?: _uiState.value.externalFolderScans,
                    selectedTheme = AppThemePackage.fromId(newNotebook.settings.themeColorId),
                    themeMode = newNotebook.settings.themeMode,
                    appLanguage = newNotebook.settings.appLanguage,
                    importStatusMessage = "Notizbuch '${newNotebook.name}' mit ${activeHistory.size} Wörtern erstellt!",
                    postImportApiKeyPrompt = promptKey
                )
            }
        }
    }

    private fun getFileNameFromUri(uri: Uri, context: Context): String? {
        var name: String? = null
        if (uri.scheme == "content") {
            val cursor = context.contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val index = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (index != -1) {
                        name = it.getString(index)
                    }
                }
            }
        }
        return name ?: uri.lastPathSegment
    }

    fun openCreateNotebookDialog() {
        val currentLanguage = themePreferences.getAppLanguage()
        _uiState.update {
            it.copy(
                appLanguage = currentLanguage,
                isCreateNotebookDialogOpen = true,
                createNotebookError = null
            )
        }
    }

    fun closeCreateNotebookDialog() {
        _uiState.update { it.copy(isCreateNotebookDialogOpen = false, createNotebookError = null) }
    }

    fun openManageNotebooksDialog(initialSection: Int = 0) {
        val currentLanguage = themePreferences.getAppLanguage()
        _uiState.update {
            it.copy(
                appLanguage = currentLanguage,
                isManageNotebooksDialogOpen = true,
                manageNotebooksInitialSection = initialSection
            )
        }
        startBackupAutoRefreshTicker()
        refreshBackupNotebooks()
    }

    fun closeManageNotebooksDialog() {
        backupTickerJob?.cancel()
        backupTickerJob = null
        _uiState.update { it.copy(isManageNotebooksDialogOpen = false) }
    }

    fun onOpenNotebookManagerFromSettings(initialSection: Int = 0) {
        val currentLanguage = themePreferences.getAppLanguage()
        _uiState.update {
            it.copy(
                isApiKeyDialogOpen = false,
                appLanguage = currentLanguage,
                isManageNotebooksDialogOpen = true,
                manageNotebooksInitialSection = initialSection
            )
        }
        startBackupAutoRefreshTicker()
        refreshBackupNotebooks()
    }

    fun onThemeModeSelected(mode: String) {
        themePreferences.saveThemeMode(mode)
        _uiState.update { it.copy(themeMode = mode) }
        val currentSettings = _uiState.value.activeNotebook?.settings
        if (currentSettings != null) {
            val updated = currentSettings.copy(themeMode = mode)
            saveActiveNotebookSettings(updated)
        }
    }

    fun onAppLanguageSelected(languageCode: String) {
        val cleanCode = when (languageCode.lowercase().trim()) {
            "en" -> "en"
            "ar" -> "ar"
            else -> "de"
        }
        themePreferences.saveAppLanguage(cleanCode)
        _uiState.update { it.copy(appLanguage = cleanCode) }
        val currentSettings = _uiState.value.activeNotebook?.settings
        if (currentSettings != null) {
            val updated = currentSettings.copy(appLanguage = cleanCode)
            saveActiveNotebookSettings(updated)
        }
    }

    fun onTranslationLanguageSelected(languageCode: String) {
        val cleanCode = when (languageCode.lowercase().trim()) {
            "ar" -> "ar"
            else -> "en"
        }
        themePreferences.saveTranslationLanguage(cleanCode)
        _uiState.update { it.copy(translationLanguage = cleanCode) }
        val currentSettings = _uiState.value.activeNotebook?.settings
        if (currentSettings != null) {
            val updated = currentSettings.copy(translationLanguage = cleanCode)
            saveActiveNotebookSettings(updated)
        }
    }

    fun onVoiceSearchLanguageSelected(languageCode: String) {
        val cleanCode = ThemePreferences.normalizeVoiceSearchLanguage(languageCode)
        themePreferences.saveVoiceSearchLanguage(cleanCode)
        _uiState.update { it.copy(voiceSearchLanguage = cleanCode) }
    }

    fun saveActiveNotebookSettings(settings: NotebookSettings) {
        _uiState.update { current ->
            val updatedActive = current.activeNotebook?.copy(settings = settings)
            if (updatedActive != null) current.copy(activeNotebook = updatedActive) else current
        }
        viewModelScope.launch(Dispatchers.IO) {
            notebookRepository.saveActiveSettings(settings)
        }
    }

    override fun onCleared() {
        super.onCleared()
        ttsManager.shutdown()
    }

    private data class TripleSync(
        val snapshot: com.example.data.notebook.BackupScanSnapshot,
        val discovery: SyncDiscoveryResult,
        val permState: DeletionPermissionState
    )
}
