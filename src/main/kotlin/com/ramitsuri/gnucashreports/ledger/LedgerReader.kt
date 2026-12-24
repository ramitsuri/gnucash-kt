package com.ramitsuri.gnucashreports.ledger

import java.net.InetAddress
import java.sql.Connection
import java.sql.DriverManager

class LedgerReader(val dbPath: String) {

    private fun <T> withConnection(block: (Connection) -> T): T {
        val url = "jdbc:sqlite:$dbPath"
        return DriverManager.getConnection(url).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("PRAGMA busy_timeout = 10000;")
            }
            block(conn)
        }
    }

    fun checkLock(): LockState = withConnection { conn ->
        val tableExists = conn.prepareStatement(
            "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'gnclock';",
        ).use { stmt ->
            stmt.executeQuery().use { rs ->
                rs.next() && rs.getInt(1) > 0
            }
        }
        if (!tableExists) return@withConnection LockState.Unlocked

        val row = conn.prepareStatement("SELECT Hostname, PID FROM gnclock LIMIT 1;").use { stmt ->
            stmt.executeQuery().use { rs ->
                if (rs.next()) {
                    Pair(rs.getString("Hostname") ?: "unknown", rs.getLong("PID"))
                } else {
                    null
                }
            }
        } ?: return@withConnection LockState.Unlocked

        val (hostname, pid) = row
        val currentHost = try {
            InetAddress.getLocalHost().hostName
        } catch (_: Exception) {
            "localhost"
        }

        val cleanCurrent = currentHost.replace(".local", "").lowercase()
        val cleanLockHost = hostname.replace(".local", "").lowercase()
        val isSameHost = cleanLockHost == cleanCurrent ||
            cleanLockHost == "localhost" ||
            cleanCurrent == "localhost" ||
            (
                cleanLockHost.isNotEmpty() &&
                    cleanCurrent.isNotEmpty() &&
                    (cleanCurrent.contains(cleanLockHost) || cleanLockHost.contains(cleanCurrent))
                )

        if (isSameHost && pid > 0) {
            val isAlive = ProcessHandle.of(pid).filter { it.isAlive }.isPresent
            if (isAlive) {
                LockState.Locked(hostname, pid)
            } else {
                LockState.Stale(hostname, pid)
            }
        } else {
            LockState.Locked(hostname, pid)
        }
    }

    fun clearStaleLock() = withConnection { conn ->
        val tableExists = conn.prepareStatement(
            "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'gnclock';",
        ).use { stmt ->
            stmt.executeQuery().use { rs ->
                rs.next() && rs.getInt(1) > 0
            }
        }
        if (tableExists) {
            conn.createStatement().use { stmt ->
                stmt.executeUpdate("DELETE FROM gnclock;")
            }
        }
    }

    fun resolveCurrencyGuid(mnemonic: String = "USD"): String = withConnection { conn ->
        val sql1 =
            "SELECT guid FROM commodities WHERE mnemonic = ? AND namespace = 'CURRENCY' LIMIT 1;"
        conn.prepareStatement(sql1).use { stmt ->
            stmt.setString(1, mnemonic)
            stmt.executeQuery().use { rs ->
                if (rs.next()) {
                    return@withConnection rs.getString("guid")
                }
            }
        }

        val sql2 = "SELECT guid FROM commodities WHERE namespace = 'CURRENCY' LIMIT 1;"
        conn.prepareStatement(sql2).use { stmt ->
            stmt.executeQuery().use { rs ->
                if (rs.next()) {
                    return@withConnection rs.getString("guid")
                }
            }
        }

        val msg = "Currency '$mnemonic' was not found in commodities table."
        throw IllegalStateException(msg)
    }

    fun fetchAccounts(): List<LedgerAccount> = withConnection { conn ->
        fetchAccountsInternal(conn)
    }

    fun getAccountBalance(accountGuid: String, recursive: Boolean = true): Long =
        withConnection { conn ->
            val sql = if (recursive) {
                """
                WITH RECURSIVE subaccounts AS (
                    SELECT guid FROM accounts WHERE guid = ?
                    UNION ALL
                    SELECT a.guid FROM accounts a
                    JOIN subaccounts s ON a.parent_guid = s.guid
                )
                SELECT COALESCE(SUM(value_num), 0) 
                FROM splits 
                WHERE account_guid IN subaccounts;
                """.trimIndent()
            } else {
                "SELECT COALESCE(SUM(value_num), 0) FROM splits WHERE account_guid = ?;"
            }

            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, accountGuid)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getLong(1) else 0L
                }
            }
        }

    fun fetchAccountSummary(accountGuid: String): AccountBalanceSummary = withConnection { conn ->
        val sql = """
            SELECT
                COALESCE(SUM(value_num), 0) AS total_balance,
                COALESCE(SUM(CASE WHEN reconcile_state IN ('c', 'y') THEN value_num ELSE 0 END), 0) AS cleared_balance,
                COALESCE(SUM(CASE WHEN reconcile_state = 'y' THEN value_num ELSE 0 END), 0) AS reconciled_balance,
                COUNT(DISTINCT tx_guid) AS total_transactions
            FROM splits
            WHERE account_guid = ?;
        """.trimIndent()

        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, accountGuid)
            stmt.executeQuery().use { rs ->
                if (rs.next()) {
                    AccountBalanceSummary(
                        totalBalance = rs.getLong("total_balance"),
                        clearedBalance = rs.getLong("cleared_balance"),
                        reconciledBalance = rs.getLong("reconciled_balance"),
                        totalTransactions = rs.getInt("total_transactions"),
                    )
                } else {
                    AccountBalanceSummary(0L, 0L, 0L, 0)
                }
            }
        }
    }

    fun fetchAccountTransactionCount(accountGuid: String, searchQuery: String? = null): Int =
        withConnection { conn ->
            val trimmed = searchQuery?.trim() ?: ""
            if (trimmed.isEmpty()) {
                val sql = "SELECT COUNT(DISTINCT tx_guid) FROM splits WHERE account_guid = ?;"
                conn.prepareStatement(sql).use { stmt ->
                    stmt.setString(1, accountGuid)
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) rs.getInt(1) else 0
                    }
                }
            } else {
                val pattern = "%$trimmed%"
                val sql = """
                SELECT COUNT(DISTINCT t.guid)
                FROM splits s
                JOIN transactions t ON s.tx_guid = t.guid
                WHERE s.account_guid = ?
                  AND (t.description LIKE ? OR t.num LIKE ? OR s.memo LIKE ?);
                """.trimIndent()
                conn.prepareStatement(sql).use { stmt ->
                    stmt.setString(1, accountGuid)
                    stmt.setString(2, pattern)
                    stmt.setString(3, pattern)
                    stmt.setString(4, pattern)
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) rs.getInt(1) else 0
                    }
                }
            }
        }

    private data class TxRow(
        val txGuid: String,
        val postDate: String,
        val enterDate: String,
        val num: String,
        val description: String,
        val netAmount: Long,
        val reconcileState: String,
        val runningBalance: Long,
    )

    private data class CanonicalTxHead(
        val guid: String,
        val postDate: String,
        val enterDate: String,
        val num: String,
        val description: String,
    )

    private fun fetchSplitsForTransactions(
        conn: Connection,
        txGuids: Collection<String>,
        accountsMap: Map<String, LedgerAccount>,
    ): List<LedgerSplit> {
        if (txGuids.isEmpty()) return emptyList()
        val splitRecords = ArrayList<LedgerSplit>()
        for (chunk in txGuids.chunked(500)) {
            val placeholders = chunk.joinToString(", ") { "?" }
            val splitsSql = """
                SELECT guid, tx_guid, account_guid, memo, action, reconcile_state, 
                       value_num, value_denom, quantity_num, quantity_denom
                FROM splits
                WHERE tx_guid IN ($placeholders);
            """.trimIndent()
            conn.prepareStatement(splitsSql).use { stmt ->
                chunk.forEachIndexed { idx, guid ->
                    stmt.setString(idx + 1, guid)
                }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val sGuid = rs.getString("guid") ?: ""
                        val sTxGuid = rs.getString("tx_guid") ?: ""
                        val sAcctGuid = rs.getString("account_guid") ?: ""
                        val sMemo = rs.getString("memo") ?: ""
                        val sAction = rs.getString("action") ?: ""
                        val sRecState = rs.getString("reconcile_state") ?: "n"
                        val sValNum = rs.getLong("value_num")
                        val sValDenom = rs.getLong("value_denom").let { if (it > 0) it else 100L }
                        val sQtyNumVal = rs.getLong("quantity_num")
                        val sQtyNum = if (rs.wasNull()) sValNum else sQtyNumVal
                        val sQtyDenom = rs.getLong("quantity_denom").let { if (it > 0) it else 100L }

                        val matchedAcct = accountsMap[sAcctGuid]
                        val acctName = matchedAcct?.name ?: ""
                        val acctPath = matchedAcct?.fullPath ?: acctName

                        splitRecords.add(
                            LedgerSplit(
                                guid = sGuid,
                                txGuid = sTxGuid,
                                accountGuid = sAcctGuid,
                                accountName = acctName,
                                accountFullPath = acctPath,
                                memo = sMemo,
                                action = sAction,
                                reconcileState = sRecState,
                                valueNum = sValNum,
                                valueDenom = sValDenom,
                                quantityNum = sQtyNum,
                                quantityDenom = sQtyDenom,
                            ),
                        )
                    }
                }
            }
        }
        return splitRecords
    }

    fun fetchAllCanonicalTransactions(accountsByGuid: Map<String, LedgerAccount>? = null): List<CanonicalTransaction> =
        withConnection { conn ->
            val accountsMap = accountsByGuid ?: fetchAccountsInternal(conn).associateBy { it.guid }

            val normalizedPostDate = "REPLACE(REPLACE(REPLACE(post_date, '-', ''), ' ', ''), ':', '')"
            val normalizedEnterDate = "REPLACE(REPLACE(REPLACE(enter_date, '-', ''), ' ', ''), ':', '')"
            val querySql = """
                SELECT guid, post_date, enter_date, num, description
                FROM transactions
                ORDER BY $normalizedPostDate DESC, $normalizedEnterDate DESC, guid DESC;
            """.trimIndent()

            val txList = ArrayList<CanonicalTxHead>()
            conn.prepareStatement(querySql).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        txList.add(
                            CanonicalTxHead(
                                guid = rs.getString("guid") ?: "",
                                postDate = rs.getString("post_date") ?: "",
                                enterDate = rs.getString("enter_date") ?: "",
                                num = rs.getString("num") ?: "",
                                description = rs.getString("description") ?: "",
                            ),
                        )
                    }
                }
            }

            if (txList.isEmpty()) return@withConnection emptyList()

            val allSplits = fetchSplitsForTransactions(conn, txList.map { it.guid }, accountsMap)
            val splitsByTx = allSplits.groupBy { it.txGuid }

            txList.map { tx ->
                CanonicalTransaction(
                    guid = tx.guid,
                    postDate = tx.postDate,
                    enterDate = tx.enterDate,
                    num = tx.num,
                    description = tx.description,
                    splits = splitsByTx[tx.guid] ?: emptyList(),
                )
            }
        }

    fun fetchCanonicalTransactionsByGuids(
        guids: Collection<String>,
        accountsByGuid: Map<String, LedgerAccount>? = null,
    ): List<CanonicalTransaction> = withConnection { conn ->
        if (guids.isEmpty()) return@withConnection emptyList()

        val accountsMap = accountsByGuid ?: fetchAccountsInternal(conn).associateBy { it.guid }

        val txList = ArrayList<CanonicalTxHead>()
        for (chunk in guids.chunked(500)) {
            val placeholders = chunk.joinToString(", ") { "?" }
            val querySql = """
                SELECT guid, post_date, enter_date, num, description
                FROM transactions
                WHERE guid IN ($placeholders);
            """.trimIndent()

            conn.prepareStatement(querySql).use { stmt ->
                chunk.forEachIndexed { idx, guid ->
                    stmt.setString(idx + 1, guid)
                }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        txList.add(
                            CanonicalTxHead(
                                guid = rs.getString("guid") ?: "",
                                postDate = rs.getString("post_date") ?: "",
                                enterDate = rs.getString("enter_date") ?: "",
                                num = rs.getString("num") ?: "",
                                description = rs.getString("description") ?: "",
                            ),
                        )
                    }
                }
            }
        }

        if (txList.isEmpty()) return@withConnection emptyList()

        val sortedTxList = txList.sortedWith(
            compareByDescending<CanonicalTxHead> { it.postDate.replace("-", "").replace(" ", "").replace(":", "") }
                .thenByDescending { it.enterDate.replace("-", "").replace(" ", "").replace(":", "") }
                .thenByDescending { it.guid },
        )

        val allSplits = fetchSplitsForTransactions(conn, sortedTxList.map { it.guid }, accountsMap)
        val splitsByTx = allSplits.groupBy { it.txGuid }

        sortedTxList.map { tx ->
            CanonicalTransaction(
                guid = tx.guid,
                postDate = tx.postDate,
                enterDate = tx.enterDate,
                num = tx.num,
                description = tx.description,
                splits = splitsByTx[tx.guid] ?: emptyList(),
            )
        }
    }

    fun fetchAccountHistory(
        accountGuid: String,
        limit: Int = 250,
        offset: Int = 0,
        orderDescending: Boolean = true,
        accountsByGuid: Map<String, LedgerAccount>? = null,
        searchQuery: String? = null,
    ): List<AccountTransactionRecord> = withConnection { conn ->
        val accountsMap = accountsByGuid ?: fetchAccountsInternal(conn).associateBy { it.guid }

        val normalizedPostDate =
            "REPLACE(REPLACE(REPLACE(post_date, '-', ''), ' ', ''), ':', '')"
        val normalizedEnterDate =
            "REPLACE(REPLACE(REPLACE(enter_date, '-', ''), ' ', ''), ':', '')"
        val orderClause = if (orderDescending) {
            "ORDER BY $normalizedPostDate DESC, $normalizedEnterDate DESC, tx_guid DESC"
        } else {
            "ORDER BY $normalizedPostDate ASC, $normalizedEnterDate ASC, tx_guid ASC"
        }

        val trimmedSearch = searchQuery?.trim() ?: ""
        val searchFilterClause = if (trimmedSearch.isEmpty()) {
            ""
        } else {
            "WHERE (description LIKE ? OR num LIKE ? OR combined_memo LIKE ?)"
        }

        val query1Sql = """
            WITH account_txs AS (
                SELECT 
                    t.guid AS tx_guid,
                    t.post_date,
                    t.enter_date,
                    t.num,
                    t.description,
                    GROUP_CONCAT(COALESCE(s.memo, '')) AS combined_memo,
                    SUM(s.value_num) AS net_amount,
                    CASE 
                        WHEN SUM(CASE WHEN s.reconcile_state = 'n' THEN 1 ELSE 0 END) > 0 THEN 'n'
                        WHEN SUM(CASE WHEN s.reconcile_state = 'c' THEN 1 ELSE 0 END) > 0 THEN 'c'
                        WHEN SUM(CASE WHEN s.reconcile_state = 'y' THEN 1 ELSE 0 END) > 0 THEN 'y'
                        ELSE MIN(s.reconcile_state)
                    END AS reconcile_state
                FROM splits s
                JOIN transactions t ON s.tx_guid = t.guid
                WHERE s.account_guid = ?
                GROUP BY t.guid, t.post_date, t.enter_date, t.num, t.description
            ),
            running_calc AS (
                SELECT
                    tx_guid,
                    post_date,
                    enter_date,
                    num,
                    description,
                    combined_memo,
                    net_amount,
                    reconcile_state,
                    SUM(net_amount) OVER (
                        ORDER BY $normalizedPostDate ASC, $normalizedEnterDate ASC, tx_guid ASC
                        ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW
                    ) AS running_balance
                FROM account_txs
            )
            SELECT tx_guid, post_date, enter_date, num, description, net_amount, reconcile_state, running_balance
            FROM running_calc
            $searchFilterClause
            $orderClause
            LIMIT ? OFFSET ?;
        """.trimIndent()

        val txRows = ArrayList<TxRow>()
        conn.prepareStatement(query1Sql).use { stmt ->
            var paramIdx = 1
            stmt.setString(paramIdx++, accountGuid)
            if (trimmedSearch.isNotEmpty()) {
                val pattern = "%$trimmedSearch%"
                stmt.setString(paramIdx++, pattern)
                stmt.setString(paramIdx++, pattern)
                stmt.setString(paramIdx++, pattern)
            }
            stmt.setInt(paramIdx++, limit)
            stmt.setInt(paramIdx, offset)

            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    txRows.add(
                        TxRow(
                            txGuid = rs.getString("tx_guid") ?: "",
                            postDate = rs.getString("post_date") ?: "",
                            enterDate = rs.getString("enter_date") ?: "",
                            num = rs.getString("num") ?: "",
                            description = rs.getString("description") ?: "",
                            netAmount = rs.getLong("net_amount"),
                            reconcileState = rs.getString("reconcile_state") ?: "n",
                            runningBalance = rs.getLong("running_balance"),
                        ),
                    )
                }
            }
        }

        if (txRows.isEmpty()) return@withConnection emptyList()

        val txGuids = txRows.map { it.txGuid }
        val splitRecords = fetchSplitsForTransactions(conn, txGuids, accountsMap)

        val splitsByTx = splitRecords.groupBy { it.txGuid }

        txRows.map { row ->
            val txSplits = splitsByTx[row.txGuid] ?: emptyList()
            val isMultiSplit = txSplits.size > 2

            val transferAccountDisplay = when {
                txSplits.size == 2 -> {
                    val otherSplit = txSplits.find { it.accountGuid != accountGuid }
                        ?: txSplits.first()
                    otherSplit.accountFullPath.ifEmpty { otherSplit.accountName }
                }
                txSplits.size > 2 -> "⊞ [${txSplits.size} Splits]"
                txSplits.size == 1 -> {
                    val single = txSplits[0]
                    single.accountFullPath.ifEmpty { single.accountName }
                }
                else -> ""
            }

            AccountTransactionRecord(
                txGuid = row.txGuid,
                postDate = row.postDate,
                enterDate = row.enterDate,
                num = row.num,
                description = row.description,
                netAmount = row.netAmount,
                runningBalance = row.runningBalance,
                reconcileState = row.reconcileState,
                splits = txSplits,
                isMultiSplit = isMultiSplit,
                transferAccountDisplay = transferAccountDisplay,
            )
        }
    }

    private fun fetchAccountsInternal(conn: Connection): List<LedgerAccount> {
        val hiddenGuids = HashSet<String>()
        val placeholderGuids = HashSet<String>()

        val hasSlots = conn.prepareStatement(
            "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'slots';",
        ).use { stmt ->
            stmt.executeQuery().use { rs ->
                rs.next() && rs.getInt(1) > 0
            }
        }

        if (hasSlots) {
            val slotsSql = """
                SELECT obj_guid, name, int64_val, string_val 
                FROM slots 
                WHERE name IN ('hidden', 'placeholder');
            """.trimIndent()
            conn.prepareStatement(slotsSql).use { stmt ->
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val objGuid = rs.getString("obj_guid") ?: continue
                        val sName = rs.getString("name") ?: ""
                        val intVal = rs.getLong("int64_val")
                        val strVal = rs.getString("string_val")
                        val isTrue = (intVal == 1L) || (strVal?.lowercase() == "true")
                        if (isTrue) {
                            if (sName == "hidden") {
                                hiddenGuids.add(objGuid)
                            } else if (sName == "placeholder") {
                                placeholderGuids.add(objGuid)
                            }
                        }
                    }
                }
            }
        }

        val accountsSql = """
            SELECT guid, name, account_type, commodity_guid, 
                   commodity_scu, non_std_scu, parent_guid, 
                   code, description, hidden, placeholder
            FROM accounts;
        """.trimIndent()

        val flatNodes = ArrayList<LedgerAccount>()
        conn.prepareStatement(accountsSql).use { stmt ->
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val guid = rs.getString("guid") ?: continue
                    val name = rs.getString("name") ?: ""
                    val accountType = rs.getString("account_type") ?: ""
                    val commodityGuid = rs.getString("commodity_guid") ?: ""
                    val scuVal = rs.getInt("commodity_scu")
                    val commodityScu = if (scuVal > 0) scuVal else 100
                    val parentGuid = rs.getString("parent_guid")
                    val code = rs.getString("code") ?: ""
                    val desc = rs.getString("description") ?: ""
                    val hiddenCol = rs.getInt("hidden") != 0
                    val placeholderCol = rs.getInt("placeholder") != 0

                    val hidden = hiddenCol || hiddenGuids.contains(guid)
                    val placeholder = placeholderCol || placeholderGuids.contains(guid)

                    flatNodes.add(
                        LedgerAccount(
                            guid = guid,
                            name = name,
                            accountType = accountType,
                            commodityGuid = commodityGuid,
                            commodityScu = commodityScu,
                            parentGuid = parentGuid,
                            code = code,
                            description = desc,
                            placeholder = placeholder,
                            hidden = hidden,
                        ),
                    )
                }
            }
        }

        return AccountTreeBuilder.resolvePaths(flatNodes)
    }

    fun transactionExists(guid: String): Boolean = withConnection { conn ->
        conn.prepareStatement("SELECT 1 FROM transactions WHERE guid = ? LIMIT 1;").use { stmt ->
            stmt.setString(1, guid)
            stmt.executeQuery().use { rs ->
                rs.next()
            }
        }
    }

    fun fetchFuzzyDuplicates(
        postDateYYYYMMDD: String,
        amountCents: Long,
        windowDays: Int = 3,
    ): List<AccountTransactionRecord> = withConnection { conn ->
        val digits = postDateYYYYMMDD.replace("-", "").trim()
        if (amountCents <= 0 || digits.length < 8) return@withConnection emptyList()
        val yyyymmdd = digits.substring(0, 8)

        val (startDateStr, endDateStr) = try {
            val date = java.time.LocalDate.parse(
                yyyymmdd,
                java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"),
            )
            val start = date.minusDays(
                windowDays.toLong(),
            ).format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"))
            val end = date.plusDays(
                windowDays.toLong(),
            ).format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"))
            Pair(start, end)
        } catch (_: Exception) {
            return@withConnection emptyList()
        }

        val txGuidsSql = """
            SELECT DISTINCT t.guid
            FROM transactions t
            JOIN splits s ON s.tx_guid = t.guid
            WHERE SUBSTR(REPLACE(t.post_date, '-', ''), 1, 8) >= ?
              AND SUBSTR(REPLACE(t.post_date, '-', ''), 1, 8) <= ?
              AND ABS(s.value_num) = ?;
        """.trimIndent()

        val txGuids = ArrayList<String>()
        conn.prepareStatement(txGuidsSql).use { stmt ->
            stmt.setString(1, startDateStr)
            stmt.setString(2, endDateStr)
            stmt.setLong(3, amountCents)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    rs.getString(1)?.let { txGuids.add(it) }
                }
            }
        }

        if (txGuids.isEmpty()) return@withConnection emptyList()

        val accountsMap = fetchAccountsInternal(conn).associateBy { it.guid }

        val txRows = ArrayList<TxRow>()
        for (chunk in txGuids.chunked(500)) {
            val placeholders = chunk.joinToString(", ") { "?" }
            val querySql = """
                SELECT t.guid AS tx_guid, t.post_date, t.enter_date, t.num, t.description,
                       SUM(s.value_num) AS net_amount,
                       CASE 
                           WHEN SUM(CASE WHEN s.reconcile_state = 'n' THEN 1 ELSE 0 END) > 0 THEN 'n'
                           WHEN SUM(CASE WHEN s.reconcile_state = 'c' THEN 1 ELSE 0 END) > 0 THEN 'c'
                           WHEN SUM(CASE WHEN s.reconcile_state = 'y' THEN 1 ELSE 0 END) > 0 THEN 'y'
                           ELSE MIN(s.reconcile_state)
                       END AS reconcile_state
                FROM transactions t
                JOIN splits s ON s.tx_guid = t.guid
                WHERE t.guid IN ($placeholders)
                GROUP BY t.guid, t.post_date, t.enter_date, t.num, t.description;
            """.trimIndent()

            conn.prepareStatement(querySql).use { stmt ->
                chunk.forEachIndexed { idx, guid ->
                    stmt.setString(idx + 1, guid)
                }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        txRows.add(
                            TxRow(
                                txGuid = rs.getString("tx_guid") ?: "",
                                postDate = rs.getString("post_date") ?: "",
                                enterDate = rs.getString("enter_date") ?: "",
                                num = rs.getString("num") ?: "",
                                description = rs.getString("description") ?: "",
                                netAmount = rs.getLong("net_amount"),
                                reconcileState = rs.getString("reconcile_state") ?: "n",
                                runningBalance = 0L,
                            ),
                        )
                    }
                }
            }
        }

        if (txRows.isEmpty()) return@withConnection emptyList()

        val splitRecords = fetchSplitsForTransactions(conn, txGuids, accountsMap)

        val splitsByTx = splitRecords.groupBy { it.txGuid }

        txRows.map { row ->
            val txSplits = splitsByTx[row.txGuid] ?: emptyList()
            val isMultiSplit = txSplits.size > 2

            val transferAccountDisplay = when {
                txSplits.size == 2 -> {
                    val first = txSplits.firstOrNull()
                    first?.accountFullPath?.ifEmpty { first.accountName } ?: ""
                }
                txSplits.size > 2 -> "⊞ [${txSplits.size} Splits]"
                txSplits.size == 1 -> {
                    val single = txSplits[0]
                    single.accountFullPath.ifEmpty { single.accountName }
                }
                else -> ""
            }

            AccountTransactionRecord(
                txGuid = row.txGuid,
                postDate = row.postDate,
                enterDate = row.enterDate,
                num = row.num,
                description = row.description,
                netAmount = row.netAmount,
                runningBalance = row.runningBalance,
                reconcileState = row.reconcileState,
                splits = txSplits,
                isMultiSplit = isMultiSplit,
                transferAccountDisplay = transferAccountDisplay,
            )
        }
    }

    fun findDuplicates(cardAccountGuid: String, amountCents: Long, dateYYYYMMDD: String): Int =
        withConnection { conn ->
            HistoricalIndexBuilder.findDuplicates(conn, cardAccountGuid, amountCents, dateYYYYMMDD)
        }

    fun loadHistoryIndex(): HistoryIndex = withConnection { conn ->
        HistoricalIndexBuilder.loadHistoryIndex(conn)
    }

    fun suggestDescriptions(
        query: String,
        historyIndex: HistoryIndex? = null,
        minCharacters: Int = 3,
        limit: Int = 6,
    ): List<HistoricalDescriptionItem> {
        val index = historyIndex ?: loadHistoryIndex()
        return HistoricalIndexBuilder.suggestDescriptions(query, index, minCharacters, limit)
    }

    fun matchMerchant(
        rawMerchant: String,
        historyIndex: HistoryIndex? = null,
    ): MerchantMatchResult? {
        val index = historyIndex ?: loadHistoryIndex()
        return HistoricalIndexBuilder.matchMerchant(rawMerchant, index)
    }

    fun verifyLedgerIntegrity(): LedgerIntegrityReport = withConnection { conn ->
        val totalTxSql = "SELECT COUNT(*) FROM transactions;"
        val totalTx = conn.prepareStatement(totalTxSql).use { stmt ->
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

        val unbalancedSql = """
            SELECT COUNT(*) FROM (
                SELECT tx_guid FROM splits GROUP BY tx_guid HAVING SUM(value_num) != 0
            );
        """.trimIndent()
        val unbalanced = conn.prepareStatement(unbalancedSql).use { stmt ->
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

        val singleSplitsSql = """
            SELECT COUNT(*) FROM (
                SELECT t.guid
                FROM transactions t
                LEFT JOIN splits s ON t.guid = s.tx_guid
                GROUP BY t.guid
                HAVING COUNT(s.guid) < 2
            );
        """.trimIndent()
        val singleSplits = conn.prepareStatement(singleSplitsSql).use { stmt ->
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

        LedgerIntegrityReport(
            totalTransactions = totalTx,
            unbalancedTransactions = unbalanced,
            singleSplitTransactions = singleSplits,
        )
    }
}
