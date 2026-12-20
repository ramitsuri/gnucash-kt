package com.ramitsuri.gnucashreports.extract.sqlite

import com.ramitsuri.gnucashreports.model.report.MonthYear
import java.io.File
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.datetime.Month

class SqliteExtractorTest {

    private lateinit var tempFile: File
    private lateinit var extractor: SqliteExtractor

    @BeforeTest
    fun setUp() {
        tempFile = File.createTempFile("test_sqlite_extractor_", ".gnucash")
        setupDatabaseSchema(tempFile)
        extractor = SqliteExtractor()
    }

    @AfterTest
    fun tearDown() {
        if (tempFile.exists()) {
            tempFile.delete()
        }
    }

    private fun executeSql(sql: String) {
        DriverManager.getConnection("jdbc:sqlite:${tempFile.absolutePath}").use { conn ->
            conn.createStatement().use { stmt ->
                for (statement in sql.split(";")) {
                    val trimmed = statement.trim()
                    if (trimmed.isNotEmpty()) {
                        stmt.execute(trimmed)
                    }
                }
            }
        }
    }

    private fun setupDatabaseSchema(file: File) {
        val ddl = """
            CREATE TABLE accounts (
                guid TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                account_type TEXT NOT NULL,
                commodity_guid TEXT,
                commodity_scu INTEGER DEFAULT 100,
                non_std_scu INTEGER DEFAULT 0,
                parent_guid TEXT,
                code TEXT,
                description TEXT,
                hidden INTEGER DEFAULT 0,
                placeholder INTEGER DEFAULT 0
            );
            CREATE TABLE transactions (
                guid TEXT PRIMARY KEY,
                currency_guid TEXT NOT NULL,
                num TEXT,
                post_date TEXT NOT NULL,
                enter_date TEXT NOT NULL,
                description TEXT
            );
            CREATE TABLE splits (
                guid TEXT PRIMARY KEY,
                tx_guid TEXT NOT NULL,
                account_guid TEXT NOT NULL,
                memo TEXT,
                action TEXT,
                reconcile_state TEXT DEFAULT 'n',
                reconcile_date TEXT DEFAULT '1970-01-01 00:00:00',
                value_num INTEGER NOT NULL,
                value_denom INTEGER DEFAULT 100,
                quantity_num INTEGER NOT NULL,
                quantity_denom INTEGER DEFAULT 100,
                lot_guid TEXT
            );
            INSERT INTO accounts VALUES ('root_id', 'Root Account', 'ROOT', NULL, 100, 0, '', NULL, NULL, 0, 0);
            INSERT INTO accounts VALUES ('asset_id', 'Assets', 'ASSET', NULL, 100, 0, 'root_id', NULL, NULL, 0, 0);
            INSERT INTO accounts VALUES ('bank_id', 'Checking', 'BANK', NULL, 100, 0, 'asset_id', NULL, NULL, 0, 0);
        """.trimIndent()

        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { stmt ->
                for (statement in ddl.split(";")) {
                    val trimmed = statement.trim()
                    if (trimmed.isNotEmpty()) {
                        stmt.execute(trimmed)
                    }
                }
            }
        }
    }

    @Test
    fun testExtractZeroMatchingTransactions() {
        val since = MonthYear(month = Month.JANUARY, year = 2026)
        val data = extractor.extract(since, tempFile)

        assertEquals(3, data.accounts.size)
        assertTrue(data.transactions.isEmpty())
    }

    @Test
    fun testExtractWithMatchingTransactionsAndLegacyDates() {
        executeSql(
            """
            INSERT INTO transactions VALUES ('tx1', 'usd', '', '2026-01-15 10:00:00', '2026-01-15 10:00:00', 'Standard Tx');
            INSERT INTO splits VALUES ('s1', 'tx1', 'bank_id', '', '', 'n', '1970-01-01 00:00:00', 1000, 100, 1000, 100, NULL);
            """.trimIndent(),
        )

        executeSql(
            """
            INSERT INTO transactions VALUES ('tx2', 'usd', '', '20260201120000', '20260201120000', 'Legacy Tx');
            INSERT INTO splits VALUES ('s2', 'tx2', 'bank_id', '', '', 'n', '1970-01-01 00:00:00', 500, 100, 500, 100, NULL);
            """.trimIndent(),
        )

        executeSql(
            """
            INSERT INTO transactions VALUES ('tx3', 'usd', '', '2025-12-31 23:59:59', '2025-12-31 23:59:59', 'Old Tx');
            INSERT INTO splits VALUES ('s3', 'tx3', 'bank_id', '', '', 'n', '1970-01-01 00:00:00', 200, 100, 200, 100, NULL);
            """.trimIndent(),
        )

        val since = MonthYear(month = Month.JANUARY, year = 2026)
        val data = extractor.extract(since, tempFile)

        assertEquals(2, data.transactions.size)
        val txIds = data.transactions.map { it.id }.toSet()
        assertTrue(txIds.contains("tx1"))
        assertTrue(txIds.contains("tx2"))
        assertTrue(!txIds.contains("tx3"))

        val tx1 = data.transactions.first { it.id == "tx1" }
        assertEquals(1, tx1.splits.size)
        assertEquals("Assets:Checking", tx1.splits.first().accountName)
    }

    @Test
    fun testExtractExcludesEarlierLegacyDateInSameYear() {
        executeSql(
            """
            INSERT INTO transactions VALUES ('tx_jan_legacy', 'usd', '', '20260115100000', '20260115100000', 'Jan Legacy');
            INSERT INTO splits VALUES ('s1', 'tx_jan_legacy', 'bank_id', '', '', 'n', '1970-01-01 00:00:00', 1000, 100, 1000, 100, NULL);
            INSERT INTO transactions VALUES ('tx_feb_std', 'usd', '', '2026-02-01 00:00:00', '2026-02-01 00:00:00', 'Feb Std');
            INSERT INTO splits VALUES ('s2', 'tx_feb_std', 'bank_id', '', '', 'n', '1970-01-01 00:00:00', 500, 100, 500, 100, NULL);
            """.trimIndent(),
        )

        val since = MonthYear(month = Month.FEBRUARY, year = 2026)
        val data = extractor.extract(since, tempFile)

        assertEquals(listOf("tx_feb_std"), data.transactions.map { it.id })
    }
}
