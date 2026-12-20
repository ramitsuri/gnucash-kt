package com.ramitsuri.gnucashreports.ledger

import java.io.File
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LedgerReaderTest {

    private lateinit var tempFile: File
    private lateinit var reader: LedgerReader

    @BeforeTest
    fun setUp() {
        tempFile = File.createTempFile("test_ledger_", ".gnucash")
        setupDatabaseSchema(tempFile)
        reader = LedgerReader(tempFile.absolutePath)
    }

    @AfterTest
    fun tearDown() {
        if (tempFile.exists()) {
            tempFile.delete()
        }
    }

    private fun executeSqlScript(file: File, sqlScript: String) {
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { stmt ->
                for (statement in sqlScript.split(";")) {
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
            CREATE TABLE commodities (
                guid TEXT PRIMARY KEY,
                namespace TEXT NOT NULL,
                mnemonic TEXT NOT NULL
            );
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
            CREATE TABLE slots (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                obj_guid TEXT NOT NULL,
                name TEXT NOT NULL,
                slot_type INTEGER DEFAULT 1,
                int64_val INTEGER,
                string_val TEXT
            );
            INSERT INTO commodities VALUES ('usd_guid', 'CURRENCY', 'USD');
        """.trimIndent()
        executeSqlScript(file, ddl)
    }

    @Test
    fun testResolveCurrencyGuid() {
        val guid = reader.resolveCurrencyGuid("USD")
        assertEquals("usd_guid", guid)
    }

    @Test
    fun testFetchAccountsAndSlotsOrIng() {
        val sql = """
            INSERT INTO accounts (guid, name, account_type, parent_guid, hidden, placeholder) VALUES
            ('root', 'Root Account', 'ROOT', NULL, 0, 0);
            INSERT INTO accounts (guid, name, account_type, parent_guid, hidden, placeholder) VALUES
            ('a1', 'Assets', 'ASSET', 'root', 0, 0);
            INSERT INTO accounts (guid, name, account_type, parent_guid, hidden, placeholder) VALUES
            ('a2', 'Bank', 'BANK', 'a1', 0, 0);
            INSERT INTO accounts (guid, name, account_type, parent_guid, hidden, placeholder) VALUES
            ('a3', 'Checking', 'BANK', 'a2', 0, 0);
            INSERT INTO accounts (guid, name, account_type, parent_guid, hidden, placeholder) VALUES
            ('c1', 'Credit Card', 'CREDIT', 'a1', 0, 0);

            INSERT INTO slots (obj_guid, name, int64_val, string_val) VALUES
            ('c1', 'hidden', 1, NULL);
            INSERT INTO slots (obj_guid, name, int64_val, string_val) VALUES
            ('a2', 'placeholder', 0, 'true');
        """.trimIndent()
        executeSqlScript(tempFile, sql)

        val accounts = reader.fetchAccounts()
        val map = accounts.associateBy { it.guid }

        assertEquals("BANK", map["a3"]?.accountType)
        assertEquals("CREDIT", map["c1"]?.accountType)

        assertEquals("Assets:Bank:Checking", map["a3"]?.fullPath)

        // Slot OR-ing verification
        assertTrue(map["c1"]?.hidden == true)
        assertTrue(map["a2"]?.placeholder == true)
    }

    @Test
    fun testGetAccountBalanceRecursiveAndNonRecursive() {
        val sql = """
            INSERT INTO accounts (guid, name, account_type, parent_guid) VALUES ('root', 'Root Account', 'ROOT', NULL);
            INSERT INTO accounts (guid, name, account_type, parent_guid) VALUES ('assets', 'Assets', 'ASSET', 'root');
            INSERT INTO accounts (guid, name, account_type, parent_guid) VALUES ('bank', 'Bank', 'BANK', 'assets');
            INSERT INTO accounts (guid, name, account_type, parent_guid) VALUES ('checking', 'Checking', 'BANK', 'bank');

            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description) VALUES
            ('tx1', 'usd_guid', '', '2026-11-01 10:00:00', '2026-11-01 10:00:00', 'Tx 1');
            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description) VALUES
            ('tx2', 'usd_guid', '', '2026-11-02 10:00:00', '2026-11-02 10:00:00', 'Tx 2');

            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s1', 'tx1', 'bank', 5000, 5000);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s2', 'tx1', 'equity', -5000, -5000);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s3', 'tx2', 'checking', 3000, 3000);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s4', 'tx2', 'equity', -3000, -3000);
        """.trimIndent()
        executeSqlScript(tempFile, sql)

        assertEquals(5000L, reader.getAccountBalance("bank", recursive = false))
        assertEquals(3000L, reader.getAccountBalance("checking", recursive = false))

        // Recursive sum on parent account 'bank' should include child 'checking' (5000 + 3000 = 8000)
        assertEquals(8000L, reader.getAccountBalance("bank", recursive = true))
        // Recursive sum on root 'assets' should include bank (5000) + checking (3000) = 8000
        assertEquals(8000L, reader.getAccountBalance("assets", recursive = true))
    }

    @Test
    fun testFetchAccountSummary() {
        val sql = """
            INSERT INTO accounts (guid, name, account_type) VALUES ('acc1', 'Checking', 'BANK');

            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description) VALUES ('tx1', 'usd_guid', '', '2026-11-01 10:00:00', '2026-11-01 10:00:00', 'T1');
            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description) VALUES ('tx2', 'usd_guid', '', '2026-11-02 10:00:00', '2026-11-02 10:00:00', 'T2');
            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description) VALUES ('tx3', 'usd_guid', '', '2026-11-03 10:00:00', '2026-11-03 10:00:00', 'T3');

            INSERT INTO splits (guid, tx_guid, account_guid, reconcile_state, value_num, quantity_num) VALUES ('s1', 'tx1', 'acc1', 'n', 1000, 1000);
            INSERT INTO splits (guid, tx_guid, account_guid, reconcile_state, value_num, quantity_num) VALUES ('s2', 'tx2', 'acc1', 'c', 2000, 2000);
            INSERT INTO splits (guid, tx_guid, account_guid, reconcile_state, value_num, quantity_num) VALUES ('s3', 'tx3', 'acc1', 'y', 3000, 3000);
        """.trimIndent()
        executeSqlScript(tempFile, sql)

        val summary = reader.fetchAccountSummary("acc1")
        assertEquals(6000L, summary.totalBalance)
        assertEquals(5000L, summary.clearedBalance) // 'c' + 'y' = 2000 + 3000
        assertEquals(3000L, summary.reconciledBalance) // 'y' = 3000
        assertEquals(3, summary.totalTransactions)
    }

    @Test
    fun testFetchAccountHistoryRunningBalanceAndTransfers() {
        val sql = """
            INSERT INTO accounts (guid, name, account_type, parent_guid) VALUES ('root', 'Root Account', 'ROOT', NULL);
            INSERT INTO accounts (guid, name, account_type, parent_guid) VALUES ('assets', 'Assets', 'ASSET', 'root');
            INSERT INTO accounts (guid, name, account_type, parent_guid) VALUES ('bank', 'Checking', 'BANK', 'assets');
            INSERT INTO accounts (guid, name, account_type, parent_guid) VALUES ('groceries', 'Groceries', 'EXPENSE', 'root');
            INSERT INTO accounts (guid, name, account_type, parent_guid) VALUES ('income', 'Salary', 'INCOME', 'root');

            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description) VALUES ('tx1', 'usd_guid', '101', '2026-11-01 10:00:00', '2026-11-01 10:00:00', 'Paycheck');
            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description) VALUES ('tx2', 'usd_guid', '102', '2026-11-02 10:00:00', '2026-11-02 10:00:00', 'Trader Joe''s');
            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description) VALUES ('tx3', 'usd_guid', '103', '2026-11-03 10:00:00', '2026-11-03 10:00:00', 'Split Purchase');

            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s1', 'tx1', 'bank', 10000, 10000);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s2', 'tx1', 'income', -10000, -10000);

            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s3', 'tx2', 'bank', -2500, -2500);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s4', 'tx2', 'groceries', 2500, 2500);

            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s5', 'tx3', 'bank', -3000, -3000);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s6', 'tx3', 'groceries', 2000, 2000);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s7', 'tx3', 'income', 1000, 1000);
        """.trimIndent()
        executeSqlScript(tempFile, sql)

        // Descending order (default)
        val historyDesc = reader.fetchAccountHistory("bank", orderDescending = true)
        assertEquals(3, historyDesc.size)

        // Latest tx (tx3): netAmount = -3000, runningBalance = 4500 (10000 - 2500 - 3000)
        val latest = historyDesc[0]
        assertEquals("tx3", latest.txGuid)
        assertEquals(-3000L, latest.netAmount)
        assertEquals(4500L, latest.runningBalance)
        assertTrue(latest.isMultiSplit)
        assertEquals("⊞ [3 Splits]", latest.transferAccountDisplay)

        // Middle tx (tx2): 2 splits -> transferAccountDisplay = "Groceries"
        val middle = historyDesc[1]
        assertEquals("tx2", middle.txGuid)
        assertEquals(-2500L, middle.netAmount)
        assertEquals(7500L, middle.runningBalance)
        assertFalse(middle.isMultiSplit)
        assertEquals("Groceries", middle.transferAccountDisplay)

        // Earliest tx (tx1): netAmount = 10000, runningBalance = 10000
        val earliest = historyDesc[2]
        assertEquals("tx1", earliest.txGuid)
        assertEquals(10000L, earliest.netAmount)
        assertEquals(10000L, earliest.runningBalance)
        assertEquals("Salary", earliest.transferAccountDisplay)

        // Ascending order
        val historyAsc = reader.fetchAccountHistory("bank", orderDescending = false)
        assertEquals("tx1", historyAsc[0].txGuid)
        assertEquals("tx3", historyAsc[2].txGuid)

        // Search query test
        val searchResult = reader.fetchAccountHistory("bank", searchQuery = "Trader")
        assertEquals(1, searchResult.size)
        assertEquals("tx2", searchResult[0].txGuid)
    }

    @Test
    fun testFindDuplicatesHyphenatedAndUnhyphenated() {
        val sql = """
            INSERT INTO accounts (guid, name, account_type) VALUES ('card1', 'Credit Card', 'CREDIT');

            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description) VALUES ('tx1', 'usd_guid', '', '2026-11-18 10:00:00', '2026-11-18 10:00:00', 'Store A');
            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description) VALUES ('tx2', 'usd_guid', '', '20261118120000', '20261118120000', 'Store B');

            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s1', 'tx1', 'card1', -4500, -4500);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s2', 'tx1', 'other', 4500, 4500);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s3', 'tx2', 'card1', -4500, -4500);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s4', 'tx2', 'other', 4500, 4500);
        """.trimIndent()
        executeSqlScript(tempFile, sql)

        // Amount $45.00 = 4500 cents
        val countHyphenated = reader.findDuplicates(
            cardAccountGuid = "card1",
            amountCents = 4500,
            dateYYYYMMDD = "2026-11-18",
        )
        assertEquals(2, countHyphenated)

        val countUnhyphenated = reader.findDuplicates(
            cardAccountGuid = "card1",
            amountCents = 4500,
            dateYYYYMMDD = "20261118",
        )
        assertEquals(2, countUnhyphenated)

        val countNoMatch = reader.findDuplicates(
            cardAccountGuid = "card1",
            amountCents = 9999,
            dateYYYYMMDD = "2026-11-18",
        )
        assertEquals(0, countNoMatch)
    }

    @Test
    fun testLoadHistoryIndexAndMerchantMatching() {
        val sql = """
            INSERT INTO accounts (guid, name, account_type) VALUES ('card1', 'Credit Card', 'CREDIT');
            INSERT INTO accounts (guid, name, account_type) VALUES ('groceries', 'Groceries', 'EXPENSE');
            INSERT INTO accounts (guid, name, account_type) VALUES ('dining', 'Restaurants', 'EXPENSE');

            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description) VALUES ('tx1', 'usd_guid', '', '2026-11-10 10:00:00', '2026-11-10 10:00:00', 'Whole Foods - Lunch');
            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description) VALUES ('tx2', 'usd_guid', '', '2026-11-12 10:00:00', '2026-11-12 10:00:00', 'Whole Foods - Dinner');

            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s1', 'tx1', 'card1', -2000, -2000);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s2', 'tx1', 'groceries', 2000, 2000);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s3', 'tx2', 'card1', -3500, -3500);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s4', 'tx2', 'groceries', 3500, 3500);
        """.trimIndent()
        executeSqlScript(tempFile, sql)

        val index = reader.loadHistoryIndex()

        // Test merchant matching
        val match = reader.matchMerchant("Whole Foods", index)
        assertNotNull(match)
        assertEquals("Whole Foods - Dinner", match.suggestedDescription)
        assertEquals("groceries", match.suggestedExpenseAccountGuid)

        // Test description autocomplete suggestions
        val suggestions = reader.suggestDescriptions("Whole", index)
        assertTrue(suggestions.isNotEmpty())
        assertEquals("Whole Foods - Dinner", suggestions[0].description)
    }

    @Test
    fun testVerifyLedgerIntegrity() {
        val sql = """
            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description) VALUES ('tx1', 'usd_guid', '', '2026-11-01 10:00:00', '2026-11-01 10:00:00', 'Balanced Tx');

            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s1', 'tx1', 'acct1', 1000, 1000);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s2', 'tx1', 'acct2', -1000, -1000);
        """.trimIndent()
        executeSqlScript(tempFile, sql)

        val report1 = reader.verifyLedgerIntegrity()
        assertEquals(1, report1.totalTransactions)
        assertEquals(0, report1.unbalancedTransactions)
        assertEquals(0, report1.singleSplitTransactions)
        assertTrue(report1.isHealthy)

        // Introduce unbalanced transaction and single split transaction
        val sql2 = """
            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description) VALUES ('tx2', 'usd_guid', '', '2026-11-02 10:00:00', '2026-11-02 10:00:00', 'Unbalanced Tx');
            INSERT INTO transactions (guid, currency_guid, num, post_date, enter_date, description) VALUES ('tx3', 'usd_guid', '', '2026-11-03 10:00:00', '2026-11-03 10:00:00', 'Single Split Tx');

            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s3', 'tx2', 'acct1', 1000, 1000);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s4', 'tx2', 'acct2', -500, -500);
            INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('s5', 'tx3', 'acct1', 2000, 2000);
        """.trimIndent()
        executeSqlScript(tempFile, sql2)

        val report2 = reader.verifyLedgerIntegrity()
        assertEquals(3, report2.totalTransactions)
        assertEquals(2, report2.unbalancedTransactions)
        assertEquals(1, report2.singleSplitTransactions)
        assertFalse(report2.isHealthy)

        // Zero-split orphaned transaction should also be detected
        executeSqlScript(
            tempFile,
            "INSERT INTO transactions " +
                "(guid, currency_guid, num, post_date, enter_date, description) " +
                "VALUES ('tx4', 'usd_guid', '', '2026-11-04 10:00:00', " +
                "'2026-11-04 10:00:00', 'No Splits Tx');",
        )
        val report3 = reader.verifyLedgerIntegrity()
        assertEquals(4, report3.totalTransactions)
        assertEquals(2, report3.singleSplitTransactions)
        assertFalse(report3.isHealthy)
    }

    @Test
    fun testCheckLockAndClearStaleLock() {
        // Initially unlocked (no gnclock table)
        assertEquals(LockState.Unlocked, reader.checkLock())

        // Create gnclock table with a stale lock (non-existent PID)
        val sql = """
            CREATE TABLE gnclock (Hostname TEXT, PID INTEGER);
            INSERT INTO gnclock VALUES ('localhost', 999999);
        """.trimIndent()
        executeSqlScript(tempFile, sql)

        val lockState = reader.checkLock()
        assertTrue(lockState is LockState.Stale)

        // Clear stale lock
        reader.clearStaleLock()
        assertEquals(LockState.Unlocked, reader.checkLock())
    }
}
