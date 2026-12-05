package com.example.data.notebook

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.example.data.local.WordHistoryEntity
import com.example.data.model.extractNounQuickDetails
import com.example.data.model.extractVerbQuickDetails
import com.example.data.model.optSafeString
import com.example.data.model.sanitizeHistoryWord
import com.example.util.ExportSharingManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Repository managing the "Notizbücher" (Autonomous Learning Workbooks) hierarchy.
 * Organized cleanly on disk under `Documents/Deklination/`:
 *   - `Notebooks/`: Active notebook files named `Notebook_<Name>.json`
 *   - `Exports/`: User PDF & Excel exports (`PDF_<Name>_YYYY-MM-DD.pdf`, `Excel_<Name>_YYYY-MM-DD.xlsx`)
 *   - `System_Backups/`: Internal state (`history.json`, `settings.json`, per-notebook state, and migrated root backups)
 */
class NotebookRepository(private val context: Context) {

    companion object {
        private const val TAG = "NotebookRepository"
        const val BASE_DEKLINATION_FOLDER = "Deklination"
        const val NOTEBOOKS_SUBFOLDER = "Notebooks"
        const val EXPORTS_SUBFOLDER = "Exports"
        const val SYSTEM_BACKUPS_SUBFOLDER = "System_Backups"
        const val INTERNAL_NOTEBOOKS_DIR = "Notizbücher"
        const val SHIELD_BACKUPS_DIR_NAME = "Deklo_Shield_Backups"
        const val LEGACY_PRIVATE_SHIELD_DIR_NAME = "shield_backups"
        const val ROOT_FOLDER_NAME = "Deklination/System_Backups/Notizbücher"
        const val LEGACY_ROOT_FOLDER_NAME = "Deklination/Notizbücher"
        const val PLACEHOLDER_NOTEBOOK_NAME = "Deklo"
        const val DEFAULT_NOTEBOOK_ID = "Allgemein"
        const val SETTINGS_FILE_NAME = "settings.json"
        const val HISTORY_FILE_NAME = "history.json"
        private const val PREFS_NAME = "notebook_system_prefs"
        private const val PREF_ACTIVE_NOTEBOOK = "active_notebook_id"
        private const val PREF_ACTIVE_NOTEBOOK_NAME = "active_notebook_display_name"
        private const val PREF_TOMBSTONES_PREFIX = "deleted_tombstones_"
        private const val PREF_DELETED_PRIMARY_IDS = "deleted_primary_notebook_ids"
        private const val PREF_SHIELD_TREE_URI = "shield_public_tree_uri"
        private const val PREF_LEGACY_MIGRATED_V1 = "legacy_storage_migrated_v1"
        private const val PREF_UPGRADE_CLEANUP_DEKLO_V2 = "upgrade_cleanup_deklo_v2"
        private const val PREF_SHIELD_INITIALIZED_V2 = "shield_backups_seeded_v2"
        private const val PREF_SHIELD_PUBLIC_MIGRATED_V3 = "shield_public_migrated_v3"
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val activeIdChanges by lazy {
        kotlinx.coroutines.flow.MutableStateFlow(prefs.getString(PREF_ACTIVE_NOTEBOOK, "") ?: "")
    }

    var backupManager: NotebookBackupManager? = null

    @Volatile
    private var cachedBaseDir: File? = null

    @Volatile
    private var cachedRootDir: File? = null

    @Volatile
    private var isInitialized: Boolean = false

    private val wordCountCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Int>>()
    private val fileNameSanitizeRegex = Regex("[\\\\/:*?\"<>|]")

    /**
     * Checks if a directory exists or can be created, and is writable and readable.
     */
    private fun isDirWritableAndReadable(dir: File): Boolean {
        return try {
            if (!dir.exists()) {
                if (!dir.mkdirs()) return false
            }
            if (dir.isDirectory && dir.canRead() && dir.canWrite()) {
                val testProbe = File(dir, ".probe_${System.nanoTime()}")
                testProbe.writeText("ok")
                val readOk = testProbe.readText() == "ok"
                testProbe.delete()
                readOk
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Resolves the base `Deklination` directory (`Documents/Deklination/`), falling back to
     * app-specific external or internal storage if public Documents is restricted.
     */
    fun getBaseDeklinationDirectory(): File {
        cachedBaseDir?.let { return it }
        prefs.getString("notebook_base_directory", null)?.let { persisted ->
            return File(persisted).also { cachedBaseDir = it }
        }
        try {
            val publicDocs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            val primaryBase = File(publicDocs, BASE_DEKLINATION_FOLDER)
            if (isDirWritableAndReadable(primaryBase)) {
                prefs.edit().putString("notebook_base_directory", primaryBase.absolutePath).apply()
                cachedBaseDir = primaryBase
                return primaryBase
            }
        } catch (_: Throwable) {}

        try {
            val appExtDocs = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
            if (appExtDocs != null) {
                val fallbackBase = File(appExtDocs, BASE_DEKLINATION_FOLDER)
                if (isDirWritableAndReadable(fallbackBase)) {
                    prefs.edit().putString("notebook_base_directory", fallbackBase.absolutePath).apply()
                    cachedBaseDir = fallbackBase
                    return fallbackBase
                }
            }
        } catch (_: Throwable) {}

        val internalBase = File(context.filesDir, BASE_DEKLINATION_FOLDER)
        try { internalBase.mkdirs() } catch (_: Throwable) {}
        prefs.edit().putString("notebook_base_directory", internalBase.absolutePath).apply()
        cachedBaseDir = internalBase
        return internalBase
    }

    /**
     * Active notebooks subfolder: `Documents/Deklination/Notebooks/`
     */
    fun getNotebooksDirectory(): File {
        val dir = File(getBaseDeklinationDirectory(), NOTEBOOKS_SUBFOLDER)
        if (!dir.exists()) {
            try { dir.mkdirs() } catch (_: Throwable) {}
        }
        return dir
    }

    /**
     * User exports subfolder: `Documents/Deklination/Exports/`
     */
    fun getExportsDirectory(): File {
        val dir = File(getBaseDeklinationDirectory(), EXPORTS_SUBFOLDER)
        if (!dir.exists()) {
            try { dir.mkdirs() } catch (_: Throwable) {}
        }
        return dir
    }

    /**
     * Internal state and backups subfolder: `Documents/Deklination/System_Backups/`
     */
    fun getSystemBackupsDirectory(): File {
        val dir = File(getBaseDeklinationDirectory(), SYSTEM_BACKUPS_SUBFOLDER)
        if (!dir.exists()) {
            try { dir.mkdirs() } catch (_: Throwable) {}
        }
        return dir
    }

    /**
     * User-accessible dedicated System-Backup (Shield) folder under public `Documents/Deklo_Shield_Backups/`,
     * intentionally separated from `Documents/Deklination/` (live notebooks & registry) and not inside
     * app-private `Android/data/` storage so users can browse it in Android's file manager.
     */
    fun getPublicShieldDirectoryFile(): File {
        val publicDocs = try {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        } catch (_: Throwable) {
            null
        }
        return if (publicDocs != null) {
            File(publicDocs, SHIELD_BACKUPS_DIR_NAME)
        } else {
            File(getBaseDeklinationDirectory().parentFile ?: context.filesDir, SHIELD_BACKUPS_DIR_NAME)
        }
    }

    fun getShieldTreeUri(): Uri? {
        val raw = prefs.getString(PREF_SHIELD_TREE_URI, null)?.trim().orEmpty()
        if (raw.isBlank()) return null
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return null
        val hasPerm = runCatching {
            context.contentResolver.persistedUriPermissions.any {
                it.uri == uri && it.isReadPermission && it.isWritePermission
            }
        }.getOrDefault(false)
        if (!hasPerm) return null
        val doc = runCatching { DocumentFile.fromTreeUri(context, uri) }.getOrNull()
        return if (doc != null && doc.exists() && doc.isDirectory && doc.canRead()) uri else null
    }

    fun setShieldTreeUri(uri: Uri?) {
        if (uri == null) {
            prefs.edit().remove(PREF_SHIELD_TREE_URI).apply()
        } else {
            prefs.edit().putString(PREF_SHIELD_TREE_URI, uri.toString()).apply()
        }
    }

    fun isDefaultPrimaryInSharedStorage(): Boolean {
        val basePath = getBaseDeklinationDirectory().absolutePath
        val filesPath = context.filesDir.absolutePath
        val extPath = runCatching { context.getExternalFilesDir(null)?.absolutePath }.getOrNull()
        val pkgDataSegment = "/Android/data/${context.packageName}"
        if (basePath.startsWith(filesPath)) return false
        if (extPath != null && basePath.startsWith(extPath)) return false
        if (basePath.contains(pkgDataSegment, ignoreCase = true)) return false
        return true
    }

    fun getAppShieldBackupsDirectory(): File {
        val dir = getPublicShieldDirectoryFile()
        if (!dir.exists()) {
            try { dir.mkdirs() } catch (_: Throwable) {}
        }
        return dir
    }

    fun getAppShieldBackupsDirectoryReadOnly(): File = getPublicShieldDirectoryFile()

    /**
     * Resolves the internal notebook state root directory: `Documents/Deklination/System_Backups/Notizbücher/`
     */
    fun getRootDirectory(): File {
        cachedRootDir?.let { cached ->
            if (cached.exists() && cached.isDirectory) {
                return cached
            }
        }

        val dir = File(getSystemBackupsDirectory(), INTERNAL_NOTEBOOKS_DIR)
        try { dir.mkdirs() } catch (_: Throwable) {}
        cachedRootDir = dir
        return dir
    }

    fun getRootDirectoryReadOnly(): File {
        cachedRootDir?.let { return it }
        return File(File(getBaseDeklinationDirectory(), SYSTEM_BACKUPS_SUBFOLDER), INTERNAL_NOTEBOOKS_DIR)
    }

    /**
     * Synchronizes a single notebook's unified JSON (`Notebook_<Name>.json`) into `Notebooks/`.
     */
    @Synchronized
    fun syncNotebookFileToNotebooksSubfolder(notebookId: String) {
        try {
            if (notebookId.isBlank()) return
            val root = getRootDirectory()
            val folder = File(root, notebookId)
            if (!folder.exists() || !folder.isDirectory) return

            val settingsFile = File(folder, SETTINGS_FILE_NAME)
            val rawSettings = if (settingsFile.exists()) {
                NotebookSettings.fromJson(settingsFile.readText(), fallbackName = notebookId)
            } else {
                NotebookSettings(notebookId = notebookId, notebookName = notebookId)
            }
            val cleanName = ExportSharingManager.stripNotebookPrefix(rawSettings.notebookName.ifBlank { notebookId })
                .trim()
                .ifBlank { "Notizbuch" }
            val settings = rawSettings.copy(notebookId = notebookId, notebookName = cleanName)

            val historyFile = File(folder, HISTORY_FILE_NAME)
            val items = if (historyFile.exists()) {
                parseJsonHistory(historyFile.readText())
            } else {
                emptyList()
            }

            val jsonObj = JSONObject().apply {
                put("version", 2)
                put("notebook_id", notebookId)
                put("notebook_name", cleanName)
                put("notebookName", cleanName)
                put("exported_at", System.currentTimeMillis())
                put("settings", settings.toExportSettingsJson())
                val serializedWords = serializeHistoryToJson(items)
                put("words", serializedWords)
                put("history", serializedWords)
            }

            val notebooksDir = getNotebooksDirectory()
            val targetFileName = ExportSharingManager.buildNotebookFileName(cleanName, defaultName = "Notizbuch")
            val targetFile = File(notebooksDir, targetFileName)
            writeAtomic(targetFile, jsonObj.toString(2))
        } catch (e: Exception) {
            Log.w(TAG, "Failed syncing notebook $notebookId to Notebooks/ subfolder: ${e.message}")
        }
    }

    /**
     * Safely migrates legacy files and folders from the root `Documents/Deklination/` directory
     * into `Notebooks/` and `System_Backups/` once during legacy upgrade.
     * Never re-imports deleted notebooks from leftover files on subsequent launches.
     */
    @Synchronized
    fun migrateLegacyStorageIfNeeded() {
        if (prefs.getBoolean(PREF_LEGACY_MIGRATED_V1, false)) return
        try {
            val baseDir = getBaseDeklinationDirectory()
            val notebooksDir = getNotebooksDirectory()
            val exportsDir = getExportsDirectory()
            val systemBackupsDir = getSystemBackupsDirectory()
            val internalRoot = getRootDirectory()

            notebooksDir.mkdirs()
            exportsDir.mkdirs()
            systemBackupsDir.mkdirs()
            internalRoot.mkdirs()

            // 1. Migrate legacy `Deklination/Notizbücher/` directory into `System_Backups/Notizbücher/` and `Notebooks/`
            val legacyNotizbuecherDir = File(baseDir, INTERNAL_NOTEBOOKS_DIR)
            if (legacyNotizbuecherDir.exists() && legacyNotizbuecherDir.isDirectory &&
                legacyNotizbuecherDir.absolutePath != internalRoot.absolutePath
            ) {
                val legacySubDirs = legacyNotizbuecherDir.listFiles { f -> f.isDirectory } ?: emptyArray()
                var allSubDirsMigrated = true
                for (subDir in legacySubDirs) {
                    try {
                        val cleanId = sanitizeFileName(ExportSharingManager.stripNotebookPrefix(subDir.name))
                            .ifBlank { DEFAULT_NOTEBOOK_ID }
                        val targetSubDir = File(internalRoot, cleanId).apply { mkdirs() }

                        val legacySettings = File(subDir, SETTINGS_FILE_NAME)
                        val targetSettings = File(targetSubDir, SETTINGS_FILE_NAME)
                        if (legacySettings.exists() && legacySettings.length() > 0L) {
                            if (!targetSettings.exists() || targetSettings.length() == 0L) {
                                legacySettings.copyTo(targetSettings, overwrite = true)
                            }
                        }

                        val legacyHistory = File(subDir, HISTORY_FILE_NAME)
                        val targetHistory = File(targetSubDir, HISTORY_FILE_NAME)
                        if (legacyHistory.exists() && legacyHistory.length() > 0L) {
                            val currentTargetText = if (targetHistory.exists()) targetHistory.readText().trim() else ""
                            if (currentTargetText.isEmpty()) {
                                legacyHistory.copyTo(targetHistory, overwrite = true)
                            }
                        }

                        // Sync to active `Notebooks/Notebook_<Name>.json`
                        syncNotebookFileToNotebooksSubfolder(cleanId)
                    } catch (e: Exception) {
                        allSubDirsMigrated = false
                        Log.w(TAG, "Error migrating legacy notebook dir ${subDir.name}: ${e.message}")
                    }
                }
                if (allSubDirsMigrated) {
                    legacyNotizbuecherDir.deleteRecursively()
                }
            }

            // 2. Migrate root `.json` files in `Documents/Deklination/`
            val rootJsonFiles = baseDir.listFiles { f ->
                f.isFile && f.name.endsWith(".json", ignoreCase = true)
            } ?: emptyArray()

            for (rootFile in rootJsonFiles) {
                try {
                    val fileName = rootFile.name
                    val rawText = rootFile.readText(Charsets.UTF_8).trim()
                    if (rawText.isEmpty()) {
                        rootFile.delete()
                        continue
                    }

                    val isValidJson = try {
                        if (rawText.startsWith("[")) {
                            JSONArray(rawText)
                            true
                        } else if (rawText.startsWith("{")) {
                            JSONObject(rawText)
                            true
                        } else false
                    } catch (_: Exception) {
                        false
                    }

                    if (!isValidJson) continue

                    if (fileName.equals(HISTORY_FILE_NAME, ignoreCase = true) ||
                        fileName.equals(SETTINGS_FILE_NAME, ignoreCase = true)
                    ) {
                        // Internal state file -> move to System_Backups/
                        val targetSysFile = File(systemBackupsDir, fileName)
                        val archiveDest = if (!targetSysFile.exists() || targetSysFile.length() == 0L) {
                            targetSysFile
                        } else {
                            val existingText = try { targetSysFile.readText(Charsets.UTF_8).trim() } catch (_: Exception) { "" }
                            if ((existingText.isEmpty() || existingText == "[]") && rawText != "[]") {
                                targetSysFile
                            } else {
                                File(systemBackupsDir, "legacy_root_$fileName")
                            }
                        }
                        val tmp = File(systemBackupsDir, ".tmp_${System.nanoTime()}.json")
                        tmp.writeText(rawText, Charsets.UTF_8)
                        if (tmp.exists() && tmp.length() > 0L) {
                            tmp.copyTo(archiveDest, overwrite = true)
                            tmp.delete()
                            if (archiveDest.exists() && archiveDest.length() > 0L) {
                                rootFile.delete()
                            }
                        } else {
                            tmp.delete()
                        }
                    } else {
                        // Root notebook `.json` file (e.g. `A1.1.json` or `Notebook_A1.1.json`)
                        val parsed = parseImportedJson(rawText, fileName)
                        if (parsed is ImportedJsonResult.SingleNotebook) {
                            val cleanName = ExportSharingManager.stripNotebookPrefix(parsed.detectedName)
                                .ifBlank { ExportSharingManager.stripNotebookPrefix(fileName) }
                                .ifBlank { DEFAULT_NOTEBOOK_ID }
                            val safeFolderId = sanitizeFileName(cleanName).ifBlank { DEFAULT_NOTEBOOK_ID }
                            val nbDir = File(internalRoot, safeFolderId).apply { mkdirs() }
                            val nbSettingsFile = File(nbDir, SETTINGS_FILE_NAME)
                            val nbHistoryFile = File(nbDir, HISTORY_FILE_NAME)

                            if (!nbSettingsFile.exists() || nbSettingsFile.length() == 0L) {
                                val finalSettings = (parsed.settings ?: NotebookSettings(notebookName = cleanName))
                                    .copy(notebookName = cleanName)
                                nbSettingsFile.writeText(finalSettings.toJson(), Charsets.UTF_8)
                            }
                            val existingHistoryText = if (nbHistoryFile.exists()) nbHistoryFile.readText().trim() else ""
                            if (existingHistoryText.isEmpty()) {
                                nbHistoryFile.writeText(serializeHistoryToJson(parsed.words).toString(2), Charsets.UTF_8)
                            }

                            syncNotebookFileToNotebooksSubfolder(safeFolderId)
                        }

                        // Move old root copy into System_Backups/ and verify before deleting from root
                        val backupArchive = File(systemBackupsDir, fileName)
                        val tmp = File(systemBackupsDir, ".tmp_${System.nanoTime()}.json")
                        tmp.writeText(rawText, Charsets.UTF_8)
                        if (tmp.exists() && tmp.length() > 0L) {
                            tmp.copyTo(backupArchive, overwrite = true)
                            tmp.delete()
                            val targetNotebookFile = File(
                                notebooksDir,
                                ExportSharingManager.buildNotebookFileName(fileName)
                            )
                            if (backupArchive.exists() && backupArchive.length() > 0L &&
                                (!targetNotebookFile.exists() || targetNotebookFile.length() > 0L)
                            ) {
                                rootFile.delete()
                            }
                        } else {
                            tmp.delete()
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error migrating root file ${rootFile.name}: ${e.message}")
                }
            }

            // 3. Check `Notebooks/` subfolder for any existing `.json` files (both `Notebook_<Name>.json` and legacy `<Name>.json`)
            val notebookJsonFiles = notebooksDir.listFiles { f ->
                f.isFile && f.name.endsWith(".json", ignoreCase = true) && !f.name.startsWith(".")
            } ?: emptyArray()

            for (nbFile in notebookJsonFiles) {
                try {
                    val rawText = nbFile.readText(Charsets.UTF_8).trim()
                    if (rawText.isEmpty()) continue
                    val parsed = parseImportedJson(rawText, nbFile.name)
                    if (parsed is ImportedJsonResult.SingleNotebook) {
                        val cleanName = ExportSharingManager.stripNotebookPrefix(parsed.detectedName)
                            .ifBlank { ExportSharingManager.stripNotebookPrefix(nbFile.name) }
                            .ifBlank { DEFAULT_NOTEBOOK_ID }
                        val safeFolderId = sanitizeFileName(cleanName).ifBlank { DEFAULT_NOTEBOOK_ID }
                        val nbDir = File(internalRoot, safeFolderId).apply { mkdirs() }
                        val nbSettingsFile = File(nbDir, SETTINGS_FILE_NAME)
                        val nbHistoryFile = File(nbDir, HISTORY_FILE_NAME)

                        if (!nbSettingsFile.exists() || nbSettingsFile.length() == 0L) {
                            val finalSettings = (parsed.settings ?: NotebookSettings(notebookName = cleanName))
                                .copy(notebookName = cleanName)
                            nbSettingsFile.writeText(finalSettings.toJson(), Charsets.UTF_8)
                        }
                        val existingHistoryText = if (nbHistoryFile.exists()) nbHistoryFile.readText().trim() else ""
                        if ((existingHistoryText.isEmpty()) && parsed.words.isNotEmpty()) {
                            nbHistoryFile.writeText(serializeHistoryToJson(parsed.words).toString(2), Charsets.UTF_8)
                        }

                        val expectedFileName = ExportSharingManager.buildNotebookFileName(cleanName, defaultName = DEFAULT_NOTEBOOK_ID)
                        if (!nbFile.name.equals(expectedFileName, ignoreCase = true)) {
                            // Legacy unprefixed file inside Notebooks/ -> create Notebook_<Name>.json and move legacy copy to System_Backups/
                            syncNotebookFileToNotebooksSubfolder(safeFolderId)
                            val newPrefixedFile = File(notebooksDir, expectedFileName)
                            if (newPrefixedFile.exists() && newPrefixedFile.length() > 0L) {
                                nbFile.copyTo(File(systemBackupsDir, nbFile.name), overwrite = true)
                                nbFile.delete()
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error inspecting notebook file ${nbFile.name}: ${e.message}")
                }
            }
            // 4. Consolidate only confirmed phantom duplicate folders (e.g. `Notebook_A1.1` alongside `A1.1`)
            consolidateDuplicateNotebookDirectories(internalRoot, systemBackupsDir)
        } catch (e: Exception) {
            Log.w(TAG, "Storage migration note: ${e.message}")
        } finally {
            prefs.edit().putBoolean(PREF_LEGACY_MIGRATED_V1, true).apply()
        }
    }

    private val duplicateSuffixRegex = Regex("""(?:\s*_\d+|\s*\(\d+\))+$""")

    // Preserves literal numeric prefixes (such as "2 · Name") and only strips internal "Notebook_" prefix.
    fun stripDuplicateNotebookSuffix(rawName: String): String =
        ExportSharingManager.stripNotebookPrefix(rawName).trim()

    /**
     * Consolidates only confirmed app-created phantom duplicate directories (such as `Notebook_<Name>` alongside `<Name>`),
     * never merging distinct user/imported notebooks or stripping `"2 · "` prefixes.
     */
    private fun consolidateDuplicateNotebookDirectories(internalRoot: File, systemBackupsDir: File) {
        val dirs = internalRoot.listFiles { f -> f.isDirectory } ?: return
        if (dirs.size <= 1) return

        val savedActiveId = prefs.getString(PREF_ACTIVE_NOTEBOOK, null)
        val grouped = dirs.groupBy { dir ->
            val rawSettings = try {
                val sf = File(dir, SETTINGS_FILE_NAME)
                if (sf.exists()) NotebookSettings.fromJson(sf.readText(), fallbackName = dir.name)
                else null
            } catch (_: Throwable) {
                null
            }
            val explicitId = rawSettings?.notebookId?.trim().orEmpty()
            val isPrefixedPhantom = dir.name.startsWith(ExportSharingManager.NOTEBOOK_FILE_PREFIX, ignoreCase = true)
            if (isPrefixedPhantom) {
                ExportSharingManager.stripNotebookPrefix(dir.name).trim().lowercase(Locale.ROOT)
            } else if (explicitId.isNotBlank()) {
                "id::$explicitId"
            } else {
                "dir::${dir.name.trim().lowercase(Locale.ROOT)}"
            }
        }

        for ((key, group) in grouped) {
            if (group.size <= 1) continue
            // Only consolidate if at least one directory is a confirmed prefixed phantom (`Notebook_<X>`) or shares identical notebookId
            if (!key.startsWith("id::") && group.none { it.name.startsWith(ExportSharingManager.NOTEBOOK_FILE_PREFIX, true) }) {
                continue
            }
            val canonicalDir = group.maxByOrNull { dir ->
                val isActiveBonus = if (dir.name == savedActiveId) 1_000_000_000L else 0L
                val isUnprefixedBonus = if (!dir.name.startsWith(ExportSharingManager.NOTEBOOK_FILE_PREFIX, ignoreCase = true)) 10_000_000L else 0L
                val hf = File(dir, HISTORY_FILE_NAME)
                val sizeBonus = if (hf.exists()) hf.length().coerceAtMost(1_000_000L) else 0L
                isActiveBonus + isUnprefixedBonus + sizeBonus + (dir.lastModified() / 1000L)
            } ?: continue

            val canonicalWords = loadNotebookHistoryLocalOnly(canonicalDir.name).toMutableList()
            var mergedWords = canonicalWords.toList()
            for (dupDir in group) {
                if (dupDir.absolutePath == canonicalDir.absolutePath) continue
                try {
                    val dupWords = loadNotebookHistoryLocalOnly(dupDir.name)
                    if (dupWords.isNotEmpty()) {
                        mergedWords = mergeItemsCumulatively(mergedWords, dupWords)
                        val archiveFile = File(systemBackupsDir, "archived_${dupDir.name}_$HISTORY_FILE_NAME")
                        File(dupDir, HISTORY_FILE_NAME).takeIf { it.exists() && it.length() > 0L }?.copyTo(archiveFile, overwrite = true)
                    }
                    if (savedActiveId == dupDir.name) {
                        prefs.edit().putString(PREF_ACTIVE_NOTEBOOK, canonicalDir.name).apply()
                    }
                    dupDir.deleteRecursively()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed consolidating duplicate dir ${dupDir.name}: ${e.message}")
                }
            }

            try {
                val sf = File(canonicalDir, SETTINGS_FILE_NAME)
                if (sf.exists()) {
                    val currentSettings = NotebookSettings.fromJson(sf.readText(), fallbackName = canonicalDir.name)
                    val cleanCanonicalName = ExportSharingManager.stripNotebookPrefix(
                        currentSettings.notebookName.ifBlank { canonicalDir.name }
                    ).trim().ifBlank { canonicalDir.name }
                    val updated = currentSettings.copy(
                        notebookId = currentSettings.notebookId.ifBlank { canonicalDir.name },
                        notebookName = cleanCanonicalName
                    )
                    sf.writeText(updated.toJson(), Charsets.UTF_8)
                }
            } catch (_: Throwable) {}

            if (mergedWords.size > canonicalWords.size) {
                saveNotebookHistoryLocalOnly(canonicalDir.name, mergedWords)
            } else {
                syncNotebookFileToNotebooksSubfolder(canonicalDir.name)
            }
        }
    }

    private fun ensureNotebookIdsPopulated(root: File) {
        val dirs = try { root.listFiles { f -> f.isDirectory } ?: emptyArray() } catch (_: Throwable) { emptyArray() }
        for (dir in dirs) {
            try {
                val settingsFile = File(dir, SETTINGS_FILE_NAME)
                if (settingsFile.exists()) {
                    val current = NotebookSettings.fromJson(settingsFile.readText(), fallbackName = dir.name)
                    if (current.notebookId.isBlank()) {
                        writeAtomic(settingsFile, current.copy(notebookId = dir.name).toJson())
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun upgradeCleanupAllgemeinPlaceholderIfConfirmed(root: File) {
        if (prefs.getBoolean(PREF_UPGRADE_CLEANUP_DEKLO_V2, false)) return
        try {
            val dirs = try { root.listFiles { f -> f.isDirectory } ?: emptyArray() } catch (_: Throwable) { emptyArray() }
            for (dir in dirs) {
                if (!dir.name.equals(DEFAULT_NOTEBOOK_ID, ignoreCase = true)) continue
                val settingsFile = File(dir, SETTINGS_FILE_NAME)
                val settings = if (settingsFile.exists()) {
                    runCatching { NotebookSettings.fromJson(settingsFile.readText(), fallbackName = dir.name) }.getOrNull()
                } else null

                val hasCustomSettings = settings != null && (
                    settings.notebookId.isNotBlank() ||
                        (settings.notebookName.isNotBlank() && !settings.notebookName.equals(DEFAULT_NOTEBOOK_ID, ignoreCase = true)) ||
                        settings.customApiKey.isNotBlank() ||
                        settings.openRouterApiKey.isNotBlank() ||
                        settings.storageFolderUri.isNotBlank() ||
                        settings.themeMode != "auto" ||
                        (settings.themeColorId.isNotBlank() && settings.themeColorId != "Dunkelblau" && settings.themeColorId != "Schiefer") ||
                        settings.ttsSpeed != 1.0f ||
                        settings.bodyFontSize != 9.0f ||
                        settings.headerFontSize != 10.5f ||
                        settings.bodyColorHex != "#1F2937" ||
                        settings.headerColorHex != "#1E3A8A" ||
                        settings.fontFamilyName != "Roboto"
                    )
                if (hasCustomSettings) continue

                val historyItems = runCatching { loadNotebookHistoryLocalOnly(dir.name) }.getOrNull() ?: continue
                if (historyItems.isNotEmpty()) continue

                val notebooksFile = File(getNotebooksDirectory(), ExportSharingManager.buildNotebookFileName(DEFAULT_NOTEBOOK_ID, defaultName = DEFAULT_NOTEBOOK_ID))
                if (notebooksFile.exists() && notebooksFile.length() > 0L) {
                    val nbWords = runCatching {
                        val rootObj = JSONObject(notebooksFile.readText())
                        val arr = rootObj.optJSONArray("words") ?: rootObj.optJSONArray("history")
                        arr?.length() ?: 0
                    }.getOrDefault(-1)
                    if (nbWords != 0) continue
                }

                // Confirmed empty app-generated Allgemein placeholder -> clean removal
                dir.deleteRecursively()
                notebooksFile.delete()
                File(getNotebooksDirectory(), "${DEFAULT_NOTEBOOK_ID}.json").delete()
                if (prefs.getString(PREF_ACTIVE_NOTEBOOK, null)?.equals(dir.name, ignoreCase = true) == true) {
                    prefs.edit().remove(PREF_ACTIVE_NOTEBOOK).remove(PREF_ACTIVE_NOTEBOOK_NAME).apply()
                    activeIdChanges.value = ""
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Upgrade cleanup check note: ${e.message}")
        } finally {
            prefs.edit().putBoolean(PREF_UPGRADE_CLEANUP_DEKLO_V2, true).apply()
        }
    }

    private fun seedAppShieldBackupsOnce(root: File) {
        if (!prefs.getBoolean(PREF_SHIELD_PUBLIC_MIGRATED_V3, false)) {
            try {
                // One-time non-destructive migration of older app-private shield_backups -> public Deklo_Shield_Backups
                val legacyDirs = listOfNotNull(
                    runCatching { context.getExternalFilesDir(LEGACY_PRIVATE_SHIELD_DIR_NAME) }.getOrNull(),
                    File(context.filesDir, LEGACY_PRIVATE_SHIELD_DIR_NAME)
                )
                for (legacyDir in legacyDirs) {
                    if (!legacyDir.exists() || !legacyDir.isDirectory) continue
                    val files = legacyDir.listFiles { f ->
                        f.isFile && f.name.endsWith(".json", ignoreCase = true) && !f.name.startsWith(".")
                    } ?: continue
                    for (legacyFile in files) {
                        val text = runCatching { legacyFile.readText(Charsets.UTF_8).trim() }.getOrNull()
                            ?.takeIf { it.isNotEmpty() } ?: continue
                        val parsedId = runCatching {
                            if (text.startsWith("{")) {
                                val r = JSONObject(text)
                                r.optString("notebook_id", "").ifBlank {
                                    r.optJSONObject("settings")?.optString("notebookId", "").orEmpty()
                                }
                            } else ""
                        }.getOrDefault("")
                        if (parsedId.isNotBlank() && !hasSystemBackupForNotebook(parsedId)) {
                            writeShieldContent(legacyFile.name, parsedId, text)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Public shield migration note: ${e.message}")
            } finally {
                prefs.edit().putBoolean(PREF_SHIELD_PUBLIC_MIGRATED_V3, true).apply()
            }
        }
        if (prefs.getBoolean(PREF_SHIELD_INITIALIZED_V2, false)) return
        try {
            val dirs = try { root.listFiles { f -> f.isDirectory } ?: emptyArray() } catch (_: Throwable) { emptyArray() }
            for (dir in dirs) {
                val id = dir.name
                if (!hasSystemBackupForNotebook(id)) {
                    val items = loadNotebookHistoryLocalOnly(id)
                    saveSystemBackupHistory(id, items)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Shield seed note: ${e.message}")
        } finally {
            prefs.edit().putBoolean(PREF_SHIELD_INITIALIZED_V2, true).apply()
        }
    }

    /**
     * Initializes directory structure and runs one-time upgrades without creating
     * a fake saved default notebook when the user has 0 saved notebooks.
     */
    @Synchronized
    fun ensureInitialized() {
        if (isInitialized) return
        val root = getRootDirectory()
        migrateLegacyStorageIfNeeded()
        upgradeCleanupAllgemeinPlaceholderIfConfirmed(root)
        ensureNotebookIdsPopulated(root)
        seedAppShieldBackupsOnce(root)

        val remainingDirs = try {
            root.listFiles { file -> file.isDirectory } ?: emptyArray()
        } catch (_: Exception) {
            emptyArray()
        }

        if (remainingDirs.isEmpty()) {
            prefs.edit()
                .remove(PREF_ACTIVE_NOTEBOOK)
                .remove(PREF_ACTIVE_NOTEBOOK_NAME)
                .apply()
            activeIdChanges.value = ""
        } else {
            val saved = prefs.getString(PREF_ACTIVE_NOTEBOOK, null)
            if (saved.isNullOrBlank() || !File(root, saved).exists()) {
                val first = remainingDirs.sortedBy { it.name.lowercase(Locale.ROOT) }.first()
                setActiveNotebookId(first.name)
            }
        }
        isInitialized = true
    }

    fun getActiveNotebookId(): String {
        ensureInitialized()
        val saved = prefs.getString(PREF_ACTIVE_NOTEBOOK, null)?.trim().orEmpty()
        if (saved.isNotBlank()) {
            val folder = File(getRootDirectory(), saved)
            if (folder.exists() && folder.isDirectory) {
                return saved
            }
        }
        val firstAvailable = listAllNotebooks().firstOrNull()?.id.orEmpty()
        if (firstAvailable.isNotBlank()) {
            setActiveNotebookId(firstAvailable)
        } else {
            prefs.edit()
                .remove(PREF_ACTIVE_NOTEBOOK)
                .remove(PREF_ACTIVE_NOTEBOOK_NAME)
                .apply()
            activeIdChanges.value = ""
        }
        return firstAvailable
    }

    fun setActiveNotebookId(id: String) {
        val folder = File(getRootDirectory(), id)
        if (folder.exists() && folder.isDirectory) {
            val settingsFile = File(folder, SETTINGS_FILE_NAME)
            val displayName = if (settingsFile.exists()) {
                try {
                    val raw = NotebookSettings.fromJson(settingsFile.readText(), fallbackName = id).notebookName
                    ExportSharingManager.stripNotebookPrefix(raw).trim().ifBlank {
                        ExportSharingManager.stripNotebookPrefix(id).trim().ifBlank { id }
                    }
                } catch (_: Throwable) {
                    ExportSharingManager.stripNotebookPrefix(id).trim().ifBlank { id }
                }
            } else {
                ExportSharingManager.stripNotebookPrefix(id).trim().ifBlank { id }
            }
            prefs.edit()
                .putString(PREF_ACTIVE_NOTEBOOK, id)
                .putString(PREF_ACTIVE_NOTEBOOK_NAME, displayName)
                .apply()
            activeIdChanges.value = id
        }
    }

    /**
     * Synchronously peeks at persisted primary notebook directories without blocking on migrations
     * or disk writes, so cold start never flashes the empty "Deklo" placeholder when saved notebooks exist
     * or while loading is still in progress.
     */
    fun getQuickInitialPrimarySnapshot(): PrimaryNotebooksStartupSnapshot {
        val savedId = prefs.getString(PREF_ACTIVE_NOTEBOOK, null)?.trim()
        val savedName = prefs.getString(PREF_ACTIVE_NOTEBOOK_NAME, null)?.trim()

        val candidateRoots = buildList {
            prefs.getString("notebook_base_directory", null)?.let { persisted ->
                add(File(persisted, "$SYSTEM_BACKUPS_SUBFOLDER/$INTERNAL_NOTEBOOKS_DIR"))
            }
            cachedRootDir?.let { add(it) }
            try {
                val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                add(File(pub, ROOT_FOLDER_NAME))
            } catch (_: Throwable) {}
            try {
                context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)?.let { ext ->
                    add(File(ext, ROOT_FOLDER_NAME))
                }
            } catch (_: Throwable) {}
            add(File(context.filesDir, ROOT_FOLDER_NAME))
        }.distinctBy { it.absolutePath }

        val existingRoot = candidateRoots.firstOrNull { it.exists() && it.isDirectory }
            ?: return PrimaryNotebooksStartupSnapshot(
                loadState = PrimaryNotebooksLoadState.LOADING,
                notebooks = emptyList(),
                activeNotebook = null
            )

        if (!existingRoot.canRead()) {
            return PrimaryNotebooksStartupSnapshot(
                loadState = PrimaryNotebooksLoadState.UNAVAILABLE,
                notebooks = emptyList(),
                activeNotebook = null,
                unavailableReason = existingRoot.absolutePath
            )
        }

        val allDirs = try {
            existingRoot.listFiles { f -> f.isDirectory }
        } catch (_: Throwable) {
            null
        } ?: return PrimaryNotebooksStartupSnapshot(
            loadState = PrimaryNotebooksLoadState.UNAVAILABLE,
            notebooks = emptyList(),
            activeNotebook = null,
            unavailableReason = existingRoot.absolutePath
        )

        if (allDirs.isEmpty()) {
            return PrimaryNotebooksStartupSnapshot(
                loadState = PrimaryNotebooksLoadState.LOADING,
                notebooks = emptyList(),
                activeNotebook = null
            )
        }

        val upgradeCleanupDone = prefs.getBoolean(PREF_UPGRADE_CLEANUP_DEKLO_V2, false)
        val filteredDirs = allDirs.filter { dir ->
            if (!upgradeCleanupDone && dir.name.equals(DEFAULT_NOTEBOOK_ID, ignoreCase = true) && allDirs.size == 1) {
                val hf = File(dir, HISTORY_FILE_NAME)
                val isEmptyHistory = !hf.exists() || runCatching { hf.readText().trim() }
                    .getOrDefault("").let { it.isEmpty() || it == "[]" }
                !isEmptyHistory
            } else {
                true
            }
        }

        if (filteredDirs.isEmpty()) {
            return PrimaryNotebooksStartupSnapshot(
                loadState = PrimaryNotebooksLoadState.LOADING,
                notebooks = emptyList(),
                activeNotebook = null
            )
        }

        val notebooks = filteredDirs.mapNotNull { dir ->
            try {
                val settingsFile = File(dir, SETTINGS_FILE_NAME)
                val isSavedMatch = !savedId.isNullOrBlank() &&
                    (dir.name == savedId || dir.name.equals(savedId, ignoreCase = true))
                val fallbackDisplay = ExportSharingManager.stripNotebookPrefix(
                    if (isSavedMatch && !savedName.isNullOrBlank()) savedName else dir.name
                ).trim().ifBlank { dir.name }
                val rawSettings = if (settingsFile.exists()) {
                    try {
                        NotebookSettings.fromJson(settingsFile.readText(), fallbackName = fallbackDisplay)
                    } catch (_: Throwable) {
                        NotebookSettings(notebookId = dir.name, notebookName = fallbackDisplay)
                    }
                } else {
                    NotebookSettings(notebookId = dir.name, notebookName = fallbackDisplay)
                }
                val cleanDisplayName = ExportSharingManager.stripNotebookPrefix(
                    rawSettings.notebookName.ifBlank { fallbackDisplay }
                ).trim().ifBlank { fallbackDisplay }
                val hf = File(dir, HISTORY_FILE_NAME)
                Notebook(
                    id = dir.name,
                    name = cleanDisplayName,
                    lastModified = maxOf(dir.lastModified(), settingsFile.lastModified(), hf.lastModified()),
                    wordCount = 0,
                    settings = rawSettings.copy(
                        notebookId = rawSettings.notebookId.ifBlank { dir.name },
                        notebookName = cleanDisplayName
                    )
                )
            } catch (_: Throwable) {
                null
            }
        }.sortedWith(
            compareByDescending<Notebook> { !savedId.isNullOrBlank() && (it.id == savedId || it.id.equals(savedId, ignoreCase = true)) }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name.trim() }
        )

        if (notebooks.isEmpty()) {
            return PrimaryNotebooksStartupSnapshot(
                loadState = PrimaryNotebooksLoadState.LOADING,
                notebooks = emptyList(),
                activeNotebook = null
            )
        }

        val resolvedActive = if (!savedId.isNullOrBlank()) {
            notebooks.firstOrNull { it.id == savedId || it.id.equals(savedId, ignoreCase = true) }
                ?: notebooks.first()
        } else {
            notebooks.first()
        }

        return PrimaryNotebooksStartupSnapshot(
            loadState = PrimaryNotebooksLoadState.LOADED,
            notebooks = notebooks,
            activeNotebook = resolvedActive
        )
    }

    fun getQuickInitialActiveNotebookOrNull(): Notebook? = getQuickInitialPrimarySnapshot().activeNotebook

    fun getQuickInitialActiveNotebook(): Notebook? = getQuickInitialActiveNotebookOrNull()

    fun generateNotebookId(): String {
        val root = getRootDirectory()
        while (true) {
            val candidate = "nb_${java.util.UUID.randomUUID().toString().replace("-", "").take(10)}"
            if (!File(root, candidate).exists()) return candidate
        }
    }

    /**
     * Trims surrounding whitespace and resolves a unique notebook name using case-insensitive matching.
     * Existing saved notebooks remain untouched; duplicates get the next available `"2 · Name"` prefix.
     */
    fun buildNumericDuplicateName(rawName: String, existingNamesLower: Set<String>): String {
        val cleanBase = ExportSharingManager.stripNotebookPrefix(rawName).trim().ifBlank { "Notizbuch" }
        if (!existingNamesLower.contains(cleanBase.lowercase(Locale.ROOT))) {
            return cleanBase
        }
        var counter = 2
        while (true) {
            val candidate = "$counter · $cleanBase"
            if (!existingNamesLower.contains(candidate.lowercase(Locale.ROOT))) {
                return candidate
            }
            counter++
        }
    }

    /**
     * Reads all Primary notebooks from the authoritative registry, returning `null` if the
     * primary registry directory exists but cannot be read (distinct from a confirmed empty list).
     */
    @Synchronized
    fun readAllPrimaryNotebooksOrNull(): List<Notebook>? {
        ensureInitialized()
        val root = getRootDirectory()
        if (!root.exists() || !root.isDirectory || !root.canRead()) {
            return null
        }
        val dirs = try {
            root.listFiles { file -> file.isDirectory }
        } catch (_: Throwable) {
            null
        } ?: return null
        if (dirs.isEmpty()) return emptyList()

        val activePrefId = prefs.getString(PREF_ACTIVE_NOTEBOOK, null)
        return dirs.mapNotNull { dir ->
            try {
                val settingsFile = File(dir, SETTINGS_FILE_NAME)
                val fallbackDisplay = ExportSharingManager.stripNotebookPrefix(dir.name).trim().ifBlank { dir.name }
                val rawSettings = if (settingsFile.exists()) {
                    NotebookSettings.fromJson(settingsFile.readText(), fallbackName = fallbackDisplay)
                } else {
                    NotebookSettings(notebookId = dir.name, notebookName = fallbackDisplay)
                }
                val cleanDisplayName = ExportSharingManager.stripNotebookPrefix(
                    rawSettings.notebookName.ifBlank { fallbackDisplay }
                ).trim().ifBlank { fallbackDisplay }
                val settings = rawSettings.copy(
                    notebookId = rawSettings.notebookId.ifBlank { dir.name },
                    notebookName = cleanDisplayName
                )

                val historyFile = File(dir, HISTORY_FILE_NAME)
                val wordCount = if (historyFile.exists()) {
                    val stamp = historyFile.lastModified() xor (historyFile.length() shl 16)
                    val cacheKey = historyFile.absolutePath
                    val cachedEntry = wordCountCache[cacheKey]
                    if (cachedEntry != null && cachedEntry.first == stamp) {
                        cachedEntry.second
                    } else {
                        val content = historyFile.readText().trim()
                        val count = if (content.isNotEmpty() && content != "[]") {
                            try {
                                JSONArray(content).length()
                            } catch (_: Exception) {
                                0
                            }
                        } else 0
                        wordCountCache[cacheKey] = stamp to count
                        count
                    }
                } else 0

                Notebook(
                    id = dir.name,
                    name = cleanDisplayName,
                    lastModified = maxOf(dir.lastModified(), settingsFile.lastModified(), historyFile.lastModified()),
                    wordCount = wordCount,
                    settings = settings
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error reading notebook directory: ${dir.name}", e)
                null
            }
        }.sortedWith(
            compareByDescending<Notebook> { it.id == activePrefId }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name.trim() }
        )
    }

    /**
     * Startup loader that reconciles the authoritative primary registry (`System_Backups/Notizbücher/`)
     * and configured primary storage (`Documents/Deklination/Notebooks/` + any external folder marked Primary).
     * Never reads External Backup folders (`!isPrimary`) or Shield backups into the primary list.
     */
    @Synchronized
    fun loadPrimaryNotebooksStartupSnapshot(
        backupManager: NotebookBackupManager? = this.backupManager
    ): PrimaryNotebooksStartupSnapshot {
        ensureInitialized()
        val initialRegistry = readAllPrimaryNotebooksOrNull()
            ?: return PrimaryNotebooksStartupSnapshot(
                loadState = PrimaryNotebooksLoadState.UNAVAILABLE,
                notebooks = emptyList(),
                activeNotebook = null,
                unavailableReason = getRootDirectoryReadOnly().absolutePath
            )

        val baseDir = getBaseDeklinationDirectory()
        val notebooksDir = File(baseDir, NOTEBOOKS_SUBFOLDER)
        val localBaseUnreadable = !baseDir.exists() || !baseDir.isDirectory || !baseDir.canRead()
        val localPrimaryUnreadable = localBaseUnreadable || (
            notebooksDir.exists() && (
                !notebooksDir.isDirectory ||
                    !notebooksDir.canRead() ||
                    runCatching { notebooksDir.listFiles() }.getOrNull() == null
                )
            )

        if (!localPrimaryUnreadable && notebooksDir.exists() && notebooksDir.isDirectory) {
            val localCandidates = scanDiscoverableLocalPrimaryCandidates()
            for (candidate in localCandidates) {
                val path = candidate.absoluteFilePath ?: continue
                val raw = runCatching { File(path).readText(Charsets.UTF_8) }.getOrNull() ?: continue
                recognizeDiscoveredPrimaryCandidate(candidate, raw)
            }
        }

        var externalPrimaryUnreachable = false
        var externalPrimaryLabel: String? = null
        if (backupManager != null) {
            val extScan = backupManager.scanExternalPrimaryStartupCandidates()
            externalPrimaryLabel = extScan.folderLabel
            if (!extScan.isReachable) {
                externalPrimaryUnreachable = true
            } else {
                val existingNow = readAllPrimaryNotebooksOrNull().orEmpty()
                val knownIds = existingNow.map { it.id }.toMutableSet()
                val knownNames = existingNow.map { it.name.trim().lowercase(Locale.ROOT) }.toMutableSet()
                for ((candidate, rawJson) in extScan.candidates) {
                    if (isPrimaryNotebookTombstoned(candidate.notebookId)) continue
                    val normName = candidate.displayName.trim().lowercase(Locale.ROOT)
                    if (candidate.notebookId in knownIds || normName in knownNames) continue
                    val registered = recognizeDiscoveredPrimaryCandidate(candidate, rawJson)
                    if (registered != null) {
                        knownIds.add(registered.id)
                        knownNames.add(registered.name.trim().lowercase(Locale.ROOT))
                    }
                }
            }
        }

        val finalRegistry = readAllPrimaryNotebooksOrNull()
            ?: return PrimaryNotebooksStartupSnapshot(
                loadState = PrimaryNotebooksLoadState.UNAVAILABLE,
                notebooks = emptyList(),
                activeNotebook = null,
                unavailableReason = getRootDirectoryReadOnly().absolutePath
            )

        if (finalRegistry.isEmpty() && (localPrimaryUnreadable || externalPrimaryUnreachable)) {
            return PrimaryNotebooksStartupSnapshot(
                loadState = PrimaryNotebooksLoadState.UNAVAILABLE,
                notebooks = emptyList(),
                activeNotebook = null,
                unavailableReason = externalPrimaryLabel ?: notebooksDir.absolutePath
            )
        }

        if (finalRegistry.isEmpty()) {
            prefs.edit()
                .remove(PREF_ACTIVE_NOTEBOOK)
                .remove(PREF_ACTIVE_NOTEBOOK_NAME)
                .apply()
            activeIdChanges.value = ""
            return PrimaryNotebooksStartupSnapshot(
                loadState = PrimaryNotebooksLoadState.LOADED,
                notebooks = emptyList(),
                activeNotebook = null
            )
        }

        val savedActiveId = prefs.getString(PREF_ACTIVE_NOTEBOOK, null)?.trim().orEmpty()
        val savedActiveName = prefs.getString(PREF_ACTIVE_NOTEBOOK_NAME, null)?.trim().orEmpty()
        val resolvedActive = finalRegistry.find { it.id == savedActiveId }
            ?: finalRegistry.find { it.id.equals(savedActiveId, ignoreCase = true) }
            ?: finalRegistry.find { savedActiveName.isNotBlank() && it.name.trim().equals(savedActiveName, ignoreCase = true) }
            ?: finalRegistry.first()
        prefs.edit()
            .putString(PREF_ACTIVE_NOTEBOOK, resolvedActive.id)
            .putString(PREF_ACTIVE_NOTEBOOK_NAME, resolvedActive.name)
            .apply()
        activeIdChanges.value = resolvedActive.id

        return PrimaryNotebooksStartupSnapshot(
            loadState = PrimaryNotebooksLoadState.LOADED,
            notebooks = finalRegistry,
            activeNotebook = resolvedActive
        )
    }

    /**
     * Lists all Primary notebooks found in the root directory.
     * Never auto-creates a saved "Allgemein" or "Deklo" notebook when empty.
     * Preserves distinct notebooks and `"2 · Name"` prefixes intact.
     */
    @Synchronized
    fun listAllNotebooks(): List<Notebook> = readAllPrimaryNotebooksOrNull() ?: emptyList()

    fun getActiveNotebook(): Notebook? {
        val all = listAllNotebooks()
        if (all.isEmpty()) {
            prefs.edit()
                .remove(PREF_ACTIVE_NOTEBOOK)
                .remove(PREF_ACTIVE_NOTEBOOK_NAME)
                .apply()
            activeIdChanges.value = ""
            return null
        }
        val activeId = getActiveNotebookId()
        val resolved = all.find { it.id == activeId }
            ?: all.find { it.id.equals(activeId, ignoreCase = true) }
            ?: all.first()
        prefs.edit()
            .putString(PREF_ACTIVE_NOTEBOOK, resolved.id)
            .putString(PREF_ACTIVE_NOTEBOOK_NAME, resolved.name)
            .apply()
        return resolved
    }

    /**
     * Creates a new notebook with an immutable internal ID and atomic files,
     * applying `"2 · Name"` numbering on duplicate display names.
     * Rolls back cleanly if initial writes fail.
     */
    @Synchronized
    fun createNotebook(
        name: String,
        initialThemeColorId: String = "Schiefer",
        themeMode: String = "auto",
        baseSettings: NotebookSettings? = null
    ): Notebook {
        ensureInitialized()
        val root = getRootDirectory()
        val inheritedSettings = baseSettings ?: runCatching {
            val currentActiveId = prefs.getString(PREF_ACTIVE_NOTEBOOK, null)
            if (!currentActiveId.isNullOrBlank()) loadNotebookSettings(currentActiveId) else null
        }.getOrNull()

        val rawDisplay = ExportSharingManager.stripNotebookPrefix(name.trim()).ifBlank { "Neues Notizbuch" }
        val existingDisplayNames = listAllNotebooks().map { it.name.trim().lowercase(Locale.ROOT) }.toSet()
        val finalDisplay = buildNumericDuplicateName(rawDisplay, existingDisplayNames)

        val notebookId = generateNotebookId()
        val folder = File(root, notebookId)
        try {
            if (!folder.mkdirs() && !folder.isDirectory) {
                throw java.io.IOException("Failed creating directory $notebookId")
            }

            val settings = (inheritedSettings ?: NotebookSettings()).copy(
                notebookId = notebookId,
                notebookName = finalDisplay,
                themeColorId = initialThemeColorId,
                themeMode = themeMode
            )

            writeAtomic(File(folder, SETTINGS_FILE_NAME), settings.toJson())
            writeAtomic(File(folder, HISTORY_FILE_NAME), "[]")
            clearDeletedPrimaryTombstone(notebookId)
            setActiveNotebookId(notebookId)
            syncNotebookFileToNotebooksSubfolder(notebookId)
            saveSystemBackupHistory(notebookId, emptyList())

            val notebook = Notebook(
                id = notebookId,
                name = settings.notebookName,
                lastModified = System.currentTimeMillis(),
                wordCount = 0,
                settings = settings
            )

            backupManager?.backupSingleNotebookNow(notebookId)
            return notebook
        } catch (e: Exception) {
            runCatching { folder.deleteRecursively() }
            throw e
        }
    }

    /**
     * Renames a notebook's display name in metadata and export/backup filenames while keeping
     * its internal [notebookId] strictly immutable. Rejects blank names or duplicates.
     */
    @Synchronized
    fun renameNotebookWithResult(notebookId: String, newName: String): RenameNotebookResult {
        ensureInitialized()
        val trimmedNew = ExportSharingManager.stripNotebookPrefix(newName.trim()).trim()
        if (trimmedNew.isBlank()) {
            return RenameNotebookResult.InvalidName
        }

        val all = listAllNotebooks()
        val target = all.find { it.id == notebookId }
            ?: all.find { it.id.equals(notebookId, ignoreCase = true) }
            ?: return RenameNotebookResult.Failure("Notizbuch nicht gefunden")

        val hasConflict = all.any {
            it.id != target.id && it.name.trim().equals(trimmedNew, ignoreCase = true)
        }
        if (hasConflict) {
            return RenameNotebookResult.DuplicateNameConflict(trimmedNew)
        }

        val effectiveId = target.id
        val oldDisplayName = target.name
        val root = getRootDirectory()
        val targetFolder = File(root, effectiveId)
        if (!targetFolder.exists() || !targetFolder.isDirectory) {
            return RenameNotebookResult.Failure("Notizbuchordner existiert nicht")
        }

        val settingsFile = File(targetFolder, SETTINGS_FILE_NAME)
        val currentSettings = if (settingsFile.exists()) {
            runCatching {
                NotebookSettings.fromJson(settingsFile.readText(), fallbackName = oldDisplayName)
            }.getOrDefault(target.settings)
        } else {
            target.settings
        }

        val updatedSettings = currentSettings.copy(
            notebookId = effectiveId,
            notebookName = trimmedNew
        )
        try {
            writeAtomic(settingsFile, updatedSettings.toJson())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write updated settings.json on rename", e)
            return RenameNotebookResult.Failure(e.localizedMessage ?: "Umbenennen fehlgeschlagen")
        }

        if (getActiveNotebookId() == effectiveId) {
            prefs.edit().putString(PREF_ACTIVE_NOTEBOOK_NAME, trimmedNew).apply()
        }

        // Update Notebooks/Notebook_<Name>.json safely without deleting unrelated notebooks
        try {
            val notebooksDir = getNotebooksDirectory()
            val oldNotebookFileName = ExportSharingManager.buildNotebookFileName(oldDisplayName, defaultName = "Notizbuch")
            val newNotebookFileName = ExportSharingManager.buildNotebookFileName(trimmedNew, defaultName = "Notizbuch")
            syncNotebookFileToNotebooksSubfolder(effectiveId)
            if (!oldNotebookFileName.equals(newNotebookFileName, ignoreCase = true)) {
                val otherUsesOldName = all.any { it.id != effectiveId && it.name.trim().equals(oldDisplayName.trim(), ignoreCase = true) }
                if (!otherUsesOldName) {
                    File(notebooksDir, oldNotebookFileName).delete()
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed updating Notebooks/ file on rename", e)
        }

        // Update Shield backup metadata/filename for this exact notebookId without losing entries
        try {
            renameAppShieldBackup(effectiveId, oldDisplayName, trimmedNew)
        } catch (e: Throwable) {
            Log.w(TAG, "Failed updating shield backup on rename", e)
        }

        // Update external backup folders preserving isolated entries
        try {
            backupManager?.onNotebookRenamed(oldDisplayName, effectiveId, trimmedNew)
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to mirror notebook rename in backup manager", e)
        }

        val refreshed = listAllNotebooks().find { it.id == effectiveId }
            ?: target.copy(name = trimmedNew, settings = updatedSettings)
        return RenameNotebookResult.Success(refreshed)
    }

    @Synchronized
    fun renameNotebook(notebookId: String, newName: String): Notebook? {
        return when (val result = renameNotebookWithResult(notebookId, newName)) {
            is RenameNotebookResult.Success -> result.notebook
            else -> getActiveNotebook()
        }
    }

    private fun loadDeletedPrimaryIds(): MutableSet<String> {
        val raw = prefs.getString(PREF_DELETED_PRIMARY_IDS, null) ?: return linkedSetOf()
        return try {
            val arr = JSONArray(raw)
            val out = linkedSetOf<String>()
            for (i in 0 until arr.length()) {
                val id = arr.optString(i).trim()
                if (id.isNotBlank()) out.add(id)
            }
            out
        } catch (_: Throwable) {
            linkedSetOf()
        }
    }

    private fun saveDeletedPrimaryIds(ids: Set<String>) {
        val arr = JSONArray()
        ids.forEach { arr.put(it) }
        prefs.edit().putString(PREF_DELETED_PRIMARY_IDS, arr.toString()).commit()
    }

    @Synchronized
    fun markPrimaryNotebookDeleted(notebookId: String) {
        if (notebookId.isBlank()) return
        val ids = loadDeletedPrimaryIds()
        if (ids.add(notebookId)) {
            saveDeletedPrimaryIds(ids)
        }
    }

    @Synchronized
    fun clearDeletedPrimaryTombstone(notebookId: String) {
        if (notebookId.isBlank()) return
        val ids = loadDeletedPrimaryIds()
        if (ids.remove(notebookId)) {
            saveDeletedPrimaryIds(ids)
        }
    }

    fun isPrimaryNotebookTombstoned(notebookId: String): Boolean {
        if (notebookId.isBlank()) return false
        return notebookId in loadDeletedPrimaryIds()
    }

    private fun notebooksFileMatchesNotebook(
        file: File,
        notebookId: String,
        notebookName: String,
        allNotebooks: List<Notebook>
    ): Boolean {
        if (!file.exists() || !file.isFile) return false
        return try {
            val text = file.readText(Charsets.UTF_8).trim()
            if (text.startsWith("{")) {
                val obj = JSONObject(text)
                val fileNbId = obj.optString("notebook_id", "").ifBlank {
                    obj.optJSONObject("settings")?.optString("notebookId", "").orEmpty()
                }
                if (fileNbId.isNotBlank()) {
                    return fileNbId == notebookId
                }
            }
            val otherSharesName = allNotebooks.any {
                it.id != notebookId && it.name.trim().equals(notebookName.trim(), ignoreCase = true)
            }
            if (otherSharesName) return false
            val stripped = ExportSharingManager.stripNotebookPrefix(
                file.name.removeSuffix(".json").removeSuffix(".JSON")
            )
            stripped.equals(notebookName.trim(), ignoreCase = true) ||
                stripped.equals(notebookId.trim(), ignoreCase = true)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Deletes ONLY the target saved notebook's files from primary storage for its exact [notebookId]
     * after verifying deletion permission, and verifies physical deletion succeeded.
     * NEVER deletes Shield or external backup copies, and NEVER auto-creates "Allgemein" or "Deklo".
     */
    @Synchronized
    fun deleteNotebookWithVerification(notebookId: String): DeleteNotebookResult {
        ensureInitialized()
        val bm = backupManager
        if (bm != null && !bm.getDeletionPermissionState().isGranted) {
            return DeleteNotebookResult.PermissionRequired(bm.getDeletionPermissionState())
        }

        val root = getRootDirectory()
        val all = listAllNotebooks()
        val targetNb = all.find { it.id == notebookId }
            ?: all.find { it.id.equals(notebookId, ignoreCase = true) }
            ?: return DeleteNotebookResult.Failure("Notizbuch nicht gefunden")
        val effectiveId = targetNb.id
        val nbName = targetNb.name

        // 1. If an external Primary folder is configured, delete the primary file there first & verify
        if (bm != null) {
            val externalPrimaryDeleted = bm.deletePrimaryNotebookInExternalFolder(effectiveId, nbName)
            if (!externalPrimaryDeleted) {
                return DeleteNotebookResult.Failure("Externer Primärordner konnte nicht aktualisiert werden")
            }
        }

        // 2. Delete the target notebook's internal directory & verify physical deletion
        val folder = File(root, effectiveId)
        if (folder.exists()) {
            val deletedDir = folder.deleteRecursively()
            if (!deletedDir || folder.exists()) {
                return DeleteNotebookResult.Failure("Primärordner konnte nicht gelöscht werden")
            }
        }

        // 3. Delete the corresponding file(s) in Notebooks/ for this exact notebookId & verify
        try {
            val notebooksDir = getNotebooksDirectory()
            val nbFiles = notebooksDir.listFiles { f -> f.isFile && f.name.endsWith(".json", true) } ?: emptyArray()
            val expectedFileName = ExportSharingManager.buildNotebookFileName(nbName, defaultName = "Notizbuch")
            val legacyFileName = "${ExportSharingManager.sanitizeFileName(nbName, defaultName = "Notizbuch")}.json"
            for (f in nbFiles) {
                if (f.name.equals(expectedFileName, true) || f.name.equals(legacyFileName, true)) {
                    if (notebooksFileMatchesNotebook(f, effectiveId, nbName, all)) {
                        if (!f.delete() || f.exists()) {
                            return DeleteNotebookResult.Failure("Notizbuchdatei ${f.name} konnte nicht gelöscht werden")
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            return DeleteNotebookResult.Failure(e.localizedMessage ?: "Löschfehler")
        }

        // Record primary deletion tombstone so read-only Sync does not silently revive it
        markPrimaryNotebookDeleted(effectiveId)

        // Clear deletion tombstones for this deleted notebook ID
        prefs.edit().remove("$PREF_TOMBSTONES_PREFIX$effectiveId").apply()

        // Cancel pending backup debounce jobs ONLY — NEVER delete Shield or external backups!
        bm?.onNotebookDeleted(effectiveId, nbName)

        // Select remaining saved notebook, or leave active selection empty (Deklo UI placeholder)
        val remaining = listAllNotebooks()
        val currentActive = prefs.getString(PREF_ACTIVE_NOTEBOOK, null)
        if (remaining.isEmpty()) {
            prefs.edit()
                .remove(PREF_ACTIVE_NOTEBOOK)
                .remove(PREF_ACTIVE_NOTEBOOK_NAME)
                .apply()
            activeIdChanges.value = ""
        } else if (currentActive == null || currentActive.equals(effectiveId, ignoreCase = true) || !File(root, currentActive).exists()) {
            setActiveNotebookId(remaining.first().id)
        }

        return DeleteNotebookResult.Success
    }

    @Synchronized
    fun deleteNotebook(notebookId: String): Boolean {
        return deleteNotebookWithVerification(notebookId) is DeleteNotebookResult.Success
    }

    /**
     * Saves settings for the currently active notebook.
     */
    @Synchronized
    fun saveActiveSettings(settings: NotebookSettings): Boolean {
        return saveNotebookSettings(getActiveNotebookId(), settings)
    }

    @Synchronized
    fun loadNotebookSettings(notebookId: String): NotebookSettings {
        val cleanFallback = ExportSharingManager.stripNotebookPrefix(notebookId).ifBlank { notebookId }
        val folder = File(getRootDirectory(), notebookId)
        val file = File(folder, SETTINGS_FILE_NAME)
        if (!file.exists()) return NotebookSettings(notebookName = cleanFallback)
        return try {
            val parsed = NotebookSettings.fromJson(file.readText(), fallbackName = cleanFallback)
            parsed.copy(
                notebookName = ExportSharingManager.stripNotebookPrefix(parsed.notebookName).ifBlank { cleanFallback }
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error loading notebook settings for $notebookId", e)
            NotebookSettings(notebookName = cleanFallback)
        }
    }

    @Synchronized
    fun saveNotebookSettings(notebookId: String, settings: NotebookSettings): Boolean {
        return try {
            val cleanName = ExportSharingManager.stripNotebookPrefix(settings.notebookName).ifBlank {
                ExportSharingManager.stripNotebookPrefix(notebookId).ifBlank { DEFAULT_NOTEBOOK_ID }
            }
            val cleanSettings = settings.copy(notebookName = cleanName)
            val folder = File(getRootDirectory(), notebookId)
            folder.mkdirs()
            val file = File(folder, SETTINGS_FILE_NAME)
            file.writeText(cleanSettings.toJson())
            syncNotebookFileToNotebooksSubfolder(notebookId)
            backupManager?.scheduleBackup(notebookId)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error saving notebook settings", e)
            false
        }
    }

    /**
     * Normalized deduplication key for comparing history entries by word/sentence and grammatical type.
     */
    fun normalizeHistoryKey(word: String, type: String): String {
        return "${word.trim().lowercase()}_${type.trim().lowercase()}"
    }

    /**
     * Loads the per-notebook timestamped single-item deletion tombstones (`normalizedKey -> deletedAtMillis`).
     */
    @Synchronized
    fun loadDeletionTombstones(notebookId: String): Map<String, Long> {
        val raw = prefs.getString("$PREF_TOMBSTONES_PREFIX$notebookId", null) ?: return emptyMap()
        return try {
            val obj = JSONObject(raw)
            val map = LinkedHashMap<String, Long>(obj.length())
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val ts = obj.optLong(k, 0L)
                if (k.isNotBlank() && ts > 0L) {
                    map[k] = ts
                }
            }
            map
        } catch (_: Exception) {
            emptyMap()
        }
    }

    @Synchronized
    private fun saveDeletionTombstones(notebookId: String, map: Map<String, Long>) {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        prefs.edit().putString("$PREF_TOMBSTONES_PREFIX$notebookId", obj.toString()).commit()
    }

    @Synchronized
    fun recordDeletionTombstone(notebookId: String, key: String, deletedAt: Long) {
        if (key.isBlank() || deletedAt <= 0L) return
        val current = loadDeletionTombstones(notebookId).toMutableMap()
        val existing = current[key] ?: 0L
        if (deletedAt > existing) {
            current[key] = deletedAt
            saveDeletionTombstones(notebookId, current)
        }
    }

    @Synchronized
    fun clearDeletionTombstone(notebookId: String, key: String) {
        if (key.isBlank()) return
        val current = loadDeletionTombstones(notebookId)
        if (key !in current) return
        val updated = current.toMutableMap()
        updated.remove(key)
        saveDeletionTombstones(notebookId, updated)
    }

    @Synchronized
    fun clearDeletionTombstones(notebookId: String, keys: Collection<String>) {
        if (keys.isEmpty()) return
        val current = loadDeletionTombstones(notebookId)
        if (current.isEmpty()) return
        val updated = current.toMutableMap()
        var changed = false
        for (k in keys) {
            if (updated.remove(k) != null) changed = true
        }
        if (changed) {
            saveDeletionTombstones(notebookId, updated)
        }
    }

    fun filterByTombstones(
        items: List<WordHistoryEntity>,
        tombstones: Map<String, Long>
    ): List<WordHistoryEntity> {
        if (tombstones.isEmpty() || items.isEmpty()) return items
        return items.filterNot { item ->
            val key = normalizeHistoryKey(item.word, item.type)
            val deletedAt = tombstones[key] ?: return@filterNot false
            item.timestamp <= deletedAt
        }
    }

    /**
     * Cumulatively merges `incomingItems` into `existingItems` without losing existing entries
     * and without creating duplicates. When matching keys exist, strictly newer timestamps win
     * so stale records never overwrite newer ones (unless [preferIncomingOnEqualTimestamp] is true
     * or the manual translation of [editedTranslationKey] was explicitly edited).
     */
    fun mergeItemsCumulatively(
        existingItems: List<WordHistoryEntity>,
        incomingItems: List<WordHistoryEntity>,
        editedTranslationKey: String? = null,
        preferIncomingOnEqualTimestamp: Boolean = false
    ): List<WordHistoryEntity> {
        val retained = existingItems.associateByTo(LinkedHashMap()) { normalizeHistoryKey(it.word, it.type) }
        val added = LinkedHashMap<String, WordHistoryEntity>()
        val usedIds = retained.values.mapTo(HashSet()) { it.id }
        var nextId = usedIds.maxOrNull() ?: 0L
        for (item in incomingItems) {
            if (item.word.isBlank() || item.word.trim().equals("null", ignoreCase = true)) continue
            val key = normalizeHistoryKey(item.word, item.type)
            val previous = retained[key] ?: added[key]
            if (previous == null) {
                val id = if (item.id > 0 && usedIds.add(item.id)) item.id else {
                    do { nextId++ } while (!usedIds.add(nextId))
                    nextId
                }
                added[key] = item.copy(id = id)
            } else {
                val incomingWins = if (preferIncomingOnEqualTimestamp) {
                    item.timestamp >= previous.timestamp
                } else {
                    item.timestamp > previous.timestamp
                }
                val base = if (incomingWins) item else previous
                val other = if (incomingWins) previous else item
                val resolvedManual = when {
                    key == editedTranslationKey -> item.manualTranslation
                    incomingWins -> item.manualTranslation.ifBlank { previous.manualTranslation }
                    else -> previous.manualTranslation.ifBlank { item.manualTranslation }
                }
                val updated = base.copy(
                    id = previous.id,
                    timestamp = base.timestamp,
                    data = base.data.ifBlank { other.data },
                    rawJsonResult = base.rawJsonResult.ifBlank { other.rawJsonResult },
                    meaningEnglish = base.meaningEnglish.ifBlank { other.meaningEnglish },
                    translationLanguage = base.translationLanguage.ifBlank { other.translationLanguage },
                    manualTranslation = resolvedManual,
                    gender = base.gender.ifBlank { other.gender },
                    genderArticle = base.genderArticle.ifBlank { other.genderArticle }
                )
                if (key in retained) retained[key] = updated else added[key] = updated
            }
        }
        return added.values + retained.values
    }

    @Synchronized
    internal fun currentNotebookHistory(id: String): List<WordHistoryEntity> = loadNotebookHistory(id)

    /**
     * Reconciles a notebook's live history across local storage, designated external primary storage,
     * and optional live in-memory/Room items for the active notebook using newest-wins resolution
     * minus active single-item deletion tombstones. Preserves intentional Clear All empty state.
     */
    @Synchronized
    fun reconcileNotebookPrimaryHistory(
        notebookId: String,
        liveRoomItems: List<WordHistoryEntity>? = null
    ): List<WordHistoryEntity> {
        val tombstones = loadDeletionTombstones(notebookId)
        val localItems = filterByTombstones(loadNotebookHistoryLocalOnly(notebookId), tombstones)
        val externalPrimary = backupManager?.loadHistoryFromPrimaryIfReachable(notebookId)
            ?.let { filterByTombstones(it, tombstones) }
        val roomFiltered = if (notebookId == getActiveNotebookId() && liveRoomItems != null) {
            filterByTombstones(liveRoomItems, tombstones)
        } else {
            null
        }

        // Preserve intentional Clear All state when local & external primary are both empty and Room has nothing newer.
        if (localItems.isEmpty() && (externalPrimary == null || externalPrimary.isEmpty()) &&
            (roomFiltered == null || roomFiltered.isEmpty())
        ) {
            return emptyList()
        }

        var reconciled = localItems
        if (!externalPrimary.isNullOrEmpty()) {
            reconciled = mergeItemsCumulatively(reconciled, externalPrimary)
        }
        if (!roomFiltered.isNullOrEmpty()) {
            reconciled = mergeItemsCumulatively(reconciled, roomFiltered)
        }
        return reconciled
    }

    internal fun mergeImportedHistory(entries: List<WordHistoryEntity>): List<WordHistoryEntity> =
        mergeItemsCumulatively(emptyList(), entries.sortedBy { it.timestamp })
            .sortedByDescending { it.timestamp }

    private fun writeAtomic(file: File, content: String) {
        val atomicFile = android.util.AtomicFile(file)
        val stream = atomicFile.startWrite()
        try {
            stream.write(content.toByteArray(Charsets.UTF_8))
            atomicFile.finishWrite(stream)
        } catch (e: Exception) {
            atomicFile.failWrite(stream)
            throw e
        }
    }

    /**
     * Resolves the display name of a notebook by ID without triggering full recursive initialization.
     */
    private fun resolveCleanNotebookDisplayName(notebookId: String): String {
        val folder = File(getRootDirectory(), notebookId)
        val settingsFile = File(folder, SETTINGS_FILE_NAME)
        val rawName = if (settingsFile.exists()) {
            try {
                NotebookSettings.fromJson(settingsFile.readText(), fallbackName = notebookId).notebookName
            } catch (_: Throwable) {
                notebookId
            }
        } else {
            notebookId
        }
        return ExportSharingManager.stripNotebookPrefix(rawName.ifBlank { notebookId }).ifBlank { DEFAULT_NOTEBOOK_ID }
    }

    private fun buildShieldFileName(cleanName: String, notebookId: String): String {
        val safeName = ExportSharingManager.sanitizeFileName(cleanName, defaultName = "Notizbuch")
        val safeId = ExportSharingManager.sanitizeFileName(notebookId, defaultName = "id")
        return "Notebook_${safeName}__${safeId}.json"
    }

    private data class ShieldDiskRecord(
        val fileName: String,
        val lastModified: Long,
        val rawText: String
    )

    private fun readShieldRecordsFromDiskReadOnly(): List<ShieldDiskRecord> {
        val records = mutableListOf<ShieldDiskRecord>()
        val seenNames = HashSet<String>()

        // 1. User-granted SAF tree URI for Deklo_Shield_Backups (reads all files including external copies)
        val treeUri = getShieldTreeUri()
        if (treeUri != null) {
            val docDir = runCatching { DocumentFile.fromTreeUri(context, treeUri) }.getOrNull()
            if (docDir != null && docDir.exists() && docDir.isDirectory && docDir.canRead()) {
                val docs = runCatching { docDir.listFiles() }.getOrDefault(emptyArray())
                for (doc in docs) {
                    val name = doc.name ?: continue
                    if (!doc.isFile || !name.endsWith(".json", ignoreCase = true) || name.startsWith(".")) continue
                    val raw = runCatching {
                        context.contentResolver.openInputStream(doc.uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    }.getOrNull()?.trim().orEmpty()
                    if (raw.isNotEmpty() && seenNames.add(name.lowercase(Locale.ROOT))) {
                        records.add(ShieldDiskRecord(name, doc.lastModified(), raw))
                    }
                }
                return records
            }
        }

        // 2. Direct java.io.File scan of Documents/Deklo_Shield_Backups/
        val shieldDir = getPublicShieldDirectoryFile()
        if (shieldDir.exists() && shieldDir.isDirectory && shieldDir.canRead()) {
            val files = runCatching {
                shieldDir.listFiles { f ->
                    f.isFile && f.name.endsWith(".json", ignoreCase = true) && !f.name.startsWith(".")
                } ?: emptyArray()
            }.getOrDefault(emptyArray())
            for (file in files) {
                val raw = runCatching { file.readText(Charsets.UTF_8).trim() }.getOrNull().orEmpty()
                if (raw.isNotEmpty() && seenNames.add(file.name.lowercase(Locale.ROOT))) {
                    records.add(ShieldDiskRecord(file.name, file.lastModified(), raw))
                }
            }
        }

        // 3. Android 10+ MediaStore.Files query for Documents/Deklo_Shield_Backups/ (handles scoped storage)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val collection = MediaStore.Files.getContentUri("external")
                val projection = arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.DATE_MODIFIED,
                    MediaStore.MediaColumns.RELATIVE_PATH
                )
                val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
                val args = arrayOf("%$SHIELD_BACKUPS_DIR_NAME%")
                context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                    val modCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(nameCol) ?: continue
                        if (!name.endsWith(".json", ignoreCase = true) || name.startsWith(".")) continue
                        if (!seenNames.add(name.lowercase(Locale.ROOT))) continue
                        val rowId = cursor.getLong(idCol)
                        val rowUri = android.content.ContentUris.withAppendedId(collection, rowId)
                        val raw = runCatching {
                            context.contentResolver.openInputStream(rowUri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        }.getOrNull()?.trim().orEmpty()
                        if (raw.isNotEmpty()) {
                            records.add(ShieldDiskRecord(name, cursor.getLong(modCol) * 1000L, raw))
                        }
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "MediaStore shield scan note: ${e.message}")
            }
        }

        return records
    }

    private fun extractNotebookIdFromRawJson(text: String): String {
        val trimmed = text.trim()
        if (!trimmed.startsWith("{")) return ""
        return runCatching {
            val root = JSONObject(trimmed)
            root.optString("notebook_id", "").ifBlank {
                root.optJSONObject("settings")?.optString("notebookId", "").orEmpty()
            }.trim()
        }.getOrDefault("")
    }

    private fun findShieldRecordForNotebook(notebookId: String): ShieldDiskRecord? {
        if (notebookId.isBlank()) return null
        val records = readShieldRecordsFromDiskReadOnly()
        records.firstOrNull { extractNotebookIdFromRawJson(it.rawText) == notebookId }?.let { return it }
        val suffixMatch = "__${ExportSharingManager.sanitizeFileName(notebookId, defaultName = "id")}.json"
        return records.firstOrNull { it.fileName.endsWith(suffixMatch, ignoreCase = true) }
    }

    fun hasSystemBackupForNotebook(notebookId: String): Boolean {
        if (notebookId.isBlank()) return false
        return findShieldRecordForNotebook(notebookId) != null
    }

    private fun writeShieldContent(targetFileName: String, notebookId: String, jsonContent: String): Boolean {
        // 1. Prefer user-granted SAF tree if configured
        val treeUri = getShieldTreeUri()
        if (treeUri != null) {
            val docDir = runCatching { DocumentFile.fromTreeUri(context, treeUri) }.getOrNull()
            if (docDir != null && docDir.exists() && docDir.canWrite()) {
                val existingDoc = findExistingShieldDoc(docDir, notebookId, targetFileName)
                if (existingDoc != null && existingDoc.name != targetFileName) {
                    runCatching { existingDoc.renameTo(targetFileName) }
                }
                val doc = existingDoc ?: docDir.createFile("application/json", targetFileName)
                if (doc != null) {
                    val ok = runCatching {
                        context.contentResolver.openOutputStream(doc.uri, "wt")?.use {
                            it.write(jsonContent.toByteArray(Charsets.UTF_8))
                        } != null
                    }.getOrDefault(false)
                    if (ok) {
                        backupManager?.acknowledgeShieldFile(doc.name ?: targetFileName)
                        return true
                    }
                }
            }
        }

        // 2. Direct java.io.File write to Documents/Deklo_Shield_Backups/ if writable
        val shieldDir = getPublicShieldDirectoryFile()
        if (isDirWritableAndReadable(shieldDir)) {
            val existing = findExistingShieldFile(shieldDir, notebookId, targetFileName)
            val destination = if (existing != null && existing.name != targetFileName) {
                val renamed = File(shieldDir, targetFileName)
                if (existing.renameTo(renamed)) renamed else existing
            } else {
                existing ?: File(shieldDir, targetFileName)
            }
            writeAtomic(destination, jsonContent)
            val wroteOk = destination.exists() && destination.length() > 0L
            if (wroteOk) {
                backupManager?.acknowledgeShieldFile(destination.name)
            }
            return wroteOk
        }

        // 3. Android 10+ MediaStore.Files inside public Documents/Deklo_Shield_Backups/
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return try {
                val collection = MediaStore.Files.getContentUri("external")
                val existingRecord = findShieldRecordForNotebook(notebookId)
                val queryName = existingRecord?.fileName ?: targetFileName
                val existingUri = findMediaStoreUri(collection, queryName)
                if (existingUri != null) {
                    if (queryName != targetFileName) {
                        val renameValues = ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, targetFileName)
                        }
                        runCatching { context.contentResolver.update(existingUri, renameValues, null, null) }
                    }
                    val updatedOk = context.contentResolver.openOutputStream(existingUri, "wt")?.use {
                        it.write(jsonContent.toByteArray(Charsets.UTF_8))
                    } != null
                    if (updatedOk) {
                        backupManager?.acknowledgeShieldFile(targetFileName)
                    }
                    updatedOk
                } else {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, targetFileName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                        put(
                            MediaStore.MediaColumns.RELATIVE_PATH,
                            "${Environment.DIRECTORY_DOCUMENTS}/$SHIELD_BACKUPS_DIR_NAME"
                        )
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val inserted = context.contentResolver.insert(collection, values) ?: return false
                    try {
                        context.contentResolver.openOutputStream(inserted, "wt")?.use {
                            it.write(jsonContent.toByteArray(Charsets.UTF_8))
                        } ?: throw java.io.IOException("Null output stream")
                        val publish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                        context.contentResolver.update(inserted, publish, null, null)
                        backupManager?.acknowledgeShieldFile(targetFileName)
                        true
                    } catch (e: Throwable) {
                        runCatching { context.contentResolver.delete(inserted, null, null) }
                        false
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "MediaStore shield write failed: ${e.message}")
                false
            }
        }

        return false
    }

    private fun findMediaStoreUri(collection: Uri, displayName: String): Uri? {
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
        val args = arrayOf("%$SHIELD_BACKUPS_DIR_NAME%", displayName)
        return context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                android.content.ContentUris.withAppendedId(collection, id)
            } else null
        }
    }

    private fun findExistingShieldDoc(dir: DocumentFile, notebookId: String, targetName: String): DocumentFile? {
        val docs = runCatching { dir.listFiles() }.getOrDefault(emptyArray())
        for (doc in docs) {
            val name = doc.name ?: continue
            if (!doc.isFile || !name.endsWith(".json", ignoreCase = true)) continue
            val raw = runCatching {
                context.contentResolver.openInputStream(doc.uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            }.getOrNull().orEmpty()
            if (extractNotebookIdFromRawJson(raw) == notebookId) return doc
        }
        val suffix = "__${ExportSharingManager.sanitizeFileName(notebookId, defaultName = "id")}.json"
        return docs.firstOrNull { it.name?.endsWith(suffix, ignoreCase = true) == true }
            ?: dir.findFile(targetName)
    }

    private fun findExistingShieldFile(dir: File, notebookId: String, targetName: String): File? {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json", ignoreCase = true) && !f.name.startsWith(".") }
            ?: return null
        for (file in files) {
            val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
            if (extractNotebookIdFromRawJson(raw) == notebookId) return file
        }
        val suffix = "__${ExportSharingManager.sanitizeFileName(notebookId, defaultName = "id")}.json"
        return files.firstOrNull { it.name.endsWith(suffix, ignoreCase = true) }
            ?: files.firstOrNull { it.name.equals(targetName, ignoreCase = true) }
    }

    private fun renameAppShieldBackup(notebookId: String, oldDisplayName: String, newDisplayName: String) {
        val existingRecord = findShieldRecordForNotebook(notebookId)
        val existingWords = if (existingRecord != null) {
            parseBackupSnapshotContent(existingRecord.rawText, existingRecord.fileName).first
        } else {
            loadNotebookHistoryLocalOnly(notebookId)
        }
        val settings = loadNotebookSettings(notebookId).copy(notebookId = notebookId, notebookName = newDisplayName)
        val serializedWords = serializeHistoryToJson(existingWords)
        val jsonObj = JSONObject().apply {
            put("version", 2)
            put("notebook_id", notebookId)
            put("notebook_name", newDisplayName)
            put("notebookName", newDisplayName)
            put("exported_at", System.currentTimeMillis())
            put("settings", settings.toExportSettingsJson())
            put("words", serializedWords)
            put("history", serializedWords)
        }
        val targetFileName = buildShieldFileName(newDisplayName, notebookId)
        writeShieldContent(targetFileName, notebookId, jsonObj.toString(2))
    }

    /**
     * Loads the shield backup history for a notebook from Deklo's public Shield directory (`Documents/Deklo_Shield_Backups/`).
     */
    @Synchronized
    fun loadSystemBackupHistory(notebookId: String = getActiveNotebookId()): List<WordHistoryEntity> {
        if (notebookId.isBlank()) return emptyList()
        val record = findShieldRecordForNotebook(notebookId) ?: return emptyList()
        return parseBackupSnapshotContent(record.rawText, record.fileName).first
    }

    /**
     * Writes the shield backup file for a saved notebook keyed by its immutable [notebookId].
     */
    @Synchronized
    fun saveSystemBackupHistory(notebookId: String, items: List<WordHistoryEntity>): Boolean {
        if (notebookId.isBlank()) return false
        val rootDir = getRootDirectoryReadOnly()
        if (!File(rootDir, notebookId).exists()) return false
        return try {
            val cleanName = resolveCleanNotebookDisplayName(notebookId)
            val settings = loadNotebookSettings(notebookId).copy(notebookId = notebookId, notebookName = cleanName)
            val serializedWords = serializeHistoryToJson(items)
            val jsonObj = JSONObject().apply {
                put("version", 2)
                put("notebook_id", notebookId)
                put("notebook_name", cleanName)
                put("notebookName", cleanName)
                put("exported_at", System.currentTimeMillis())
                put("settings", settings.toExportSettingsJson())
                put("words", serializedWords)
                put("history", serializedWords)
            }
            val targetFileName = buildShieldFileName(cleanName, notebookId)
            writeShieldContent(targetFileName, notebookId, jsonObj.toString(2))
        } catch (e: Exception) {
            Log.w(TAG, "Failed saving shield backup history for $notebookId: ${e.message}")
            false
        }
    }

    /**
     * Cumulatively merges `incomingItems` into the app-specific shield backup file for [notebookId].
     */
    @Synchronized
    fun syncInternalBackupCumulatively(
        notebookId: String,
        incomingItems: List<WordHistoryEntity>,
        editedTranslationKey: String? = null,
        preferIncomingOnEqualTimestamp: Boolean = false
    ) {
        if (notebookId.isBlank() || incomingItems.isEmpty()) return
        val tombstones = loadDeletionTombstones(notebookId)
        val existingBackup = filterByTombstones(loadSystemBackupHistory(notebookId), tombstones)
        val merged = filterByTombstones(
            mergeItemsCumulatively(
                existingItems = existingBackup,
                incomingItems = incomingItems,
                editedTranslationKey = editedTranslationKey,
                preferIncomingOnEqualTimestamp = preferIncomingOnEqualTimestamp
            ),
            tombstones
        )
        saveSystemBackupHistory(notebookId, merged)
    }

    /**
     * Deletes a single specific entry from the app-specific shield backup file for [notebookId].
     */
    @Synchronized
    private fun deleteFromInternalSystemBackup(
        notebookId: String,
        id: Long,
        word: String? = null,
        type: String? = null
    ) {
        try {
            val existingBackup = loadSystemBackupHistory(notebookId).toMutableList()
            if (existingBackup.isEmpty()) return
            val removed = existingBackup.removeAll {
                ((word == null || type == null) && it.id == id) || (word != null && type != null &&
                    it.word.trim().equals(word.trim(), ignoreCase = true) &&
                    it.type.trim().equals(type.trim(), ignoreCase = true))
            }
            if (removed) {
                saveSystemBackupHistory(notebookId, existingBackup)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error deleting item from shield backup: ${e.message}")
        }
    }

    /**
     * Loads the search history items for the active notebook (empty list when no saved notebooks exist).
     */
    @Synchronized
    fun loadActiveHistory(): List<WordHistoryEntity> {
        val activeId = getActiveNotebookId()
        if (activeId.isBlank()) return emptyList()
        return loadNotebookHistory(activeId)
    }

    /**
     * Loads the local Primary storage history for a notebook without querying external SAF folders.
     */
    @Synchronized
    fun loadNotebookHistoryLocalOnly(notebookId: String): List<WordHistoryEntity> {
        if (notebookId.isBlank()) return emptyList()
        val folder = File(getRootDirectory(), notebookId)
        val file = File(folder, HISTORY_FILE_NAME)
        if (file.exists() || File(file.path + ".bak").exists()) {
            return try {
                val content = android.util.AtomicFile(file).readFully().toString(Charsets.UTF_8).trim()
                parseJsonHistory(content)
            } catch (e: Exception) {
                Log.e(TAG, "Error loading notebook history for $notebookId", e)
                emptyList()
            }
        }

        return emptyList()
    }

    /**
     * Saves history items directly to local Primary storage (`System_Backups/Notizbücher/<id>/history.json`
     * and `Notebooks/Notebook_<Name>.json`) without triggering external backup jobs.
     */
    @Synchronized
    fun saveNotebookHistoryLocalOnly(notebookId: String, items: List<WordHistoryEntity>): Boolean {
        if (notebookId.isBlank()) return false
        val folder = File(getRootDirectory(), notebookId)
        folder.mkdirs()
        val file = File(folder, HISTORY_FILE_NAME)
        return try {
            val jsonArray = serializeHistoryToJson(items)
            writeAtomic(file, jsonArray.toString(2))
            val stamp = file.lastModified() xor (file.length() shl 16)
            wordCountCache[file.absolutePath] = stamp to items.size
            syncNotebookFileToNotebooksSubfolder(notebookId)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error saving local notebook history for $notebookId", e)
            false
        }
    }

    private fun commitHistory(notebookId: String, items: List<WordHistoryEntity>): Boolean {
        if (notebookId.isBlank()) return false
        backupManager?.commitPrimary(notebookId, items)
        return saveNotebookHistoryLocalOnly(notebookId, items)
    }

    @Synchronized
    fun loadNotebookHistory(notebookId: String): List<WordHistoryEntity> {
        if (notebookId.isBlank()) return emptyList()
        val tombstones = loadDeletionTombstones(notebookId)
        val external = backupManager?.loadHistoryFromPrimary(notebookId)
            ?: return filterByTombstones(loadNotebookHistoryLocalOnly(notebookId), tombstones)
        val filteredExternal = filterByTombstones(external, tombstones)
        if (loadNotebookHistoryLocalOnly(notebookId) != filteredExternal) {
            saveNotebookHistoryLocalOnly(notebookId, filteredExternal)
        }
        return filteredExternal
    }

    /**
     * Saves the search history items to the active notebook.
     */
    @Synchronized
    fun saveActiveHistory(items: List<WordHistoryEntity>, triggerBackup: Boolean = true): Boolean {
        val activeId = getActiveNotebookId()
        if (activeId.isBlank()) return false
        val savedLocal = commitHistory(activeId, items)
        if (!savedLocal) return false
        if (triggerBackup && items.isNotEmpty()) {
            syncInternalBackupCumulatively(activeId, items, preferIncomingOnEqualTimestamp = true)
            backupManager?.scheduleBackup(activeId)
        }
        return savedLocal
    }

    @Synchronized
    fun saveActiveHistoryPrimaryOnly(items: List<WordHistoryEntity>): Boolean {
        val activeId = getActiveNotebookId()
        if (activeId.isBlank()) return false
        return commitHistory(activeId, items)
    }

    @Synchronized
    fun appendOrUpdateItemInActiveHistory(item: WordHistoryEntity, translationEdited: Boolean = false): Boolean {
        val activeId = getActiveNotebookId()
        if (activeId.isBlank()) return false
        return appendOrUpdateItemInNotebook(activeId, item, translationEdited)
    }

    @Synchronized
    fun appendOrUpdateItemInNotebook(notebookId: String, item: WordHistoryEntity, translationEdited: Boolean = false): Boolean {
        if (notebookId.isBlank()) return false
        if (listAllNotebooks().none { it.id == notebookId }) return false
        val activeId = notebookId
        val targetKey = normalizeHistoryKey(item.word, item.type)
        val existingTombstoneAt = loadDeletionTombstones(activeId)[targetKey]
        if (existingTombstoneAt != null) {
            clearDeletionTombstone(activeId, targetKey)
            backupManager?.clearPendingDeletion(activeId, targetKey)
        }
        val effectiveIncomingItem = if (existingTombstoneAt != null && item.timestamp <= existingTombstoneAt) {
            item.copy(timestamp = existingTombstoneAt + 1L)
        } else {
            item
        }

        val items = loadNotebookHistory(notebookId).toMutableList()
        val existingIndex = items.indexOfFirst {
            normalizeHistoryKey(it.word, it.type) == targetKey
        }

        val effectiveItem: WordHistoryEntity
        val saved: Boolean
        if (existingIndex >= 0) {
            val existing = items[existingIndex]
            val effectiveManual = if (translationEdited || effectiveIncomingItem.manualTranslation.isNotBlank()) {
                effectiveIncomingItem.manualTranslation
            } else {
                existing.manualTranslation
            }
            effectiveItem = existing.copy(
                meaningEnglish = effectiveIncomingItem.meaningEnglish.ifBlank { existing.meaningEnglish },
                data = effectiveIncomingItem.data.ifBlank { existing.data },
                rawJsonResult = effectiveIncomingItem.rawJsonResult.ifBlank { existing.rawJsonResult },
                translationLanguage = effectiveIncomingItem.translationLanguage.ifBlank { existing.translationLanguage },
                gender = effectiveIncomingItem.gender.ifBlank { existing.gender },
                genderArticle = effectiveIncomingItem.genderArticle.ifBlank { existing.genderArticle },
                manualTranslation = effectiveManual
            )
            if (effectiveItem != existing) {
                items[existingIndex] = effectiveItem
                saved = commitHistory(activeId, items)
            } else {
                saved = true
            }
        } else {
            val updated = mergeItemsCumulatively(items, listOf(effectiveIncomingItem))
            effectiveItem = updated.first()
            items.clear()
            items.addAll(updated)
            saved = commitHistory(activeId, items)
        }

        if (!saved) return false

        try {
            syncInternalBackupCumulatively(
                notebookId = activeId,
                incomingItems = items,
                editedTranslationKey = targetKey.takeIf { translationEdited },
                preferIncomingOnEqualTimestamp = true
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing shield backup", e)
        }

        try {
            backupManager?.syncEntryAdded(activeId, effectiveItem, fullUpdatedItems = items, editedTranslationKey = targetKey.takeIf { translationEdited })
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing added entry to backups", e)
        }
        return saved
    }

    @Synchronized
    fun deleteItemInActiveHistory(id: Long, word: String? = null, type: String? = null): Boolean {
        val activeId = getActiveNotebookId()
        if (activeId.isBlank()) return false
        val items = loadActiveHistory().toMutableList()
        val matchedPrimary = items.filter {
            ((word == null || type == null) && it.id == id) || (word != null && type != null &&
                it.word.trim().equals(word.trim(), ignoreCase = true) &&
                it.type.trim().equals(type.trim(), ignoreCase = true))
        }
        val sysBackupItems = loadSystemBackupHistory(activeId)
        val matchedBackup = sysBackupItems.filter {
            ((word == null || type == null) && it.id == id) || (word != null && type != null &&
                it.word.trim().equals(word.trim(), ignoreCase = true) &&
                it.type.trim().equals(type.trim(), ignoreCase = true))
        }
        val allMatched = matchedPrimary + matchedBackup
        val maxTs = allMatched.maxOfOrNull { it.timestamp } ?: 0L
        val deletedAt = maxOf(System.currentTimeMillis(), maxTs)

        val keysToTombstone = buildSet {
            if (word != null && type != null) add(normalizeHistoryKey(word, type))
            allMatched.forEach { add(normalizeHistoryKey(it.word, it.type)) }
        }
        keysToTombstone.forEach { recordDeletionTombstone(activeId, it, deletedAt) }

        val resolvedWord = word ?: allMatched.firstOrNull()?.word
        val resolvedType = type ?: allMatched.firstOrNull()?.type

        val removed = items.removeAll {
            ((word == null || type == null) && it.id == id) || (word != null && type != null &&
                it.word.trim().equals(word.trim(), ignoreCase = true) &&
                it.type.trim().equals(type.trim(), ignoreCase = true))
        }
        if (removed) {
            commitHistory(activeId, items)
        }
        deleteFromInternalSystemBackup(activeId, id, resolvedWord, resolvedType)
        try {
            backupManager?.syncEntryDeleted(
                notebookId = activeId,
                itemId = id,
                word = resolvedWord,
                type = resolvedType,
                deletedAt = deletedAt,
                fullUpdatedItems = items
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing deleted entry to backups", e)
        }
        return true
    }

    @Synchronized
    fun clearActiveHistory(): Boolean {
        val activeId = getActiveNotebookId()
        if (activeId.isBlank()) return false
        return commitHistory(activeId, emptyList())
    }

    @Synchronized
    fun promoteSystemBackupToPrimary(notebookId: String = getActiveNotebookId()): List<WordHistoryEntity> {
        if (notebookId.isBlank()) return emptyList()
        val backupBaseline = loadSystemBackupHistory(notebookId)
        val keys = backupBaseline.map { normalizeHistoryKey(it.word, it.type) }
        clearDeletionTombstones(notebookId, keys)
        backupManager?.clearPendingDeletions(notebookId, keys)
        commitHistory(notebookId, backupBaseline)
        saveSystemBackupHistory(notebookId, backupBaseline)
        try {
            backupManager?.syncPromotedBaselineToAllFolders(notebookId, backupBaseline)
        } catch (e: Exception) {
            Log.w(TAG, "Error syncing promoted system backup baseline to folders: ${e.message}")
        }
        return backupBaseline
    }

    /**
     * Strictly read-only scan of Deklo's dedicated public Shield backup folder (`Documents/Deklo_Shield_Backups/`).
     * Never creates files, folders, or placeholder entries.
     */
    @Synchronized
    fun listSystemBackupNotebooks(): List<BackupNotebookEntry> {
        val records = readShieldRecordsFromDiskReadOnly()
        if (records.isEmpty()) return emptyList()

        val entries = records.mapNotNull { rec ->
            try {
                val text = rec.rawText.trim()
                if (text.isEmpty()) return@mapNotNull null

                val fallbackName = ExportSharingManager.stripNotebookPrefix(
                    rec.fileName.removeSuffix(".json").removeSuffix(".JSON")
                ).substringBefore("__").trim().ifBlank { "Notizbuch" }

                var displayName = fallbackName
                var resolvedNotebookId = ""
                var wordCount = 0
                var themeColorId = "Dunkelblau"

                if (text.startsWith("[")) {
                    val arr = JSONArray(text)
                    wordCount = arr.length()
                } else if (text.startsWith("{")) {
                    val root = JSONObject(text)
                    val arr = root.optJSONArray("words") ?: root.optJSONArray("history") ?: return@mapNotNull null
                    wordCount = arr.length()
                    resolvedNotebookId = root.optString("notebook_id", "").trim()
                    val rawName = root.optString("notebook_name").ifBlank { root.optString("notebookName") }.trim()
                    if (rawName.isNotBlank()) {
                        displayName = ExportSharingManager.stripNotebookPrefix(rawName).trim().ifBlank { fallbackName }
                    }
                    val settingsObj = root.optJSONObject("settings")
                    if (settingsObj != null) {
                        val parsedSettings = NotebookSettings.parseFromExportSettingsJson(settingsObj, displayName)
                        themeColorId = parsedSettings.themeColorId
                        if (resolvedNotebookId.isBlank()) {
                            resolvedNotebookId = parsedSettings.notebookId
                        }
                    }
                } else {
                    return@mapNotNull null
                }

                BackupNotebookEntry(
                    uniqueKey = "shield::${rec.fileName}",
                    notebookId = resolvedNotebookId.ifBlank { sanitizeFileName(displayName).ifBlank { rec.fileName } },
                    displayName = displayName,
                    wordCount = wordCount,
                    lastModified = rec.lastModified,
                    themeColorId = themeColorId,
                    sourceType = BackupNotebookSourceType.SYSTEM_BACKUP,
                    sourceLabel = "Documents/$SHIELD_BACKUPS_DIR_NAME",
                    sourceFolderUri = getShieldTreeUri()?.toString(),
                    fileName = rec.fileName
                )
            } catch (e: Exception) {
                Log.w(TAG, "Error inspecting shield backup file ${rec.fileName}: ${e.message}")
                null
            }
        }

        return entries
            .groupBy { it.notebookId.ifBlank { it.uniqueKey } }
            .values
            .mapNotNull { group ->
                group.maxByOrNull { entry ->
                    entry.wordCount.toLong() * 1000L + (entry.lastModified / 1000L)
                }
            }
            .sortedWith(String.CASE_INSENSITIVE_ORDER.let { cmp ->
                Comparator { a, b -> cmp.compare(a.displayName.trim(), b.displayName.trim()) }
            })
    }

    /**
     * Reads full words and optional settings from Deklo's public Shield backup folder.
     */
    fun readSystemBackupSnapshot(fileName: String): Pair<List<WordHistoryEntity>, NotebookSettings?> {
        return try {
            val raw = readSystemBackupRawJson(fileName) ?: return emptyList<WordHistoryEntity>() to null
            parseBackupSnapshotContent(raw, fileName)
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading shield backup snapshot $fileName: ${e.message}")
            emptyList<WordHistoryEntity>() to null
        }
    }

    /**
     * Parses a JSON snapshot string into (words, optional settings).
     */
    fun parseBackupSnapshotContent(text: String, fallbackFileName: String): Pair<List<WordHistoryEntity>, NotebookSettings?> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList<WordHistoryEntity>() to null
        return when (val parsed = parseImportedJson(trimmed, fallbackFileName)) {
            is ImportedJsonResult.SingleNotebook -> parsed.words to parsed.settings
            is ImportedJsonResult.MultipleNotebooks -> {
                val first = parsed.packages.firstOrNull()
                if (first != null) first.words to first.settings else emptyList<WordHistoryEntity>() to null
            }
            ImportedJsonResult.EmptyOrInvalid -> emptyList<WordHistoryEntity>() to null
        }
    }

    /**
     * Returns raw JSON text for a shield backup snapshot.
     */
    fun readSystemBackupRawJson(fileName: String): String? {
        return try {
            readShieldRecordsFromDiskReadOnly()
                .firstOrNull { it.fileName.equals(fileName, ignoreCase = true) }
                ?.rawText
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Strictly prohibits in-app deletion of System-Backup (Shield) files.
     */
    fun deleteShieldBackupEntry(fileName: String): Boolean {
        Log.i(TAG, "Blocked in-app deletion for Shield backup: $fileName")
        return false
    }

    fun deleteSystemBackupNotebook(fileName: String, displayName: String = ""): Boolean {
        Log.i(TAG, "Blocked in-app deletion for Shield backup: $fileName")
        return false
    }

    /**
     * Strictly read-only discovery scan of the local `Documents/Deklination/Notebooks/` directory
     * for valid notebook `.json` files not yet registered in primary notebooks and not deleted by user.
     */
    @Synchronized
    fun scanDiscoverableLocalPrimaryCandidates(): List<SyncDiscoveryCandidate> {
        val notebooksDir = File(getBaseDeklinationDirectory(), NOTEBOOKS_SUBFOLDER)
        if (!notebooksDir.exists() || !notebooksDir.isDirectory || !notebooksDir.canRead()) return emptyList()
        val files = runCatching {
            notebooksDir.listFiles { f ->
                f.isFile &&
                    f.name.endsWith(".json", ignoreCase = true) &&
                    !f.name.startsWith(".") &&
                    !f.name.equals(HISTORY_FILE_NAME, ignoreCase = true) &&
                    !f.name.equals(SETTINGS_FILE_NAME, ignoreCase = true)
            } ?: emptyArray()
        }.getOrDefault(emptyArray())

        val existingNotebooks = listAllNotebooks()
        val registeredIds = existingNotebooks.map { it.id }.toSet()
        val registeredNamesLower = existingNotebooks.map { it.name.trim().lowercase(Locale.ROOT) }.toSet()
        val tombstonedIds = loadDeletedPrimaryIds()

        val candidates = mutableListOf<SyncDiscoveryCandidate>()
        for (file in files) {
            try {
                val text = file.readText(Charsets.UTF_8).trim()
                if (text.isEmpty()) continue
                val fallbackName = ExportSharingManager.stripNotebookPrefix(
                    file.name.removeSuffix(".json").removeSuffix(".JSON")
                ).trim().ifBlank { continue }

                var displayName = fallbackName
                var resolvedId = ""
                var wordCount = 0
                var themeColorId = "Dunkelblau"
                if (text.startsWith("[")) {
                    wordCount = JSONArray(text).length()
                } else if (text.startsWith("{")) {
                    val root = JSONObject(text)
                    val arr = root.optJSONArray("words") ?: root.optJSONArray("history") ?: continue
                    wordCount = arr.length()
                    resolvedId = root.optString("notebook_id", "").trim()
                    val rawName = root.optString("notebook_name").ifBlank { root.optString("notebookName") }.trim()
                    if (rawName.isNotBlank()) {
                        displayName = ExportSharingManager.stripNotebookPrefix(rawName).trim().ifBlank { fallbackName }
                    }
                    root.optJSONObject("settings")?.let { sObj ->
                        val parsed = NotebookSettings.parseFromExportSettingsJson(sObj, displayName)
                        themeColorId = parsed.themeColorId
                        if (resolvedId.isBlank()) resolvedId = parsed.notebookId
                    }
                } else {
                    continue
                }

                // Skip only legacy un-IDed empty placeholders ("Deklo" / "Allgemein" with 0 words);
                // preserve real user-created notebooks named "Deklo" that carry a stable "nb_..." ID.
                if (wordCount == 0 &&
                    !resolvedId.startsWith("nb_") &&
                    (displayName.equals(PLACEHOLDER_NOTEBOOK_NAME, ignoreCase = true) ||
                        displayName.equals(DEFAULT_NOTEBOOK_ID, ignoreCase = true))
                ) {
                    continue
                }

                val stableId = resolvedId.ifBlank { sanitizeFileName(displayName).ifBlank { file.name } }
                if (stableId in tombstonedIds) continue
                val alreadyRegistered = (resolvedId.isNotBlank() && resolvedId in registeredIds) ||
                    displayName.trim().lowercase(Locale.ROOT) in registeredNamesLower
                if (alreadyRegistered) continue

                candidates.add(
                    SyncDiscoveryCandidate(
                        uniqueKey = "discover::primary_local::${file.absolutePath}",
                        source = SyncDiscoverySource.PRIMARY_NOTEBOOKS,
                        notebookId = stableId,
                        displayName = displayName,
                        wordCount = wordCount,
                        lastModified = file.lastModified(),
                        themeColorId = themeColorId,
                        sourceLabel = "Documents/$BASE_DEKLINATION_FOLDER/$NOTEBOOKS_SUBFOLDER",
                        sourceFolderUri = null,
                        fileName = file.name,
                        absoluteFilePath = file.absolutePath
                    )
                )
            } catch (_: Throwable) {}
        }
        return candidates
    }

    /**
     * Recognizes and registers a user-confirmed discovered Primary notebook candidate
     * strictly inside Primary storage without touching External Backups or Shield backups.
     */
    @Synchronized
    fun recognizeDiscoveredPrimaryCandidate(
        candidate: SyncDiscoveryCandidate,
        rawJsonText: String
    ): Notebook? {
        ensureInitialized()
        val parsed = parseBackupSnapshotContent(rawJsonText, candidate.fileName)
        val words = parsed.first
        val importedSettings = parsed.second
        val existingAll = listAllNotebooks()
        val existingIds = existingAll.map { it.id }.toSet()
        val targetId = if (candidate.notebookId.startsWith("nb_") && candidate.notebookId !in existingIds) {
            candidate.notebookId
        } else {
            generateNotebookId()
        }
        clearDeletedPrimaryTombstone(targetId)
        if (candidate.notebookId.isNotBlank()) clearDeletedPrimaryTombstone(candidate.notebookId)

        val cleanBaseName = ExportSharingManager.stripNotebookPrefix(candidate.displayName.trim()).trim()
            .ifBlank { "Notizbuch" }
        val existingNamesLower = existingAll.map { it.name.trim().lowercase(Locale.ROOT) }.toSet()
        val finalDisplayName = buildNumericDuplicateName(cleanBaseName, existingNamesLower)

        val root = getRootDirectory()
        val folder = File(root, targetId)
        return try {
            if (!folder.mkdirs() && !folder.isDirectory) return null
            val settings = (importedSettings ?: NotebookSettings()).copy(
                notebookId = targetId,
                notebookName = finalDisplayName,
                customApiKey = "",
                openRouterApiKey = "",
                storageFolderUri = ""
            )
            val cleanWords = mergeItemsCumulatively(emptyList(), words)
            writeAtomic(File(folder, SETTINGS_FILE_NAME), settings.toJson())
            writeAtomic(File(folder, HISTORY_FILE_NAME), serializeHistoryToJson(cleanWords).toString(2))
            if (existingAll.isEmpty()) {
                setActiveNotebookId(targetId)
            }
            listAllNotebooks().find { it.id == targetId } ?: Notebook(
                id = targetId,
                name = finalDisplayName,
                lastModified = System.currentTimeMillis(),
                wordCount = cleanWords.size,
                settings = settings
            )
        } catch (e: Exception) {
            runCatching { folder.deleteRecursively() }
            Log.w(TAG, "Failed recognizing discovered primary notebook ${candidate.displayName}: ${e.message}")
            null
        }
    }

    /**
     * Promotes any backup notebook snapshot to become the active Primary notebook:
     * - If a Primary saved notebook matches by immutable [notebookId], updates that notebook cleanly.
     * - Otherwise creates a new isolated saved notebook (applying `"2 · Name"` if needed on name collision).
     */
    @Synchronized
    fun promoteBackupSnapshot(
        displayName: String,
        words: List<WordHistoryEntity>,
        importedSettings: NotebookSettings? = null,
        sourceNotebookId: String = ""
    ): Notebook {
        ensureInitialized()
        val cleanDisplay = ExportSharingManager.stripNotebookPrefix(displayName.trim()).ifBlank { "Notizbuch" }
        val all = listAllNotebooks()
        val matchById = if (sourceNotebookId.isNotBlank()) {
            all.find { it.id == sourceNotebookId }
        } else null
        val existingMatch = matchById ?: all.find {
            it.name.trim().equals(cleanDisplay, ignoreCase = true)
        }

        val targetId: String
        val finalDisplayName: String
        val effectiveSettings: NotebookSettings
        if (existingMatch != null) {
            targetId = existingMatch.id
            finalDisplayName = existingMatch.name
            val localSettings = loadNotebookSettings(targetId)
            effectiveSettings = if (importedSettings != null) {
                localSettings.copy(
                    notebookId = targetId,
                    notebookName = finalDisplayName,
                    themeColorId = importedSettings.themeColorId.ifBlank { localSettings.themeColorId },
                    themeMode = importedSettings.themeMode.ifBlank { localSettings.themeMode }
                )
            } else {
                localSettings.copy(notebookId = targetId, notebookName = finalDisplayName)
            }
            val folder = File(getRootDirectory(), targetId).apply { mkdirs() }
            writeAtomic(File(folder, SETTINGS_FILE_NAME), effectiveSettings.toJson())
        } else {
            val existingNamesLower = all.map { it.name.trim().lowercase(Locale.ROOT) }.toSet()
            finalDisplayName = buildNumericDuplicateName(cleanDisplay, existingNamesLower)
            targetId = generateNotebookId()
            val folder = File(getRootDirectory(), targetId).apply { mkdirs() }
            effectiveSettings = (importedSettings ?: NotebookSettings()).copy(
                notebookId = targetId,
                notebookName = finalDisplayName,
                customApiKey = "",
                openRouterApiKey = "",
                storageFolderUri = ""
            )
            writeAtomic(File(folder, SETTINGS_FILE_NAME), effectiveSettings.toJson())
        }

        val promotedKeys = words.map { normalizeHistoryKey(it.word, it.type) }
        clearDeletionTombstones(targetId, promotedKeys)
        backupManager?.clearPendingDeletions(targetId, promotedKeys)

        commitHistory(targetId, words)
        saveSystemBackupHistory(targetId, words)
        setActiveNotebookId(targetId)

        try {
            backupManager?.syncPromotedBaselineToAllFolders(targetId, words)
        } catch (e: Exception) {
            Log.w(TAG, "Error syncing promoted backup snapshot to folders: ${e.message}")
        }

        return listAllNotebooks().find { it.id == targetId }
            ?: Notebook(
                id = targetId,
                name = finalDisplayName,
                lastModified = System.currentTimeMillis(),
                wordCount = words.size,
                settings = effectiveSettings
            )
    }

    // =========================================================================
    // Direct JSON Export and Import (Direct JSON, zero ZIP compression)
    // =========================================================================

    fun buildNotebookJsonString(notebookId: String, items: List<WordHistoryEntity>): String {
        val notebook = listAllNotebooks().find { it.id == notebookId }
        val name = ExportSharingManager.stripNotebookPrefix(notebook?.name ?: notebookId).ifBlank { "Notizbuch" }
        val settings = loadNotebookSettings(notebookId).copy(notebookId = notebookId, notebookName = name)

        val serialized = serializeHistoryToJson(items)
        val obj = JSONObject().apply {
            put("version", 2)
            put("notebook_id", notebookId)
            put("notebook_name", name)
            put("notebookName", name)
            put("exported_at", System.currentTimeMillis())
            put("settings", settings.toExportSettingsJson())
            put("words", serialized)
            put("history", serialized)
        }
        return obj.toString(2)
    }

    /**
     * Exports a single notebook to a formatted JSON string.
     * Always reconciles live Primary state (including live Room items when exporting the active notebook)
     * so exported snapshots are never stale or incomplete.
     */
    @Synchronized
    fun exportNotebookToJsonString(
        notebookId: String,
        liveRoomItems: List<WordHistoryEntity>? = null
    ): String {
        val items = reconcileNotebookPrimaryHistory(notebookId, liveRoomItems)
        return buildNotebookJsonString(notebookId, items)
    }

    /**
     * Exports all or selected notebooks into a single combined JSON string.
     * Reconciles each target notebook's live state at the exact moment of export.
     */
    @Synchronized
    fun exportNotebooksCombinedJsonString(
        notebookIds: List<String> = emptyList(),
        activeLiveRoomItems: List<WordHistoryEntity>? = null
    ): String {
        val all = listAllNotebooks()
        val targets = if (notebookIds.isEmpty()) all else all.filter { it.id in notebookIds }
        val rootObj = JSONObject().apply {
            put("version", 2)
            put("exported_at", System.currentTimeMillis())
        }

        val notebooksArray = JSONArray()
        for (nb in targets) {
            val cleanName = ExportSharingManager.stripNotebookPrefix(nb.name).ifBlank { nb.name }
            val items = reconcileNotebookPrimaryHistory(nb.id, activeLiveRoomItems)
            val settings = loadNotebookSettings(nb.id)
            val serialized = serializeHistoryToJson(items)
            val sectionObj = JSONObject().apply {
                put("notebook_name", cleanName)
                put("notebookName", cleanName)
                put("settings", settings.toExportSettingsJson())
                put("words", serialized)
                put("history", serialized)
            }
            notebooksArray.put(sectionObj)
            rootObj.put(cleanName, sectionObj)
        }
        rootObj.put("notebooks", notebooksArray)
        return rootObj.toString(2)
    }

    /**
     * Exports all or selected notebooks as individual JSON files (`Notebook_<Name>.json`)
     * into the `Notebooks/` subfolder of a SAF folder (treeUri).
     * Returns the count of successfully created JSON files.
     */
    fun exportNotebooksToTreeUri(
        context: Context,
        treeUri: Uri,
        notebookIds: List<String> = emptyList(),
        activeLiveRoomItems: List<WordHistoryEntity>? = null
    ): Int {
        val all = listAllNotebooks()
        val targets = if (notebookIds.isEmpty()) all else all.filter { it.id in notebookIds }
        val documentDir = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, treeUri) ?: return 0
        if (!documentDir.canWrite()) return 0

        val targetSubDir = if (documentDir.name?.equals(NOTEBOOKS_SUBFOLDER, ignoreCase = true) == true) {
            documentDir
        } else {
            // Also ensure Exports and System_Backups subfolders exist in the selected folder
            try {
                if (documentDir.findFile(EXPORTS_SUBFOLDER) == null) {
                    documentDir.createDirectory(EXPORTS_SUBFOLDER)
                }
                if (documentDir.findFile(SYSTEM_BACKUPS_SUBFOLDER) == null) {
                    documentDir.createDirectory(SYSTEM_BACKUPS_SUBFOLDER)
                }
            } catch (_: Exception) {}
            documentDir.findFile(NOTEBOOKS_SUBFOLDER)
                ?: documentDir.createDirectory(NOTEBOOKS_SUBFOLDER)
                ?: documentDir
        }

        var count = 0
        for (nb in targets) {
            try {
                val cleanName = ExportSharingManager.stripNotebookPrefix(nb.name).ifBlank { DEFAULT_NOTEBOOK_ID }
                val items = reconcileNotebookPrimaryHistory(nb.id, activeLiveRoomItems)
                val settings = loadNotebookSettings(nb.id)
                val serialized = serializeHistoryToJson(items)
                val jsonString = JSONObject().apply {
                    put("version", 2)
                    put("notebook_name", cleanName)
                    put("notebookName", cleanName)
                    put("exported_at", System.currentTimeMillis())
                    put("settings", settings.toExportSettingsJson())
                    put("words", serialized)
                    put("history", serialized)
                }.toString(2)

                val fileName = ExportSharingManager.buildNotebookFileName(cleanName, defaultName = "Notizbuch")

                val target = targetSubDir.findFile(fileName)
                    ?: targetSubDir.createFile("application/json", fileName)
                if (target != null && ExportSharingManager.saveJsonToUri(context, target.uri, jsonString)) count++
            } catch (e: Exception) {
                Log.e(TAG, "Error writing notebook ${nb.name} to tree URI", e)
            }
        }
        return count
    }

    /**
     * Resolves a non-conflicting notebook name by appending a suffix like (2), (3) if it already exists.
     */
    fun resolveUniqueNotebookName(baseName: String): String {
        val existingNames = listAllNotebooks().map { it.name.trim().lowercase() }.toSet()
        val cleanBase = ExportSharingManager.stripNotebookPrefix(baseName).trim().ifBlank { "Notizbuch" }
        if (!existingNames.contains(cleanBase.lowercase())) {
            return cleanBase
        }
        var counter = 2
        while (true) {
            val candidate = "$cleanBase ($counter)"
            if (!existingNames.contains(candidate.lowercase())) {
                return candidate
            }
            counter++
        }
    }

    /**
     * Parses an arbitrary JSON string into either a single notebook or multiple notebooks representation.
     * Supports both new formats (`Notebook_<Name>.json` with settings) and legacy formats (`<Name>.json`, `history.json`).
     * Automatically strips any `Notebook_` prefix from detected notebook names.
     */
    fun parseImportedJson(jsonString: String, fallbackFileName: String = "Importiertes_Notizbuch"): ImportedJsonResult {
        val trimmed = jsonString.trim()
        if (trimmed.isEmpty()) return ImportedJsonResult.EmptyOrInvalid

        val cleanFallback = ExportSharingManager.stripNotebookPrefix(
            fallbackFileName.removeSuffix(".json").removeSuffix(".JSON").trim()
        ).ifBlank { "Importiertes_Notizbuch" }

        try {
            // Case 1: Root is a JSON Array of words (legacy format)
            if (trimmed.startsWith("[")) {
                val items = parseJsonHistory(trimmed)
                return if (items.isNotEmpty()) {
                    ImportedJsonResult.SingleNotebook(cleanFallback, items, null)
                } else {
                    ImportedJsonResult.EmptyOrInvalid
                }
            }

            val rootObj = JSONObject(trimmed)

            // Case 2: Root object has "words" or "history" array directly (single notebook)
            if (rootObj.has("words") || rootObj.has("history")) {
                val wordsArray = rootObj.optJSONArray("words") ?: rootObj.optJSONArray("history")
                val rawName = rootObj.optString("notebook_name").ifBlank { rootObj.optString("notebookName") }.trim()
                val name = ExportSharingManager.stripNotebookPrefix(rawName).ifBlank { cleanFallback }
                val items = if (wordsArray != null) parseJsonHistory(wordsArray.toString()) else emptyList()
                val settingsObj = rootObj.optJSONObject("settings")
                val settings = if (settingsObj != null) NotebookSettings.parseFromExportSettingsJson(settingsObj, name) else null
                return if (items.isNotEmpty() || settings != null) {
                    ImportedJsonResult.SingleNotebook(name, items, settings)
                } else {
                    ImportedJsonResult.EmptyOrInvalid
                }
            }

            // Case 3: Root object contains "notebooks" array
            val notebooksArray = rootObj.optJSONArray("notebooks")
            if (notebooksArray != null && notebooksArray.length() > 0) {
                val packages = mutableListOf<ImportedNotebookPackage>()
                for (i in 0 until notebooksArray.length()) {
                    val itemObj = notebooksArray.getJSONObject(i)
                    val rawName = itemObj.optString("notebook_name").ifBlank { itemObj.optString("notebookName", "Notizbuch ${i + 1}") }
                    val name = ExportSharingManager.stripNotebookPrefix(rawName).ifBlank { "Notizbuch ${i + 1}" }
                    val wordsArray = itemObj.optJSONArray("words") ?: itemObj.optJSONArray("history")
                    val items = if (wordsArray != null) parseJsonHistory(wordsArray.toString()) else emptyList()
                    val settingsObj = itemObj.optJSONObject("settings")
                    val settings = if (settingsObj != null) NotebookSettings.parseFromExportSettingsJson(settingsObj, name) else null
                    packages.add(ImportedNotebookPackage(name, items, settings))
                }
                return when {
                    packages.size == 1 -> ImportedJsonResult.SingleNotebook(packages[0].name, packages[0].words, packages[0].settings)
                    packages.size > 1 -> ImportedJsonResult.MultipleNotebooks(packages)
                    else -> ImportedJsonResult.EmptyOrInvalid
                }
            }

            // Case 4: Key-value map: { "Notebook1": { "settings": ..., "words": [...] }, ... }
            val packages = mutableListOf<ImportedNotebookPackage>()
            val keys = rootObj.keys()
            val metadataKeys = setOf("version", "exported_at", "type", "description")

            while (keys.hasNext()) {
                val key = keys.next()
                if (key in metadataKeys) continue
                val cleanKey = ExportSharingManager.stripNotebookPrefix(key).ifBlank { key }

                val value = rootObj.opt(key)
                if (value is JSONObject) {
                    val wordsArray = value.optJSONArray("words") ?: value.optJSONArray("history")
                    val items = if (wordsArray != null) parseJsonHistory(wordsArray.toString()) else emptyList()
                    val settingsObj = value.optJSONObject("settings")
                    val settings = if (settingsObj != null) NotebookSettings.parseFromExportSettingsJson(settingsObj, cleanKey) else null
                    if (items.isNotEmpty() || settings != null) {
                        packages.add(ImportedNotebookPackage(cleanKey, items, settings))
                    }
                } else if (value is JSONArray) {
                    val items = parseJsonHistory(value.toString())
                    if (items.isNotEmpty()) {
                        packages.add(ImportedNotebookPackage(cleanKey, items, null))
                    }
                }
            }

            return when {
                packages.size > 1 -> ImportedJsonResult.MultipleNotebooks(packages)
                packages.size == 1 -> ImportedJsonResult.SingleNotebook(packages[0].name, packages[0].words, packages[0].settings)
                else -> ImportedJsonResult.EmptyOrInvalid
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing imported JSON", e)
        }

        return ImportedJsonResult.EmptyOrInvalid
    }

    /**
     * Creates a new isolated saved notebook from imported content, preserving any existing
     * notebooks untouched and applying `"2 · Name"` numbering on case-insensitive name collision.
     */
    @Synchronized
    fun importSingleNotebookAsNew(
        name: String,
        words: List<WordHistoryEntity>,
        importedSettings: NotebookSettings? = null
    ): Notebook {
        ensureInitialized()
        val root = getRootDirectory()
        val cleanBaseName = ExportSharingManager.stripNotebookPrefix(name.trim()).trim().ifBlank { "Notizbuch" }
        val normalizedIncoming = words.filter { it.word.isNotBlank() && !it.word.trim().equals("null", ignoreCase = true) }

        val existingNamesLower = listAllNotebooks().map { it.name.trim().lowercase(Locale.ROOT) }.toSet()
        val finalDisplayName = buildNumericDuplicateName(cleanBaseName, existingNamesLower)

        val folderName = generateNotebookId()
        val targetDir = File(root, folderName)
        try {
            if (!targetDir.mkdirs() && !targetDir.isDirectory) {
                throw java.io.IOException("Failed creating directory $folderName")
            }

            val finalSettings = (importedSettings?.copy(
                notebookId = folderName,
                notebookName = finalDisplayName,
                customApiKey = "",
                openRouterApiKey = "",
                storageFolderUri = ""
            ) ?: NotebookSettings(notebookId = folderName, notebookName = finalDisplayName))

            val cleanWords = mergeItemsCumulatively(emptyList(), normalizedIncoming)
            writeAtomic(File(targetDir, SETTINGS_FILE_NAME), finalSettings.toJson())
            check(commitHistory(folderName, cleanWords)) { "Primary notebook write failed" }
            saveSystemBackupHistory(folderName, cleanWords)

            val notebook = Notebook(
                id = folderName,
                name = finalSettings.notebookName,
                lastModified = System.currentTimeMillis(),
                wordCount = cleanWords.size,
                settings = finalSettings
            )
            setActiveNotebookId(folderName)
            backupManager?.backupSingleNotebookNow(folderName)
            return listAllNotebooks().find { it.id == folderName } ?: notebook
        } catch (e: Exception) {
            runCatching { targetDir.deleteRecursively() }
            throw e
        }
    }

    /**
     * Merges imported words into the currently active notebook without losing existing items,
     * resolving conflicts by newest timestamp and preventing duplication.
     */
    @Synchronized
    fun importSingleNotebookMergeActive(newWords: List<WordHistoryEntity>): List<WordHistoryEntity> {
        val activeId = getActiveNotebookId()
        check(activeId.isNotBlank()) { "Kein aktives Notizbuch vorhanden" }
        val importedKeys = newWords.map { normalizeHistoryKey(it.word, it.type) }
        clearDeletionTombstones(activeId, importedKeys)
        backupManager?.clearPendingDeletions(activeId, importedKeys)
        val current = loadActiveHistory()
        val merged = mergeItemsCumulatively(current, newWords.sortedBy { it.timestamp })
        check(saveActiveHistory(merged)) { "Could not save imported history" }
        backupManager?.backupSingleNotebookNow(activeId)
        return merged
    }

    /**
     * Imports multiple notebooks as separate individual notebooks.
     */
    fun importMultipleNotebooksSeparate(packages: List<ImportedNotebookPackage>): List<Notebook> {
        val importedList = mutableListOf<Notebook>()
        for (pkg in packages) {
            val nb = importSingleNotebookAsNew(pkg.name, pkg.words, pkg.settings)
            importedList.add(nb)
        }
        if (importedList.isNotEmpty()) {
            setActiveNotebookId(importedList.first().id)
        }
        return importedList
    }

    /**
     * Imports multiple notebooks combined as a single notebook.
     */
    fun importMultipleNotebooksAsSingle(
        name: String,
        allWords: List<WordHistoryEntity>,
        firstSettings: NotebookSettings? = null
    ): Notebook {
        return importSingleNotebookAsNew(name, mergeImportedHistory(allWords), firstSettings)
    }

    private fun sanitizeFileName(name: String): String {
        return name.replace(fileNameSanitizeRegex, "_").trim()
    }

    fun serializeHistoryToJson(items: List<WordHistoryEntity>): JSONArray {
        val jsonArray = JSONArray()
        for (item in items) {
            val obj = JSONObject().apply {
                put("id", item.id)
                put("word", item.word)
                put("type", item.type)
                put("data", item.data)
                put("timestamp", item.timestamp)
                put("gender", item.gender)
                put("genderArticle", item.genderArticle)
                put("meaningEnglish", item.meaningEnglish)
                put("rawJsonResult", item.rawJsonResult)
                put("translationLanguage", item.translationLanguage)
                put("manualTranslation", item.manualTranslation)
                put("manual_translation", item.manualTranslation)
                put("subtitles", item.manualTranslation)
                put("custom_translation", item.manualTranslation)
                if (item.type.equals("Verb", ignoreCase = true)) {
                    val details = extractVerbQuickDetails(item)
                    put("verb", details.verb.ifBlank { item.word })
                    put("auxiliary", details.auxiliary.removeSurrounding("(", ")"))
                    put("praeteritum", details.praeteritum)
                    put("partizip1", details.partizip1)
                    put("partizip2", details.partizip2)
                    put("verb_type", details.verbType)
                    put("separable", details.separable)
                    put("case_object", details.caseObject)
                    put("english", details.englishMeaning)
                } else {
                    val details = extractNounQuickDetails(item)
                    put("singular", details.singular)
                    put("plural", details.plural)
                    put("pluralNoun", details.plural)
                    put("genitive", details.genitiveSingular)
                    put("genitiveSingular", details.genitiveSingular)
                    put("dativePlural", details.dativePlural)
                    put("english", details.englishMeaning)
                }
            }
            jsonArray.put(obj)
        }
        return jsonArray
    }

    fun parseJsonHistory(jsonString: String): List<WordHistoryEntity> {
        val result = mutableListOf<WordHistoryEntity>()
        val trimmed = jsonString.trim()
        if (trimmed.isEmpty() || trimmed == "[]") return result

        try {
            val jsonArray = JSONArray(trimmed)
            val usedIds = HashSet<Long>(jsonArray.length())
            var nextFallbackId = 1L
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.optJSONObject(i) ?: continue
                val rawWord = obj.optSafeString("word").ifBlank {
                    obj.optSafeString("verb").ifBlank {
                        obj.optSafeString("infinitiv")
                    }
                }
                val explicitData = obj.optSafeString("data")
                val explicitRaw = obj.optSafeString("rawJsonResult")
                val baseJson = explicitData.ifBlank { explicitRaw }.ifBlank {
                    val clone = JSONObject(obj.toString())
                    clone.remove("data")
                    clone.remove("rawJsonResult")
                    clone.toString()
                }
                val data = explicitData.ifBlank { baseJson }
                val rawJsonResult = explicitRaw.ifBlank { data }
                val type = obj.optSafeString("type", "Nomen")
                val cleanWord = sanitizeHistoryWord(rawWord, data.ifBlank { rawJsonResult }, type)
                if (cleanWord.isBlank() || cleanWord.equals("null", ignoreCase = true)) {
                    continue // Skip and remove corrupted null records
                }
                val meaningEnglish = obj.optSafeString("meaningEnglish").ifBlank {
                    obj.optSafeString("english")
                }
                val gender = obj.optSafeString("gender").ifBlank {
                    obj.optSafeString("auxiliary")
                }
                val genderArticle = obj.optSafeString("genderArticle").ifBlank {
                    obj.optSafeString("partizip2")
                }
                val translationLanguage = obj.optSafeString("translationLanguage", "en")
                val manualTranslation = obj.optSafeString("manualTranslation")
                    .ifBlank { obj.optSafeString("manual_translation") }
                    .ifBlank { obj.optSafeString("subtitles") }
                    .ifBlank { obj.optSafeString("custom_translation") }

                var parsedId = obj.optLong("id", 0L)
                if (parsedId <= 0L || !usedIds.add(parsedId)) {
                    while (!usedIds.add(nextFallbackId)) {
                        nextFallbackId++
                    }
                    parsedId = nextFallbackId
                }

                result.add(
                    WordHistoryEntity(
                        id = parsedId,
                        word = cleanWord,
                        type = type,
                        data = data,
                        timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
                        gender = gender,
                        genderArticle = genderArticle,
                        meaningEnglish = meaningEnglish,
                        rawJsonResult = rawJsonResult,
                        translationLanguage = translationLanguage,
                        manualTranslation = manualTranslation
                    )
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing history json", e)
        }
        return result
    }
}

sealed class ImportedJsonResult {
    data class SingleNotebook(
        val detectedName: String,
        val words: List<WordHistoryEntity>,
        val settings: NotebookSettings? = null
    ) : ImportedJsonResult()

    data class MultipleNotebooks(
        val packages: List<ImportedNotebookPackage>
    ) : ImportedJsonResult() {
        val notebooks: Map<String, List<WordHistoryEntity>>
            get() = packages.associate { it.name to it.words }
    }

    object EmptyOrInvalid : ImportedJsonResult()
}
