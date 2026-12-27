package com.example.dalyoko.data.budget

import androidx.room.withTransaction
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.BudgetPoolEntity
import com.example.dalyoko.data.local.BudgetReservationEntity
import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface BudgetStore {
    suspend fun <R> transaction(block: suspend () -> R): R
    suspend fun insertPoolIgnore(pool: BudgetPoolEntity)
    suspend fun getPool(poolKey: String): BudgetPoolEntity?
    suspend fun updatePoolLimit(poolKey: String, limitMicros: Long, maxRequests: Int, updatedAt: Long)
    suspend fun insertEntryIgnore(entry: UsageLedgerEntryEntity): Long
    suspend fun getEntry(attemptId: String): UsageLedgerEntryEntity?
    suspend fun saveEntry(entry: UsageLedgerEntryEntity)
    suspend fun getAllEntries(): List<UsageLedgerEntryEntity>
    suspend fun getReservedEntries(): List<UsageLedgerEntryEntity> =
        getAllEntries().filter { it.settlementState == SettlementStates.RESERVED }
    suspend fun getEntriesByPool(poolKey: String): List<UsageLedgerEntryEntity>
    suspend fun sumOccupiedByPool(poolKey: String): Long
    suspend fun sumOccupiedByDay(dayKey: String): Long
    suspend fun countByPool(poolKey: String): Int
    suspend fun upsertReservation(entity: BudgetReservationEntity)
    suspend fun getReservation(attemptId: String): BudgetReservationEntity?
}

class RoomBudgetStore(private val db: AppDatabase) : BudgetStore {
    private val dao get() = db.budgetDao()

    override suspend fun <R> transaction(block: suspend () -> R): R = db.withTransaction { block() }

    override suspend fun insertPoolIgnore(pool: BudgetPoolEntity) { dao.insertPoolIgnore(pool) }

    override suspend fun getPool(poolKey: String): BudgetPoolEntity? = dao.getPool(poolKey)

    override suspend fun updatePoolLimit(poolKey: String, limitMicros: Long, maxRequests: Int, updatedAt: Long) {
        dao.updatePool(poolKey, limitMicros, maxRequests, updatedAt)
    }

    override suspend fun insertEntryIgnore(entry: UsageLedgerEntryEntity): Long = dao.insertEntryIgnore(entry)

    override suspend fun getEntry(attemptId: String): UsageLedgerEntryEntity? = dao.getEntry(attemptId)

    override suspend fun saveEntry(entry: UsageLedgerEntryEntity) { dao.updateEntry(entry) }

    override suspend fun getAllEntries(): List<UsageLedgerEntryEntity> = dao.getAll()

    override suspend fun getReservedEntries(): List<UsageLedgerEntryEntity> = dao.getReserved()

    override suspend fun getEntriesByPool(poolKey: String): List<UsageLedgerEntryEntity> = dao.getByPool(poolKey)

    override suspend fun sumOccupiedByPool(poolKey: String): Long = dao.sumOccupiedByPool(poolKey)

    override suspend fun sumOccupiedByDay(dayKey: String): Long = dao.sumOccupiedByDay(dayKey)

    override suspend fun countByPool(poolKey: String): Int = dao.countByPool(poolKey)

    override suspend fun upsertReservation(entity: BudgetReservationEntity) { dao.upsertReservation(entity) }

    override suspend fun getReservation(attemptId: String): BudgetReservationEntity? = dao.getReservation(attemptId)
}

class InMemoryBudgetStore : BudgetStore {
    private val txMutex = Mutex()
    private val pools = linkedMapOf<String, BudgetPoolEntity>()
    private val entries = linkedMapOf<String, UsageLedgerEntryEntity>()
    private val reservations = linkedMapOf<String, BudgetReservationEntity>()

    override suspend fun <R> transaction(block: suspend () -> R): R = txMutex.withLock { block() }

    override suspend fun insertPoolIgnore(pool: BudgetPoolEntity) { pools.putIfAbsent(pool.poolKey, pool) }

    override suspend fun getPool(poolKey: String): BudgetPoolEntity? = pools[poolKey]

    override suspend fun updatePoolLimit(poolKey: String, limitMicros: Long, maxRequests: Int, updatedAt: Long) {
        pools[poolKey]?.let { pools[poolKey] = it.copy(limitMicros = limitMicros, maxRequests = maxRequests, updatedAt = updatedAt) }
    }

    override suspend fun insertEntryIgnore(entry: UsageLedgerEntryEntity): Long {
        if (entries.containsKey(entry.attemptId)) return -1L
        entries[entry.attemptId] = entry
        return 1L
    }

    override suspend fun getEntry(attemptId: String): UsageLedgerEntryEntity? = entries[attemptId]

    override suspend fun saveEntry(entry: UsageLedgerEntryEntity) { entries[entry.attemptId] = entry }

    override suspend fun getAllEntries(): List<UsageLedgerEntryEntity> = entries.values.toList()

    override suspend fun getEntriesByPool(poolKey: String): List<UsageLedgerEntryEntity> = entries.values.filter { it.poolKey == poolKey }

    override suspend fun sumOccupiedByPool(poolKey: String): Long =
        getEntriesByPool(poolKey).sumOf(::occupiedAmount)

    override suspend fun sumOccupiedByDay(dayKey: String): Long =
        entries.values.filter { it.dayKey == dayKey }.sumOf(::occupiedAmount)

    override suspend fun countByPool(poolKey: String): Int = getEntriesByPool(poolKey).size

    override suspend fun upsertReservation(entity: BudgetReservationEntity) { reservations[entity.attemptId] = entity }

    override suspend fun getReservation(attemptId: String): BudgetReservationEntity? = reservations[attemptId]

    companion object {
        internal fun occupiedAmount(e: UsageLedgerEntryEntity): Long = when (e.settlementState) {
            SettlementStates.SETTLED -> e.settledCostMicros ?: 0L
            SettlementStates.RELEASED -> 0L
            else -> e.reservedCostMicros
        }
    }
}
