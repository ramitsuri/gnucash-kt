package com.ramitsuri.gnucashreports.ledger

import com.ramitsuri.gnucashreports.model.report.MonthYear
import java.util.concurrent.locks.ReentrantLock

class LedgerStore(
    val dbPath: String,
    val backupRetentionDays: Int = 30,
    var onMutation: (MonthYear) -> Unit = {},
) {
    private val writeLock = ReentrantLock()
    val reader = LedgerReader(dbPath)
    val writer = LedgerWriter(
        dbPath = dbPath,
        backupRetentionDays = backupRetentionDays,
        onMutation = { onMutation(it) },
        writeLock = writeLock,
    )

    fun checkLock(): LockState = reader.checkLock()

    fun clearStaleLock() = writer.clearStaleLock(reader)

    fun commitTransaction(draft: TransactionDraft) = writer.commitTransaction(draft, reader)

    fun commitBatch(drafts: List<TransactionDraft>) = writer.commitBatch(drafts, reader)

    fun editTransaction(guid: String, draft: TransactionDraft) =
        writer.editTransaction(guid, draft, reader)

    fun deleteTransaction(guid: String) = writer.deleteTransaction(guid, reader)

    fun resolveCurrencyGuid(mnemonic: String = "USD"): String = reader.resolveCurrencyGuid(mnemonic)

    fun fetchAccounts(): List<LedgerAccount> = reader.fetchAccounts()

    fun getAccountBalance(accountGuid: String, recursive: Boolean = true): Long =
        reader.getAccountBalance(accountGuid, recursive)

    fun fetchAccountSummary(accountGuid: String): AccountBalanceSummary =
        reader.fetchAccountSummary(accountGuid)

    fun fetchAccountTransactionCount(accountGuid: String, searchQuery: String? = null): Int =
        reader.fetchAccountTransactionCount(accountGuid, searchQuery)

    fun fetchAccountHistory(
        accountGuid: String,
        limit: Int = 250,
        offset: Int = 0,
        orderDescending: Boolean = true,
        accountsByGuid: Map<String, LedgerAccount>? = null,
        searchQuery: String? = null,
    ): List<AccountTransactionRecord> = reader.fetchAccountHistory(
        accountGuid = accountGuid,
        limit = limit,
        offset = offset,
        orderDescending = orderDescending,
        accountsByGuid = accountsByGuid,
        searchQuery = searchQuery,
    )

    fun findDuplicates(cardAccountGuid: String, amountCents: Long, dateYYYYMMDD: String): Int =
        reader.findDuplicates(cardAccountGuid, amountCents, dateYYYYMMDD)

    fun loadHistoryIndex(): HistoryIndex = reader.loadHistoryIndex()

    fun verifyLedgerIntegrity(): LedgerIntegrityReport = reader.verifyLedgerIntegrity()
}
