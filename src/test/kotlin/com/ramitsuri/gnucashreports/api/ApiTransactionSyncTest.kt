package com.ramitsuri.gnucashreports.api

import com.ramitsuri.gnucashreports.ledger.LedgerReader
import com.ramitsuri.gnucashreports.ledger.LedgerWriter
import com.ramitsuri.gnucashreports.ledger.TransactionSyncStore
import com.ramitsuri.gnucashreports.model.report.Config
import com.ramitsuri.gnucashreports.reports.ReportRegenerator
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.File
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json

class ApiTransactionSyncTest {

    private lateinit var gnucashFile: File
    private lateinit var syncDbFile: File

    private val usdCurrencyGuid = "11111111111111111111111111111111"
    private val rootAccountGuid = "22222222222222222222222222222222"
    private val assetsAccountGuid = "33333333333333333333333333333333"
    private val checkingAccountGuid = "44444444444444444444444444444444"
    private val expensesAccountGuid = "55555555555555555555555555555555"

    private val json = Json {
        prettyPrint = true
        isLenient = true
        ignoreUnknownKeys = true
    }

    @BeforeTest
    fun setUp() {
        gnucashFile = File.createTempFile("test_sync_gnucash_", ".gnucash")
        syncDbFile = File.createTempFile("test_sync_db_", ".sqlite")
        setupDatabaseSchema(gnucashFile)
    }

    @AfterTest
    fun tearDown() {
        if (gnucashFile.exists()) gnucashFile.delete()
        if (syncDbFile.exists()) syncDbFile.delete()

        gnucashFile.parentFile?.listFiles { _, name -> name.startsWith(gnucashFile.name) }?.forEach { it.delete() }
        syncDbFile.parentFile?.listFiles { _, name -> name.startsWith(syncDbFile.name) }?.forEach { it.delete() }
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

        val inserts = """
            INSERT INTO commodities (guid, namespace, mnemonic) VALUES ('$usdCurrencyGuid', 'CURRENCY', 'USD');
            INSERT INTO accounts (guid, name, account_type, commodity_guid, parent_guid) VALUES ('$rootAccountGuid', 'Root Account', 'ROOT', '$usdCurrencyGuid', NULL);
            INSERT INTO accounts (guid, name, account_type, commodity_guid, parent_guid) VALUES ('$assetsAccountGuid', 'Assets', 'ASSET', '$usdCurrencyGuid', '$rootAccountGuid');
            INSERT INTO accounts (guid, name, account_type, commodity_guid, parent_guid) VALUES ('$checkingAccountGuid', 'Checking Account', 'BANK', '$usdCurrencyGuid', '$assetsAccountGuid');
            INSERT INTO accounts (guid, name, account_type, commodity_guid, parent_guid) VALUES ('$expensesAccountGuid', 'Groceries', 'EXPENSE', '$usdCurrencyGuid', '$rootAccountGuid');
        """.trimIndent()

        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { stmt ->
                for (statement in inserts.split(";")) {
                    val trimmed = statement.trim()
                    if (trimmed.isNotEmpty()) {
                        stmt.execute(trimmed)
                    }
                }
            }
        }
    }

    private fun createConfig(): Config {
        return Config(
            file = gnucashFile.absolutePath,
            expenseRootAccount = "Groceries",
            incomeRootAccount = "Income",
            assetsRootAccount = "Assets",
            liabilitiesRootAccount = "Liabilities",
            reports = emptyList(),
            recentTransactionsOnly = false,
            txGroupConfig = Config.TxGroupConfig(daysInPastToInclude = 30, txGroups = emptyList()),
            accountBalances = emptyList(),
        )
    }

    @Test
    fun testInitialChangesQueryWithoutParamsReturnsFullSyncRequired() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(gnucashFile.absolutePath)
        val syncStore = TransactionSyncStore(syncDbFile.absolutePath)
        val writer = LedgerWriter(
            dbPath = gnucashFile.absolutePath,
            onTransactionsChanged = { upserted, deleted -> syncStore.recordChanges(upserted, deleted) },
        )
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator = ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator, syncStore = syncStore)
        }

        val response = client.get("/api/transactions/changes")
        assertEquals(HttpStatusCode.OK, response.status)

        val syncResp = json.decodeFromString<TransactionChangesResponse>(response.bodyAsText())
        assertTrue(syncResp.fullSyncRequired)
        assertTrue(syncResp.epoch.isNotBlank())
        assertEquals(0L, syncResp.latestSeq)
        assertTrue(syncResp.upserted.isEmpty())
        assertTrue(syncResp.deletedGuids.isEmpty())
    }

    @Test
    fun testChangesWithMatchingEpochAndSeqReturnsNoChanges() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(gnucashFile.absolutePath)
        val syncStore = TransactionSyncStore(syncDbFile.absolutePath)
        val writer = LedgerWriter(
            dbPath = gnucashFile.absolutePath,
            onTransactionsChanged = { upserted, deleted -> syncStore.recordChanges(upserted, deleted) },
        )
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator = ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator, syncStore = syncStore)
        }

        val firstResp = json.decodeFromString<TransactionChangesResponse>(client.get("/api/transactions/changes").bodyAsText())
        val epoch = firstResp.epoch
        val seq = firstResp.latestSeq

        val secondResp = json.decodeFromString<TransactionChangesResponse>(
            client.get("/api/transactions/changes?sinceSeq=$seq&epoch=$epoch").bodyAsText(),
        )

        assertFalse(secondResp.fullSyncRequired)
        assertEquals(epoch, secondResp.epoch)
        assertEquals(seq, secondResp.latestSeq)
        assertTrue(secondResp.upserted.isEmpty())
        assertTrue(secondResp.deletedGuids.isEmpty())
    }

    @Test
    fun testBatchCommitEditDeleteAndSyncLifecycle() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(gnucashFile.absolutePath)
        val syncStore = TransactionSyncStore(syncDbFile.absolutePath)
        val writer = LedgerWriter(
            dbPath = gnucashFile.absolutePath,
            onTransactionsChanged = { upserted, deleted -> syncStore.recordChanges(upserted, deleted) },
        )
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator = ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator, syncStore = syncStore)
        }

        val initialSync = json.decodeFromString<TransactionChangesResponse>(client.get("/api/transactions/changes").bodyAsText())
        val epoch = initialSync.epoch

        // 1. Commit Batch
        val tx1Guid = "a1111111111111111111111111111111"
        val split1Guid = "b1111111111111111111111111111111"
        val split2Guid = "c1111111111111111111111111111111"

        val batchReq = BatchTransactionsRequest(
            transactions = listOf(
                TransactionDraftDto(
                    guid = tx1Guid,
                    currencyGuid = usdCurrencyGuid,
                    num = "101",
                    postDate = "2026-01-15 10:00:00",
                    enterDate = "2026-01-15 10:00:00",
                    description = "Grocery Shopping",
                    splits = listOf(
                        SplitDraftDto(
                            guid = split1Guid,
                            accountGuid = checkingAccountGuid,
                            valueNum = -5000,
                        ),
                        SplitDraftDto(
                            guid = split2Guid,
                            accountGuid = expensesAccountGuid,
                            valueNum = 5000,
                        ),
                    ),
                ),
            ),
        )

        val batchPostResp = client.post("/api/transactions/batch") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BatchTransactionsRequest.serializer(), batchReq))
        }
        assertEquals(HttpStatusCode.OK, batchPostResp.status)

        // Delta pull after batch commit
        val delta1 = json.decodeFromString<TransactionChangesResponse>(
            client.get("/api/transactions/changes?sinceSeq=0&epoch=$epoch").bodyAsText(),
        )
        assertFalse(delta1.fullSyncRequired)
        assertEquals(1L, delta1.latestSeq)
        assertEquals(1, delta1.upserted.size)
        assertEquals(tx1Guid, delta1.upserted[0].guid)
        assertEquals("Grocery Shopping", delta1.upserted[0].description)
        assertEquals(2, delta1.upserted[0].splits.size)
        assertTrue(delta1.deletedGuids.isEmpty())

        // Re-submitting idempotent batch does NOT bump latestSeq
        client.post("/api/transactions/batch") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BatchTransactionsRequest.serializer(), batchReq))
        }
        val delta1NoOp = json.decodeFromString<TransactionChangesResponse>(
            client.get("/api/transactions/changes?sinceSeq=1&epoch=$epoch").bodyAsText(),
        )
        assertEquals(1L, delta1NoOp.latestSeq)
        assertTrue(delta1NoOp.upserted.isEmpty())

        // 2. Edit Transaction
        val editDraft = TransactionDraftDto(
            guid = tx1Guid,
            currencyGuid = usdCurrencyGuid,
            num = "101",
            postDate = "2026-01-15 10:00:00",
            enterDate = "2026-01-15 10:00:00",
            description = "Whole Foods Groceries",
            splits = listOf(
                SplitDraftDto(
                    guid = split1Guid,
                    accountGuid = checkingAccountGuid,
                    valueNum = -6000,
                ),
                SplitDraftDto(
                    guid = split2Guid,
                    accountGuid = expensesAccountGuid,
                    valueNum = 6000,
                ),
            ),
        )
        val editResp = client.put("/api/transactions/$tx1Guid") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(TransactionDraftDto.serializer(), editDraft))
        }
        assertEquals(HttpStatusCode.OK, editResp.status)

        val delta2 = json.decodeFromString<TransactionChangesResponse>(
            client.get("/api/transactions/changes?sinceSeq=1&epoch=$epoch").bodyAsText(),
        )
        assertFalse(delta2.fullSyncRequired)
        assertEquals(2L, delta2.latestSeq)
        assertEquals(1, delta2.upserted.size)
        assertEquals("Whole Foods Groceries", delta2.upserted[0].description)

        // 3. Delete Transaction
        val deleteResp = client.delete("/api/transactions/$tx1Guid")
        assertEquals(HttpStatusCode.OK, deleteResp.status)

        val delta3 = json.decodeFromString<TransactionChangesResponse>(
            client.get("/api/transactions/changes?sinceSeq=2&epoch=$epoch").bodyAsText(),
        )
        assertFalse(delta3.fullSyncRequired)
        assertEquals(3L, delta3.latestSeq)
        assertTrue(delta3.upserted.isEmpty())
        assertEquals(listOf(tx1Guid), delta3.deletedGuids)
    }

    @Test
    fun testFailedWriteDoesNotBumpSeq() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(gnucashFile.absolutePath)
        val syncStore = TransactionSyncStore(syncDbFile.absolutePath)
        val writer = LedgerWriter(
            dbPath = gnucashFile.absolutePath,
            onTransactionsChanged = { upserted, deleted -> syncStore.recordChanges(upserted, deleted) },
        )
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator = ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator, syncStore = syncStore)
        }

        val initialSync = json.decodeFromString<TransactionChangesResponse>(client.get("/api/transactions/changes").bodyAsText())
        val epoch = initialSync.epoch

        // Submit unbalanced transaction
        val unbalancedReq = BatchTransactionsRequest(
            transactions = listOf(
                TransactionDraftDto(
                    guid = "b1111111111111111111111111111111",
                    currencyGuid = usdCurrencyGuid,
                    postDate = "2026-01-15 10:00:00",
                    description = "Unbalanced Tx",
                    splits = listOf(
                        SplitDraftDto(accountGuid = checkingAccountGuid, valueNum = -1000),
                    ),
                ),
            ),
        )

        val failResp = client.post("/api/transactions/batch") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BatchTransactionsRequest.serializer(), unbalancedReq))
        }
        assertEquals(HttpStatusCode.BadRequest, failResp.status)

        val delta = json.decodeFromString<TransactionChangesResponse>(
            client.get("/api/transactions/changes?sinceSeq=0&epoch=$epoch").bodyAsText(),
        )
        assertEquals(0L, delta.latestSeq)
        assertTrue(delta.upserted.isEmpty())
    }

    @Test
    fun testStaleEpochOrFutureSeqTriggersFullSync() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(gnucashFile.absolutePath)
        val syncStore = TransactionSyncStore(syncDbFile.absolutePath)
        val writer = LedgerWriter(
            dbPath = gnucashFile.absolutePath,
            onTransactionsChanged = { upserted, deleted -> syncStore.recordChanges(upserted, deleted) },
        )
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator = ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator, syncStore = syncStore)
        }

        val staleEpochResp = json.decodeFromString<TransactionChangesResponse>(
            client.get("/api/transactions/changes?sinceSeq=0&epoch=wrong-epoch").bodyAsText(),
        )
        assertTrue(staleEpochResp.fullSyncRequired)

        val currentEpoch = syncStore.currentState().epoch

        val futureSeqResp = json.decodeFromString<TransactionChangesResponse>(
            client.get("/api/transactions/changes?sinceSeq=999&epoch=$currentEpoch").bodyAsText(),
        )
        assertTrue(futureSeqResp.fullSyncRequired)

        val negativeSeqResp = json.decodeFromString<TransactionChangesResponse>(
            client.get("/api/transactions/changes?sinceSeq=-1&epoch=$currentEpoch").bodyAsText(),
        )
        assertTrue(negativeSeqResp.fullSyncRequired)
    }

    @Test
    fun testNonNumericSinceSeqReturnsHttp400() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(gnucashFile.absolutePath)
        val syncStore = TransactionSyncStore(syncDbFile.absolutePath)
        val writer = LedgerWriter(
            dbPath = gnucashFile.absolutePath,
            onTransactionsChanged = { upserted, deleted -> syncStore.recordChanges(upserted, deleted) },
        )
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator = ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator, syncStore = syncStore)
        }

        val response = client.get("/api/transactions/changes?sinceSeq=abc")
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun testSyncResetRotatesEpochAndForcesFullSync() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(gnucashFile.absolutePath)
        val syncStore = TransactionSyncStore(syncDbFile.absolutePath)
        val writer = LedgerWriter(
            dbPath = gnucashFile.absolutePath,
            onTransactionsChanged = { upserted, deleted -> syncStore.recordChanges(upserted, deleted) },
        )
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator = ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator, syncStore = syncStore)
        }

        val initialSync = json.decodeFromString<TransactionChangesResponse>(client.get("/api/transactions/changes").bodyAsText())
        val oldEpoch = initialSync.epoch

        val resetResp = client.post("/api/transactions/sync/reset")
        assertEquals(HttpStatusCode.OK, resetResp.status)
        val resetObj = json.decodeFromString<ResetSyncResponse>(resetResp.bodyAsText())

        assertNotEquals(oldEpoch, resetObj.epoch)
        assertEquals(0L, resetObj.latestSeq)

        val deltaOldEpoch = json.decodeFromString<TransactionChangesResponse>(
            client.get("/api/transactions/changes?sinceSeq=0&epoch=$oldEpoch").bodyAsText(),
        )
        assertTrue(deltaOldEpoch.fullSyncRequired)
        assertEquals(resetObj.epoch, deltaOldEpoch.epoch)
    }

    @Test
    fun testSyncChangeRecordedEvenIfOnMutationThrows() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(gnucashFile.absolutePath)
        val syncStore = TransactionSyncStore(syncDbFile.absolutePath)
        val writer = LedgerWriter(
            dbPath = gnucashFile.absolutePath,
            onMutation = { throw RuntimeException("report regen failed") },
            onTransactionsChanged = { upserted, deleted -> syncStore.recordChanges(upserted, deleted) },
        )
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator = ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator, syncStore = syncStore)
        }

        val initialSync = json.decodeFromString<TransactionChangesResponse>(client.get("/api/transactions/changes").bodyAsText())
        val batchReq = BatchTransactionsRequest(
            transactions = listOf(
                TransactionDraftDto(
                    guid = "d1111111111111111111111111111111",
                    currencyGuid = usdCurrencyGuid,
                    postDate = "2026-12-20 10:00:00",
                    enterDate = "2026-12-20 10:00:00",
                    description = "Callback Failure Test",
                    splits = listOf(
                        SplitDraftDto(
                            guid = "e1111111111111111111111111111111",
                            accountGuid = checkingAccountGuid,
                            valueNum = -1500,
                        ),
                        SplitDraftDto(
                            guid = "f1111111111111111111111111111111",
                            accountGuid = expensesAccountGuid,
                            valueNum = 1500,
                        ),
                    ),
                ),
            ),
        )
        val batchResp = client.post("/api/transactions/batch") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BatchTransactionsRequest.serializer(), batchReq))
        }
        assertEquals(HttpStatusCode.InternalServerError, batchResp.status)

        val deltaSync = json.decodeFromString<TransactionChangesResponse>(
            client.get("/api/transactions/changes?sinceSeq=${initialSync.latestSeq}&epoch=${initialSync.epoch}").bodyAsText(),
        )
        assertEquals(initialSync.latestSeq + 1, deltaSync.latestSeq)
        assertEquals(1, deltaSync.upserted.size)
        assertEquals("Callback Failure Test", deltaSync.upserted[0].description)
    }
}
