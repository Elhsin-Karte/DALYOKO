package com.example.dalyoko.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface BudgetDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPoolIgnore(entity: BudgetPoolEntity): Long

    @Query("SELECT * FROM budget_pools WHERE poolKey = :poolKey LIMIT 1")
    suspend fun getPool(poolKey: String): BudgetPoolEntity?

    @Query("SELECT * FROM budget_pools")
    suspend fun getAllPools(): List<BudgetPoolEntity>

    @Query("UPDATE budget_pools SET limitMicros = :limitMicros, maxRequests = :maxRequests, updatedAt = :updatedAt WHERE poolKey = :poolKey")
    suspend fun updatePool(poolKey: String, limitMicros: Long, maxRequests: Int, updatedAt: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEntryIgnore(entity: UsageLedgerEntryEntity): Long

    @Update
    suspend fun updateEntry(entity: UsageLedgerEntryEntity)

    @Query("SELECT * FROM usage_ledger_entries WHERE attemptId = :attemptId LIMIT 1")
    suspend fun getEntry(attemptId: String): UsageLedgerEntryEntity?

    @Query("SELECT * FROM usage_ledger_entries WHERE logicalRequestId = :logicalRequestId ORDER BY createdAt ASC, rowid ASC")
    suspend fun getByLogicalRequest(logicalRequestId: String): List<UsageLedgerEntryEntity>

    @Query("SELECT * FROM usage_ledger_entries WHERE runId = :runId ORDER BY createdAt ASC, rowid ASC")
    suspend fun getByRun(runId: String): List<UsageLedgerEntryEntity>

    @Query("SELECT * FROM usage_ledger_entries WHERE runId = :runId ORDER BY createdAt ASC, rowid ASC")
    fun observeByRun(runId: String): Flow<List<UsageLedgerEntryEntity>>

    @Query("SELECT * FROM usage_ledger_entries WHERE poolKey = :poolKey ORDER BY createdAt ASC, rowid ASC")
    suspend fun getByPool(poolKey: String): List<UsageLedgerEntryEntity>

    @Query("SELECT * FROM usage_ledger_entries WHERE poolKey = :poolKey ORDER BY createdAt ASC, rowid ASC")
    fun observeByPool(poolKey: String): Flow<List<UsageLedgerEntryEntity>>

    @Query("SELECT * FROM budget_pools WHERE poolKey = :poolKey LIMIT 1")
    fun observePool(poolKey: String): Flow<BudgetPoolEntity?>

    @Query("SELECT * FROM usage_ledger_entries ORDER BY createdAt DESC, rowid DESC")
    suspend fun getAll(): List<UsageLedgerEntryEntity>

    @Query("SELECT * FROM usage_ledger_entries ORDER BY createdAt DESC, rowid DESC")
    fun observeAll(): Flow<List<UsageLedgerEntryEntity>>

    @Query("SELECT * FROM usage_ledger_entries WHERE settlementState = 'PENDING_REVIEW' ORDER BY createdAt ASC")
    suspend fun getPendingReview(): List<UsageLedgerEntryEntity>

    @Query("SELECT * FROM usage_ledger_entries WHERE settlementState = 'RESERVED' ORDER BY createdAt ASC")
    suspend fun getReserved(): List<UsageLedgerEntryEntity>

    @Query(
        """
        SELECT COALESCE(SUM(CASE
            WHEN settlementState = 'SETTLED' THEN COALESCE(settledCostMicros, 0)
            WHEN settlementState = 'RELEASED' THEN 0
            ELSE reservedCostMicros END), 0)
        FROM usage_ledger_entries WHERE poolKey = :poolKey
        """,
    )
    suspend fun sumOccupiedByPool(poolKey: String): Long

    @Query(
        """
        SELECT COALESCE(SUM(CASE
            WHEN settlementState = 'SETTLED' THEN COALESCE(settledCostMicros, 0)
            WHEN settlementState = 'RELEASED' THEN 0
            ELSE reservedCostMicros END), 0)
        FROM usage_ledger_entries WHERE dayKey = :dayKey
        """,
    )
    suspend fun sumOccupiedByDay(dayKey: String): Long

    @Query("SELECT COUNT(*) FROM usage_ledger_entries WHERE poolKey = :poolKey")
    suspend fun countByPool(poolKey: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertReservation(entity: BudgetReservationEntity)

    @Query("SELECT * FROM budget_reservations WHERE attemptId = :attemptId LIMIT 1")
    suspend fun getReservation(attemptId: String): BudgetReservationEntity?

    @Query("SELECT * FROM budget_reservations WHERE poolKey = :poolKey")
    suspend fun getReservationsByPool(poolKey: String): List<BudgetReservationEntity>
}
