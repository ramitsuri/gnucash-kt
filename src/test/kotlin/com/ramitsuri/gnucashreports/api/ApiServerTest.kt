package com.ramitsuri.gnucashreports.api

import com.ramitsuri.gnucashreports.ledger.LedgerReader
import com.ramitsuri.gnucashreports.ledger.LedgerWriter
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
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json

class ApiServerTest {

    private lateinit var tempFile: File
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
        tempFile = File.createTempFile("test_api_server_", ".gnucash")
        setupDatabaseSchema(tempFile)
    }

    @AfterTest
    fun tearDown() {
        if (tempFile.exists()) {
            tempFile.delete()
        }
        tempFile.parentFile?.listFiles { _, name -> name.startsWith(tempFile.name) }?.forEach {
            it.delete()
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
            file = tempFile.absolutePath,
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
    fun testHealthEndpoint() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(tempFile.absolutePath)
        val writer = LedgerWriter(tempFile.absolutePath)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator =
            ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator)
        }

        val response = client.get("/api/health")
        assertEquals(HttpStatusCode.OK, response.status)
        val health = json.decodeFromString<HealthResponse>(response.bodyAsText())
        assertEquals("ok", health.status)
        assertTrue(health.integrityHealthy)
        assertEquals("unlocked", health.lockState)
    }

    @Test
    fun testIntegrityEndpoint() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(tempFile.absolutePath)
        val writer = LedgerWriter(tempFile.absolutePath)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator =
            ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator)
        }

        val response = client.get("/api/integrity")
        assertEquals(HttpStatusCode.OK, response.status)
        val integrity = json.decodeFromString<IntegrityResponse>(response.bodyAsText())
        assertEquals(0, integrity.totalTransactions)
        assertEquals(0, integrity.unbalancedTransactions)
        assertTrue(integrity.isHealthy)
    }

    @Test
    fun testLockAndClearStaleEndpoints() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(tempFile.absolutePath)
        val writer = LedgerWriter(tempFile.absolutePath)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator =
            ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator)
        }

        // Initially unlocked
        val lockResp = client.get("/api/lock")
        assertEquals(HttpStatusCode.OK, lockResp.status)
        val lockData = json.decodeFromString<LockResponse>(lockResp.bodyAsText())
        assertEquals("unlocked", lockData.state)

        // Clear stale on unlocked succeeds
        val clearResp = client.post("/api/lock/clear-stale")
        assertEquals(HttpStatusCode.OK, clearResp.status)

        // Insert stale lock (dead PID on localhost)
        DriverManager.getConnection("jdbc:sqlite:${tempFile.absolutePath}").use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("INSERT INTO gnclock (Hostname, PID) VALUES ('localhost', 99999999);")
            }
        }

        val staleLockResp = client.get("/api/lock")
        assertEquals(HttpStatusCode.OK, staleLockResp.status)
        val staleLockData = json.decodeFromString<LockResponse>(staleLockResp.bodyAsText())
        assertEquals("stale", staleLockData.state)

        // Clear stale clears it
        val clearStaleResp = client.post("/api/lock/clear-stale")
        assertEquals(HttpStatusCode.OK, clearStaleResp.status)

        val lockAfterClear = client.get("/api/lock")
        val lockAfterClearData = json.decodeFromString<LockResponse>(lockAfterClear.bodyAsText())
        assertEquals("unlocked", lockAfterClearData.state)
    }

    @Test
    fun testReportsRegenerateEndpoint() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(tempFile.absolutePath)
        val writer = LedgerWriter(tempFile.absolutePath)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        var generatedCount = 0
        val reportRegenerator =
            ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ ->
                generatedCount++
            })

        application {
            apiModule(config, reader, writer, reportRegenerator)
        }

        val response = client.post("/api/reports/regenerate")
        assertEquals(HttpStatusCode.OK, response.status)
        val regenResp = json.decodeFromString<RegenerateReportsResponse>(response.bodyAsText())
        assertEquals("completed", regenResp.status)
        assertEquals(1, generatedCount)

        val badSinceResp = client.post("/api/reports/regenerate?since=not-a-date")
        assertEquals(HttpStatusCode.BadRequest, badSinceResp.status)
    }

    @Test
    fun testBackupsCreateEndpoint() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(tempFile.absolutePath)
        val writer = LedgerWriter(tempFile.absolutePath)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator =
            ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator)
        }

        val response = client.post("/api/backups/create")
        assertEquals(HttpStatusCode.OK, response.status)
        val backupResp = json.decodeFromString<CreateBackupResponse>(response.bodyAsText())
        assertTrue(backupResp.path.isNotEmpty())
        assertTrue(backupResp.sizeBytes > 0)
        assertTrue(File(backupResp.path).exists())
    }

    @Test
    fun testAccountsEndpoints() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(tempFile.absolutePath)
        val writer = LedgerWriter(tempFile.absolutePath)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator =
            ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator)
        }

        val response = client.get("/api/accounts")
        assertEquals(HttpStatusCode.OK, response.status)
        val rawAccountsJson = response.bodyAsText()
        // Swift JSONDecoder requires default-valued keys to be present on the wire.
        assertTrue(rawAccountsJson.contains("\"code\":"))
        assertTrue(rawAccountsJson.contains("\"description\":"))
        assertTrue(rawAccountsJson.contains("\"placeholder\":"))
        assertTrue(rawAccountsJson.contains("\"hidden\":"))
        assertTrue(rawAccountsJson.contains("\"commodityScu\":"))
        assertTrue(rawAccountsJson.contains("\"isSelectable\":"))
        val accounts = json.decodeFromString<List<LedgerAccountDto>>(rawAccountsJson)
        assertTrue(accounts.isNotEmpty())

        val checkingAcc = accounts.find { it.guid == checkingAccountGuid }
        assertTrue(checkingAcc != null)

        // Test balance endpoint
        val balResp = client.get("/api/accounts/$checkingAccountGuid/balance?recursive=true")
        assertEquals(HttpStatusCode.OK, balResp.status)
        val balData = json.decodeFromString<AccountBalanceDto>(balResp.bodyAsText())
        assertEquals(checkingAccountGuid, balData.accountGuid)
        assertEquals(0L, balData.balanceCents)

        // Test summary endpoint
        val sumResp = client.get("/api/accounts/$checkingAccountGuid/summary")
        assertEquals(HttpStatusCode.OK, sumResp.status)
        val sumData = json.decodeFromString<AccountSummaryDto>(sumResp.bodyAsText())
        assertEquals(0L, sumData.totalBalance)
        assertEquals(0, sumData.totalTransactions)

        // Test transactions endpoint
        val txsResp = client.get(
            "/api/accounts/$checkingAccountGuid/transactions?limit=10&offset=0",
        )
        assertEquals(HttpStatusCode.OK, txsResp.status)
        val txsData = json.decodeFromString<AccountTransactionsResponse>(txsResp.bodyAsText())
        assertEquals(0, txsData.totalCount)
        assertTrue(txsData.items.isEmpty())
    }

    @Test
    fun testBatchTransactionsAndDeleteFlow() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(tempFile.absolutePath)
        val writer = LedgerWriter(tempFile.absolutePath)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator =
            ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator)
        }

        val txGuid = "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4"
        val split1Guid = "11111111111111111111111111111101"
        val split2Guid = "11111111111111111111111111111102"

        val batchReq = BatchTransactionsRequest(
            transactions = listOf(
                TransactionDraftDto(
                    guid = txGuid,
                    currencyGuid = usdCurrencyGuid,
                    postDate = "2026-02-23 10:00:00",
                    description = "Trader Joe's",
                    splits = listOf(
                        SplitDraftDto(
                            guid = split1Guid,
                            accountGuid = expensesAccountGuid,
                            valueNum = 2550L,
                            valueDenom = 100L,
                        ),
                        SplitDraftDto(
                            guid = split2Guid,
                            accountGuid = checkingAccountGuid,
                            valueNum = -2550L,
                            valueDenom = 100L,
                        ),
                    ),
                ),
            ),
        )

        val batchResp = client.post("/api/transactions/batch") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BatchTransactionsRequest.serializer(), batchReq))
        }

        assertEquals(HttpStatusCode.OK, batchResp.status)
        val batchData = json.decodeFromString<BatchTransactionsResponse>(batchResp.bodyAsText())
        assertEquals(1, batchData.count)
        assertEquals(listOf(txGuid), batchData.txGuids)

        // Verify balance after insert
        val balResp = client.get("/api/accounts/$checkingAccountGuid/balance")
        val balData = json.decodeFromString<AccountBalanceDto>(balResp.bodyAsText())
        assertEquals(-2550L, balData.balanceCents)

        // Verify transactions list
        val txsResp = client.get("/api/accounts/$checkingAccountGuid/transactions")
        val txsData = json.decodeFromString<AccountTransactionsResponse>(txsResp.bodyAsText())
        assertEquals(1, txsData.totalCount)
        assertEquals(1, txsData.items.size)
        assertEquals("Trader Joe's", txsData.items[0].description)

        // Delete transaction
        val delResp = client.delete("/api/transactions/$txGuid")
        assertEquals(HttpStatusCode.OK, delResp.status)
        val delData = json.decodeFromString<DeleteTransactionResponse>(delResp.bodyAsText())
        assertTrue(delData.deleted)

        // Verify balance restored to 0
        val balAfterDel = client.get("/api/accounts/$checkingAccountGuid/balance")
        val balAfterDelData = json.decodeFromString<AccountBalanceDto>(balAfterDel.bodyAsText())
        assertEquals(0L, balAfterDelData.balanceCents)
    }

    @Test
    fun testBatchTransactions_UnbalancedError() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(tempFile.absolutePath)
        val writer = LedgerWriter(tempFile.absolutePath)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator =
            ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator)
        }

        val batchReq = BatchTransactionsRequest(
            transactions = listOf(
                TransactionDraftDto(
                    guid = "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4",
                    currencyGuid = usdCurrencyGuid,
                    postDate = "2026-02-23 10:00:00",
                    description = "Unbalanced Tx",
                    splits = listOf(
                        SplitDraftDto(
                            accountGuid = expensesAccountGuid,
                            valueNum = 2550L,
                        ),
                        SplitDraftDto(
                            accountGuid = checkingAccountGuid,
                            valueNum = -2000L,
                        ),
                    ),
                ),
            ),
        )

        val response = client.post("/api/transactions/batch") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BatchTransactionsRequest.serializer(), batchReq))
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        val error = json.decodeFromString<ErrorResponse>(response.bodyAsText())
        assertEquals("UNBALANCED_TRANSACTION", error.error)
    }

    @Test
    fun testDeleteTransaction_NotFound() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(tempFile.absolutePath)
        val writer = LedgerWriter(tempFile.absolutePath)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator =
            ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator)
        }

        val response = client.delete("/api/transactions/nonexistentguid1234567890123456")
        assertEquals(HttpStatusCode.NotFound, response.status)
        val error = json.decodeFromString<ErrorResponse>(response.bodyAsText())
        assertEquals("NOT_FOUND", error.error)
    }

    @Test
    fun testDuplicatesAndHistoryIndexEndpoints() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(tempFile.absolutePath)
        val writer = LedgerWriter(tempFile.absolutePath)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator =
            ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator)
        }

        val dupPath = "/api/transactions/duplicates?" +
            "cardAccountGuid=$checkingAccountGuid&amountCents=2550&date=20260223"
        val dupResp = client.get(dupPath)
        assertEquals(HttpStatusCode.OK, dupResp.status)
        val dupData = json.decodeFromString<DuplicateCheckResponse>(dupResp.bodyAsText())
        assertEquals(0, dupData.count)

        val histResp = client.get("/api/history/index")
        assertEquals(HttpStatusCode.OK, histResp.status)
        val histData = json.decodeFromString<HistoryIndexResponse>(histResp.bodyAsText())
        assertTrue(histData.merchantMap.isEmpty())
        assertTrue(histData.descriptionItems.isEmpty())
    }

    @Test
    fun testEditTransactionFlow() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(tempFile.absolutePath)
        val writer = LedgerWriter(tempFile.absolutePath)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator =
            ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator)
        }

        val txGuid = "b1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d5"
        val split1Guid = "22222222222222222222222222222201"
        val split2Guid = "22222222222222222222222222222202"

        val batchReq = BatchTransactionsRequest(
            transactions = listOf(
                TransactionDraftDto(
                    guid = txGuid,
                    currencyGuid = usdCurrencyGuid,
                    postDate = "2026-02-23 10:00:00",
                    description = "Original Description",
                    splits = listOf(
                        SplitDraftDto(
                            guid = split1Guid,
                            accountGuid = expensesAccountGuid,
                            valueNum = 2550L,
                            valueDenom = 100L,
                        ),
                        SplitDraftDto(
                            guid = split2Guid,
                            accountGuid = checkingAccountGuid,
                            valueNum = -2550L,
                            valueDenom = 100L,
                        ),
                    ),
                ),
            ),
        )

        client.post("/api/transactions/batch") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BatchTransactionsRequest.serializer(), batchReq))
        }

        val editReq = TransactionDraftDto(
            guid = txGuid,
            currencyGuid = usdCurrencyGuid,
            postDate = "2026-02-24 10:00:00",
            description = "Edited Description",
            splits = listOf(
                SplitDraftDto(
                    guid = split1Guid,
                    accountGuid = expensesAccountGuid,
                    valueNum = 3000L,
                    valueDenom = 100L,
                ),
                SplitDraftDto(
                    guid = split2Guid,
                    accountGuid = checkingAccountGuid,
                    valueNum = -3000L,
                    valueDenom = 100L,
                ),
            ),
        )

        val editResp = client.put("/api/transactions/$txGuid") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(TransactionDraftDto.serializer(), editReq))
        }

        assertEquals(HttpStatusCode.OK, editResp.status)
        val editedDto = json.decodeFromString<TransactionDraftDto>(editResp.bodyAsText())
        assertEquals("Edited Description", editedDto.description)
        assertEquals("2026-02-24 10:00:00", editedDto.postDate)
        assertEquals(3000L, editedDto.splits[0].valueNum)

        // Verify balance after edit
        val balResp = client.get("/api/accounts/$checkingAccountGuid/balance")
        val balData = json.decodeFromString<AccountBalanceDto>(balResp.bodyAsText())
        assertEquals(-3000L, balData.balanceCents)
    }

    @Test
    fun testEditTransaction_NotFound() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(tempFile.absolutePath)
        val writer = LedgerWriter(tempFile.absolutePath)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator =
            ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator)
        }

        val editReq = TransactionDraftDto(
            guid = "nonexistentguid1234567890123456",
            currencyGuid = usdCurrencyGuid,
            postDate = "2026-02-24 10:00:00",
            description = "Edited Description",
            splits = listOf(
                SplitDraftDto(
                    accountGuid = expensesAccountGuid,
                    valueNum = 3000L,
                    valueDenom = 100L,
                ),
                SplitDraftDto(
                    accountGuid = checkingAccountGuid,
                    valueNum = -3000L,
                    valueDenom = 100L,
                ),
            ),
        )

        val editResp = client.put("/api/transactions/nonexistentguid1234567890123456") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(TransactionDraftDto.serializer(), editReq))
        }

        assertEquals(HttpStatusCode.NotFound, editResp.status)
    }

    @Test
    fun testEditTransaction_BadRequest() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(tempFile.absolutePath)
        val writer = LedgerWriter(tempFile.absolutePath)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val reportRegenerator =
            ReportRegenerator(config = config, scope = scope, onGenerate = { _, _, _ -> })

        application {
            apiModule(config, reader, writer, reportRegenerator)
        }

        val txGuid = "c1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d6"
        val batchReq = BatchTransactionsRequest(
            transactions = listOf(
                TransactionDraftDto(
                    guid = txGuid,
                    currencyGuid = usdCurrencyGuid,
                    postDate = "2026-02-23 10:00:00",
                    description = "Original Description",
                    splits = listOf(
                        SplitDraftDto(
                            accountGuid = expensesAccountGuid,
                            valueNum = 2550L,
                            valueDenom = 100L,
                        ),
                        SplitDraftDto(
                            accountGuid = checkingAccountGuid,
                            valueNum = -2550L,
                            valueDenom = 100L,
                        ),
                    ),
                ),
            ),
        )

        client.post("/api/transactions/batch") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BatchTransactionsRequest.serializer(), batchReq))
        }

        val editReq = TransactionDraftDto(
            guid = txGuid,
            currencyGuid = usdCurrencyGuid,
            postDate = "2026-02-24 10:00:00",
            description = "Edited Description",
            splits = listOf(
                SplitDraftDto(
                    accountGuid = expensesAccountGuid,
                    // Unbalanced!
                    valueNum = 3000L,
                    valueDenom = 100L,
                ),
                SplitDraftDto(
                    accountGuid = checkingAccountGuid,
                    // Unbalanced!
                    valueNum = -2550L,
                    valueDenom = 100L,
                ),
            ),
        )

        val editResp = client.put("/api/transactions/$txGuid") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(TransactionDraftDto.serializer(), editReq))
        }

        assertEquals(HttpStatusCode.BadRequest, editResp.status)
        val error = json.decodeFromString<ErrorResponse>(editResp.bodyAsText())
        assertEquals("UNBALANCED_TRANSACTION", error.error)
    }
}
