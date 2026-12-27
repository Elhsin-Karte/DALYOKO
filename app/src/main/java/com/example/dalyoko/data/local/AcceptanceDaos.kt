package com.example.dalyoko.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface RunAcceptanceDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSpec(entity: RunAcceptanceSpecEntity)

    @Query("SELECT * FROM run_acceptance_specs WHERE runId = :runId LIMIT 1")
    suspend fun getSpec(runId: String): RunAcceptanceSpecEntity?

    @Query("SELECT * FROM run_acceptance_specs WHERE runId = :runId LIMIT 1")
    fun observeSpec(runId: String): Flow<RunAcceptanceSpecEntity?>

    @Query("SELECT * FROM run_acceptance_specs WHERE conversationId = :conversationId ORDER BY updatedAt DESC, createdAt DESC LIMIT 1")
    fun observeLatestSpec(conversationId: String): Flow<RunAcceptanceSpecEntity?>

    @Query("SELECT * FROM run_acceptance_specs WHERE conversationId = :conversationId ORDER BY updatedAt DESC, createdAt DESC LIMIT 1")
    suspend fun getLatestSpec(conversationId: String): RunAcceptanceSpecEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertItems(items: List<RunExpectedArtifactEntity>)

    @Update
    suspend fun updateItem(entity: RunExpectedArtifactEntity)

    @Query("SELECT * FROM run_expected_artifacts WHERE runId = :runId ORDER BY rowid ASC")
    suspend fun getItems(runId: String): List<RunExpectedArtifactEntity>

    @Query("SELECT * FROM run_expected_artifacts WHERE runId = :runId ORDER BY rowid ASC")
    fun observeItems(runId: String): Flow<List<RunExpectedArtifactEntity>>

    @Query("SELECT * FROM run_expected_artifacts WHERE id = :itemId LIMIT 1")
    suspend fun getItem(itemId: String): RunExpectedArtifactEntity?

    @Query("DELETE FROM run_expected_artifacts WHERE runId = :runId")
    suspend fun deleteItemsForRun(runId: String)

    @Query("DELETE FROM run_acceptance_specs WHERE runId = :runId")
    suspend fun deleteSpec(runId: String)
}
