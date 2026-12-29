package com.example.dalyoko.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface TrialGroupDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TrialGroupEntity)

    @Query("SELECT * FROM trial_groups WHERE id = :id LIMIT 1")
    suspend fun get(id: String): TrialGroupEntity?

    @Query("SELECT * FROM trial_groups ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<TrialGroupEntity>>

    @Query("SELECT * FROM trial_groups ORDER BY createdAt DESC")
    suspend fun getAll(): List<TrialGroupEntity>
}

@Dao
interface TrialBranchDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TrialBranchEntity)

    @Query("SELECT * FROM trial_branches WHERE id = :id LIMIT 1")
    suspend fun get(id: String): TrialBranchEntity?

    @Query("SELECT * FROM trial_branches WHERE trialConversationId = :conversationId LIMIT 1")
    suspend fun getByTrialConversationId(conversationId: String): TrialBranchEntity?

    @Query("SELECT * FROM trial_branches WHERE groupId = :groupId ORDER BY side ASC")
    suspend fun getByGroup(groupId: String): List<TrialBranchEntity>

    @Query("SELECT * FROM trial_branches WHERE groupId = :groupId ORDER BY side ASC")
    fun observeByGroup(groupId: String): Flow<List<TrialBranchEntity>>
}

@Dao
interface TrialFileChangeDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TrialFileChangeEntity)

    @Query("SELECT * FROM trial_file_changes WHERE branchId = :branchId ORDER BY relativePath ASC")
    suspend fun getByBranch(branchId: String): List<TrialFileChangeEntity>

    @Query("SELECT * FROM trial_file_changes WHERE branchId = :branchId AND relativePath = :relativePath LIMIT 1")
    suspend fun getForPath(branchId: String, relativePath: String): TrialFileChangeEntity?

    @Query("DELETE FROM trial_file_changes WHERE branchId = :branchId AND relativePath = :relativePath")
    suspend fun deleteForPath(branchId: String, relativePath: String)
}

@Dao
interface TrialAdoptionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TrialAdoptionEntity)

    @Query("SELECT * FROM trial_adoptions WHERE id = :id LIMIT 1")
    suspend fun get(id: String): TrialAdoptionEntity?

    @Query("SELECT * FROM trial_adoptions WHERE groupId = :groupId ORDER BY createdAt DESC")
    suspend fun getByGroup(groupId: String): List<TrialAdoptionEntity>

    @Query("SELECT * FROM trial_adoptions WHERE groupId = :groupId ORDER BY createdAt DESC")
    fun observeByGroup(groupId: String): Flow<List<TrialAdoptionEntity>>

    @Query("SELECT * FROM trial_adoptions WHERE status = :status ORDER BY createdAt ASC")
    suspend fun getByStatus(status: String): List<TrialAdoptionEntity>
}

@Dao
interface TrialResultCardDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TrialResultCardEntity)

    @Query("SELECT * FROM trial_result_cards WHERE id = :id LIMIT 1")
    suspend fun get(id: String): TrialResultCardEntity?

    @Query("SELECT * FROM trial_result_cards WHERE branchId = :branchId ORDER BY createdAt ASC")
    suspend fun getByBranch(branchId: String): List<TrialResultCardEntity>

    @Query(
        "SELECT * FROM trial_result_cards WHERE branchId IN (SELECT id FROM trial_branches WHERE groupId = :groupId) ORDER BY createdAt DESC",
    )
    suspend fun getByGroup(groupId: String): List<TrialResultCardEntity>

    @Query(
        "SELECT * FROM trial_result_cards WHERE branchId IN (SELECT id FROM trial_branches WHERE groupId = :groupId) ORDER BY createdAt DESC",
    )
    fun observeByGroup(groupId: String): Flow<List<TrialResultCardEntity>>
}
