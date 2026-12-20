package com.ramitsuri.gnucashreports.ledger

import com.ramitsuri.gnucashreports.model.report.MonthYear
import java.io.File
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.datetime.Month

class LedgerWriterTest {

    private lateinit var tempFile: File
    private lateinit var store: LedgerStore
    private var mutatedMonths = mutableListOf<MonthYear>()

    @BeforeTest
    fun setUp() {
        tempFile = File.createTempFile("test_ledger_writer_", ".gnucash")
        setupDatabaseSchema(tempFile)
        mutatedMonths.clear()
        store = LedgerStore(
            dbPath = tempFile.absolutePath,
            onMutation = { mutatedMonths.add(it) },
        )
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
            CREATE TABLE gnclock (
                Hostname TEXT,
                PID INTEGER
            );
            INSERT INTO commodities VALUES ('usd_guid', 'CURRENCY', 'USD');
            INSERT INTO accounts (guid, name, account_type) VALUES ('root', 'Root Account', 'ROOT');
            INSERT INTO accounts (guid, name, account_type, parent_guid) VALUES ('assets', 'Assets', 'ASSET', 'root');
            INSERT INTO accounts (guid, name, account_type, parent_guid) VALUES ('card_guid', 'Amex Card', 'CREDIT', 'root');
            INSERT INTO accounts (guid, name, account_type, parent_guid) VALUES ('exp_groc_guid', 'Groceries', 'EXPENSE', 'root');
            INSERT INTO accounts (guid, name, account_type, parent_guid) VALUES ('income_guid', 'Income', 'INCOME', 'root');
        """.trimIndent()
        executeSqlScript(file, ddl)
    }

    @Test
    fun testHappyPathSingleAndMultiSplitBatch() {
        val tx1Guid = "11111111111111111111111111111111"
        val s1Guid = "11111111111111111111111111111112"
        val s2Guid = "11111111111111111111111111111113"

        val draft1 = TransactionDraft(
            guid = tx1Guid,
            currencyGuid = "usd_guid",
            postDate = "20261024120000",
            description = "Groceries Store",
            splits = listOf(
                SplitDraft(guid = s1Guid, accountGuid = "exp_groc_guid", valueNum = 4500),
                SplitDraft(guid = s2Guid, accountGuid = "card_guid", valueNum = -4500),
            ),
        )

        val tx2Guid = "22222222222222222222222222222221"
        val s3Guid = "22222222222222222222222222222222"
        val s4Guid = "22222222222222222222222222222223"
        val s5Guid = "22222222222222222222222222222224"

        val draft2 = TransactionDraft(
            guid = tx2Guid,
            currencyGuid = "usd_guid",
            postDate = "20260815100000",
            description = "Multi Split Tx",
            splits = listOf(
                SplitDraft(guid = s3Guid, accountGuid = "exp_groc_guid", valueNum = 3000),
                SplitDraft(guid = s4Guid, accountGuid = "income_guid", valueNum = -1000),
                SplitDraft(guid = s5Guid, accountGuid = "card_guid", valueNum = -2000),
            ),
        )

        store.commitBatch(listOf(draft1, draft2))

        // Check balances
        assertEquals(-6500L, store.getAccountBalance("card_guid", recursive = false))
        assertEquals(7500L, store.getAccountBalance("exp_groc_guid", recursive = false))

        // Earliest affected month in batch is August 2026 (2026-08)
        assertEquals(1, mutatedMonths.size)
        assertEquals(MonthYear(month = Month.AUGUST, year = 2026), mutatedMonths[0])
    }

    @Test
    fun testUnbalancedRejection() {
        val draft = TransactionDraft(
            guid = "11111111111111111111111111111111",
            currencyGuid = "usd_guid",
            postDate = "20261024120000",
            description = "Unbalanced Tx",
            splits = listOf(
                SplitDraft(
                    guid = "11111111111111111111111111111112",
                    accountGuid = "exp_groc_guid",
                    valueNum = 5000,
                ),
                SplitDraft(
                    guid = "11111111111111111111111111111113",
                    accountGuid = "card_guid",
                    valueNum = -4000,
                ),
            ),
        )

        assertFailsWith<InvalidTransactionException> {
            store.commitTransaction(draft)
        }

        val history = store.fetchAccountHistory("card_guid")
        assertTrue(history.isEmpty())
    }

    @Test
    fun testLessThanTwoSplitsRejection() {
        val draft = TransactionDraft(
            guid = "11111111111111111111111111111111",
            currencyGuid = "usd_guid",
            postDate = "20261024120000",
            description = "Single Split Tx",
            splits = listOf(
                SplitDraft(
                    guid = "11111111111111111111111111111112",
                    accountGuid = "exp_groc_guid",
                    valueNum = 0,
                ),
            ),
        )

        assertFailsWith<InvalidTransactionException> {
            store.commitTransaction(draft)
        }
    }

    @Test
    fun testInvalidUuidRejection() {
        val invalidTxGuidDraft = TransactionDraft(
            guid = "invalid-tx-guid",
            currencyGuid = "usd_guid",
            postDate = "20261024120000",
            description = "Bad Tx GUID",
            splits = listOf(
                SplitDraft(
                    guid = "11111111111111111111111111111112",
                    accountGuid = "exp_groc_guid",
                    valueNum = 100,
                ),
                SplitDraft(
                    guid = "11111111111111111111111111111113",
                    accountGuid = "card_guid",
                    valueNum = -100,
                ),
            ),
        )

        assertFailsWith<InvalidTransactionException> {
            store.commitTransaction(invalidTxGuidDraft)
        }

        val invalidSplitGuidDraft = TransactionDraft(
            guid = "11111111111111111111111111111111",
            currencyGuid = "usd_guid",
            postDate = "20261024120000",
            description = "Bad Split GUID",
            splits = listOf(
                SplitDraft(
                    guid = "invalid-split-guid",
                    accountGuid = "exp_groc_guid",
                    valueNum = 100,
                ),
                SplitDraft(
                    guid = "11111111111111111111111111111113",
                    accountGuid = "card_guid",
                    valueNum = -100,
                ),
            ),
        )

        assertFailsWith<InvalidTransactionException> {
            store.commitTransaction(invalidSplitGuidDraft)
        }
    }

    @Test
    fun testInvalidAccountGuidRejection() {
        val draft = TransactionDraft(
            guid = "11111111111111111111111111111111",
            currencyGuid = "usd_guid",
            postDate = "20261024120000",
            description = "Non-existent Account",
            splits = listOf(
                SplitDraft(
                    guid = "11111111111111111111111111111112",
                    accountGuid = "exp_groc_guid",
                    valueNum = 100,
                ),
                SplitDraft(
                    guid = "11111111111111111111111111111113",
                    accountGuid = "ghost_account_guid",
                    valueNum = -100,
                ),
            ),
        )

        assertFailsWith<InvalidTransactionException> {
            store.commitTransaction(draft)
        }
    }

    @Test
    fun testIdenticalRetryIdempotency() {
        val draft = TransactionDraft(
            guid = "11111111111111111111111111111111",
            currencyGuid = "usd_guid",
            postDate = "20261024120000",
            description = "Idempotent Store",
            splits = listOf(
                SplitDraft(
                    guid = "11111111111111111111111111111112",
                    accountGuid = "exp_groc_guid",
                    valueNum = 2500,
                ),
                SplitDraft(
                    guid = "11111111111111111111111111111113",
                    accountGuid = "card_guid",
                    valueNum = -2500,
                ),
            ),
        )

        store.commitTransaction(draft)
        assertEquals(1, mutatedMonths.size)

        // Re-commit exact same draft -> should succeed idempotently without re-inserting or calling onMutation again
        store.commitTransaction(draft)
        assertEquals(1, mutatedMonths.size)

        val count = store.fetchAccountTransactionCount("card_guid")
        assertEquals(1, count)
    }

    @Test
    fun testConflictingGuidRejection() {
        val draft1 = TransactionDraft(
            guid = "11111111111111111111111111111111",
            currencyGuid = "usd_guid",
            postDate = "20261024120000",
            description = "Original Store",
            splits = listOf(
                SplitDraft(
                    guid = "11111111111111111111111111111112",
                    accountGuid = "exp_groc_guid",
                    valueNum = 2500,
                ),
                SplitDraft(
                    guid = "11111111111111111111111111111113",
                    accountGuid = "card_guid",
                    valueNum = -2500,
                ),
            ),
        )

        store.commitTransaction(draft1)

        // Same GUID, different description
        val draft2Conflict = TransactionDraft(
            guid = "11111111111111111111111111111111",
            currencyGuid = "usd_guid",
            postDate = "20261024120000",
            description = "Different Store",
            splits = listOf(
                SplitDraft(
                    guid = "11111111111111111111111111111112",
                    accountGuid = "exp_groc_guid",
                    valueNum = 2500,
                ),
                SplitDraft(
                    guid = "11111111111111111111111111111113",
                    accountGuid = "card_guid",
                    valueNum = -2500,
                ),
            ),
        )

        assertFailsWith<DuplicateGuidConflictException> {
            store.commitTransaction(draft2Conflict)
        }
    }

    @Test
    fun testActiveGnclockRejection() {
        // Lock DB with active process PID
        val currentPid = ProcessHandle.current().pid()
        executeSqlScript(tempFile, "INSERT INTO gnclock VALUES ('localhost', $currentPid);")

        val draft = TransactionDraft(
            guid = "11111111111111111111111111111111",
            currencyGuid = "usd_guid",
            postDate = "20261024120000",
            description = "Locked Store",
            splits = listOf(
                SplitDraft(
                    guid = "11111111111111111111111111111112",
                    accountGuid = "exp_groc_guid",
                    valueNum = 1000,
                ),
                SplitDraft(
                    guid = "11111111111111111111111111111113",
                    accountGuid = "card_guid",
                    valueNum = -1000,
                ),
            ),
        )

        assertFailsWith<DatabaseLockedException> {
            store.commitTransaction(draft)
        }
    }

    @Test
    fun testStaleGnclockClearing() {
        // Insert dead PID on localhost into gnclock
        executeSqlScript(tempFile, "INSERT INTO gnclock VALUES ('localhost', 999999);")

        assertTrue(store.checkLock() is LockState.Stale)

        val draft = TransactionDraft(
            guid = "11111111111111111111111111111111",
            currencyGuid = "usd_guid",
            postDate = "20261024120000",
            description = "Stale Lock Store",
            splits = listOf(
                SplitDraft(
                    guid = "11111111111111111111111111111112",
                    accountGuid = "exp_groc_guid",
                    valueNum = 1000,
                ),
                SplitDraft(
                    guid = "11111111111111111111111111111113",
                    accountGuid = "card_guid",
                    valueNum = -1000,
                ),
            ),
        )

        // Should automatically clear stale lock and succeed
        store.commitTransaction(draft)

        assertEquals(LockState.Unlocked, store.checkLock())
        assertEquals(1, store.fetchAccountTransactionCount("card_guid"))
    }

    @Test
    fun testFullRollbackIfSecondDraftFails() {
        val draftValid = TransactionDraft(
            guid = "11111111111111111111111111111111",
            currencyGuid = "usd_guid",
            postDate = "20261024120000",
            description = "Valid Draft 1",
            splits = listOf(
                SplitDraft(
                    guid = "11111111111111111111111111111112",
                    accountGuid = "exp_groc_guid",
                    valueNum = 1000,
                ),
                SplitDraft(
                    guid = "11111111111111111111111111111113",
                    accountGuid = "card_guid",
                    valueNum = -1000,
                ),
            ),
        )

        val draftInvalid = TransactionDraft(
            guid = "22222222222222222222222222222221",
            currencyGuid = "usd_guid",
            postDate = "20261025120000",
            description = "Invalid Draft 2",
            splits = listOf(
                SplitDraft(
                    guid = "22222222222222222222222222222222",
                    accountGuid = "non_existent_account",
                    valueNum = 1000,
                ),
                SplitDraft(
                    guid = "22222222222222222222222222222223",
                    accountGuid = "card_guid",
                    valueNum = -1000,
                ),
            ),
        )

        assertFailsWith<InvalidTransactionException> {
            store.commitBatch(listOf(draftValid, draftInvalid))
        }

        // Draft 1 should NOT be in the DB
        val count = store.fetchAccountTransactionCount("card_guid")
        assertEquals(0, count)
    }

    @Test
    fun testDeleteTransactionHappyPathAndMissingGuid() {
        val txGuid = "11111111111111111111111111111111"
        val draft = TransactionDraft(
            guid = txGuid,
            currencyGuid = "usd_guid",
            postDate = "20261024120000",
            description = "To Be Deleted",
            splits = listOf(
                SplitDraft(
                    guid = "11111111111111111111111111111112",
                    accountGuid = "exp_groc_guid",
                    valueNum = 1500,
                ),
                SplitDraft(
                    guid = "11111111111111111111111111111113",
                    accountGuid = "card_guid",
                    valueNum = -1500,
                ),
            ),
        )

        store.commitTransaction(draft)
        assertEquals(1, store.fetchAccountTransactionCount("card_guid"))

        mutatedMonths.clear()

        // Delete happy path
        store.deleteTransaction(txGuid)
        assertEquals(0, store.fetchAccountTransactionCount("card_guid"))

        // Verify onMutation callback was invoked for October 2026
        assertEquals(1, mutatedMonths.size)
        assertEquals(MonthYear(month = Month.OCTOBER, year = 2026), mutatedMonths[0])

        // Missing GUID deletion throws NotFoundException
        assertFailsWith<NotFoundException> {
            store.deleteTransaction(txGuid)
        }
    }

    @Test
    fun testEditTransactionSuccessAndFailure() {
        val txGuid = "11111111111111111111111111111111"
        val splitGuid1 = "11111111111111111111111111111112"
        val splitGuid2 = "11111111111111111111111111111113"
        val draft = TransactionDraft(
            guid = txGuid,
            currencyGuid = "usd_guid",
            postDate = "20261024120000",
            description = "Original Description",
            splits = listOf(
                SplitDraft(guid = splitGuid1, accountGuid = "card_guid", valueNum = -1000),
                SplitDraft(guid = splitGuid2, accountGuid = "exp_groc_guid", valueNum = 1000),
            ),
        )

        store.commitTransaction(draft)
        assertEquals(1, store.fetchAccountTransactionCount("card_guid"))
        mutatedMonths.clear()

        // 1. Edit with unchanged GUID but changed description, amount, keeping splits
        val editDraft1 = draft.copy(
            description = "Edited Description",
            splits = listOf(
                SplitDraft(
                    guid = splitGuid1,
                    accountGuid = "card_guid",
                    valueNum = -1500,
                    memo = "Updated Memo",
                ),
                SplitDraft(guid = splitGuid2, accountGuid = "exp_groc_guid", valueNum = 1500),
            ),
        )

        store.editTransaction(txGuid, editDraft1)

        // Ensure month mutated once since post_date didn't change
        assertEquals(1, mutatedMonths.size)
        assertEquals(MonthYear(month = Month.OCTOBER, year = 2026), mutatedMonths[0])

        var history = store.fetchAccountHistory("card_guid")
        assertEquals(1, history.size)
        assertEquals("Edited Description", history[0].description)
        assertEquals(-1500, history[0].netAmount)
        assertEquals("Updated Memo", history[0].splits.first { it.guid == splitGuid1 }.memo)

        mutatedMonths.clear()

        // 2. Edit changing the post_date, deleting one split and adding another
        val splitGuid3 = "11111111111111111111111111111114"
        val editDraft2 = editDraft1.copy(
            postDate = "20261101120000",
            splits = listOf(
                SplitDraft(
                    guid = splitGuid1,
                    accountGuid = "card_guid",
                    valueNum = -1500,
                    memo = "Updated Memo",
                ),
                // deleting splitGuid2, inserting splitGuid3
                SplitDraft(guid = splitGuid3, accountGuid = "income_guid", valueNum = 1500),
            ),
        )

        store.editTransaction(txGuid, editDraft2)

        // We expect TWO mutations: Oct 2026 (old date) and Nov 2026 (new date)
        assertEquals(2, mutatedMonths.size)
        assertTrue(mutatedMonths.contains(MonthYear(month = Month.OCTOBER, year = 2026)))
        assertTrue(mutatedMonths.contains(MonthYear(month = Month.NOVEMBER, year = 2026)))

        history = store.fetchAccountHistory("card_guid")
        assertEquals(1, history.size)
        assertEquals(txGuid, history[0].txGuid)
        // ensure splitGuid2 is gone
        assertTrue(store.fetchAccountHistory("exp_groc_guid").isEmpty())
        // ensure splitGuid3 is present
        assertEquals(1, store.fetchAccountHistory("income_guid").size)

        // 3. Edit failure: targeting non-existent GUID
        assertFailsWith<NotFoundException> {
            store.editTransaction("33333333333333333333333333333333", editDraft2)
        }

        // 4. Edit failure: trying to change the transaction GUID
        val editDraftDiffGuid = editDraft2.copy(guid = "44444444444444444444444444444444")
        assertFailsWith<InvalidTransactionException> {
            store.editTransaction(txGuid, editDraftDiffGuid)
        }

        // 5. Invalid postDate rejected before touching the DB
        val badDateDraft = editDraft2.copy(postDate = "2026-02-30")
        assertFailsWith<InvalidTransactionException> {
            store.editTransaction(txGuid, badDateDraft)
        }

        // 6. Duplicate transaction GUID within the same batch rejected
        val dupDraft = TransactionDraft(
            guid = "55555555555555555555555555555555",
            currencyGuid = "usd_guid",
            postDate = "2026-10-24 12:00:00",
            description = "Dup Batch",
            splits = listOf(
                SplitDraft(
                    guid = "55555555555555555555555555555556",
                    accountGuid = "exp_groc_guid",
                    valueNum = 100,
                ),
                SplitDraft(
                    guid = "55555555555555555555555555555557",
                    accountGuid = "card_guid",
                    valueNum = -100,
                ),
            ),
        )
        assertFailsWith<InvalidTransactionException> {
            store.commitBatch(listOf(dupDraft, dupDraft))
        }
    }

    @Test
    fun testGoldenRowByRowDiffVsSwift() {
        val txGuid = "a1b2c3d4e5f607182930415263748596"
        val s1Guid = "f1e2d3c4b5a697887766554433221100"
        val s2Guid = "00112233445566778899aabbccddeeff"

        val draft = TransactionDraft.createCreditCardTransaction(
            postDate = "20261024120000",
            description = "Sample Store - Groceries",
            cardAccountGuid = "card_guid",
            expenseAccountGuid = "exp_groc_guid",
            amountCents = 4567,
            currencyGuid = "usd_guid",
        )
        val testDraft = draft.copy(
            guid = txGuid,
            splits = listOf(
                draft.splits[0].copy(guid = s1Guid),
                draft.splits[1].copy(guid = s2Guid),
            ),
        )

        store.commitTransaction(testDraft)

        // Read raw database rows using JDBC to verify exact schema & column values
        DriverManager.getConnection("jdbc:sqlite:${tempFile.absolutePath}").use { conn ->
            // 1. Transactions row verification
            conn.prepareStatement("SELECT * FROM transactions WHERE guid = ?;").use { stmt ->
                stmt.setString(1, txGuid)
                stmt.executeQuery().use { rs ->
                    assertTrue(rs.next(), "Transaction row exists")
                    assertEquals(txGuid, rs.getString("guid"))
                    assertEquals("usd_guid", rs.getString("currency_guid"))
                    assertEquals("", rs.getString("num") ?: "")
                    assertEquals("2026-10-24 12:00:00", rs.getString("post_date"))

                    val enterDate = rs.getString("enter_date")
                    assertEquals(19, enterDate.length, "enter_date is 19-char ISO timestamp")
                    assertTrue(enterDate.contains("-") && enterDate.contains(":"))

                    assertEquals("Sample Store - Groceries", rs.getString("description"))
                }
            }

            // 2. Splits rows verification
            conn.prepareStatement(
                "SELECT * FROM splits WHERE tx_guid = ? ORDER BY value_num DESC;",
            ).use { stmt ->
                stmt.setString(1, txGuid)
                stmt.executeQuery().use { rs ->
                    // First split: Expense (+4567)
                    assertTrue(rs.next(), "Split 1 exists")
                    assertEquals(s1Guid, rs.getString("guid"))
                    assertEquals(txGuid, rs.getString("tx_guid"))
                    assertEquals("exp_groc_guid", rs.getString("account_guid"))
                    assertEquals("", rs.getString("memo") ?: "")
                    assertEquals("", rs.getString("action") ?: "")
                    assertEquals("n", rs.getString("reconcile_state"))
                    assertEquals("1970-01-01 00:00:00", rs.getString("reconcile_date"))
                    assertEquals(4567L, rs.getLong("value_num"))
                    assertEquals(100L, rs.getLong("value_denom"))
                    assertEquals(4567L, rs.getLong("quantity_num"))
                    assertEquals(100L, rs.getLong("quantity_denom"))
                    assertNull(rs.getString("lot_guid"))

                    // Second split: Credit Card Liability (-4567)
                    assertTrue(rs.next(), "Split 2 exists")
                    assertEquals(s2Guid, rs.getString("guid"))
                    assertEquals(txGuid, rs.getString("tx_guid"))
                    assertEquals("card_guid", rs.getString("account_guid"))
                    assertEquals("", rs.getString("memo") ?: "")
                    assertEquals("", rs.getString("action") ?: "")
                    assertEquals("n", rs.getString("reconcile_state"))
                    assertEquals("1970-01-01 00:00:00", rs.getString("reconcile_date"))
                    assertEquals(-4567L, rs.getLong("value_num"))
                    assertEquals(100L, rs.getLong("value_denom"))
                    assertEquals(-4567L, rs.getLong("quantity_num"))
                    assertEquals(100L, rs.getLong("quantity_denom"))
                    assertNull(rs.getString("lot_guid"))

                    assertFalse(rs.next(), "No extra splits")
                }
            }
        }
    }
}
