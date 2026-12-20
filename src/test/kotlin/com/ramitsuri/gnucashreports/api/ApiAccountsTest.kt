@file:Suppress("ktlint:standard:max-line-length")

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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json

class ApiAccountsTest {

    private lateinit var tempFile: File
    private val usdCurrencyGuid = "11111111111111111111111111111111"
    private val rootAccountGuid = "22222222222222222222222222222222"
    private val assetsAccountGuid = "33333333333333333333333333333333"

    private val json = Json {
        prettyPrint = true
        isLenient = true
        ignoreUnknownKeys = true
    }

    @BeforeTest
    fun setUp() {
        tempFile = File.createTempFile("test_api_accounts_", ".gnucash")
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
            CREATE TABLE slots (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                obj_guid TEXT NOT NULL,
                name TEXT NOT NULL,
                slot_type INTEGER DEFAULT 1,
                int64_val INTEGER,
                string_val TEXT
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
    fun testCreateAccount_ValidTypes() = testApplication {
        val config = createConfig()
        var regenCalled = false
        val reportRegenerator =
            ReportRegenerator(
                config = config,
                scope = CoroutineScope(Dispatchers.Default),
            ) { _, _, _ ->
                regenCalled = true
            }

        application {
            apiModule(
                config,
                LedgerReader(tempFile.absolutePath),
                LedgerWriter(tempFile.absolutePath),
                reportRegenerator,
            )
        }

        val allowedTypes =
            listOf("ASSET", "BANK", "CASH", "CREDIT", "LIABILITY", "PAYABLE", "RECEIVABLE", "INCOME", "EXPENSE", "EQUITY")
        for (type in allowedTypes) {
            val req = CreateAccountRequest(
                name = "Test $type",
                accountType = type,
                parentGuid = assetsAccountGuid,
            )
            val resp = client.post("/api/accounts") {
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(CreateAccountRequest.serializer(), req))
            }
            assertEquals(HttpStatusCode.Created, resp.status)
            val acc = json.decodeFromString<LedgerAccountDto>(resp.bodyAsText())
            assertEquals("Test $type", acc.name)
            assertEquals(type, acc.accountType) // raw preserved
            assertEquals(assetsAccountGuid, acc.parentGuid)
        }
    }

    @Test
    fun testCreateAccount_InvalidAndDuplicates() = testApplication {
        val config = createConfig()
        application {
            apiModule(
                config,
                LedgerReader(tempFile.absolutePath),
                LedgerWriter(tempFile.absolutePath),
                ReportRegenerator(config = config, scope = CoroutineScope(Dispatchers.Default)),
            )
        }

        // Invalid type
        val req1 =
            CreateAccountRequest(
                name = "Bad Type",
                accountType = "ROOT",
                parentGuid = rootAccountGuid,
            )
        val resp1 = client.post("/api/accounts") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateAccountRequest.serializer(), req1))
        }
        assertEquals(HttpStatusCode.BadRequest, resp1.status)

        // Missing parent
        val req2 =
            CreateAccountRequest(
                name = "No parent",
                accountType = "BANK",
                parentGuid = "invalidguid",
            )
        val resp2 = client.post("/api/accounts") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateAccountRequest.serializer(), req2))
        }
        assertEquals(HttpStatusCode.BadRequest, resp2.status)

        // Invalid name
        val req3 =
            CreateAccountRequest(
                name = "Has:Colon",
                accountType = "BANK",
                parentGuid = assetsAccountGuid,
            )
        val resp3 = client.post("/api/accounts") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateAccountRequest.serializer(), req3))
        }
        assertEquals(HttpStatusCode.BadRequest, resp3.status)

        // Duplicate name
        val req4 =
            CreateAccountRequest(
                name = "Assets",
                accountType = "BANK",
                parentGuid = rootAccountGuid,
            ) // Assets already under ROOT
        val resp4 = client.post("/api/accounts") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateAccountRequest.serializer(), req4))
        }
        assertEquals(HttpStatusCode.Conflict, resp4.status)
    }

    @Test
    fun testUpdateAccount_CyclesAndReparenting() = testApplication {
        val config = createConfig()
        val writer = LedgerWriter(tempFile.absolutePath)
        val reader = LedgerReader(tempFile.absolutePath)
        application {
            apiModule(
                config,
                reader,
                writer,
                ReportRegenerator(config = config, scope = CoroutineScope(Dispatchers.Default)),
            )
        }

        val a = writer.createAccount(
            CreateAccountRequest(name = "A", accountType = "BANK", parentGuid = rootAccountGuid),
        )
        val b = writer.createAccount(
            CreateAccountRequest(name = "B", accountType = "BANK", parentGuid = a.guid),
        )
        val c = writer.createAccount(
            CreateAccountRequest(name = "C", accountType = "BANK", parentGuid = b.guid),
        )

        // Update self-parenting
        val req1 =
            UpdateAccountRequest(
                name = "A",
                parentGuid = a.guid,
                placeholder = false,
                hidden = false,
            )
        val resp1 = client.put("/api/accounts/${a.guid}") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateAccountRequest.serializer(), req1))
        }
        assertEquals(HttpStatusCode.BadRequest, resp1.status)
        assertTrue(resp1.bodyAsText().contains("CYCLE_DETECTED"))

        // Update direct cycle A -> B -> A
        val req2 =
            UpdateAccountRequest(
                name = "A",
                parentGuid = b.guid,
                placeholder = false,
                hidden = false,
            )
        val resp2 = client.put("/api/accounts/${a.guid}") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateAccountRequest.serializer(), req2))
        }
        assertEquals(HttpStatusCode.BadRequest, resp2.status)
        assertTrue(resp2.bodyAsText().contains("CYCLE_DETECTED"))

        // Update deep cycle A -> C -> A
        val req3 =
            UpdateAccountRequest(
                name = "A",
                parentGuid = c.guid,
                placeholder = false,
                hidden = false,
            )
        val resp3 = client.put("/api/accounts/${a.guid}") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateAccountRequest.serializer(), req3))
        }
        assertEquals(HttpStatusCode.BadRequest, resp3.status)
        assertTrue(resp3.bodyAsText().contains("CYCLE_DETECTED"))

        // ROOT edit should fail
        val rootReq =
            UpdateAccountRequest(
                name = "Root Account",
                parentGuid = a.guid,
                placeholder = false,
                hidden = false,
            )
        val rootResp = client.put("/api/accounts/$rootAccountGuid") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateAccountRequest.serializer(), rootReq))
        }
        assertEquals(HttpStatusCode.BadRequest, rootResp.status)
    }

    @Test
    fun testUpdateAccount_SlotsSync() = testApplication {
        val config = createConfig()
        val writer = LedgerWriter(tempFile.absolutePath)
        val reader = LedgerReader(tempFile.absolutePath)
        application {
            apiModule(
                config,
                reader,
                writer,
                ReportRegenerator(config = config, scope = CoroutineScope(Dispatchers.Default)),
            )
        }

        val acc = writer.createAccount(
            CreateAccountRequest(
                name = "ToHide",
                accountType = "BANK",
                parentGuid = rootAccountGuid,
            ),
        )

        // Manually insert existing slots that will be updated
        DriverManager.getConnection("jdbc:sqlite:${tempFile.absolutePath}").use { conn ->
            conn.createStatement().execute(
                "INSERT INTO slots (obj_guid, name, int64_val, string_val) VALUES ('${acc.guid}', 'hidden', 0, 'false')",
            )
            conn.createStatement().execute(
                "INSERT INTO slots (obj_guid, name, int64_val, string_val) VALUES ('${acc.guid}', 'placeholder', 0, 'false')",
            )
        }

        // Set hidden/placeholder
        val req =
            UpdateAccountRequest(
                name = "ToHide",
                parentGuid = rootAccountGuid,
                hidden = true,
                placeholder = true,
            )
        val resp = client.put("/api/accounts/${acc.guid}") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateAccountRequest.serializer(), req))
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val dto = json.decodeFromString<LedgerAccountDto>(resp.bodyAsText())
        assertTrue(dto.hidden)
        assertTrue(dto.placeholder)

        // Assert slots in db were updated
        DriverManager.getConnection("jdbc:sqlite:${tempFile.absolutePath}").use { conn ->
            conn.prepareStatement(
                "SELECT count(*) FROM slots WHERE obj_guid = ? AND name IN ('hidden', 'placeholder') AND int64_val = 1",
            ).use { stmt ->
                stmt.setString(1, acc.guid)
                val rs = stmt.executeQuery()
                rs.next()
                assertEquals(2, rs.getInt(1))
            }
        }

        // Set them to false
        val req2 =
            UpdateAccountRequest(
                name = "ToHide",
                parentGuid = rootAccountGuid,
                hidden = false,
                placeholder = false,
            )
        val resp2 = client.put("/api/accounts/${acc.guid}") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(UpdateAccountRequest.serializer(), req2))
        }
        assertEquals(HttpStatusCode.OK, resp2.status)
        val dto2 = json.decodeFromString<LedgerAccountDto>(resp2.bodyAsText())
        assertFalse(dto2.hidden)
        assertFalse(dto2.placeholder)

        // Assert slots in db deleted
        DriverManager.getConnection("jdbc:sqlite:${tempFile.absolutePath}").use { conn ->
            conn.prepareStatement(
                "SELECT count(*) FROM slots WHERE obj_guid = ? AND name IN ('hidden', 'placeholder')",
            ).use { stmt ->
                stmt.setString(1, acc.guid)
                val rs = stmt.executeQuery()
                rs.next()
                assertEquals(0, rs.getInt(1))
            }
        }
        // Create a fresh account with NO pre-existing slot rows
        val freshAcc = writer.createAccount(
            CreateAccountRequest(
                name = "FreshNoSlots",
                accountType = "bank",
                parentGuid = rootAccountGuid,
            ),
        )
        assertEquals("BANK", freshAcc.accountType)
        val freshResp = client.put("/api/accounts/${freshAcc.guid}") {
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    UpdateAccountRequest.serializer(),
                    UpdateAccountRequest(
                        name = "FreshNoSlots",
                        parentGuid = rootAccountGuid,
                        hidden = true,
                        placeholder = true,
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, freshResp.status)
        DriverManager.getConnection("jdbc:sqlite:${tempFile.absolutePath}").use { conn ->
            conn.prepareStatement(
                "SELECT count(*) FROM slots WHERE obj_guid = ? AND name IN ('hidden', 'placeholder') AND int64_val = 1",
            ).use { stmt ->
                stmt.setString(1, freshAcc.guid)
                val rs = stmt.executeQuery()
                rs.next()
                assertEquals(2, rs.getInt(1))
            }
        }
    }

    @Test
    fun testDeleteAccount() = testApplication {
        val config = createConfig()
        val writer = LedgerWriter(tempFile.absolutePath)
        val reader = LedgerReader(tempFile.absolutePath)
        application {
            apiModule(
                config,
                reader,
                writer,
                ReportRegenerator(config = config, scope = CoroutineScope(Dispatchers.Default)),
            )
        }

        // Create empty leaf
        val leaf = writer.createAccount(
            CreateAccountRequest(name = "Leaf", accountType = "BANK", parentGuid = rootAccountGuid),
        )

        // Delete empty leaf
        val delResp = client.delete("/api/accounts/${leaf.guid}")
        assertEquals(HttpStatusCode.OK, delResp.status)

        // Try deleting root
        val rootDelResp = client.delete("/api/accounts/$rootAccountGuid")
        assertEquals(HttpStatusCode.BadRequest, rootDelResp.status)

        // Try deleting parent with children
        val p = writer.createAccount(
            CreateAccountRequest(
                name = "Parent",
                accountType = "BANK",
                parentGuid = rootAccountGuid,
            ),
        )
        writer.createAccount(
            CreateAccountRequest(name = "Child", accountType = "BANK", parentGuid = p.guid),
        )
        val pDelResp = client.delete("/api/accounts/${p.guid}")
        assertEquals(HttpStatusCode.Conflict, pDelResp.status)
        assertTrue(pDelResp.bodyAsText().contains("ACCOUNT_NOT_EMPTY"))

        // Try deleting account with splits
        val s = writer.createAccount(
            CreateAccountRequest(
                name = "SplitAcc",
                accountType = "BANK",
                parentGuid = rootAccountGuid,
            ),
        )
        DriverManager.getConnection("jdbc:sqlite:${tempFile.absolutePath}").use { conn ->
            conn.createStatement().execute(
                "INSERT INTO splits (guid, tx_guid, account_guid, value_num, quantity_num) VALUES ('123', '456', '${s.guid}', 100, 100)",
            )
        }
        val sDelResp = client.delete("/api/accounts/${s.guid}")
        assertEquals(HttpStatusCode.Conflict, sDelResp.status)
        assertTrue(sDelResp.bodyAsText().contains("ACCOUNT_NOT_EMPTY"))
    }
}
