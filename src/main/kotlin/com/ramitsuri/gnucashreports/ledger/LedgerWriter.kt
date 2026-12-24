@file:Suppress("ktlint:standard:max-line-length")

package com.ramitsuri.gnucashreports.ledger

import com.ramitsuri.gnucashreports.api.CreateAccountRequest
import com.ramitsuri.gnucashreports.api.UpdateAccountRequest
import com.ramitsuri.gnucashreports.model.report.MonthYear
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class LedgerWriter(
    val dbPath: String,
    val backupRetentionDays: Int = 30,
    var onMutation: (MonthYear) -> Unit = {},
    var onTransactionsChanged: (upsertedGuids: List<String>, deletedGuids: List<String>) -> Unit = { _, _ -> },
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

    private fun checkLockAndBackup(reader: LedgerReader) {
        when (val lockState = reader.checkLock()) {
            is LockState.Stale -> reader.clearStaleLock()
            is LockState.Locked -> throw DatabaseLockedException(lockState.hostname, lockState.pid)
            is LockState.Unlocked -> {}
        }
        BackupManager.createDailyBackupIfNeeded(dbPath, backupRetentionDays)
    }

    fun createAccount(
        dto: CreateAccountRequest,
        reader: LedgerReader = LedgerReader(
            dbPath,
        ),
    ): LedgerAccount = writeLock.withLock {
        val name = dto.name.trim()
        if (name.isEmpty()) throw InvalidAccountException("Account name cannot be empty.")
        if (name.contains(":")) throw InvalidAccountException("Account name cannot contain ':'.")

        val allowedTypes =
            setOf("ASSET", "BANK", "CASH", "CREDIT", "LIABILITY", "PAYABLE", "RECEIVABLE", "INCOME", "EXPENSE", "EQUITY")
        val type = dto.accountType.trim().uppercase()
        if (type !in allowedTypes) {
            throw InvalidAccountException("Invalid or unsupported accountType: $type")
        }

        val newGuid = TransactionDraft.generateGuid()
        val usdGuid = reader.resolveCurrencyGuid("USD")

        // Validate DB preconditions before clearing stale locks or creating backups
        withConnection { conn ->
            val parentExists = conn.prepareStatement(
                "SELECT 1 FROM accounts WHERE guid = ?;",
            ).use { stmt ->
                stmt.setString(1, dto.parentGuid)
                stmt.executeQuery().use { it.next() }
            }
            if (!parentExists) {
                throw InvalidAccountException(
                    "Parent account '${dto.parentGuid}' does not exist.",
                )
            }

            val siblingExists = conn.prepareStatement(
                "SELECT 1 FROM accounts WHERE parent_guid = ? AND lower(name) = ?;",
            ).use { stmt ->
                stmt.setString(1, dto.parentGuid)
                stmt.setString(2, name.lowercase())
                stmt.executeQuery().use { it.next() }
            }
            if (siblingExists) {
                throw DuplicateAccountException(
                    "Account with name '$name' already exists under parent '${dto.parentGuid}'.",
                )
            }
        }

        checkLockAndBackup(reader)

        withConnection { conn ->
            conn.autoCommit = false
            try {
                conn.prepareStatement(
                    """
                    INSERT INTO accounts (
                        guid, name, account_type, commodity_guid, commodity_scu, non_std_scu, 
                        parent_guid, code, description, hidden, placeholder
                    ) VALUES (?, ?, ?, ?, 100, 0, ?, ?, ?, ?, ?);
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.setString(1, newGuid)
                    stmt.setString(2, name)
                    stmt.setString(3, type)
                    stmt.setString(4, usdGuid)
                    stmt.setString(5, dto.parentGuid)
                    stmt.setString(6, dto.code ?: "")
                    stmt.setString(7, dto.description ?: "")
                    stmt.setInt(8, if (dto.hidden == true) 1 else 0)
                    stmt.setInt(9, if (dto.placeholder == true) 1 else 0)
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

        return reader.fetchAccounts().first { it.guid == newGuid }
    }

    fun updateAccount(
        guid: String,
        dto: UpdateAccountRequest,
        reader: LedgerReader = LedgerReader(
            dbPath,
        ),
    ): LedgerAccount = writeLock.withLock {
        val name = dto.name.trim()
        if (name.isEmpty()) throw InvalidAccountException("Account name cannot be empty.")
        if (name.contains(":")) throw InvalidAccountException("Account name cannot contain ':'.")

        // Validate DB preconditions before clearing stale locks or creating backups
        withConnection { conn ->
            val accountType = conn.prepareStatement("SELECT account_type FROM accounts WHERE guid = ?;").use { stmt ->
                stmt.setString(1, guid)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getString("account_type") else null
                }
            } ?: throw NotFoundException("Account with GUID '$guid' not found.")

            if (accountType.equals("ROOT", ignoreCase = true)) {
                throw InvalidAccountException("Cannot reparent or edit the ROOT account.")
            }

            // Validate target parent exists
            val parentExists = conn.prepareStatement(
                "SELECT 1 FROM accounts WHERE guid = ?;",
            ).use { stmt ->
                stmt.setString(1, dto.parentGuid)
                stmt.executeQuery().use { it.next() }
            }
            if (!parentExists) {
                throw InvalidAccountException(
                    "Parent account '${dto.parentGuid}' does not exist.",
                )
            }

            // Validate no sibling with same name (except self)
            val siblingExists = conn.prepareStatement(
                "SELECT guid FROM accounts WHERE parent_guid = ? AND lower(name) = ?;",
            ).use { stmt ->
                stmt.setString(1, dto.parentGuid)
                stmt.setString(2, name.lowercase())
                stmt.executeQuery().use { rs ->
                    var duplicate = false
                    while (rs.next()) {
                        if (rs.getString("guid") != guid) duplicate = true
                    }
                    duplicate
                }
            }
            if (siblingExists) {
                throw DuplicateAccountException(
                    "Account with name '$name' already exists under target parent '${dto.parentGuid}'.",
                )
            }

            // Cycle detection (also guards against pre-existing DB cycles)
            if (dto.parentGuid == guid) {
                throw CycleDetectedException("Account cannot be its own parent.")
            }
            val visited = HashSet<String>()
            var currentParent: String? = dto.parentGuid
            while (!currentParent.isNullOrEmpty()) {
                if (currentParent == guid) {
                    throw CycleDetectedException("Cycle detected in account hierarchy.")
                }
                if (!visited.add(currentParent)) {
                    throw CycleDetectedException("Existing cycle detected in account hierarchy.")
                }
                currentParent = conn.prepareStatement("SELECT parent_guid FROM accounts WHERE guid = ?;").use { stmt ->
                    stmt.setString(1, currentParent)
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) rs.getString("parent_guid") else null
                    }
                }
            }
        }

        checkLockAndBackup(reader)

        withConnection { conn ->
            conn.autoCommit = false
            try {
                conn.prepareStatement(
                    """
                    UPDATE accounts 
                    SET name = ?, parent_guid = ?, code = ?, description = ?, hidden = ?, placeholder = ? 
                    WHERE guid = ?;
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.setString(1, name)
                    stmt.setString(2, dto.parentGuid)
                    stmt.setString(3, dto.code ?: "")
                    stmt.setString(4, dto.description ?: "")
                    stmt.setInt(5, if (dto.hidden) 1 else 0)
                    stmt.setInt(6, if (dto.placeholder) 1 else 0)
                    stmt.setString(7, guid)
                    stmt.executeUpdate()
                }

                // Slots sync
                updateSlot(conn, guid, "hidden", dto.hidden)
                updateSlot(conn, guid, "placeholder", dto.placeholder)

                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            } finally {
                conn.autoCommit = true
            }
        }

        return reader.fetchAccounts().first { it.guid == guid }
    }

    private fun updateSlot(conn: Connection, guid: String, key: String, isTrue: Boolean) {
        if (isTrue) {
            val updated = conn.prepareStatement(
                "UPDATE slots SET int64_val = 1, string_val = 'true' WHERE obj_guid = ? AND name = ?;",
            ).use { stmt ->
                stmt.setString(1, guid)
                stmt.setString(2, key)
                stmt.executeUpdate()
            }
            if (updated == 0) {
                conn.prepareStatement(
                    "INSERT INTO slots (obj_guid, name, slot_type, int64_val, string_val) VALUES (?, ?, 4, 1, 'true');",
                ).use { stmt ->
                    stmt.setString(1, guid)
                    stmt.setString(2, key)
                    stmt.executeUpdate()
                }
            }
        } else {
            conn.prepareStatement(
                "DELETE FROM slots WHERE obj_guid = ? AND name = ?;",
            ).use { stmt ->
                stmt.setString(1, guid)
                stmt.setString(2, key)
                stmt.executeUpdate()
            }
        }
    }

    fun deleteAccount(
        guid: String,
        reader: LedgerReader = LedgerReader(
            dbPath,
        ),
    ) = writeLock.withLock {
        // Validate DB preconditions before clearing stale locks or creating backups
        withConnection { conn ->
            val accountType = conn.prepareStatement("SELECT account_type FROM accounts WHERE guid = ?;").use { stmt ->
                stmt.setString(1, guid)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getString("account_type") else null
                }
            } ?: throw NotFoundException("Account with GUID '$guid' not found.")

            if (accountType.equals("ROOT", ignoreCase = true)) {
                throw InvalidAccountException("Cannot delete the ROOT account.")
            }

            // Reject if any child account has parent_guid = guid
            val hasChild = conn.prepareStatement(
                "SELECT 1 FROM accounts WHERE parent_guid = ? LIMIT 1;",
            ).use { stmt ->
                stmt.setString(1, guid)
                stmt.executeQuery().use { it.next() }
            }
            if (hasChild) {
                throw AccountNotEmptyException(
                    "Cannot delete account: it has child accounts.",
                )
            }

            // Reject if any split has account_guid = guid
            val hasSplit = conn.prepareStatement(
                "SELECT 1 FROM splits WHERE account_guid = ? LIMIT 1;",
            ).use { stmt ->
                stmt.setString(1, guid)
                stmt.executeQuery().use { it.next() }
            }
            if (hasSplit) {
                throw AccountNotEmptyException(
                    "Cannot delete account: it has transactions.",
                )
            }
        }

        checkLockAndBackup(reader)

        withConnection { conn ->
            conn.autoCommit = false
            try {
                conn.prepareStatement("DELETE FROM slots WHERE obj_guid = ?;").use { stmt ->
                    stmt.setString(1, guid)
                    stmt.executeUpdate()
                }
                conn.prepareStatement("DELETE FROM accounts WHERE guid = ?;").use { stmt ->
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
    }

    fun commitTransaction(draft: TransactionDraft, reader: LedgerReader = LedgerReader(dbPath)) {
        commitBatch(listOf(draft), reader)
    }

    fun commitBatch(drafts: List<TransactionDraft>, reader: LedgerReader = LedgerReader(dbPath)) =
        writeLock.withLock {
            if (drafts.isEmpty()) return@withLock

            // 1. Validate every draft and check for duplicate GUIDs within the batch
            val seenTxGuids = HashSet<String>()
            val seenSplitGuids = HashSet<String>()
            withConnection { conn ->
                val existingAccountGuids = fetchAllAccountGuids(conn)
                for (draft in drafts) {
                    validateDraft(draft, existingAccountGuids)
                    if (!seenTxGuids.add(draft.guid)) {
                        throw InvalidTransactionException(
                            "Duplicate transaction GUID '${draft.guid}' in batch.",
                        )
                    }
                    for (split in draft.splits) {
                        if (!seenSplitGuids.add(split.guid)) {
                            throw InvalidTransactionException(
                                "Duplicate split GUID '${split.guid}' in batch.",
                            )
                        }
                    }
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

            // 6. Record sync change before onMutation so a report regen error can't skip it
            if (insertedMonthYears.isNotEmpty()) {
                onTransactionsChanged(draftsToInsert.map { it.guid }, emptyList())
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

            // 5. Record sync change before onMutation so a report regen error can't skip it
            onTransactionsChanged(emptyList(), listOf(guid))
            val deletedMonthYear = DateNormalization.parseMonthYear(postDate)
            onMutation(deletedMonthYear)
        }

    fun editTransaction(
        guid: String,
        draft: TransactionDraft,
        reader: LedgerReader = LedgerReader(dbPath),
    ) = writeLock.withLock {
        // 1. Fetch existing post_date and splits (read-only)
        val (oldPostDate, existingSplitGuids) = withConnection { conn ->
            val postDate = conn.prepareStatement(
                "SELECT post_date FROM transactions WHERE guid = ?;",
            ).use { stmt ->
                stmt.setString(1, guid)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getString("post_date") else null
                }
            } ?: throw NotFoundException("Transaction with GUID '$guid' not found.")

            val splits = mutableSetOf<String>()
            conn.prepareStatement("SELECT guid FROM splits WHERE tx_guid = ?;").use { stmt ->
                stmt.setString(1, guid)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        splits.add(rs.getString("guid"))
                    }
                }
            }
            Pair(postDate, splits)
        }

        // 2. Ensure we are not changing the transaction GUID before touching locks or backups
        if (guid != draft.guid) {
            throw InvalidTransactionException(
                "Changing the transaction GUID is not allowed during edit.",
            )
        }

        // 3. Validate the draft
        withConnection { conn ->
            val existingAccountGuids = fetchAllAccountGuids(conn)
            validateDraft(draft, existingAccountGuids)
        }

        // 4. Lock check
        when (val lockState = reader.checkLock()) {
            is LockState.Stale -> reader.clearStaleLock()
            is LockState.Locked -> throw DatabaseLockedException(
                lockState.hostname,
                lockState.pid,
            )
            is LockState.Unlocked -> {}
        }

        // 5. Backup before write
        BackupManager.createDailyBackupIfNeeded(dbPath, backupRetentionDays)

        // 6. Update transaction and splits inside ONE SQLite transaction
        withConnection { conn ->
            conn.autoCommit = false
            try {
                // Update transaction
                conn.prepareStatement(
                    "UPDATE transactions SET num = ?, post_date = ?, description = ? " +
                        "WHERE guid = ?;",
                ).use { stmt ->
                    stmt.setString(1, draft.num)
                    stmt.setString(2, DateNormalization.normalizeToGnuCashDate(draft.postDate))
                    stmt.setString(3, draft.description)
                    stmt.setString(4, guid)
                    stmt.executeUpdate()
                }

                val payloadSplitGuids = draft.splits.map { it.guid }.toSet()

                // Update or Insert splits
                conn.prepareStatement(
                    "UPDATE splits SET account_guid = ?, memo = ?, action = ?, value_num = ?, " +
                        "value_denom = ?, quantity_num = ?, quantity_denom = ? " +
                        "WHERE guid = ? AND tx_guid = ?;",
                ).use { updateSplitStmt ->
                    conn.prepareStatement(
                        "INSERT INTO splits (guid, tx_guid, account_guid, memo, action, " +
                            "reconcile_state, reconcile_date, value_num, value_denom, " +
                            "quantity_num, quantity_denom, lot_guid) VALUES (?, ?, ?, ?, ?, ?, " +
                            "'1970-01-01 00:00:00', ?, ?, ?, ?, NULL);",
                    ).use { insertSplitStmt ->
                        for (split in draft.splits) {
                            if (existingSplitGuids.contains(split.guid)) {
                                // UPDATE in place
                                updateSplitStmt.setString(1, split.accountGuid)
                                updateSplitStmt.setString(2, split.memo)
                                updateSplitStmt.setString(3, split.action)
                                updateSplitStmt.setLong(4, split.valueNum)
                                updateSplitStmt.setLong(5, split.valueDenom)
                                updateSplitStmt.setLong(6, split.quantityNum)
                                updateSplitStmt.setLong(7, split.quantityDenom)
                                updateSplitStmt.setString(8, split.guid)
                                updateSplitStmt.setString(9, guid)
                                updateSplitStmt.executeUpdate()
                            } else {
                                // INSERT new split
                                insertSplitStmt.setString(1, split.guid)
                                insertSplitStmt.setString(2, guid)
                                insertSplitStmt.setString(3, split.accountGuid)
                                insertSplitStmt.setString(4, split.memo)
                                insertSplitStmt.setString(5, split.action)
                                insertSplitStmt.setString(6, split.reconcileState.ifEmpty { "n" })
                                insertSplitStmt.setLong(7, split.valueNum)
                                insertSplitStmt.setLong(8, split.valueDenom)
                                insertSplitStmt.setLong(9, split.quantityNum)
                                insertSplitStmt.setLong(10, split.quantityDenom)
                                insertSplitStmt.executeUpdate()
                            }
                        }
                    }
                }

                // Delete absent splits
                val splitsToDelete = existingSplitGuids - payloadSplitGuids
                if (splitsToDelete.isNotEmpty()) {
                    conn.prepareStatement(
                        "DELETE FROM splits WHERE guid = ? AND tx_guid = ?;",
                    ).use { deleteStmt ->
                        for (splitGuid in splitsToDelete) {
                            deleteStmt.setString(1, splitGuid)
                            deleteStmt.setString(2, guid)
                            deleteStmt.executeUpdate()
                        }
                    }
                }

                // Post-write verification
                verifyPostWriteIntegrity(conn, guid)
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            } finally {
                conn.autoCommit = true
            }
        }

        // 7. Record sync change before onMutation so a report regen error can't skip it
        onTransactionsChanged(listOf(guid), emptyList())
        val deletedMonthYear = DateNormalization.parseMonthYear(oldPostDate)
        val newMonthYear = DateNormalization.parseMonthYear(draft.postDate)
        onMutation(deletedMonthYear)
        if (deletedMonthYear != newMonthYear) {
            onMutation(newMonthYear)
        }
    }

    private fun validateDraft(draft: TransactionDraft, validAccountGuids: Set<String>) {
        if (draft.description.trim().isEmpty()) {
            throw InvalidTransactionException("Transaction description cannot be empty.")
        }
        if (draft.currencyGuid.trim().isEmpty()) {
            throw InvalidTransactionException("Currency GUID cannot be empty.")
        }
        try {
            DateNormalization.parseMonthYear(draft.postDate)
        } catch (e: IllegalArgumentException) {
            throw InvalidTransactionException(
                e.message ?: "Invalid postDate '${draft.postDate}'.",
            )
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
