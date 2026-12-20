package com.ramitsuri.gnucashreports.ledger

import com.ramitsuri.gnucashreports.model.report.MonthYear
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class LedgerWriter(
    val dbPath: String,
    val backupRetentionDays: Int = 30,
    var onMutation: (MonthYear) -> Unit = {},
    private val writeLock: ReentrantLock = ReentrantLock(),
) {
    private val hex32Regex = Regex("^[0-9a-f]{32}$")

    private fun <T> withConnection(block: (Connection) -> T): T {
        val url = "jdbc:sqlite:$dbPath"
        return DriverManager.getConnection(url).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("PRAGMA busy_timeout = 10000;")
            }
            block(conn)
        }
    }

    fun clearStaleLock(reader: LedgerReader = LedgerReader(dbPath)) = writeLock.withLock {
        when (val lockState = reader.checkLock()) {
            is LockState.Stale -> reader.clearStaleLock()
            is LockState.Locked -> throw DatabaseLockedException(lockState.hostname, lockState.pid)
            is LockState.Unlocked -> {}
        }
    }

    fun commitTransaction(draft: TransactionDraft, reader: LedgerReader = LedgerReader(dbPath)) {
        commitBatch(listOf(draft), reader)
    }

    fun commitBatch(drafts: List<TransactionDraft>, reader: LedgerReader = LedgerReader(dbPath)) =
        writeLock.withLock {
            if (drafts.isEmpty()) return@withLock

            // 1. Validate every draft before starting write transaction
            withConnection { conn ->
                val existingAccountGuids = fetchAllAccountGuids(conn)
                for (draft in drafts) {
                    validateDraft(draft, existingAccountGuids)
                }
            }

            // 2. Lock check & stale lock clearing
            when (val lockState = reader.checkLock()) {
                is LockState.Stale -> reader.clearStaleLock()
                is LockState.Locked -> throw DatabaseLockedException(
                    lockState.hostname,
                    lockState.pid,
                )
                is LockState.Unlocked -> {}
            }

            // 3. Backup before first write of the day
            BackupManager.createDailyBackupIfNeeded(dbPath, backupRetentionDays)

            // 4. Determine idempotency & filter out already committed drafts
            val draftsToInsert = ArrayList<TransactionDraft>()
            withConnection { conn ->
                for (draft in drafts) {
                    if (isAlreadyCommitted(conn, draft)) {
                        // Identical draft already exists -> treat as committed
                        continue
                    }
                    // Check if guid exists with DIFFERENT data -> conflict
                    if (transactionGuidExists(conn, draft.guid)) {
                        throw DuplicateGuidConflictException(draft.guid)
                    }
                    draftsToInsert.add(draft)
                }
            }

            if (draftsToInsert.isEmpty()) return@withLock

            // 5. Execute all inserts inside ONE SQLite transaction
            val insertedMonthYears = ArrayList<MonthYear>()
            withConnection { conn ->
                conn.autoCommit = false
                try {
                    for (draft in draftsToInsert) {
                        insertTransaction(conn, draft)
                        verifyPostWriteIntegrity(conn, draft.guid)
                        insertedMonthYears.add(DateNormalization.parseMonthYear(draft.postDate))
                    }
                    conn.commit()
                } catch (e: Exception) {
                    conn.rollback()
                    throw e
                } finally {
                    conn.autoCommit = true
                }
            }

            // 6. Invoke onMutation callback after successful commit
            if (insertedMonthYears.isNotEmpty()) {
                val earliestAffected = insertedMonthYears.minOrNull()!!
                onMutation(earliestAffected)
            }
        }

    fun deleteTransaction(guid: String, reader: LedgerReader = LedgerReader(dbPath)) =
        writeLock.withLock {
            // 1. Fetch existing post_date
            val postDate = withConnection { conn ->
                val sql = "SELECT post_date FROM transactions WHERE guid = ?;"
                conn.prepareStatement(sql).use { stmt ->
                    stmt.setString(1, guid)
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) rs.getString("post_date") else null
                    }
                }
            } ?: throw NotFoundException("Transaction with GUID '$guid' not found.")

            // 2. Lock check
            when (val lockState = reader.checkLock()) {
                is LockState.Stale -> reader.clearStaleLock()
                is LockState.Locked -> throw DatabaseLockedException(
                    lockState.hostname,
                    lockState.pid,
                )
                is LockState.Unlocked -> {}
            }

            // 3. Backup before write
            BackupManager.createDailyBackupIfNeeded(dbPath, backupRetentionDays)

            // 4. Delete inside ONE SQLite transaction
            withConnection { conn ->
                conn.autoCommit = false
                try {
                    conn.prepareStatement("DELETE FROM splits WHERE tx_guid = ?;").use { stmt ->
                        stmt.setString(1, guid)
                        stmt.executeUpdate()
                    }
                    conn.prepareStatement("DELETE FROM transactions WHERE guid = ?;").use { stmt ->
                        stmt.setString(1, guid)
                        stmt.executeUpdate()
                    }
                    conn.commit()
                } catch (e: Exception) {
                    conn.rollback()
                    throw e
                } finally {
                    conn.autoCommit = true
                }
            }

            // 5. Invoke onMutation callback
            val deletedMonthYear = DateNormalization.parseMonthYear(postDate)
            onMutation(deletedMonthYear)
        }

    private fun validateDraft(draft: TransactionDraft, validAccountGuids: Set<String>) {
        if (draft.description.trim().isEmpty()) {
            throw InvalidTransactionException("Transaction description cannot be empty.")
        }
        if (draft.currencyGuid.trim().isEmpty()) {
            throw InvalidTransactionException("Currency GUID cannot be empty.")
        }
        if (!hex32Regex.matches(draft.guid)) {
            val msg = "Transaction GUID '${draft.guid}' is invalid. " +
                "Must be 32 lowercase hex characters."
            throw InvalidTransactionException(msg)
        }
        if (draft.splits.size < 2) {
            throw InvalidTransactionException(
                "Transaction '${draft.description}' must have at least 2 splits.",
            )
        }
        val sum = draft.splits.sumOf { it.valueNum }
        if (sum != 0L) {
            throw InvalidTransactionException(
                "Transaction '${draft.description}' is not balanced (sum = $sum).",
            )
        }
        for (split in draft.splits) {
            if (!hex32Regex.matches(split.guid)) {
                val msg = "Split GUID '${split.guid}' is invalid. " +
                    "Must be 32 lowercase hex characters."
                throw InvalidTransactionException(msg)
            }
            if (!validAccountGuids.contains(split.accountGuid)) {
                throw InvalidTransactionException(
                    "Account GUID '${split.accountGuid}' does not exist in database.",
                )
            }
            if (split.valueDenom != 100L || split.quantityDenom != 100L) {
                val msg = "Split valueDenom (${split.valueDenom}) and " +
                    "quantityDenom (${split.quantityDenom}) must be 100."
                throw InvalidTransactionException(msg)
            }
        }
    }

    private fun fetchAllAccountGuids(conn: Connection): Set<String> {
        val result = HashSet<String>()
        conn.prepareStatement("SELECT guid FROM accounts;").use { stmt ->
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    result.add(rs.getString("guid"))
                }
            }
        }
        return result
    }

    private fun transactionGuidExists(conn: Connection, guid: String): Boolean {
        return conn.prepareStatement(
            "SELECT COUNT(*) FROM transactions WHERE guid = ?;",
        ).use { stmt ->
            stmt.setString(1, guid)
            stmt.executeQuery().use { rs ->
                rs.next() && rs.getInt(1) > 0
            }
        }
    }

    private data class SplitTuple(
        val accountGuid: String,
        val valueNum: Long,
        val memo: String,
        val action: String,
    )

    private fun isAlreadyCommitted(conn: Connection, draft: TransactionDraft): Boolean {
        val sql = "SELECT description, post_date FROM transactions WHERE guid = ?;"
        val row = conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, draft.guid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) {
                    Pair(rs.getString("description") ?: "", rs.getString("post_date") ?: "")
                } else {
                    null
                }
            }
        } ?: return false

        val (existingDesc, existingPostDate) = row
        if (existingDesc != draft.description) return false

        val normalizedExistingPostDate = DateNormalization.normalizeToGnuCashDate(existingPostDate)
        val normalizedDraftPostDate = DateNormalization.normalizeToGnuCashDate(draft.postDate)
        if (normalizedExistingPostDate != normalizedDraftPostDate) return false

        val existingSplits = ArrayList<SplitTuple>()
        conn.prepareStatement(
            "SELECT account_guid, value_num, memo, action FROM splits WHERE tx_guid = ?;",
        ).use { stmt ->
            stmt.setString(1, draft.guid)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    existingSplits.add(
                        SplitTuple(
                            accountGuid = rs.getString("account_guid") ?: "",
                            valueNum = rs.getLong("value_num"),
                            memo = rs.getString("memo") ?: "",
                            action = rs.getString("action") ?: "",
                        ),
                    )
                }
            }
        }

        val draftSplits = draft.splits.map {
            SplitTuple(
                accountGuid = it.accountGuid,
                valueNum = it.valueNum,
                memo = it.memo,
                action = it.action,
            )
        }

        val sortedExisting = existingSplits.sortedWith(
            compareBy(
                { it.accountGuid },
                { it.valueNum },
                { it.memo },
                { it.action },
            ),
        )
        val sortedDraft = draftSplits.sortedWith(
            compareBy(
                { it.accountGuid },
                { it.valueNum },
                { it.memo },
                { it.action },
            ),
        )

        return sortedExisting == sortedDraft
    }

    private fun insertTransaction(conn: Connection, draft: TransactionDraft) {
        val normalizedPostDate = DateNormalization.normalizeToGnuCashDate(draft.postDate)
        val normalizedEnterDate = if (draft.enterDate.isBlank()) {
            DateNormalization.nowUtcGnuCashDate()
        } else {
            DateNormalization.normalizeToGnuCashDate(draft.enterDate)
        }
        val defaultReconcileDate = "1970-01-01 00:00:00"

        val txSql = """
            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description)
            VALUES (?, ?, ?, ?, ?, ?);
        """.trimIndent()
        conn.prepareStatement(txSql).use { stmt ->
            stmt.setString(1, draft.guid)
            stmt.setString(2, draft.currencyGuid)
            stmt.setString(3, draft.num)
            stmt.setString(4, normalizedPostDate)
            stmt.setString(5, normalizedEnterDate)
            stmt.setString(6, draft.description)
            stmt.executeUpdate()
        }

        val splitSql = """
            INSERT INTO splits (
                guid, tx_guid, account_guid, memo, action, 
                reconcile_state, reconcile_date, 
                value_num, value_denom, quantity_num, quantity_denom, lot_guid
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL);
        """.trimIndent()
        conn.prepareStatement(splitSql).use { stmt ->
            for (split in draft.splits) {
                stmt.setString(1, split.guid)
                stmt.setString(2, draft.guid)
                stmt.setString(3, split.accountGuid)
                stmt.setString(4, split.memo)
                stmt.setString(5, split.action)
                stmt.setString(6, split.reconcileState.ifEmpty { "n" })
                stmt.setString(7, defaultReconcileDate)
                stmt.setLong(8, split.valueNum)
                stmt.setLong(9, split.valueDenom)
                stmt.setLong(10, split.quantityNum)
                stmt.setLong(11, split.quantityDenom)
                stmt.executeUpdate()
            }
        }
    }

    private fun verifyPostWriteIntegrity(conn: Connection, txGuid: String) {
        val sql = """
            SELECT COALESCE(SUM(value_num), 0) AS split_sum, COUNT(*) AS split_count 
            FROM splits 
            WHERE tx_guid = ?;
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, txGuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) {
                    val sum = rs.getLong("split_sum")
                    val count = rs.getInt("split_count")
                    if (sum != 0L || count < 2) {
                        val msg = "Transaction $txGuid failed post-write verification " +
                            "(sum=$sum, count=$count)."
                        throw LedgerIntegrityFailedException(msg)
                    }
                } else {
                    val msg = "Transaction $txGuid failed post-write verification " +
                        "(no splits found)."
                    throw LedgerIntegrityFailedException(msg)
                }
            }
        }
    }
}
