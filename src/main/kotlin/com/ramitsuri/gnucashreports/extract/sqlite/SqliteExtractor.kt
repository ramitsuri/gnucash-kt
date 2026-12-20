package com.ramitsuri.gnucashreports.extract.sqlite

import com.ramitsuri.gnucashreports.extract.Extractor
import com.ramitsuri.gnucashreports.model.Account
import com.ramitsuri.gnucashreports.model.AccountType
import com.ramitsuri.gnucashreports.model.GnuCashData
import com.ramitsuri.gnucashreports.model.Transaction
import com.ramitsuri.gnucashreports.model.TransactionSplit
import com.ramitsuri.gnucashreports.model.report.MonthYear
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import kotlinx.datetime.number

class SqliteExtractor : Extractor {
    override fun extract(since: MonthYear, gnuCashFile: File): GnuCashData {
        DriverManager
            .getConnection("jdbc:sqlite:${gnuCashFile.absolutePath}")
            .use { connection ->
                val accounts = connection.getAccounts()
                val rootAccount = accounts.first { it.type == AccountType.ROOT }

                val accountIdNameMap = accounts
                    .associate { it.id to it.name }
                val accountIdParentIdMap = accounts
                    .associate { it.id to it.parentId }
                val accountIdFullNameMap = accounts
                    .associate { account ->
                        var name = account.name
                        var parentId = account.parentId
                        while (parentId != rootAccount.id && parentId.isNotEmpty()) {
                            name = (accountIdNameMap[parentId] ?: "")
                                .plus(":")
                                .plus(name)
                            parentId = accountIdParentIdMap[parentId] ?: ""
                        }
                        account.id to name
                    }
                return GnuCashData(
                    accounts = accounts.map {
                        it.copy(
                            fullName = accountIdFullNameMap[it.id] ?: it.name,
                        )
                    },
                    transactions = connection.getTransactions(
                        since = since,
                        accountIdFullNameMap = accountIdFullNameMap,
                    ),
                )
            }
    }

    private fun Connection.getAccounts(): List<Account> {
        return createStatement().use { statement ->
            statement.queryTimeout = 30
            statement.executeQuery("SELECT * FROM accounts").use { accountsResultSet ->
                Account
                    .getResultSetMatcher()
                    .getRows(accountsResultSet)
                    .map { Account.fromRow(it) }
            }
        }
    }

    private fun Connection.getTransactions(
        since: MonthYear,
        accountIdFullNameMap: Map<String, String>,
    ): List<Transaction> {
        val sinceParamStandard = "${since.string()}-01 00:00:00"
        val monthStr = since.month.number.toString().padStart(2, '0')
        val sinceParamLegacy = "${since.year}${monthStr}01000000"

        val query = "SELECT * FROM transactions WHERE post_date >= ? OR " +
            "REPLACE(REPLACE(REPLACE(post_date, '-', ''), ' ', ''), ':', '') >= ?"
        val transactions = prepareStatement(query).use { statement ->
            statement.queryTimeout = 30
            statement.setString(1, sinceParamStandard)
            statement.setString(2, sinceParamLegacy)
            statement.executeQuery().use { transactionResultSet ->
                Transaction
                    .getResultSetMatcher()
                    .getRows(transactionResultSet)
                    .map { row ->
                        Transaction.fromRow(row)
                    }
            }
        }

        if (transactions.isEmpty()) {
            return emptyList()
        }

        val txIds = transactions.map { it.id }
        val txSplitsByTxId = txIds.chunked(900).flatMap { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val splitsQuery = "SELECT * FROM splits WHERE tx_guid IN ($placeholders)"
            prepareStatement(splitsQuery).use { statement ->
                statement.queryTimeout = 30
                chunk.forEachIndexed { index, txId ->
                    statement.setString(index + 1, txId)
                }
                statement.executeQuery().use { txSplitsResultSet ->
                    TransactionSplit
                        .getResultSetMatcher()
                        .getRows(txSplitsResultSet)
                        .map { TransactionSplit.fromRow(it) }
                        .toList()
                }
            }
        }.groupBy { it.first }
            .mapValues { (_, value) -> value.map { it.second } }

        return transactions.map { txWithoutSplits ->
            val splits = (txSplitsByTxId[txWithoutSplits.id] ?: listOf())
                .map {
                    it.copy(accountName = accountIdFullNameMap[it.accountId] ?: "")
                }
            txWithoutSplits.copy(
                splits = splits,
            )
        }
    }
}
