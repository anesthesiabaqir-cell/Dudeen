package com.example.data.notebook

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.example.data.local.ExternalHistoryStorage
import com.example.data.local.WordHistoryEntity
import com.example.util.ExportSharingManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class BackupFolder(
    val uriString: String,
    val displayName: String,
    val isPrimary: Boolean = false,
    val isReachable: Boolean = true,
    val lastBackupTimestamp: Long = 0L,
    val lastErrorMessage: String? = null
) {
    val uri: Uri get() = Uri.parse(uriString)
}

data class BackupResult(
    val totalWritten: Int,
    val successfulFolders: Int,
    val totalFolders: Int
)

/**
 * Manages multiple backup folders for all notebooks as JSON files.
 * Provides automatic mirror backups on notebook modifications and manual "Jetzt sichern".
 */
class NotebookBackupManager(
    private val context: Context,
    private val notebookRepository: NotebookRepository
) {
    companion object {
        private const val TAG = "NotebookBackupManager"
        private const val PREFS_NAME = "notebook_backup_folders_prefs"
        private const val KEY_FOLDERS_JSON = "registered_backup_folders_json"
        private const val KEY_APP_OWNED_GRANTED_ROOT_PATH = "deletion_permission_app_owned_root_path"
        private const val KEY_EXTERNAL_SAF_GRANTED_TREE_URI = "deletion_permission_external_saf_tree_uri"
        private const val KEY_CACHED_FOLDER_ENTRIES_JSON = "cached_external_folder_entries_v1"
        private const val KEY_ACKNOWLEDGED_DISCOVERY_KEYS = "acknowledged_discovery_keys_v1"
        private const val KEY_ACKNOWLEDGED_SEEDED = "acknowledged_discovery_seeded_v1"

        fun formatBackupTimestamp(timestamp: Long, appLanguage: String = "de"): String {
            if (timestamp <= 0L) {
                return when (appLanguage.lowercase().trim()) {
                    "en" -> "Not backed up yet"
                    "ar" -> "لم يتم النسخ الاحتياطي بعد"
                    else -> "Noch nicht gesichert"
                }
            }
            val sdf = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.GERMAN)
            val dateStr = sdf.format(Date(timestamp))
            return when (appLanguage.lowercase().trim()) {
                "en" -> "Last backed up: $dateStr"
                "ar" -> "آخر نسخ احتياطي: $dateStr"
                else -> "Zuletzt gesichert: $dateStr"
            }
        }

        fun shortenPathMiddle(path: String, maxLength: Int = 30): String {
            val clean = path.trim()
            if (clean.length <= maxLength) return clean
            val partLen = (maxLength - 3) / 2
            return clean.take(partLen) + "..." + clean.takeLast(partLen)
        }
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _backupFolders = MutableStateFlow<List<BackupFolder>>(emptyList())
    val backupFolders: StateFlow<List<BackupFolder>> = _backupFolders.asStateFlow()

    private val _isBackingUp = MutableStateFlow(false)
    val isBackingUp: StateFlow<Boolean> = _isBackingUp.asStateFlow()

    private val notebookDebounceJobs = ConcurrentHashMap<String, Job>()
    private var allBackupDebounceJob: Job? = null
    private val fullSyncMutex = Mutex()

    init {
        loadFoldersFromPrefs()
    }

    private fun loadFoldersFromPrefs() {
        val rawJson = prefs.getString(KEY_FOLDERS_JSON, null)
        if (rawJson.isNullOrBlank()) {
            _backupFolders.value = emptyList()
            return
        }
        try {
            val jsonArray = JSONArray(rawJson)
            val list = mutableListOf<BackupFolder>()
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                val uriStr = obj.optString("uriString")
                if (uriStr.isNotBlank()) {
                    list.add(
                        BackupFolder(
                            uriString = uriStr,
                            displayName = obj.optString("displayName", "Backup-Ordner"),
                            isPrimary = obj.optBoolean("isPrimary", false),
                            isReachable = obj.optBoolean("isReachable", true),
                            lastBackupTimestamp = obj.optLong("lastBackupTimestamp", 0L),
                            lastErrorMessage = if (obj.has("lastErrorMessage")) obj.optString("lastErrorMessage") else null
                        )
                    )
                }
            }
            _backupFolders.value = list
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load backup folders from prefs", e)
            _backupFolders.value = emptyList()
        }
    }

    private fun saveFoldersToPrefs(folders: List<BackupFolder>) {
        try {
            val jsonArray = JSONArray()
            folders.forEach { f ->
                val obj = JSONObject().apply {
                    put("uriString", f.uriString)
                    put("displayName", f.displayName)
                    put("isPrimary", f.isPrimary)
                    put("isReachable", f.isReachable)
                    put("lastBackupTimestamp", f.lastBackupTimestamp)
                    if (f.lastErrorMessage != null) put("lastErrorMessage", f.lastErrorMessage)
                }
                jsonArray.put(obj)
            }
            prefs.edit().putString(KEY_FOLDERS_JSON, jsonArray.toString()).apply()
            _backupFolders.value = folders
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save backup folders to prefs", e)
        }
    }

    /**
     * Resolves a clean, user-friendly display name from a Document tree URI.
     */
    fun resolveFolderDisplayName(uri: Uri): String {
        val docFile = try {
            DocumentFile.fromTreeUri(context, uri)
        } catch (e: Exception) {
            null
        }

        val treeDocId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (e: Exception) {
            null
        }

        return when {
            treeDocId != null && treeDocId.contains(":") -> {
                val parts = treeDocId.split(":", limit = 2)
                val volume = if (parts[0].equals("primary", ignoreCase = true)) "" else "/${parts[0]}"
                val subPath = parts[1].trimStart('/')
                val result = if (volume.isEmpty()) "/$subPath" else "$volume/$subPath"
                result.ifBlank { docFile?.name?.let { "/$it" } ?: "/Backup" }
            }
            !docFile?.name.isNullOrBlank() -> "/${docFile!!.name}"
            else -> uri.lastPathSegment?.let { "/$it" } ?: "/Backup"
        }
    }

    /**
     * Adds a new backup folder, takes persistable URI permissions, and immediately triggers an initial backup.
     */
    suspend fun addFolder(uri: Uri): BackupFolder = withContext(Dispatchers.IO) {
        val uriStr = uri.toString()

        // Take persistent read/write permissions
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(uri, flags)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to take persistable URI permission for $uri", e)
        }

        val resolvedName = resolveFolderDisplayName(uri)
        val newDocId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        val currentList = _backupFolders.value.toMutableList()

        // Deduplicate by exact URI string OR matching SAF authority + tree document ID so reselecting
        // an unavailable folder restores access in-place without creating a duplicate entry.
        val existingIndex = currentList.indexOfFirst { existing ->
            existing.uriString == uriStr || (
                newDocId != null &&
                    existing.uri.scheme == uri.scheme &&
                    existing.uri.authority == uri.authority &&
                    runCatching { DocumentsContract.getTreeDocumentId(existing.uri) == newDocId }.getOrDefault(false)
                )
        }
        val previousUriStr = if (existingIndex >= 0) currentList[existingIndex].uriString else null
        val reachable = runCatching {
            val doc = getDocumentDirReadOnly(context, uri)
            doc != null && doc.exists() && doc.isDirectory && doc.canRead()
        }.getOrDefault(true)

        val newFolder = if (existingIndex >= 0) {
            val existing = currentList[existingIndex]
            existing.copy(
                uriString = uriStr,
                displayName = resolvedName,
                isReachable = reachable,
                lastErrorMessage = if (reachable) null else existing.lastErrorMessage
            )
        } else {
            BackupFolder(
                uriString = uriStr,
                displayName = resolvedName,
                isPrimary = false,
                isReachable = reachable,
                lastBackupTimestamp = 0L,
                lastErrorMessage = null
            )
        }

        if (existingIndex >= 0) {
            currentList[existingIndex] = newFolder
        } else {
            currentList.add(newFolder)
        }

        if (previousUriStr != null && previousUriStr != uriStr) {
            // Migrate per-folder cached entries & acknowledged keys & deletion grant if Android assigned a new URI representation
            synchronized(this@NotebookBackupManager) {
                val map = loadCachedFolderEntriesMap()
                val oldEntries = map.remove(previousUriStr)
                if (oldEntries != null) {
                    map[uriStr] = oldEntries.map { entry ->
                        entry.copy(
                            uniqueKey = entry.uniqueKey.replaceFirst(
                                "folder::$previousUriStr::",
                                "folder::$uriStr::"
                            ),
                            sourceFolderUri = uriStr
                        )
                    }
                    saveCachedFolderEntriesMap(map)
                }
                val ackKeys = loadAcknowledgedKeys()
                val oldPrefix = "folder::$previousUriStr::"
                val newPrefix = "folder::$uriStr::"
                if (ackKeys.any { it.startsWith(oldPrefix) }) {
                    val migratedAck = ackKeys.map { k ->
                        if (k.startsWith(oldPrefix)) newPrefix + k.removePrefix(oldPrefix) else k
                    }.toSet()
                    saveAcknowledgedKeys(migratedAck)
                }
            }
            if (prefs.getString(KEY_EXTERNAL_SAF_GRANTED_TREE_URI, null) == previousUriStr) {
                prefs.edit().putString(KEY_EXTERNAL_SAF_GRANTED_TREE_URI, uriStr).apply()
            }
        }

        saveFoldersToPrefs(currentList)

        // Perform initial backup of all existing saved notebooks to this folder
        backupFolderInternal(newFolder)
        newFolder
    }

    /**
     * Designates a specific folder as the Primary storage location (Fresh Baseline Rule).
     * All other locations remain backup locations. Changing Primary always revokes any
     * previously granted device deletion permission so the user must re-confirm scope.
     */
    fun setPrimaryFolder(uriString: String) {
        val currentList = _backupFolders.value
        val updated = currentList.map { folder ->
            folder.copy(isPrimary = (folder.uriString == uriString))
        }
        clearDeletionPermission()
        saveFoldersToPrefs(updated)

        val newPrimary = updated.find { it.isPrimary } ?: return
        if (!isFolderReachable(newPrimary)) return

        val allNotebooks = notebookRepository.listAllNotebooks()
        val updatedFolders = updated.toMutableList()
        var foldersChanged = false

        for (nb in allNotebooks) {
            try {
                val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
                val promotedWords = readNotebookWordsFromFolder(newPrimary, fileName)

                val baselineWords = if (promotedWords != null) {
                    notebookRepository.saveNotebookHistoryLocalOnly(nb.id, promotedWords)
                    val primaryJson = notebookRepository.buildNotebookJsonString(nb.id, promotedWords)
                    writeNotebookJsonToFolder(newPrimary, fileName, primaryJson)
                    promotedWords
                } else {
                    val localWords = notebookRepository.loadNotebookHistoryLocalOnly(nb.id)
                    val primaryJson = notebookRepository.buildNotebookJsonString(nb.id, localWords)
                    writeNotebookJsonToFolder(newPrimary, fileName, primaryJson)
                    localWords
                }

                // Sync baseline cumulatively into Reserve Shield Backup
                notebookRepository.saveSystemBackupHistory(nb.id, baselineWords)

                // Sync baseline cumulatively into all non-primary Backup folders
                for (i in updatedFolders.indices) {
                    val folder = updatedFolders[i]
                    if (folder.isPrimary) {
                        updatedFolders[i] = folder.copy(
                            isReachable = true,
                            lastBackupTimestamp = System.currentTimeMillis(),
                            lastErrorMessage = null
                        )
                        foldersChanged = true
                        continue
                    }
                    if (!isFolderReachable(folder)) continue
                    val backupJson = notebookRepository.buildNotebookJsonString(nb.id, baselineWords)
                    if (writeNotebookJsonToFolder(folder, fileName, backupJson)) {
                        updatedFolders[i] = folder.copy(
                            isReachable = true,
                            lastBackupTimestamp = System.currentTimeMillis(),
                            lastErrorMessage = null
                        )
                        foldersChanged = true
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error promoting baseline for notebook ${nb.name}: ${e.message}")
            }
        }

        if (foldersChanged) {
            saveFoldersToPrefs(updatedFolders)
        }
    }

    /**
     * Unregisters a backup folder and releases persistable URI permissions.
     * Never auto-promotes another backup folder to Primary.
     */
    fun removeFolder(uriString: String) {
        val removedWasPrimary = _backupFolders.value.any { it.uriString == uriString && it.isPrimary }
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.releasePersistableUriPermission(Uri.parse(uriString), flags)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release persistable URI permission for $uriString", e)
        }

        val updated = _backupFolders.value.filterNot { it.uriString == uriString }
        if (removedWasPrimary) {
            clearDeletionPermission()
        }
        removeCachedEntriesForFolder(uriString)
        saveFoldersToPrefs(updated)
    }

    fun clearDeletionPermission() {
        prefs.edit()
            .remove(KEY_APP_OWNED_GRANTED_ROOT_PATH)
            .remove(KEY_EXTERNAL_SAF_GRANTED_TREE_URI)
            .commit()
    }

    fun getDeletionPermissionState(): DeletionPermissionState {
        val activePrimary = _backupFolders.value.find { it.isPrimary }
        if (activePrimary == null) {
            val expectedRoot = notebookRepository.getRootDirectoryReadOnly().absolutePath
            val grantedPath = prefs.getString(KEY_APP_OWNED_GRANTED_ROOT_PATH, null)
            val isDirOk = runCatching {
                val rootDir = notebookRepository.getRootDirectory()
                rootDir.exists() && rootDir.isDirectory && rootDir.canWrite()
            }.getOrDefault(false)
            val isGranted = grantedPath != null && grantedPath == expectedRoot && isDirOk
            return DeletionPermissionState(
                isGranted = isGranted,
                storageType = PrimaryStorageType.APP_OWNED,
                primaryDisplayPath = notebookRepository.getBaseDeklinationDirectory().absolutePath,
                expectedRootUriString = null
            )
        }

        val grantedUriStr = prefs.getString(KEY_EXTERNAL_SAF_GRANTED_TREE_URI, null)
        val hasPersistedGrant = if (activePrimary.uri.scheme == "file") {
            true
        } else {
            runCatching {
                context.contentResolver.persistedUriPermissions.any {
                    it.uri == activePrimary.uri && it.isReadPermission && it.isWritePermission
                }
            }.getOrDefault(false)
        }
        val reachable = isFolderReachableReadOnly(activePrimary, requireWrite = true)
        val isGranted = grantedUriStr != null &&
            grantedUriStr == activePrimary.uriString &&
            hasPersistedGrant &&
            reachable
        return DeletionPermissionState(
            isGranted = isGranted,
            storageType = PrimaryStorageType.EXTERNAL_SAF,
            primaryDisplayPath = activePrimary.displayName,
            expectedRootUriString = activePrimary.uriString
        )
    }

    fun grantAppOwnedDeletionPermission(): DeletionPermissionState {
        if (_backupFolders.value.any { it.isPrimary }) {
            return getDeletionPermissionState()
        }
        val rootPath = notebookRepository.getRootDirectory().absolutePath
        prefs.edit()
            .putString(KEY_APP_OWNED_GRANTED_ROOT_PATH, rootPath)
            .remove(KEY_EXTERNAL_SAF_GRANTED_TREE_URI)
            .commit()
        return getDeletionPermissionState()
    }

    fun grantExternalPrimaryDeletionPermission(treeUri: Uri): Boolean {
        val activePrimary = _backupFolders.value.find { it.isPrimary } ?: return false
        if (treeUri.scheme == "content") {
            try {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.takePersistableUriPermission(treeUri, flags)
            } catch (e: Exception) {
                Log.w(TAG, "Failed taking persistable permission for primary deletion grant: $treeUri", e)
            }
        }

        val exactMatch = treeUri.toString() == activePrimary.uriString || runCatching {
            treeUri.authority == activePrimary.uri.authority &&
                DocumentsContract.getTreeDocumentId(treeUri) == DocumentsContract.getTreeDocumentId(activePrimary.uri)
        }.getOrDefault(false)
        if (!exactMatch) {
            return false
        }

        val writable = runCatching {
            if (treeUri.scheme == "file") {
                val f = java.io.File(treeUri.path ?: return@runCatching false)
                f.exists() && f.canWrite()
            } else {
                val doc = DocumentFile.fromTreeUri(context, treeUri)
                doc != null && doc.exists() && doc.canWrite()
            }
        }.getOrDefault(false)
        if (!writable) return false

        prefs.edit()
            .putString(KEY_EXTERNAL_SAF_GRANTED_TREE_URI, activePrimary.uriString)
            .remove(KEY_APP_OWNED_GRANTED_ROOT_PATH)
            .commit()
        return true
    }

    fun deletePrimaryNotebookInExternalFolder(notebookId: String, notebookName: String): Boolean {
        val primary = _backupFolders.value.find { it.isPrimary } ?: return true
        if (!getDeletionPermissionState().isGranted) return false
        if (!isFolderReachableReadOnly(primary, requireWrite = true)) return false

        val cleanDeleted = ExportSharingManager.stripNotebookPrefix(notebookName).ifBlank { "Notizbuch" }
        val prefixedFileName = ExportSharingManager.buildNotebookFileName(cleanDeleted, defaultName = "Notizbuch")
        val legacyFileName = "${ExportSharingManager.sanitizeFileName(cleanDeleted, defaultName = "Notizbuch")}.json"

        prefs.edit()
            .remove(pendingKey(primary, prefixedFileName))
            .remove(pendingKey(primary, notebookName))
            .commit()

        return try {
            if (primary.uri.scheme == "file") {
                val dir = java.io.File(primary.uri.path ?: return false)
                val nbSub = java.io.File(dir, ExportSharingManager.SUBFOLDER_NOTEBOOKS)
                var allRemoved = true
                for (scanDir in listOf(nbSub, dir)) {
                    if (!scanDir.exists() || !scanDir.isDirectory) continue
                    scanDir.listFiles()?.forEach { file ->
                        if (!file.isFile || !file.name.endsWith(".json", ignoreCase = true)) return@forEach
                        val matchesId = runCatching {
                            val txt = file.readText(Charsets.UTF_8).trim()
                            if (txt.startsWith("{")) {
                                val root = JSONObject(txt)
                                val fid = root.optString("notebook_id", "").ifBlank {
                                    root.optJSONObject("settings")?.optString("notebookId", "").orEmpty()
                                }
                                fid.isNotBlank() && fid == notebookId
                            } else false
                        }.getOrDefault(false)
                        val matchesName = file.name.equals(prefixedFileName, ignoreCase = true) ||
                            file.name.equals(legacyFileName, ignoreCase = true)
                        if (matchesId || matchesName) {
                            if (!file.delete() && file.exists()) {
                                allRemoved = false
                            }
                        }
                    }
                }
                allRemoved
            } else {
                val docDir = DocumentFile.fromTreeUri(context, primary.uri) ?: return false
                if (!docDir.exists() || !docDir.canWrite()) return false
                val nbSub = docDir.findFile(ExportSharingManager.SUBFOLDER_NOTEBOOKS)
                var allRemoved = true
                for (scanDoc in listOfNotNull(nbSub, docDir)) {
                    val docs = try { scanDoc.listFiles() } catch (_: Exception) { emptyArray() }
                    for (doc in docs) {
                        val name = doc.name ?: continue
                        if (!doc.isFile || !name.endsWith(".json", ignoreCase = true)) continue
                        val matchesId = runCatching {
                            val txt = context.contentResolver.openInputStream(doc.uri)
                                ?.bufferedReader(Charsets.UTF_8)
                                ?.use { it.readText() }
                                ?.trim().orEmpty()
                            if (txt.startsWith("{")) {
                                val root = JSONObject(txt)
                                val fid = root.optString("notebook_id", "").ifBlank {
                                    root.optJSONObject("settings")?.optString("notebookId", "").orEmpty()
                                }
                                fid.isNotBlank() && fid == notebookId
                            } else false
                        }.getOrDefault(false)
                        val matchesName = name.equals(prefixedFileName, ignoreCase = true) ||
                            name.equals(legacyFileName, ignoreCase = true)
                        if (matchesId || matchesName) {
                            if (!doc.delete() && doc.exists()) {
                                allRemoved = false
                            }
                        }
                    }
                }
                allRemoved
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting notebook $notebookName from external primary folder", e)
            false
        }
    }

    /**
     * Schedules a debounced backup for a specific notebook.
     * Called whenever a notebook is modified (word added/deleted/edited, settings changed, etc.).
     */
    fun scheduleBackup(notebookId: String) {
        if (_backupFolders.value.isEmpty()) return
        notebookDebounceJobs[notebookId]?.cancel()
        notebookDebounceJobs[notebookId] = scope.launch {
            delay(400) // Debounce rapid keystrokes/imports
            backupSingleNotebookInternal(notebookId)
        }
    }

    /**
     * Immediately writes/merges a single notebook to all registered Primary and Backup folders
     * without waiting for the 400ms debounce delay.
     */
    fun backupSingleNotebookNow(notebookId: String) {
        if (_backupFolders.value.isEmpty()) return
        notebookDebounceJobs[notebookId]?.cancel()
        try {
            backupSingleNotebookInternal(notebookId)
        } catch (e: Exception) {
            Log.w(TAG, "Error in immediate single-notebook backup for $notebookId: ${e.message}")
        }
    }

    /**
     * Schedules a debounced backup for all notebooks.
     */
    fun scheduleAllBackup() {
        if (_backupFolders.value.isEmpty()) return
        allBackupDebounceJob?.cancel()
        allBackupDebounceJob = scope.launch {
            delay(500)
            backupAllNotebooksInternal()
        }
    }

    /**
     * Handles notebook renaming: preserves cumulative backup entries from the old file in each folder,
     * writes the new filename containing immutable `notebook_id`, and removes only the old renamed filename.
     */
    fun onNotebookRenamed(oldName: String, notebookId: String, newName: String = "") {
        scope.launch {
            val cleanOld = ExportSharingManager.stripNotebookPrefix(oldName)
            val safeOld = ExportSharingManager.sanitizeFileName(cleanOld, defaultName = "Notizbuch")
            val oldLegacyFileName = "$safeOld.json"
            val oldPrefixedFileName = ExportSharingManager.buildNotebookFileName(cleanOld, defaultName = "Notizbuch")
            val nb = notebookRepository.listAllNotebooks().find { it.id == notebookId }
            val resolvedNewName = newName.trim().ifBlank { nb?.name.orEmpty() }
            val newFileName = if (resolvedNewName.isNotBlank()) {
                ExportSharingManager.buildNotebookFileName(resolvedNewName, defaultName = "Notizbuch")
            } else null
            val primaryWords = notebookRepository.loadNotebookHistory(notebookId)
            val folders = _backupFolders.value

            for (folder in folders) {
                try {
                    if (!folder.isPrimary && newFileName != null && isFolderReachable(folder)) {
                        val existingOldWords = readNotebookWordsFromFolder(folder, oldPrefixedFileName).orEmpty()
                        val mergedWords = notebookRepository.mergeItemsCumulatively(existingOldWords, primaryWords)
                        val jsonToWrite = notebookRepository.buildNotebookJsonString(notebookId, mergedWords)
                        writeNotebookJsonToFolder(folder, newFileName, jsonToWrite)
                    } else if (folder.isPrimary && newFileName != null && isFolderReachable(folder)) {
                        val jsonToWrite = notebookRepository.buildNotebookJsonString(notebookId, primaryWords)
                        writeNotebookJsonToFolder(folder, newFileName, jsonToWrite)
                    }

                    if (folder.uri.scheme == "file") {
                        val dir = java.io.File(folder.uri.path ?: continue)
                        if (dir.exists() && dir.canWrite()) {
                            val nbSub = java.io.File(dir, ExportSharingManager.SUBFOLDER_NOTEBOOKS)
                            if (newFileName == null || !oldPrefixedFileName.equals(newFileName, ignoreCase = true)) {
                                java.io.File(nbSub, oldPrefixedFileName).delete()
                                java.io.File(dir, oldPrefixedFileName).delete()
                            }
                            if (newFileName == null || !oldLegacyFileName.equals(newFileName, ignoreCase = true)) {
                                java.io.File(nbSub, oldLegacyFileName).delete()
                                java.io.File(dir, oldLegacyFileName).delete()
                            }
                        }
                    } else {
                        val docDir = DocumentFile.fromTreeUri(context, folder.uri)
                        if (docDir != null && docDir.exists() && docDir.canWrite()) {
                            val nbSub = docDir.findFile(ExportSharingManager.SUBFOLDER_NOTEBOOKS)
                            if (newFileName == null || !oldPrefixedFileName.equals(newFileName, ignoreCase = true)) {
                                nbSub?.findFile(oldPrefixedFileName)?.delete()
                                docDir.findFile(oldPrefixedFileName)?.delete()
                            }
                            if (newFileName == null || !oldLegacyFileName.equals(newFileName, ignoreCase = true)) {
                                nbSub?.findFile(oldLegacyFileName)?.delete()
                                docDir.findFile(oldLegacyFileName)?.delete()
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error cleaning up renamed notebook in ${folder.displayName}", e)
                }
            }
            backupSingleNotebookInternal(notebookId)
        }
    }

    /**
     * Handles primary notebook deletion: cancels pending debounced writes only.
     * Strictly NEVER deletes files in external BACKUP folders or Reserve Shield storage.
     */
    fun onNotebookDeleted(notebookId: String, deletedNotebookName: String) {
        notebookDebounceJobs.remove(notebookId)?.cancel()
    }

    fun onNotebookDeleted(deletedNotebookName: String) {
        // Backups are strictly preserved when deleting primary notebooks.
    }

    /**
     * Manually triggers an immediate backup to all registered folders ("Jetzt sichern").
     */
    suspend fun backupAllNotebooks(): BackupResult = withContext(Dispatchers.IO) {
        _isBackingUp.value = true
        try {
            backupAllNotebooksInternal(replay = true)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "Could not synchronize notebooks", e)
            BackupResult(-1, 0, _backupFolders.value.size)
        } finally {
            _isBackingUp.value = false
        }
    }

    /**
     * Resolves a DocumentFile without creating any directories on disk.
     */
    fun getDocumentDirReadOnly(context: Context, uri: Uri): DocumentFile? {
        return try {
            if (uri.scheme == "file") {
                val path = uri.path ?: return null
                val file = java.io.File(path)
                if (file.exists() && file.isDirectory) DocumentFile.fromFile(file) else null
            } else {
                DocumentFile.fromTreeUri(context, uri)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Resolves a DocumentFile from a tree URI or a file URI (for write paths).
     */
    fun getDocumentDir(context: Context, uri: Uri): DocumentFile? {
        return try {
            if (uri.scheme == "file") {
                val path = uri.path ?: return null
                val file = java.io.File(path)
                if (!file.exists()) file.mkdirs()
                DocumentFile.fromFile(file)
            } else {
                DocumentFile.fromTreeUri(context, uri)
            }
        } catch (e: Exception) {
            null
        }
    }

    fun isFolderReachableReadOnly(folder: BackupFolder, requireWrite: Boolean = false): Boolean {
        return try {
            if (folder.uri.scheme == "file") {
                val path = folder.uri.path ?: return false
                val file = java.io.File(path)
                file.exists() && file.isDirectory && file.canRead() && (!requireWrite || file.canWrite())
            } else {
                val hasPerm = context.contentResolver.persistedUriPermissions.any {
                    it.uri == folder.uri && it.isReadPermission && (!requireWrite || it.isWritePermission)
                }
                if (!hasPerm) return false
                val docDir = DocumentFile.fromTreeUri(context, folder.uri)
                docDir != null && docDir.exists() && docDir.canRead() && (!requireWrite || docDir.canWrite())
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Checks if a registered folder is currently accessible and writable.
     */
    fun isFolderReachable(folder: BackupFolder): Boolean {
        return try {
            if (folder.uri.scheme == "file") {
                val path = folder.uri.path ?: return false
                val file = java.io.File(path)
                file.exists() && file.canWrite()
            } else {
                val docDir = DocumentFile.fromTreeUri(context, folder.uri)
                docDir != null && docDir.exists() && docDir.canWrite()
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Parses words from either a unified notebook JSON object or a raw JSON array.
     */
    private fun parseWordsFromNotebookOrHistoryJson(text: String): List<WordHistoryEntity> {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "Empty notebook file" }
        if (trimmed.startsWith("[")) {
            return notebookRepository.parseJsonHistory(trimmed)
        }
        val root = JSONObject(trimmed)
        val historyArray = root.optJSONArray("words") ?: root.optJSONArray("history")
        return notebookRepository.parseJsonHistory(requireNotNull(historyArray).toString())
    }

    /**
     * Reads existing words for a notebook from a registered backup folder.
     * Seamlessly supports both the new `Notebooks/Notebook_<Name>.json` layout and legacy `<Name>.json` files.
     */
    private fun notebookDocument(folder: BackupFolder, fileName: String, create: Boolean): DocumentFile? {
        val root = getDocumentDir(context, folder.uri)
            ?: throw java.io.IOException("Cannot open ${folder.displayName}")
        check(root.exists() && root.canRead()) { "Cannot read ${folder.displayName}" }
        val clean = ExportSharingManager.stripNotebookPrefix(fileName)
        val name = ExportSharingManager.buildNotebookFileName(clean, defaultName = "Notizbuch")
        val legacy = ExportSharingManager.sanitizeFileName(clean, defaultName = "Notizbuch") + ".json"
        val sub = if (root.name.equals(ExportSharingManager.SUBFOLDER_NOTEBOOKS, true)) root
            else root.findFile(ExportSharingManager.SUBFOLDER_NOTEBOOKS)
        for (directory in listOfNotNull(sub, root).distinctBy { it.uri }) {
            for (candidate in listOf(name, legacy).distinct()) {
                directory.findFile(candidate)?.let { return it }
            }
        }
        if (!create) return null
        val directory = sub ?: root.createDirectory(ExportSharingManager.SUBFOLDER_NOTEBOOKS)
        if (directory?.uri?.scheme == "file") {
            val file = java.io.File(requireNotNull(directory.uri.path), name)
            return DocumentFile.fromFile(file)
        }
        return directory?.createFile("application/json", name)
    }

    private fun pendingKey(folder: BackupFolder, fileName: String) =
        "pending:${folder.uriString}:${ExportSharingManager.buildNotebookFileName(fileName)}"

    fun clearPendingDeletion(notebookId: String, key: String) {
        clearPendingDeletions(notebookId, listOf(key))
    }

    fun clearPendingDeletions(notebookId: String, keys: Collection<String>) {
        if (keys.isEmpty()) return
        val folders = _backupFolders.value
        if (folders.isEmpty()) return
        val nb = notebookRepository.listAllNotebooks().find { it.id == notebookId }
        val fileName = ExportSharingManager.buildNotebookFileName(nb?.name ?: notebookId, defaultName = "Notizbuch")
        for (folder in folders) {
            val prefKey = pendingKey(folder, fileName)
            val raw = prefs.getString(prefKey, null) ?: continue
            try {
                val action = JSONObject(raw)
                var changed = false
                val removedAt = action.optJSONObject("removedAt")
                if (removedAt != null) {
                    for (k in keys) {
                        if (removedAt.has(k)) {
                            removedAt.remove(k)
                            changed = true
                        }
                    }
                    action.put("removedAt", removedAt)
                }
                val removedArr = action.optJSONArray("removed")
                if (removedArr != null && removedArr.length() > 0) {
                    val keySet = keys.toSet()
                    val filteredArr = JSONArray()
                    for (i in 0 until removedArr.length()) {
                        val existing = removedArr.optString(i)
                        if (existing !in keySet) {
                            filteredArr.put(existing)
                        } else {
                            changed = true
                        }
                    }
                    action.put("removed", filteredArr)
                }
                if (changed) {
                    prefs.edit().putString(prefKey, action.toString()).commit()
                }
            } catch (_: Exception) {}
        }
    }

    private fun applyPendingBackup(folder: BackupFolder, fileName: String) {
        val key = pendingKey(folder, fileName)
        val action = prefs.getString(key, null)?.let(::JSONObject) ?: return
        val baseline = action.optString("baseline")
        val doc = notebookDocument(folder, fileName, false)
        val original = if (baseline.isNotEmpty()) baseline else doc?.let {
            context.contentResolver.openInputStream(it.uri)?.bufferedReader()?.use { reader -> reader.readText() }
                ?: throw java.io.IOException("Cannot read ${it.name}")
        }
        if (original != null) {
            val removedAtObj = action.optJSONObject("removedAt")
            val deletedAtByKey = LinkedHashMap<String, Long>()
            if (removedAtObj != null) {
                val mapKeys = removedAtObj.keys()
                while (mapKeys.hasNext()) {
                    val k = mapKeys.next()
                    val ts = removedAtObj.optLong(k, 0L)
                    if (k.isNotBlank() && ts > 0L) {
                        deletedAtByKey[k] = ts
                    }
                }
            }
            val legacyRemoved = action.optJSONArray("removed")
            for (i in 0 until (legacyRemoved?.length() ?: 0)) {
                val k = legacyRemoved?.optString(i).orEmpty()
                if (k.isNotBlank() && k !in deletedAtByKey) {
                    deletedAtByKey[k] = Long.MAX_VALUE
                }
            }

            val words = parseWordsFromNotebookOrHistoryJson(original).filterNot {
                val normKey = notebookRepository.normalizeHistoryKey(it.word, it.type)
                val deletedAt = deletedAtByKey[normKey]
                deletedAt != null && it.timestamp <= deletedAt
            }
            val json = if (original.trimStart().startsWith("{")) JSONObject(original) else JSONObject()
            val entries = notebookRepository.serializeHistoryToJson(words)
            json.put("words", entries).put("history", entries)
            check(writeNotebookJsonToFolder(folder, fileName, json.toString(2)))
        }
        check(prefs.edit().remove(key).commit())
    }

    fun readNotebookWordsFromFolder(folder: BackupFolder, fileName: String): List<WordHistoryEntity>? {
        applyPendingBackup(folder, fileName)
        val doc = notebookDocument(folder, fileName, false) ?: return null
        val text = context.contentResolver.openInputStream(doc.uri)?.bufferedReader()?.use { it.readText() }
            ?: throw java.io.IOException("Cannot read ${doc.name}")
        return parseWordsFromNotebookOrHistoryJson(text)
    }

    fun writeNotebookJsonToFolder(folder: BackupFolder, fileName: String, jsonString: String): Boolean {
        return try {
            val doc = notebookDocument(folder, fileName, true) ?: return false
            val wroteOk = if (doc.uri.scheme == "file") {
                val atomic = android.util.AtomicFile(java.io.File(requireNotNull(doc.uri.path)))
                val output = atomic.startWrite()
                try {
                    output.write(jsonString.toByteArray(Charsets.UTF_8))
                    atomic.finishWrite(output)
                    true
                } catch (failure: Exception) {
                    atomic.failWrite(output)
                    throw failure
                }
            } else {
                val output = context.contentResolver.openOutputStream(doc.uri, "wt") ?: return false
                output.use { it.write(jsonString.toByteArray(Charsets.UTF_8)) }
                true
            }
            if (wroteOk && !folder.isPrimary) {
                val actualName = doc.name ?: ExportSharingManager.buildNotebookFileName(fileName, defaultName = "Notizbuch")
                acknowledgeDiscoveryKeys(listOf("folder::${folder.uriString}::$actualName"))
            }
            wroteOk
        } catch (failure: Exception) {
            Log.e(TAG, "Could not write ${folder.displayName}/$fileName", failure)
            false
        }
    }

    /**
     * Commits Primary items to the designated external Primary folder (if configured).
     * Never crashes local searches if the external folder is temporarily unplugged; instead
     * marks reachability accurately so the user is notified during manual sync.
     */
    fun commitPrimary(notebookId: String, items: List<WordHistoryEntity>): Boolean {
        val folders = _backupFolders.value
        val primaryIndex = folders.indexOfFirst { it.isPrimary }
        if (primaryIndex < 0) return true
        val primary = folders[primaryIndex]
        if (!isFolderReachable(primary)) {
            if (primary.isReachable) {
                val updated = folders.toMutableList()
                updated[primaryIndex] = primary.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
                saveFoldersToPrefs(updated)
            }
            return false
        }
        val json = notebookRepository.buildNotebookJsonString(notebookId, items)
        val fileName = ExportSharingManager.buildNotebookFileName(JSONObject(json).getString("notebook_name"))
        val success = writeNotebookJsonToFolder(primary, fileName, json)
        val updated = folders.toMutableList()
        updated[primaryIndex] = if (success) {
            primary.copy(isReachable = true, lastBackupTimestamp = System.currentTimeMillis(), lastErrorMessage = null)
        } else {
            primary.copy(isReachable = false, lastErrorMessage = "Schreibfehler")
        }
        saveFoldersToPrefs(updated)
        return success
    }

    fun loadHistoryFromPrimaryIfReachable(notebookId: String): List<WordHistoryEntity>? {
        val folders = _backupFolders.value
        val primaryIndex = folders.indexOfFirst { it.isPrimary }
        if (primaryIndex < 0) return null
        val primaryFolder = folders[primaryIndex]
        if (!isFolderReachable(primaryFolder)) {
            if (primaryFolder.isReachable) {
                val updated = folders.toMutableList()
                updated[primaryIndex] = primaryFolder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
                saveFoldersToPrefs(updated)
            }
            return null
        }

        val nb = notebookRepository.listAllNotebooks().find { it.id == notebookId } ?: return null
        val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
        return try {
            readNotebookWordsFromFolder(primaryFolder, fileName)
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading external primary ${primaryFolder.displayName}: ${e.message}")
            val updated = _backupFolders.value.toMutableList()
            val idx = updated.indexOfFirst { it.uriString == primaryFolder.uriString }
            if (idx >= 0) {
                updated[idx] = updated[idx].copy(isReachable = false, lastErrorMessage = e.localizedMessage ?: "Lesefehler")
                saveFoldersToPrefs(updated)
            }
            null
        }
    }

    fun loadHistoryFromPrimary(notebookId: String): List<WordHistoryEntity>? =
        loadHistoryFromPrimaryIfReachable(notebookId)

    /**
     * Adds a new entry (or updates manual translation in-place):
     * - Primary storage receives the updated active list (preserving existing positions/timestamps).
     * - Backup storages cumulatively merge without overwriting older preserved entries and without duplicating.
     * - If a backup location is unreachable, it is skipped and marked as unreachable.
     */
    fun syncEntryAdded(
        notebookId: String,
        item: WordHistoryEntity,
        fullUpdatedItems: List<WordHistoryEntity>? = null,
        editedTranslationKey: String? = null
    ) {
        writeAddedEntry(notebookId, item, fullUpdatedItems, editedTranslationKey)
    }

    private fun writeAddedEntry(
        notebookId: String,
        item: WordHistoryEntity,
        fullUpdatedItems: List<WordHistoryEntity>?,
        editedTranslationKey: String?
    ) {
        val folders = _backupFolders.value
        if (folders.isEmpty()) return

        val nb = notebookRepository.listAllNotebooks().find { it.id == notebookId } ?: return
        val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
        val updatedFolders = folders.toMutableList()
        var hasChanges = false
        val tombstones = notebookRepository.loadDeletionTombstones(notebookId)

        for (i in updatedFolders.indices) {
            val folder = updatedFolders[i]
            if (folder.isPrimary) continue
            if (!isFolderReachable(folder)) {
                if (folder.isReachable) {
                    updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
                    hasChanges = true
                }
                continue
            }

            try {
                val existingBackupWords = notebookRepository.filterByTombstones(
                    readNotebookWordsFromFolder(folder, fileName).orEmpty(),
                    tombstones
                )
                val itemsToMerge = notebookRepository.filterByTombstones(
                    fullUpdatedItems ?: listOf(item),
                    tombstones
                )
                val mergedBackupWords = notebookRepository.filterByTombstones(
                    notebookRepository.mergeItemsCumulatively(
                        existingItems = existingBackupWords,
                        incomingItems = itemsToMerge,
                        editedTranslationKey = editedTranslationKey,
                        preferIncomingOnEqualTimestamp = true
                    ),
                    tombstones
                )
                val jsonToWrite = notebookRepository.buildNotebookJsonString(notebookId, mergedBackupWords)

                val success = writeNotebookJsonToFolder(folder, fileName, jsonToWrite)
                if (success) {
                    updatedFolders[i] = folder.copy(
                        isReachable = true,
                        lastBackupTimestamp = System.currentTimeMillis(),
                        lastErrorMessage = null
                    )
                    hasChanges = true
                } else {
                    updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Schreibfehler")
                    hasChanges = true
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error syncing added entry in ${folder.displayName}", e)
                updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = e.localizedMessage)
                hasChanges = true
            }
        }

        if (hasChanges) {
            saveFoldersToPrefs(updatedFolders)
        }
    }

    /**
     * Deletes a single entry: removed from Primary storage AND from all Backups,
     * recording timestamped pending tombstones for any currently offline folders.
     */
    fun syncEntryDeleted(
        notebookId: String,
        itemId: Long,
        word: String? = null,
        type: String? = null,
        deletedAt: Long = System.currentTimeMillis(),
        fullUpdatedItems: List<WordHistoryEntity>? = null
    ) {
        val folders = _backupFolders.value
        if (folders.isEmpty()) return

        val nb = notebookRepository.listAllNotebooks().find { it.id == notebookId } ?: return
        val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
        val updatedFolders = folders.toMutableList()
        var hasChanges = false
        val normKey = if (word != null && type != null) notebookRepository.normalizeHistoryKey(word, type) else null

        for (i in updatedFolders.indices) {
            val folder = updatedFolders[i]
            if (folder.isPrimary) continue
            if (normKey != null) {
                val key = pendingKey(folder, fileName)
                val action = prefs.getString(key, null)?.let(::JSONObject) ?: JSONObject()
                val removedAt = action.optJSONObject("removedAt") ?: JSONObject()
                val prev = removedAt.optLong(normKey, 0L)
                if (deletedAt > prev) {
                    removedAt.put(normKey, deletedAt)
                    action.put("removedAt", removedAt)
                    check(prefs.edit().putString(key, action.toString()).commit())
                }
            }
            if (!isFolderReachable(folder)) {
                if (folder.isReachable) {
                    updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
                    hasChanges = true
                }
                continue
            }

            try {
                val existingWords = readNotebookWordsFromFolder(folder, fileName)?.toMutableList()
                val jsonToWrite = if (existingWords != null) {
                    existingWords.removeAll {
                        ((word == null || type == null) && it.id == itemId) || (word != null && type != null &&
                            it.word.trim().equals(word.trim(), ignoreCase = true) &&
                            it.type.trim().equals(type.trim(), ignoreCase = true) &&
                            it.timestamp <= deletedAt)
                    }
                    notebookRepository.buildNotebookJsonString(notebookId, existingWords)
                } else {
                    null
                }

                if (jsonToWrite != null) {
                    val success = writeNotebookJsonToFolder(folder, fileName, jsonToWrite)
                    if (success) {
                        if (normKey != null) {
                            val key = pendingKey(folder, fileName)
                            val rawPending = prefs.getString(key, null)
                            if (rawPending != null) {
                                runCatching {
                                    val action = JSONObject(rawPending)
                                    val removedAt = action.optJSONObject("removedAt")
                                    if (removedAt != null && removedAt.has(normKey)) {
                                        removedAt.remove(normKey)
                                        if (removedAt.length() == 0) action.remove("removedAt")
                                        val editor = prefs.edit()
                                        if (action.length() == 0) editor.remove(key) else editor.putString(key, action.toString())
                                        editor.commit()
                                    }
                                }
                            }
                        }
                        updatedFolders[i] = folder.copy(
                            isReachable = true,
                            lastBackupTimestamp = System.currentTimeMillis(),
                            lastErrorMessage = null
                        )
                        hasChanges = true
                    } else {
                        updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Schreibfehler")
                        hasChanges = true
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error syncing deleted entry in ${folder.displayName}", e)
                updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = e.localizedMessage)
                hasChanges = true
            }
        }

        if (hasChanges) {
            saveFoldersToPrefs(updatedFolders)
        }
    }

    /**
     * Updates ONLY the designated Primary folder (e.g. during partial type-clear or primary-only clear),
     * leaving all non-primary Backup folders completely untouched.
     */
    fun syncPrimaryOnly(notebookId: String, primaryItems: List<WordHistoryEntity>) {
        val folders = _backupFolders.value
        val primaryIndex = folders.indexOfFirst { it.isPrimary }
        if (primaryIndex < 0) return

        val primaryFolder = folders[primaryIndex]
        if (!isFolderReachable(primaryFolder)) {
            val updatedFolders = folders.toMutableList()
            updatedFolders[primaryIndex] = primaryFolder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
            saveFoldersToPrefs(updatedFolders)
            return
        }

        val nb = notebookRepository.listAllNotebooks().find { it.id == notebookId } ?: return
        val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
        val updatedFolders = folders.toMutableList()

        try {
            val jsonToWrite = notebookRepository.buildNotebookJsonString(notebookId, primaryItems)
            val success = writeNotebookJsonToFolder(primaryFolder, fileName, jsonToWrite)
            if (success) {
                updatedFolders[primaryIndex] = primaryFolder.copy(
                    isReachable = true,
                    lastBackupTimestamp = System.currentTimeMillis(),
                    lastErrorMessage = null
                )
            } else {
                updatedFolders[primaryIndex] = primaryFolder.copy(isReachable = false, lastErrorMessage = "Schreibfehler")
            }
            saveFoldersToPrefs(updatedFolders)
        } catch (e: Exception) {
            Log.e(TAG, "Error updating primary storage in ${primaryFolder.displayName}", e)
            updatedFolders[primaryIndex] = primaryFolder.copy(isReachable = false, lastErrorMessage = e.localizedMessage)
            saveFoldersToPrefs(updatedFolders)
        }
    }

    /**
     * Syncs a promoted baseline to the Primary folder and cumulatively merges it into all Backup folders.
     */
    fun syncPromotedBaselineToAllFolders(notebookId: String, baselineItems: List<WordHistoryEntity>) {
        val folders = _backupFolders.value
        if (folders.isEmpty()) return

        val nb = notebookRepository.listAllNotebooks().find { it.id == notebookId } ?: return
        val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
        val updatedFolders = folders.toMutableList()
        var hasChanges = false

        for (i in updatedFolders.indices) {
            val folder = updatedFolders[i]
            val json = notebookRepository.buildNotebookJsonString(notebookId, baselineItems)
            val key = pendingKey(folder, fileName)
            check(prefs.edit().putString(key, JSONObject().put("baseline", json).toString()).commit())
            if (!isFolderReachable(folder)) continue
            try {
                if (writeNotebookJsonToFolder(folder, fileName, json)) {
                    check(prefs.edit().remove(key).commit())
                    updatedFolders[i] = folder.copy(
                        isReachable = true,
                        lastBackupTimestamp = System.currentTimeMillis(),
                        lastErrorMessage = null
                    )
                    hasChanges = true
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error syncing promoted baseline to ${folder.displayName}: ${e.message}")
            }
        }

        if (hasChanges) {
            saveFoldersToPrefs(updatedFolders)
        }
    }

    /**
     * Clears the entire log (Clear All):
     * ONLY the Primary storage is completely emptied.
     * Backups remain UNTOUCHED - they are not deleted, not emptied, not overwritten.
     */
    fun syncClearAllPrimary(notebookId: String) {
        syncPrimaryOnly(notebookId, emptyList())
        // NOTE: ALL BACKUP FOLDERS (isPrimary == false) REMAIN COMPLETELY UNTOUCHED!
    }

    private fun backupSingleNotebookInternal(notebookId: String) = synchronized(notebookRepository) {
        val folders = _backupFolders.value
        if (folders.isEmpty()) return

        val allNotebooks = notebookRepository.listAllNotebooks()
        val nb = allNotebooks.find { it.id == notebookId } ?: return
        val primaryWords = try {
            notebookRepository.loadNotebookHistory(notebookId)
        } catch (e: Exception) {
            Log.e(TAG, "Error loading notebook $notebookId for backup", e)
            return
        }

        val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
        val updatedFolders = folders.toMutableList()
        var hasChanges = false
        val tombstones = notebookRepository.loadDeletionTombstones(notebookId)

        for (i in updatedFolders.indices) {
            val folder = updatedFolders[i]
            if (folder.isPrimary) continue
            try {
                val docDir = getDocumentDir(context, folder.uri)
                if (docDir == null || !docDir.exists() || !docDir.canWrite()) {
                    if (folder.isReachable) {
                        updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
                        hasChanges = true
                    }
                    continue
                }

                val existingBackupWords = notebookRepository.filterByTombstones(
                    readNotebookWordsFromFolder(folder, fileName).orEmpty(),
                    tombstones
                )
                val wordsForFolder = notebookRepository.filterByTombstones(
                    notebookRepository.mergeItemsCumulatively(
                        existingItems = existingBackupWords,
                        incomingItems = primaryWords,
                        preferIncomingOnEqualTimestamp = true
                    ),
                    tombstones
                )
                val jsonString = notebookRepository.buildNotebookJsonString(notebookId, wordsForFolder)

                val success = writeNotebookJsonToFolder(folder, fileName, jsonString)
                if (success) {
                    updatedFolders[i] = folder.copy(
                        isReachable = true,
                        lastBackupTimestamp = System.currentTimeMillis(),
                        lastErrorMessage = null
                    )
                    hasChanges = true
                } else {
                    updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Datei konnte nicht erstellt werden")
                    hasChanges = true
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error writing to backup folder ${folder.displayName}", e)
                updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = e.localizedMessage)
                hasChanges = true
            }
        }

        if (hasChanges) {
            saveFoldersToPrefs(updatedFolders)
        }
    }

    private fun backupFolderInternal(folder: BackupFolder) = synchronized(notebookRepository) {
        val allNotebooks = notebookRepository.listAllNotebooks()
        val updatedFolders = _backupFolders.value.toMutableList()
        val index = updatedFolders.indexOfFirst { it.uriString == folder.uriString }
        if (index < 0) return

        try {
            val docDir = getDocumentDir(context, folder.uri)
            if (docDir == null || !docDir.exists() || !docDir.canWrite()) {
                updatedFolders[index] = folder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
                saveFoldersToPrefs(updatedFolders)
                return
            }

            var writtenCount = 0
            for (nb in allNotebooks) {
                val tombstones = notebookRepository.loadDeletionTombstones(nb.id)
                val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
                val existingInFolder = readNotebookWordsFromFolder(folder, fileName)
                    ?.let { notebookRepository.filterByTombstones(it, tombstones) }
                val localPrimaryWords = notebookRepository.filterByTombstones(
                    notebookRepository.loadNotebookHistoryLocalOnly(nb.id),
                    tombstones
                )
                val mergedWords = if (folder.isPrimary) {
                    val merged = existingInFolder ?: localPrimaryWords
                    if (merged != localPrimaryWords) {
                        notebookRepository.saveNotebookHistoryLocalOnly(nb.id, merged)
                    }
                    notebookRepository.syncInternalBackupCumulatively(nb.id, merged, preferIncomingOnEqualTimestamp = true)
                    merged
                } else {
                    val currentPrimaryWords = notebookRepository.loadNotebookHistory(nb.id)
                    notebookRepository.filterByTombstones(
                        notebookRepository.mergeItemsCumulatively(
                            existingItems = existingInFolder.orEmpty(),
                            incomingItems = currentPrimaryWords,
                            preferIncomingOnEqualTimestamp = true
                        ),
                        tombstones
                    )
                }

                val jsonString = notebookRepository.buildNotebookJsonString(nb.id, mergedWords)
                val success = writeNotebookJsonToFolder(folder, fileName, jsonString)
                if (success) writtenCount++
            }

            val complete = writtenCount == allNotebooks.size
            updatedFolders[index] = folder.copy(
                isReachable = complete,
                lastBackupTimestamp = if (complete) System.currentTimeMillis() else folder.lastBackupTimestamp,
                lastErrorMessage = if (complete) null else "Schreibfehler"
            )
            saveFoldersToPrefs(updatedFolders)
        } catch (e: Exception) {
            Log.e(TAG, "Error writing initial backup to ${folder.displayName}", e)
            updatedFolders[index] = folder.copy(isReachable = false, lastErrorMessage = e.localizedMessage)
            saveFoldersToPrefs(updatedFolders)
        }
    }

    private fun hasBackupFileInFolder(folder: BackupFolder, notebookId: String, fileName: String): Boolean {
        val clean = ExportSharingManager.stripNotebookPrefix(fileName)
        val prefixed = ExportSharingManager.buildNotebookFileName(clean, defaultName = "Notizbuch")
        val legacy = ExportSharingManager.sanitizeFileName(clean, defaultName = "Notizbuch") + ".json"

        return try {
            if (folder.uri.scheme == "file") {
                val root = java.io.File(folder.uri.path ?: return false)
                val sub = java.io.File(root, ExportSharingManager.SUBFOLDER_NOTEBOOKS)
                for (dir in listOf(sub, root)) {
                    if (!dir.exists() || !dir.isDirectory) continue
                    for (candidate in listOf(prefixed, legacy).distinct()) {
                        val f = java.io.File(dir, candidate)
                        if (f.exists() && f.isFile && f.length() > 0L) return true
                    }
                    dir.listFiles { f -> f.isFile && f.name.endsWith(".json", ignoreCase = true) }?.forEach { f ->
                        val fid = runCatching {
                            val t = f.readText(Charsets.UTF_8).trim()
                            if (t.startsWith("{")) {
                                val r = JSONObject(t)
                                r.optString("notebook_id", "").ifBlank {
                                    r.optJSONObject("settings")?.optString("notebookId", "").orEmpty()
                                }
                            } else ""
                        }.getOrDefault("")
                        if (fid.isNotBlank() && fid == notebookId) return true
                    }
                }
                false
            } else {
                val root = getDocumentDirReadOnly(context, folder.uri) ?: return false
                val sub = if (root.name.equals(ExportSharingManager.SUBFOLDER_NOTEBOOKS, true)) root
                    else root.findFile(ExportSharingManager.SUBFOLDER_NOTEBOOKS)
                for (dir in listOfNotNull(sub, root).distinctBy { it.uri }) {
                    for (candidate in listOf(prefixed, legacy).distinct()) {
                        val doc = dir.findFile(candidate)
                        if (doc != null && doc.exists() && doc.isFile) return true
                    }
                }
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Manual "Jetzt sichern" (Backup Now):
     * - Creates ONLY missing notebook backups in RESERVE (Shield) and reachable non-primary BACKUP folders.
     * - NEVER overwrites existing backups.
     * - NEVER touches PRIMARY storage.
     */
    private fun backupAllNotebooksInternal(replay: Boolean = false): BackupResult = synchronized(notebookRepository) {
        val folders = _backupFolders.value
        val nonPrimaryFolders = folders.filter { !it.isPrimary }
        val allNotebooks = notebookRepository.listAllNotebooks()

        var totalWritten = 0
        // 1. Seed missing backups into RESERVE (Shield) without overwriting existing ones
        for (book in allNotebooks) {
            if (!notebookRepository.hasSystemBackupForNotebook(book.id)) {
                val localWords = notebookRepository.loadNotebookHistoryLocalOnly(book.id)
                if (notebookRepository.saveSystemBackupHistory(book.id, localWords)) {
                    totalWritten++
                }
            }
        }

        // 2. Seed missing backups into non-primary BACKUP folders only (never overwrite existing backups, never touch PRIMARY)
        var successfulFolders = 0
        val updatedFolders = folders.toMutableList()
        var hasChanges = false

        for (i in updatedFolders.indices) {
            val folder = updatedFolders[i]
            if (folder.isPrimary) continue
            try {
                val docDir = getDocumentDir(context, folder.uri)
                if (docDir == null || !docDir.exists() || !docDir.canWrite()) {
                    updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
                    hasChanges = true
                    continue
                }

                var folderSatisfied = 0
                for (nb in allNotebooks) {
                    val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
                    if (hasBackupFileInFolder(folder, nb.id, fileName)) {
                        folderSatisfied++
                        continue
                    }
                    val localWords = notebookRepository.loadNotebookHistoryLocalOnly(nb.id)
                    val jsonString = notebookRepository.buildNotebookJsonString(nb.id, localWords)
                    if (writeNotebookJsonToFolder(folder, fileName, jsonString)) {
                        folderSatisfied++
                        totalWritten++
                    }
                }

                val complete = folderSatisfied == allNotebooks.size
                if (complete) successfulFolders++
                updatedFolders[i] = folder.copy(
                    isReachable = complete,
                    lastBackupTimestamp = if (complete) System.currentTimeMillis() else folder.lastBackupTimestamp,
                    lastErrorMessage = if (complete) null else "Schreibfehler"
                )
                hasChanges = true
            } catch (e: Exception) {
                Log.e(TAG, "Error backing up to folder ${folder.displayName}", e)
                updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = e.localizedMessage)
                hasChanges = true
            }
        }

        if (hasChanges) {
            saveFoldersToPrefs(updatedFolders)
        }

        return BackupResult(
            totalWritten = totalWritten,
            successfulFolders = successfulFolders,
            totalFolders = nonPrimaryFolders.size
        )
    }

    /**
     * Executes a full, strictly verified manual synchronization across:
     * 1. Main History (Room database <-> Active Notebook)
     * 2. All Internal Notebooks (`System_Backups/Notizbücher/` + `Notebooks/`)
     * 3. Internal System Backups (`System_Backups/`)
     * 4. External History Storage (`System_Backups/history.json` + configured SAF folder)
     * 5. All Configured External Primary and Backup Folders
     *
     * Never masks unreachable/unwritable storage failures or reports false success.
     */
    suspend fun runFullSynchronization(
        liveRoomHistoryProvider: (suspend () -> List<WordHistoryEntity>)? = null,
        onRoomHistoryReconciled: (suspend (List<WordHistoryEntity>) -> Unit)? = null,
        externalHistoryStorage: ExternalHistoryStorage? = null
    ): FullSyncReport = fullSyncMutex.withLock {
        withContext(Dispatchers.IO) {
            _isBackingUp.value = true
            try {
                val roomItems = runCatching { liveRoomHistoryProvider?.invoke() }.getOrNull().orEmpty()
                val targetResults = mutableListOf<SyncTargetResult>()

                data class NotebookSyncState(
                    val notebook: Notebook,
                    val primaryItems: List<WordHistoryEntity>,
                    val backupItems: List<WordHistoryEntity>,
                    val localSavedOk: Boolean,
                    val systemBackupOk: Boolean
                )

                val allNotebooks = notebookRepository.listAllNotebooks()
                val activeId = notebookRepository.getActiveNotebookId()
                val notebookStates = mutableListOf<NotebookSyncState>()

                // Step 1 & 2: Reconcile Primary state per notebook and verify Internal Notebooks + System_Backups
                synchronized(notebookRepository) {
                    for (nb in allNotebooks) {
                        val tombstones = notebookRepository.loadDeletionTombstones(nb.id)
                        val primaryReconciled = notebookRepository.reconcileNotebookPrimaryHistory(
                            notebookId = nb.id,
                            liveRoomItems = if (nb.id == activeId) roomItems else null
                        )
                        val localSavedOk = notebookRepository.saveNotebookHistoryLocalOnly(nb.id, primaryReconciled)

                        val existingSys = notebookRepository.filterByTombstones(
                            notebookRepository.loadSystemBackupHistory(nb.id),
                            tombstones
                        )
                        val mergedBackup = if (primaryReconciled.isNotEmpty()) {
                            notebookRepository.filterByTombstones(
                                notebookRepository.mergeItemsCumulatively(
                                    existingItems = existingSys,
                                    incomingItems = primaryReconciled,
                                    preferIncomingOnEqualTimestamp = true
                                ),
                                tombstones
                            )
                        } else {
                            existingSys
                        }
                        val sysSavedOk = notebookRepository.saveSystemBackupHistory(nb.id, mergedBackup) &&
                            notebookRepository.loadSystemBackupHistory(nb.id).size == mergedBackup.size

                        notebookStates.add(
                            NotebookSyncState(
                                notebook = nb,
                                primaryItems = primaryReconciled,
                                backupItems = mergedBackup,
                                localSavedOk = localSavedOk,
                                systemBackupOk = sysSavedOk
                            )
                        )
                    }
                }

                // Update Room DB for Main History to match the reconciled active notebook (or empty if no saved notebooks exist)
                val activeState = notebookStates.find { it.notebook.id == activeId } ?: notebookStates.firstOrNull()
                val mainHistoryItems = activeState?.primaryItems.orEmpty()
                val roomSyncError = try {
                    onRoomHistoryReconciled?.invoke(mainHistoryItems)
                    null
                } catch (e: Exception) {
                    e.localizedMessage ?: "Room sync failed"
                }
                targetResults.add(
                    SyncTargetResult(
                        targetType = SyncTargetType.MAIN_DATABASE,
                        displayName = activeState?.notebook?.name ?: NotebookRepository.PLACEHOLDER_NOTEBOOK_NAME,
                        syncedItemCount = mainHistoryItems.size,
                        notebookCount = if (notebookStates.isEmpty()) 0 else 1,
                        succeeded = roomSyncError == null,
                        errorMessage = roomSyncError
                    )
                )

                val allInternalOk = notebookStates.all { it.localSavedOk }
                targetResults.add(
                    SyncTargetResult(
                        targetType = SyncTargetType.INTERNAL_NOTEBOOKS,
                        displayName = NotebookRepository.NOTEBOOKS_SUBFOLDER,
                        syncedItemCount = notebookStates.sumOf { it.primaryItems.size },
                        notebookCount = notebookStates.size,
                        succeeded = allInternalOk,
                        errorMessage = if (allInternalOk) null else "Local storage write verification failed"
                    )
                )

                val allSystemBackupsOk = notebookStates.all { it.systemBackupOk }
                targetResults.add(
                    SyncTargetResult(
                        targetType = SyncTargetType.SYSTEM_BACKUPS,
                        displayName = NotebookRepository.SHIELD_BACKUPS_DIR_NAME,
                        syncedItemCount = notebookStates.sumOf { it.backupItems.size },
                        notebookCount = notebookStates.size,
                        succeeded = allSystemBackupsOk,
                        errorMessage = if (allSystemBackupsOk) null else "System backup write verification failed"
                    )
                )

                // Step 4: Verify ExternalHistoryStorage (`history.json` + optional configured SAF folder)
                if (externalHistoryStorage != null) {
                    val activeTombstones = if (activeId.isNotBlank()) {
                        notebookRepository.loadDeletionTombstones(activeId)
                    } else emptyMap()
                    val existingExternalHistory = notebookRepository.filterByTombstones(
                        externalHistoryStorage.loadHistory(),
                        activeTombstones
                    )
                    val activeBackupOrPrimary = activeState?.backupItems?.ifEmpty { activeState.primaryItems }.orEmpty()
                    val mergedExternalHistory = if (activeBackupOrPrimary.isNotEmpty()) {
                        notebookRepository.filterByTombstones(
                            notebookRepository.mergeItemsCumulatively(
                                existingItems = existingExternalHistory,
                                incomingItems = activeBackupOrPrimary,
                                preferIncomingOnEqualTimestamp = true
                            ),
                            activeTombstones
                        )
                    } else {
                        existingExternalHistory
                    }
                    val (extOk, extErr) = externalHistoryStorage.saveHistoryWithVerification(mergedExternalHistory)
                    targetResults.add(
                        SyncTargetResult(
                            targetType = SyncTargetType.EXTERNAL_HISTORY,
                            displayName = externalHistoryStorage.getFolderName()
                                .takeIf { externalHistoryStorage.hasFolderUri() && it.isNotBlank() }
                                ?: ExternalHistoryStorage.FILE_NAME,
                            syncedItemCount = if (extOk) mergedExternalHistory.size else 0,
                            notebookCount = 1,
                            succeeded = extOk,
                            errorMessage = extErr
                        )
                    )
                }

                // Step 5: Sync and verify every configured external Primary & Backup folder
                val folders = _backupFolders.value
                val updatedFolders = folders.toMutableList()
                var foldersChanged = false
                for (i in updatedFolders.indices) {
                    val folder = updatedFolders[i]
                    val roleType = if (folder.isPrimary) {
                        SyncTargetType.EXTERNAL_PRIMARY_FOLDER
                    } else {
                        SyncTargetType.EXTERNAL_BACKUP_FOLDER
                    }

                    if (!isFolderReachable(folder)) {
                        updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
                        foldersChanged = true
                        targetResults.add(
                            SyncTargetResult(
                                targetType = roleType,
                                displayName = folder.displayName,
                                syncedItemCount = 0,
                                notebookCount = 0,
                                succeeded = false,
                                errorMessage = "Ordner nicht erreichbar"
                            )
                        )
                        continue
                    }

                    try {
                        var folderWrittenNotebooks = 0
                        var folderSyncedItems = 0
                        var folderError: String? = null

                        synchronized(notebookRepository) {
                            for (state in notebookStates) {
                                val nb = state.notebook
                                val tombstones = notebookRepository.loadDeletionTombstones(nb.id)
                                val fileName = ExportSharingManager.buildNotebookFileName(nb.name, defaultName = "Notizbuch")
                                val wordsForFolder = if (folder.isPrimary) {
                                    applyPendingBackup(folder, fileName)
                                    state.primaryItems
                                } else {
                                    val existingInFolder = notebookRepository.filterByTombstones(
                                        readNotebookWordsFromFolder(folder, fileName).orEmpty(),
                                        tombstones
                                    )
                                    val sourceBackup = state.backupItems.ifEmpty { state.primaryItems }
                                    notebookRepository.filterByTombstones(
                                        notebookRepository.mergeItemsCumulatively(
                                            existingItems = existingInFolder,
                                            incomingItems = sourceBackup,
                                            preferIncomingOnEqualTimestamp = true
                                        ),
                                        tombstones
                                    )
                                }

                                val jsonString = notebookRepository.buildNotebookJsonString(nb.id, wordsForFolder)
                                val wrote = writeNotebookJsonToFolder(folder, fileName, jsonString)
                                val verified = if (wrote) {
                                    runCatching {
                                        val readBack = readNotebookWordsFromFolder(folder, fileName)
                                        readBack != null && readBack.size == wordsForFolder.size
                                    }.getOrDefault(false)
                                } else false

                                if (wrote && verified) {
                                    prefs.edit().remove(pendingKey(folder, fileName)).commit()
                                    folderWrittenNotebooks++
                                    folderSyncedItems += wordsForFolder.size
                                } else {
                                    folderError = "Schreib- oder Verifizierungsfehler: ${nb.name}"
                                }
                            }
                        }

                        val complete = folderWrittenNotebooks == notebookStates.size && folderError == null
                        updatedFolders[i] = folder.copy(
                            isReachable = complete,
                            lastBackupTimestamp = if (complete) System.currentTimeMillis() else folder.lastBackupTimestamp,
                            lastErrorMessage = if (complete) null else (folderError ?: "Schreibfehler")
                        )
                        foldersChanged = true
                        targetResults.add(
                            SyncTargetResult(
                                targetType = roleType,
                                displayName = folder.displayName,
                                syncedItemCount = if (complete) folderSyncedItems else 0,
                                notebookCount = folderWrittenNotebooks,
                                succeeded = complete,
                                errorMessage = folderError
                            )
                        )
                    } catch (e: Exception) {
                        val msg = e.localizedMessage ?: "Synchronisierungsfehler"
                        updatedFolders[i] = folder.copy(isReachable = false, lastErrorMessage = msg)
                        foldersChanged = true
                        targetResults.add(
                            SyncTargetResult(
                                targetType = roleType,
                                displayName = folder.displayName,
                                syncedItemCount = 0,
                                notebookCount = 0,
                                succeeded = false,
                                errorMessage = msg
                            )
                        )
                    }
                }

                if (foldersChanged) {
                    saveFoldersToPrefs(updatedFolders)
                }

                val isOverallSuccess = targetResults.all { it.succeeded }
                val totalSynchronizedItems = maxOf(
                    mainHistoryItems.size,
                    targetResults.filter { it.succeeded }.maxOfOrNull { it.syncedItemCount } ?: 0
                )

                FullSyncReport(
                    isOverallSuccess = isOverallSuccess,
                    targets = targetResults,
                    totalSynchronizedItems = totalSynchronizedItems,
                    completedAt = System.currentTimeMillis()
                )
            } finally {
                _isBackingUp.value = false
            }
        }
    }

    data class ExternalPrimaryStartupScanResult(
        val hasExternalPrimary: Boolean = false,
        val isReachable: Boolean = true,
        val folderLabel: String? = null,
        val candidates: List<Pair<SyncDiscoveryCandidate, String>> = emptyList()
    )

    /**
     * Scans only a configured external Primary folder (`isPrimary == true`) during startup.
     * Never scans non-primary external backup folders or Shield backups into Primary.
     */
    fun scanExternalPrimaryStartupCandidates(): ExternalPrimaryStartupScanResult {
        val currentList = _backupFolders.value
        val primaryIndex = currentList.indexOfFirst { it.isPrimary }
        if (primaryIndex < 0) return ExternalPrimaryStartupScanResult()

        val externalPrimary = currentList[primaryIndex]
        val reachable = isFolderReachableReadOnly(externalPrimary, requireWrite = false)
        if (!reachable) {
            val updated = currentList.toMutableList()
            val marked = externalPrimary.copy(isReachable = false, lastErrorMessage = "Ordner nicht erreichbar")
            if (updated[primaryIndex] != marked) {
                updated[primaryIndex] = marked
                saveFoldersToPrefs(updated)
            }
            return ExternalPrimaryStartupScanResult(
                hasExternalPrimary = true,
                isReachable = false,
                folderLabel = externalPrimary.displayName,
                candidates = emptyList()
            )
        }

        val entries = runCatching { scanExternalBackupFolder(externalPrimary) }.getOrNull()
            ?: return ExternalPrimaryStartupScanResult(
                hasExternalPrimary = true,
                isReachable = false,
                folderLabel = externalPrimary.displayName,
                candidates = emptyList()
            )

        val pairs = entries.mapNotNull { entry ->
            val candidate = SyncDiscoveryCandidate(
                uniqueKey = "startup::primary_ext::${externalPrimary.uriString}::${entry.fileName}",
                source = SyncDiscoverySource.PRIMARY_NOTEBOOKS,
                notebookId = entry.notebookId,
                displayName = entry.displayName,
                wordCount = entry.wordCount,
                lastModified = entry.lastModified,
                themeColorId = entry.themeColorId,
                sourceLabel = externalPrimary.displayName,
                sourceFolderUri = externalPrimary.uriString,
                fileName = entry.fileName,
                absoluteFilePath = null
            )
            val raw = readRawJsonForPrimaryDiscoveryCandidate(candidate) ?: return@mapNotNull null
            candidate to raw
        }

        return ExternalPrimaryStartupScanResult(
            hasExternalPrimary = true,
            isReachable = true,
            folderLabel = externalPrimary.displayName,
            candidates = pairs
        )
    }

    // =========================================================================
    // Discovery Acknowledgements & Unreachable Folder Cache
    // =========================================================================

    fun acknowledgeShieldFile(fileName: String) {
        if (fileName.isBlank()) return
        acknowledgeDiscoveryKeys(listOf("shield::$fileName"))
    }

    fun acknowledgeDiscoveryKeys(keys: Collection<String>) {
        if (keys.isEmpty()) return
        synchronized(this) {
            val current = loadAcknowledgedKeys().toMutableSet()
            var changed = false
            for (k in keys) {
                if (k.isNotBlank() && current.add(k)) changed = true
            }
            if (changed) saveAcknowledgedKeys(current)
        }
    }

    private fun removeAcknowledgedKeys(keys: Collection<String>) {
        if (keys.isEmpty()) return
        synchronized(this) {
            val current = loadAcknowledgedKeys().toMutableSet()
            if (current.removeAll(keys.toSet())) {
                saveAcknowledgedKeys(current)
            }
        }
    }

    private fun loadAcknowledgedKeys(): Set<String> {
        return prefs.getStringSet(KEY_ACKNOWLEDGED_DISCOVERY_KEYS, emptySet())?.toSet() ?: emptySet()
    }

    private fun saveAcknowledgedKeys(keys: Set<String>) {
        prefs.edit().putStringSet(KEY_ACKNOWLEDGED_DISCOVERY_KEYS, keys.toSet()).commit()
    }

    private fun ensureDiscoverySeededIfNeeded(
        rawShieldEntries: List<BackupNotebookEntry>,
        reachableExternalEntries: List<BackupNotebookEntry>
    ) {
        if (prefs.getBoolean(KEY_ACKNOWLEDGED_SEEDED, false)) return
        synchronized(this) {
            if (prefs.getBoolean(KEY_ACKNOWLEDGED_SEEDED, false)) return
            val initial = (rawShieldEntries + reachableExternalEntries).map { it.uniqueKey }.toSet()
            if (initial.isNotEmpty()) {
                val merged = loadAcknowledgedKeys().toMutableSet().apply { addAll(initial) }
                saveAcknowledgedKeys(merged)
            }
            prefs.edit().putBoolean(KEY_ACKNOWLEDGED_SEEDED, true).commit()
        }
    }

    private fun loadCachedFolderEntriesMap(): MutableMap<String, List<BackupNotebookEntry>> {
        val raw = prefs.getString(KEY_CACHED_FOLDER_ENTRIES_JSON, null) ?: return LinkedHashMap()
        return try {
            val root = JSONObject(raw)
            val map = LinkedHashMap<String, List<BackupNotebookEntry>>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val folderUri = keys.next()
                val arr = root.optJSONArray(folderUri) ?: continue
                val list = mutableListOf<BackupNotebookEntry>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    list.add(
                        BackupNotebookEntry(
                            uniqueKey = o.optString("uniqueKey"),
                            notebookId = o.optString("notebookId"),
                            displayName = o.optString("displayName"),
                            wordCount = o.optInt("wordCount", 0),
                            lastModified = o.optLong("lastModified", 0L),
                            themeColorId = o.optString("themeColorId", "Dunkelblau"),
                            sourceType = BackupNotebookSourceType.EXTERNAL_FOLDER,
                            sourceLabel = o.optString("sourceLabel"),
                            sourceFolderUri = o.optString("sourceFolderUri").ifBlank { folderUri },
                            fileName = o.optString("fileName")
                        )
                    )
                }
                map[folderUri] = list
            }
            map
        } catch (_: Throwable) {
            LinkedHashMap()
        }
    }

    private fun saveCachedEntriesForFolder(folderUri: String, entries: List<BackupNotebookEntry>) {
        synchronized(this) {
            val map = loadCachedFolderEntriesMap()
            map[folderUri] = entries
            saveCachedFolderEntriesMap(map)
        }
    }

    private fun removeCachedEntriesForFolder(folderUri: String) {
        synchronized(this) {
            val map = loadCachedFolderEntriesMap()
            if (map.remove(folderUri) != null) {
                saveCachedFolderEntriesMap(map)
            }
        }
    }

    private fun saveCachedFolderEntriesMap(map: Map<String, List<BackupNotebookEntry>>) {
        val root = JSONObject()
        for ((folderUri, list) in map) {
            val arr = JSONArray()
            for (e in list) {
                arr.put(
                    JSONObject().apply {
                        put("uniqueKey", e.uniqueKey)
                        put("notebookId", e.notebookId)
                        put("displayName", e.displayName)
                        put("wordCount", e.wordCount)
                        put("lastModified", e.lastModified)
                        put("themeColorId", e.themeColorId)
                        put("sourceLabel", e.sourceLabel)
                        put("sourceFolderUri", e.sourceFolderUri ?: folderUri)
                        put("fileName", e.fileName)
                    }
                )
            }
            root.put(folderUri, arr)
        }
        prefs.edit().putString(KEY_CACHED_FOLDER_ENTRIES_JSON, root.toString()).apply()
    }

    /**
     * Strictly read-only scan across Deklo's Reserve Shield directory (`Documents/Deklo_Shield_Backups/`)
     * and all configured non-primary external Backup folders.
     * - Preserves last-known cached entries when an external folder is unreachable (never treats unavailable as empty).
     * - Removes entries for files no longer on disk inside accessible folders.
     * - Filters displayed entries by acknowledged keys so externally dropped files wait for user Sync confirmation.
     */
    suspend fun scanBackupSnapshot(): BackupScanSnapshot = withContext(Dispatchers.IO) {
        val rawShieldEntries = try {
            notebookRepository.listSystemBackupNotebooks()
        } catch (e: Exception) {
            Log.w(TAG, "Error listing shield backup notebooks: ${e.message}")
            emptyList()
        }

        val currentFolders = _backupFolders.value
        val updatedFolders = currentFolders.toMutableList()
        var foldersChanged = false
        val folderScans = mutableListOf<ExternalBackupFolderScan>()
        val cacheMap = loadCachedFolderEntriesMap()

        val reachableEntriesByFolder = LinkedHashMap<Int, List<BackupNotebookEntry>>()
        for (i in currentFolders.indices) {
            val folder = currentFolders[i]
            if (folder.isPrimary) {
                val primaryReachable = isFolderReachableReadOnly(folder, requireWrite = true)
                val markedPrimary = folder.copy(
                    isReachable = primaryReachable,
                    lastErrorMessage = if (primaryReachable) null else "Ordner nicht erreichbar"
                )
                if (updatedFolders[i] != markedPrimary) {
                    updatedFolders[i] = markedPrimary
                    foldersChanged = true
                }
                continue
            }
            if (isFolderReachableReadOnly(folder, requireWrite = false)) {
                runCatching { scanExternalBackupFolder(folder) }
                    .onSuccess { reachableEntriesByFolder[i] = it }
            }
        }

        ensureDiscoverySeededIfNeeded(
            rawShieldEntries = rawShieldEntries,
            reachableExternalEntries = reachableEntriesByFolder.values.flatten()
        )

        val currentAcknowledged = loadAcknowledgedKeys().toMutableSet()
        var ackChanged = false

        // Clean stale acknowledged shield keys only when shield directory is actually readable,
        // and include all actual shield copies on disk immediately on startup without requiring Sync.
        val shieldDir = notebookRepository.getAppShieldBackupsDirectoryReadOnly()
        val shieldReadable = notebookRepository.getShieldTreeUri() != null ||
            (shieldDir.exists() && shieldDir.isDirectory && shieldDir.canRead()) ||
            rawShieldEntries.isNotEmpty()
        if (shieldReadable) {
            val presentShieldKeys = rawShieldEntries.map { it.uniqueKey }.toSet()
            val staleShieldKeys = currentAcknowledged.filter {
                it.startsWith("shield::") && it !in presentShieldKeys
            }
            if (staleShieldKeys.isNotEmpty()) {
                currentAcknowledged.removeAll(staleShieldKeys.toSet())
                ackChanged = true
            }
            if (currentAcknowledged.addAll(presentShieldKeys)) {
                ackChanged = true
            }
        }
        val visibleShieldEntries = rawShieldEntries

        for (i in currentFolders.indices) {
            val folder = currentFolders[i]
            if (folder.isPrimary) continue

            val scannedEntries = reachableEntriesByFolder[i]
            if (scannedEntries == null) {
                val errMsg = "Ordner nicht erreichbar"
                val marked = folder.copy(isReachable = false, lastErrorMessage = errMsg)
                if (updatedFolders[i] != marked) {
                    updatedFolders[i] = marked
                    foldersChanged = true
                }
                val preservedCached = cacheMap[folder.uriString].orEmpty()
                folderScans.add(
                    ExternalBackupFolderScan(
                        folder = marked,
                        entries = preservedCached,
                        isReachable = false,
                        errorMessage = errMsg
                    )
                )
                continue
            }

            val presentKeys = scannedEntries.map { it.uniqueKey }.toSet()
            val folderPrefix = "folder::${folder.uriString}::"
            val staleFolderKeys = currentAcknowledged.filter {
                it.startsWith(folderPrefix) && it !in presentKeys
            }
            if (staleFolderKeys.isNotEmpty()) {
                currentAcknowledged.removeAll(staleFolderKeys.toSet())
                ackChanged = true
            }
            if (currentAcknowledged.addAll(presentKeys)) {
                ackChanged = true
            }

            val visibleFolderEntries = scannedEntries
            saveCachedEntriesForFolder(folder.uriString, visibleFolderEntries)

            val marked = folder.copy(isReachable = true, lastErrorMessage = null)
            if (updatedFolders[i] != marked) {
                updatedFolders[i] = marked
                foldersChanged = true
            }
            folderScans.add(
                ExternalBackupFolderScan(
                    folder = marked,
                    entries = visibleFolderEntries,
                    isReachable = true,
                    errorMessage = null
                )
            )
        }

        if (ackChanged) {
            saveAcknowledgedKeys(currentAcknowledged)
        }
        if (foldersChanged) {
            saveFoldersToPrefs(updatedFolders)
        }

        BackupScanSnapshot(
            shieldEntries = visibleShieldEntries,
            externalFolderScans = folderScans
        )
    }

    /**
     * Strictly read-only discovery scan across all three storage tiers:
     * 1. Primary location (`Documents/Deklination/Notebooks/` & configured external Primary folder)
     * 2. External Backup folders (`!isPrimary`)
     * 3. System-Backup / Shield folder (`Documents/Deklo_Shield_Backups/`)
     *
     * Never writes, imports, promotes, overwrites, or deletes files.
     */
    suspend fun scanSyncDiscoveryCandidates(): SyncDiscoveryResult = withContext(Dispatchers.IO) {
        val unavailable = mutableListOf<String>()
        val groups = mutableListOf<SyncDiscoveryGroup>()
        val acknowledged = loadAcknowledgedKeys()

        // 1. Primary candidates (local Documents/Deklination/Notebooks + external Primary folder)
        val existingPrimaryNotebooks = notebookRepository.listAllNotebooks()
        val registeredIds = existingPrimaryNotebooks.map { it.id }.toSet()
        val registeredNamesLower = existingPrimaryNotebooks.map { it.name.trim().lowercase(Locale.ROOT) }.toSet()

        val primaryCandidates = notebookRepository.scanDiscoverableLocalPrimaryCandidates().toMutableList()
        val primaryKnownIds = primaryCandidates.map { it.notebookId }.toMutableSet()
        val primaryKnownNames = primaryCandidates.map { it.displayName.trim().lowercase(Locale.ROOT) }.toMutableSet()

        val externalPrimary = _backupFolders.value.find { it.isPrimary }
        if (externalPrimary != null) {
            if (!isFolderReachableReadOnly(externalPrimary, requireWrite = false)) {
                unavailable.add(externalPrimary.displayName)
            } else {
                val scanned = runCatching { scanExternalBackupFolder(externalPrimary) }.getOrDefault(emptyList())
                for (entry in scanned) {
                    if (notebookRepository.isPrimaryNotebookTombstoned(entry.notebookId)) continue
                    val normName = entry.displayName.trim().lowercase(Locale.ROOT)
                    if (entry.notebookId in registeredIds || normName in registeredNamesLower) continue
                    if (entry.notebookId in primaryKnownIds || normName in primaryKnownNames) continue
                    primaryKnownIds.add(entry.notebookId)
                    primaryKnownNames.add(normName)
                    primaryCandidates.add(
                        SyncDiscoveryCandidate(
                            uniqueKey = "discover::primary_ext::${externalPrimary.uriString}::${entry.fileName}",
                            source = SyncDiscoverySource.PRIMARY_NOTEBOOKS,
                            notebookId = entry.notebookId,
                            displayName = entry.displayName,
                            wordCount = entry.wordCount,
                            lastModified = entry.lastModified,
                            themeColorId = entry.themeColorId,
                            sourceLabel = externalPrimary.displayName,
                            sourceFolderUri = externalPrimary.uriString,
                            fileName = entry.fileName,
                            absoluteFilePath = null
                        )
                    )
                }
            }
        }

        if (primaryCandidates.isNotEmpty()) {
            groups.add(
                SyncDiscoveryGroup(
                    source = SyncDiscoverySource.PRIMARY_NOTEBOOKS,
                    sourceLabel = primaryCandidates.first().sourceLabel,
                    folderUri = primaryCandidates.first().sourceFolderUri,
                    candidates = primaryCandidates.sortedBy { it.displayName.lowercase(Locale.ROOT) }
                )
            )
        }

        // 2. External Backup folders (non-primary)
        val externalBackupFolders = _backupFolders.value.filter { !it.isPrimary }
        for (folder in externalBackupFolders) {
            if (!isFolderReachableReadOnly(folder, requireWrite = false)) {
                unavailable.add(folder.displayName)
                continue
            }
            val rawEntries = runCatching { scanExternalBackupFolder(folder) }.getOrDefault(emptyList())
            val newForFolder = rawEntries
                .filter { it.uniqueKey !in acknowledged }
                .map { entry ->
                    SyncDiscoveryCandidate(
                        uniqueKey = entry.uniqueKey,
                        source = SyncDiscoverySource.EXTERNAL_BACKUP_FOLDER,
                        notebookId = entry.notebookId,
                        displayName = entry.displayName,
                        wordCount = entry.wordCount,
                        lastModified = entry.lastModified,
                        themeColorId = entry.themeColorId,
                        sourceLabel = folder.displayName,
                        sourceFolderUri = folder.uriString,
                        fileName = entry.fileName
                    )
                }
            if (newForFolder.isNotEmpty()) {
                groups.add(
                    SyncDiscoveryGroup(
                        source = SyncDiscoverySource.EXTERNAL_BACKUP_FOLDER,
                        sourceLabel = folder.displayName,
                        folderUri = folder.uriString,
                        candidates = newForFolder.sortedBy { it.displayName.lowercase(Locale.ROOT) }
                    )
                )
            }
        }

        // 3. System-Backup / Shield (`Documents/Deklo_Shield_Backups/`)
        val rawShield = runCatching { notebookRepository.listSystemBackupNotebooks() }.getOrDefault(emptyList())
        val newShield = rawShield
            .filter { it.uniqueKey !in acknowledged }
            .map { entry ->
                SyncDiscoveryCandidate(
                    uniqueKey = entry.uniqueKey,
                    source = SyncDiscoverySource.SYSTEM_BACKUP,
                    notebookId = entry.notebookId,
                    displayName = entry.displayName,
                    wordCount = entry.wordCount,
                    lastModified = entry.lastModified,
                    themeColorId = entry.themeColorId,
                    sourceLabel = entry.sourceLabel,
                    sourceFolderUri = entry.sourceFolderUri,
                    fileName = entry.fileName
                )
            }
        if (newShield.isNotEmpty()) {
            groups.add(
                SyncDiscoveryGroup(
                    source = SyncDiscoverySource.SYSTEM_BACKUP,
                    sourceLabel = "Documents/${NotebookRepository.SHIELD_BACKUPS_DIR_NAME}",
                    folderUri = null,
                    candidates = newShield.sortedBy { it.displayName.lowercase(Locale.ROOT) }
                )
            )
        }

        SyncDiscoveryResult(
            groups = groups,
            inaccessibleFolderLabels = unavailable.distinct()
        )
    }

    /**
     * Confirms user-selected newly discovered items from Sync strictly inside their matching source tab:
     * - PRIMARY_NOTEBOOKS -> registers inside Primary ONLY (never writes External Backups or Shield)
     * - EXTERNAL_BACKUP_FOLDER -> acknowledges inside External Backups tab ONLY
     * - SYSTEM_BACKUP -> acknowledges inside System-Backup (Shield) tab ONLY
     */
    suspend fun confirmSyncDiscoverySelection(selected: List<SyncDiscoveryCandidate>): Int = withContext(Dispatchers.IO) {
        if (selected.isEmpty()) return@withContext 0
        var confirmed = 0
        val keysToAck = mutableListOf<String>()

        for (candidate in selected) {
            when (candidate.source) {
                SyncDiscoverySource.PRIMARY_NOTEBOOKS -> {
                    val rawJson = readRawJsonForPrimaryDiscoveryCandidate(candidate)
                    if (!rawJson.isNullOrBlank()) {
                        val registered = notebookRepository.recognizeDiscoveredPrimaryCandidate(candidate, rawJson)
                        if (registered != null) confirmed++
                    }
                }
                SyncDiscoverySource.EXTERNAL_BACKUP_FOLDER,
                SyncDiscoverySource.SYSTEM_BACKUP -> {
                    keysToAck.add(candidate.uniqueKey)
                    confirmed++
                }
            }
        }

        if (keysToAck.isNotEmpty()) {
            acknowledgeDiscoveryKeys(keysToAck)
        }
        confirmed
    }

    private fun readRawJsonForPrimaryDiscoveryCandidate(candidate: SyncDiscoveryCandidate): String? {
        candidate.absoluteFilePath?.let { path ->
            val file = java.io.File(path)
            if (file.exists() && file.canRead()) {
                return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
            }
        }
        val folderUri = candidate.sourceFolderUri ?: return null
        val folder = _backupFolders.value.find { it.uriString == folderUri }
            ?: BackupFolder(uriString = folderUri, displayName = candidate.sourceLabel, isPrimary = true)
        return try {
            val doc = notebookDocument(folder, candidate.fileName, false) ?: return null
            context.contentResolver.openInputStream(doc.uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Discovers confirmed notebook snapshots stored across BOTH Reserve Shield (`Documents/Deklo_Shield_Backups/`)
     * and reachable registered external Backup folders.
     */
    suspend fun listAllBackupNotebooks(): List<BackupNotebookEntry> = withContext(Dispatchers.IO) {
        val snapshot = scanBackupSnapshot()
        (snapshot.shieldEntries + snapshot.externalFolderScans.flatMap { it.entries })
            .sortedWith(String.CASE_INSENSITIVE_ORDER.let { cmp ->
                Comparator { a, b -> cmp.compare(a.displayName.trim(), b.displayName.trim()) }
            })
    }

    private fun scanExternalBackupFolder(folder: BackupFolder): List<BackupNotebookEntry> {
        val shortFolderLabel = shortenPathMiddle(folder.displayName, 22)
        val rawEntries = mutableListOf<BackupNotebookEntry>()

        if (folder.uri.scheme == "file") {
            val dir = java.io.File(folder.uri.path ?: return emptyList())
            val nbSub = java.io.File(dir, ExportSharingManager.SUBFOLDER_NOTEBOOKS)
            val dirsToScan = listOfNotNull(
                nbSub.takeIf { it.exists() && it.isDirectory },
                dir.takeIf { it.exists() && it.isDirectory }
            )
            for (scanDir in dirsToScan) {
                val files = scanDir.listFiles { f ->
                    f.isFile &&
                        f.name.endsWith(".json", ignoreCase = true) &&
                        !f.name.startsWith(".") &&
                        !f.name.equals(NotebookRepository.HISTORY_FILE_NAME, ignoreCase = true) &&
                        !f.name.equals(NotebookRepository.SETTINGS_FILE_NAME, ignoreCase = true)
                } ?: continue
                for (f in files) {
                    try {
                        val text = f.readText(Charsets.UTF_8).trim()
                        parseBackupEntryMetadata(
                            text = text,
                            fileName = f.name,
                            lastModified = f.lastModified(),
                            folder = folder,
                            folderLabel = shortFolderLabel
                        )?.let { rawEntries.add(it) }
                    } catch (_: Exception) {}
                }
            }
        } else {
            val docDir = getDocumentDirReadOnly(context, folder.uri) ?: return emptyList()
            val nbSub = docDir.findFile(ExportSharingManager.SUBFOLDER_NOTEBOOKS)
            val dirsToScan = listOfNotNull(nbSub, docDir)
            for (scanDoc in dirsToScan) {
                val docs = try { scanDoc.listFiles() } catch (_: Exception) { emptyArray() }
                for (doc in docs) {
                    val name = doc.name ?: continue
                    if (!doc.isFile ||
                        !name.endsWith(".json", ignoreCase = true) ||
                        name.startsWith(".") ||
                        name.equals(NotebookRepository.HISTORY_FILE_NAME, ignoreCase = true) ||
                        name.equals(NotebookRepository.SETTINGS_FILE_NAME, ignoreCase = true)
                    ) continue
                    try {
                        val text = context.contentResolver.openInputStream(doc.uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }?.trim()
                            ?: continue
                        parseBackupEntryMetadata(
                            text = text,
                            fileName = name,
                            lastModified = doc.lastModified(),
                            folder = folder,
                            folderLabel = shortFolderLabel
                        )?.let { rawEntries.add(it) }
                    } catch (_: Exception) {}
                }
            }
        }

        // Deduplicate within a single external folder (by immutable notebookId if present, else normalized displayName)
        return rawEntries
            .groupBy { entry ->
                if (entry.notebookId.startsWith("nb_")) entry.notebookId
                else entry.displayName.trim().lowercase(Locale.ROOT)
            }
            .values
            .mapNotNull { group ->
                group.maxByOrNull { entry ->
                    val prefixScore = if (entry.fileName.startsWith(ExportSharingManager.NOTEBOOK_FILE_PREFIX, ignoreCase = true)) 1_000_000_000L else 0L
                    val wordScore = entry.wordCount.toLong() * 1000L
                    prefixScore + wordScore + (entry.lastModified / 1000L)
                }
            }
    }

    private fun parseBackupEntryMetadata(
        text: String,
        fileName: String,
        lastModified: Long,
        folder: BackupFolder,
        folderLabel: String
    ): BackupNotebookEntry? {
        if (text.isEmpty()) return null
        val fallbackName = ExportSharingManager.stripNotebookPrefix(
            fileName.removeSuffix(".json").removeSuffix(".JSON")
        ).trim().ifBlank { "Notizbuch" }

        var displayName = fallbackName
        var resolvedNotebookId = ""
        var wordCount = 0
        var themeColorId = "Dunkelblau"

        if (text.startsWith("[")) {
            wordCount = JSONArray(text).length()
        } else if (text.startsWith("{")) {
            val root = JSONObject(text)
            val arr = root.optJSONArray("words") ?: root.optJSONArray("history") ?: return null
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
            return null
        }

        return BackupNotebookEntry(
            uniqueKey = "folder::${folder.uriString}::$fileName",
            notebookId = resolvedNotebookId.ifBlank {
                ExportSharingManager.sanitizeFileName(displayName, defaultName = NotebookRepository.DEFAULT_NOTEBOOK_ID)
            },
            displayName = displayName,
            wordCount = wordCount,
            lastModified = lastModified,
            themeColorId = themeColorId,
            sourceType = BackupNotebookSourceType.EXTERNAL_FOLDER,
            sourceLabel = folderLabel,
            sourceFolderUri = folder.uriString,
            fileName = fileName
        )
    }

    /**
     * Reads full words and optional settings for a selected [BackupNotebookEntry].
     */
    suspend fun readBackupNotebookSnapshot(entry: BackupNotebookEntry): Pair<List<WordHistoryEntity>, NotebookSettings?> =
        withContext(Dispatchers.IO) {
            val raw = requireNotNull(readBackupNotebookRawJson(entry)) { "Cannot read ${entry.fileName}" }
            parseWordsFromNotebookOrHistoryJson(raw)
            notebookRepository.parseBackupSnapshotContent(raw, entry.fileName)
        }

    /**
     * Reads raw JSON text for a selected [BackupNotebookEntry] for export/promotion.
     */
    suspend fun exportLatestBackupNotebook(
        entry: BackupNotebookEntry,
        liveRoomItems: List<WordHistoryEntity>? = null
    ): String? {
        val archivedJson = readBackupNotebookRawJson(entry)
        return synchronized(notebookRepository) {
            val notebook = notebookRepository.listAllNotebooks().firstOrNull {
                (entry.notebookId.isNotBlank() && it.id == entry.notebookId) ||
                    it.name.equals(entry.displayName, ignoreCase = true)
            } ?: return@synchronized archivedJson
            val tombstones = notebookRepository.loadDeletionTombstones(notebook.id)
            val archive = notebookRepository.filterByTombstones(
                archivedJson?.let { parseWordsFromNotebookOrHistoryJson(it) }.orEmpty(),
                tombstones
            )
            val latest = notebookRepository.reconcileNotebookPrimaryHistory(notebook.id, liveRoomItems)
            val entries = notebookRepository.filterByTombstones(
                notebookRepository.mergeItemsCumulatively(
                    existingItems = archive,
                    incomingItems = latest,
                    preferIncomingOnEqualTimestamp = true
                ),
                tombstones
            )
            notebookRepository.buildNotebookJsonString(notebook.id, entries)
        }
    }

    suspend fun readBackupNotebookRawJson(entry: BackupNotebookEntry): String? =
        withContext(Dispatchers.IO) {
            if (entry.sourceType == BackupNotebookSourceType.SYSTEM_BACKUP) {
                return@withContext notebookRepository.readSystemBackupRawJson(entry.fileName)
            }
            val folderUri = entry.sourceFolderUri ?: return@withContext null
            val folder = _backupFolders.value.find { it.uriString == folderUri }
                ?: BackupFolder(uriString = folderUri, displayName = entry.sourceLabel)
            try {
                synchronized(notebookRepository) {
                    applyPendingBackup(folder, entry.fileName)
                    val doc = notebookDocument(folder, entry.fileName, false) ?: return@synchronized null
                    context.contentResolver.openInputStream(doc.uri)?.bufferedReader()?.use { it.readText() }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed reading backup notebook raw JSON for ${entry.displayName}: ${e.message}")
                null
            }
        }

    /**
     * Deletes strictly the targeted external backup file (`entry.fileName`) from its registered external Backup folder.
     * In-app deletion of Shield (`SYSTEM_BACKUP`) entries is strictly prohibited and always returns `false`.
     */
    suspend fun deleteBackupNotebookEntry(entry: BackupNotebookEntry): Boolean =
        withContext(Dispatchers.IO) {
            if (entry.sourceType == BackupNotebookSourceType.SYSTEM_BACKUP) {
                Log.i(TAG, "In-app deletion blocked for System-Backup (Shield): ${entry.fileName}")
                return@withContext false
            }

            val folderUri = entry.sourceFolderUri ?: return@withContext false
            val folder = _backupFolders.value.find { it.uriString == folderUri }
                ?: BackupFolder(uriString = folderUri, displayName = entry.sourceLabel)
            if (entry.fileName.isBlank()) return@withContext false

            try {
                val deletedOk = if (folder.uri.scheme == "file") {
                    val dir = java.io.File(folder.uri.path ?: return@withContext false)
                    val nbSub = java.io.File(dir, ExportSharingManager.SUBFOLDER_NOTEBOOKS)
                    val candidates = listOf(
                        java.io.File(nbSub, entry.fileName),
                        java.io.File(dir, entry.fileName)
                    ).filter { it.exists() && it.isFile }
                    if (candidates.isEmpty()) {
                        false
                    } else {
                        candidates.all { target -> target.delete() && !target.exists() }
                    }
                } else {
                    val docDir = getDocumentDir(context, folder.uri) ?: return@withContext false
                    val nbSub = docDir.findFile(ExportSharingManager.SUBFOLDER_NOTEBOOKS)
                    val exactSubDoc = nbSub?.findFile(entry.fileName)
                    val exactRootDoc = docDir.findFile(entry.fileName)
                    val candidates = listOfNotNull(exactSubDoc, exactRootDoc).filter { it.exists() }
                    if (candidates.isEmpty()) {
                        false
                    } else {
                        candidates.all { doc -> doc.delete() && !doc.exists() }
                    }
                }
                if (deletedOk) {
                    removeAcknowledgedKeys(listOf(entry.uniqueKey))
                    synchronized(this@NotebookBackupManager) {
                        val map = loadCachedFolderEntriesMap()
                        val currentList = map[folderUri]
                        if (currentList != null) {
                            map[folderUri] = currentList.filterNot { it.uniqueKey == entry.uniqueKey }
                            saveCachedFolderEntriesMap(map)
                        }
                    }
                }
                deletedOk
            } catch (e: Exception) {
                Log.w(TAG, "Failed deleting external backup notebook entry ${entry.displayName}: ${e.message}")
                false
            }
        }

    suspend fun deleteExternalBackupEntries(entries: List<BackupNotebookEntry>): BulkDeleteResult =
        withContext(Dispatchers.IO) {
            val externalOnly = entries.filter { it.sourceType == BackupNotebookSourceType.EXTERNAL_FOLDER }
            var deletedCount = 0
            val failedNames = mutableListOf<String>()
            for (entry in externalOnly) {
                if (deleteBackupNotebookEntry(entry)) {
                    deletedCount++
                } else {
                    failedNames.add(entry.displayName)
                }
            }
            BulkDeleteResult(
                requestedCount = externalOnly.size,
                deletedCount = deletedCount,
                failedNames = failedNames
            )
        }
}

