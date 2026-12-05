package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface WordHistoryDao {
    @Query("SELECT * FROM search_history WHERE LOWER(word) != 'null' AND TRIM(word) != '' ORDER BY timestamp DESC")
    fun getAllHistory(): Flow<List<WordHistoryEntity>>

    @Query("SELECT * FROM search_history WHERE LOWER(word) != 'null' AND TRIM(word) != '' ORDER BY timestamp DESC")
    suspend fun getAllHistoryList(): List<WordHistoryEntity>

    @Query("SELECT * FROM search_history WHERE LOWER(type) = LOWER(:type) AND LOWER(word) != 'null' AND TRIM(word) != '' ORDER BY timestamp DESC")
    fun getHistoryByType(type: String): Flow<List<WordHistoryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: WordHistoryEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(entities: List<WordHistoryEntity>)

    @Transaction
    suspend fun replaceAllHistory(entities: List<WordHistoryEntity>) {
        clearAll()
        if (entities.isNotEmpty()) {
            val seen = HashSet<String>(entities.size)
            val normalized = ArrayList<WordHistoryEntity>(entities.size)
            val usedIds = HashSet<Long>()
            var nextId = entities.maxOfOrNull { it.id }?.coerceAtLeast(0L) ?: 0L
            for (entity in entities) {
                val cleanWord = entity.word.trim()
                if (cleanWord.isBlank() || cleanWord.equals("null", ignoreCase = true)) continue
                val dedupKey = "${cleanWord.lowercase()}_${entity.type.trim().lowercase()}"
                if (seen.add(dedupKey)) {
                    val id = if (entity.id > 0 && usedIds.add(entity.id)) entity.id else ++nextId
                    normalized.add(entity.copy(id = id, word = cleanWord))
                }
            }
            for (chunk in normalized.chunked(250)) {
                insertAll(chunk)
            }
        }
    }

    @Query("DELETE FROM search_history WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM search_history WHERE LOWER(word) = LOWER(:word)")
    suspend fun deleteByWord(word: String)

    @Query("DELETE FROM search_history WHERE LOWER(word) = LOWER(:word) AND LOWER(type) = LOWER(:type)")
    suspend fun deleteByWordAndType(word: String, type: String)

    @Query("DELETE FROM search_history WHERE LOWER(word) = 'null' OR TRIM(word) = '' OR word IS NULL")
    suspend fun deleteCorruptedNullEntries()

    @Query("DELETE FROM search_history")
    suspend fun clearAll()

    @Query("DELETE FROM search_history WHERE LOWER(type) = LOWER(:type)")
    suspend fun clearByType(type: String)

    @Query("SELECT * FROM search_history WHERE id = :id LIMIT 1")
    suspend fun findById(id: Long): WordHistoryEntity?

    @Query("SELECT * FROM search_history WHERE LOWER(word) = LOWER(:word) LIMIT 1")
    suspend fun findByWord(word: String): WordHistoryEntity?

    @Query("SELECT * FROM search_history WHERE LOWER(word) = LOWER(:word) AND LOWER(type) = LOWER(:type) LIMIT 1")
    suspend fun findByWordAndType(word: String, type: String): WordHistoryEntity?

    @Query("UPDATE search_history SET manualTranslation = :manualTranslation WHERE LOWER(word) = LOWER(:word)")
    suspend fun updateManualTranslation(word: String, manualTranslation: String)

    @Query("UPDATE search_history SET manualTranslation = :manualTranslation WHERE LOWER(word) = LOWER(:word) AND LOWER(type) = LOWER(:type)")
    suspend fun updateManualTranslationByWordAndType(word: String, type: String, manualTranslation: String)

    @Query("UPDATE search_history SET manualTranslation = :manualTranslation WHERE id = :id")
    suspend fun updateManualTranslationById(id: Long, manualTranslation: String)
}

