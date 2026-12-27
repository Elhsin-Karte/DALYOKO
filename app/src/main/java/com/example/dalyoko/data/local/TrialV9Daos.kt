package com.example.dalyoko.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface TrialBaselineDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TrialBaselineEntity)

    @Query("SELECT * FROM trial_baselines WHERE groupId = :groupId LIMIT 1")
    suspend fun get(groupId: String): TrialBaselineEntity?

    @Query("SELECT * FROM trial_baselines WHERE groupId = :groupId LIMIT 1")
    fun observe(groupId: String): Flow<TrialBaselineEntity?>

    @Query("SELECT * FROM trial_baselines")
    suspend fun getAll(): List<TrialBaselineEntity>
}

@Dao
interface TrialBaselineFileDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<TrialBaselineFileEntity>)

    @Query("SELECT * FROM trial_baseline_files WHERE groupId = :groupId ORDER BY relativePath ASC")
    suspend fun getByGroup(groupId: String): List<TrialBaselineFileEntity>

    @Query("SELECT * FROM trial_baseline_files WHERE groupId = :groupId ORDER BY relativePath ASC")
    fun observeByGroup(groupId: String): Flow<List<TrialBaselineFileEntity>>

    @Query("SELECT * FROM trial_baseline_files WHERE groupId = :groupId AND relativePath = :relativePath LIMIT 1")
    suspend fun getForPath(groupId: String, relativePath: String): TrialBaselineFileEntity?
}

@Dao
interface TrialAttemptDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TrialAttemptEntity)

    @Query("SELECT * FROM trial_attempts WHERE id = :id LIMIT 1")
    suspend fun get(id: String): TrialAttemptEntity?

    @Query("SELECT * FROM trial_attempts WHERE branchId = :branchId ORDER BY createdAt DESC, id DESC")
    suspend fun getByBranch(branchId: String): List<TrialAttemptEntity>

    @Query("SELECT * FROM trial_attempts WHERE groupId = :groupId ORDER BY createdAt DESC, id DESC")
    suspend fun getByGroup(groupId: String): List<TrialAttemptEntity>

    @Query("SELECT * FROM trial_attempts WHERE groupId = :groupId ORDER BY createdAt DESC, id DESC")
    fun observeByGroup(groupId: String): Flow<List<TrialAttemptEntity>>

    @Query("SELECT * FROM trial_attempts WHERE status = :status ORDER BY createdAt ASC")
    suspend fun getByStatus(status: String): List<TrialAttemptEntity>
}
