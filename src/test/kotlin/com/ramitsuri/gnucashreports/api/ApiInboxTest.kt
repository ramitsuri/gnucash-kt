@file:Suppress("ktlint:standard:max-line-length")

package com.ramitsuri.gnucashreports.api

import com.ramitsuri.gnucashreports.intake.AccountKind
import com.ramitsuri.gnucashreports.intake.AccountMatcherConfig
import com.ramitsuri.gnucashreports.intake.CandidateStatus
import com.ramitsuri.gnucashreports.intake.DismissReason
import com.ramitsuri.gnucashreports.intake.EmailIntakeConfig
import com.ramitsuri.gnucashreports.intake.EmailIntakeService
import com.ramitsuri.gnucashreports.intake.FirestoreEmailDocument
import com.ramitsuri.gnucashreports.intake.FirestoreRelayClient
import com.ramitsuri.gnucashreports.intake.ParseConfidence
import com.ramitsuri.gnucashreports.intake.ParsedCandidateResult
import com.ramitsuri.gnucashreports.intake.RawEmail
import com.ramitsuri.gnucashreports.intake.StagingInboxStore
import com.ramitsuri.gnucashreports.intake.StoredCandidate
import com.ramitsuri.gnucashreports.intake.TransactionKind
import com.ramitsuri.gnucashreports.ledger.LedgerReader
import com.ramitsuri.gnucashreports.ledger.LedgerWriter
import com.ramitsuri.gnucashreports.ledger.SplitDraft
import com.ramitsuri.gnucashreports.ledger.TransactionDraft
import com.ramitsuri.gnucashreports.model.report.Config
import com.ramitsuri.gnucashreports.reports.ReportRegenerator
import io.ktor.client.request.get
import io.ktor.client.request.post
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json

class ApiInboxTest {

    private lateinit var tempDbFile: File
    private lateinit var tempInboxFile: File

    private val usdCurrencyGuid = "11111111111111111111111111111111"
    private val rootAccountGuid = "22222222222222222222222222222222"
    private val assetsAccountGuid = "33333333333333333333333333333333"
    private val checkingAccountGuid = "44444444444444444444444444444444"
    private val cardAccountGuid = "55555555555555555555555555555555"
    private val expensesAccountGuid = "66666666666666666666666666666666"

    private val json = Json {
        prettyPrint = true
        isLenient = true
        ignoreUnknownKeys = true
    }

    class FakeRelayClient(
        val emailsToFetch: MutableList<FirestoreEmailDocument> = mutableListOf(),
    ) : FirestoreRelayClient {
        val deletedDocs = mutableListOf<String>()

        override suspend fun listIncomingEmails(): List<FirestoreEmailDocument> {
            return emailsToFetch.toList()
        }

        override suspend fun deleteDocument(documentName: String) {
            deletedDocs.add(documentName)
            emailsToFetch.removeIf { it.documentName == documentName }
        }
    }

    @BeforeTest
    fun setUp() {
        tempDbFile = File.createTempFile("test_api_inbox_", ".gnucash")
        setupDatabaseSchema(tempDbFile)

        tempInboxFile = File.createTempFile("test_staging_inbox_", ".sqlite")
        tempInboxFile.delete() // Let StagingInboxStore initialize it
    }

    @AfterTest
    fun tearDown() {
        if (tempDbFile.exists()) tempDbFile.delete()
        tempDbFile.parentFile?.listFiles { _, name -> name.startsWith(tempDbFile.name) }?.forEach {
            it.delete()
        }

        if (tempInboxFile.exists()) tempInboxFile.delete()
        tempInboxFile.parentFile?.listFiles { _, name ->
            name.startsWith(
                tempInboxFile.name,
            )
        }?.forEach {
            it.delete()
        }
    }

    private fun createConfig(): Config {
        return Config(
            file = tempDbFile.absolutePath,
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

    private fun setupDatabaseSchema(file: File) {
        val url = "jdbc:sqlite:${file.absolutePath}"
        DriverManager.getConnection(url).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute(
                    """
                    CREATE TABLE commodities (
                        guid TEXT PRIMARY KEY,
                        namespace TEXT NOT NULL,
                        mnemonic TEXT NOT NULL,
                        fullname TEXT,
                        cusip TEXT,
                        fraction INTEGER NOT NULL,
                        quote_flag INTEGER NOT NULL,
                        quote_source TEXT,
                        quote_tz TEXT
                    );
                    """.trimIndent(),
                )
                stmt.execute(
                    """
                    CREATE TABLE accounts (
                        guid TEXT PRIMARY KEY,
                        name TEXT NOT NULL,
                        account_type TEXT NOT NULL,
                        commodity_guid TEXT,
                        commodity_scu INTEGER NOT NULL,
                        non_std_scu INTEGER NOT NULL,
                        parent_guid TEXT,
                        code TEXT,
                        description TEXT,
                        hidden INTEGER,
                        placeholder INTEGER
                    );
                    """.trimIndent(),
                )
                stmt.execute(
                    """
                    CREATE TABLE transactions (
                        guid TEXT PRIMARY KEY,
                        currency_guid TEXT NOT NULL,
                        num TEXT NOT NULL,
                        post_date TEXT NOT NULL,
                        enter_date TEXT NOT NULL,
                        description TEXT
                    );
                    """.trimIndent(),
                )
                stmt.execute(
                    """
                    CREATE TABLE splits (
                        guid TEXT PRIMARY KEY,
                        tx_guid TEXT NOT NULL,
                        account_guid TEXT NOT NULL,
                        memo TEXT NOT NULL,
                        action TEXT NOT NULL,
                        reconcile_state TEXT NOT NULL,
                        reconcile_date TEXT,
                        value_num INTEGER NOT NULL,
                        value_denom INTEGER NOT NULL,
                        quantity_num INTEGER NOT NULL,
                        quantity_denom INTEGER NOT NULL,
                        lot_guid TEXT
                    );
                    """.trimIndent(),
                )

                stmt.execute(
                    "INSERT INTO commodities VALUES ('$usdCurrencyGuid', 'CURRENCY', 'USD', 'US Dollar', '', 100, 1, 'currency', '');",
                )
                stmt.execute(
                    "INSERT INTO accounts VALUES ('$rootAccountGuid', 'Root Account', 'ROOT', '$usdCurrencyGuid', 100, 0, NULL, '', '', 0, 0);",
                )
                stmt.execute(
                    "INSERT INTO accounts VALUES ('$assetsAccountGuid', 'Assets', 'ASSET', '$usdCurrencyGuid', 100, 0, '$rootAccountGuid', '', '', 0, 1);",
                )
                stmt.execute(
                    "INSERT INTO accounts VALUES ('$checkingAccountGuid', 'Checking Account', 'BANK', '$usdCurrencyGuid', 100, 0, '$assetsAccountGuid', '', '', 0, 0);",
                )
                stmt.execute(
                    "INSERT INTO accounts VALUES ('$cardAccountGuid', 'Credit Card', 'CREDIT', '$usdCurrencyGuid', 100, 0, '$rootAccountGuid', '', '', 0, 0);",
                )
                stmt.execute(
                    "INSERT INTO accounts VALUES ('$expensesAccountGuid', 'Expenses', 'EXPENSE', '$usdCurrencyGuid', 100, 0, '$rootAccountGuid', '', '', 0, 0);",
                )
            }
        }
    }

    private fun createSampleCandidate(
        store: StagingInboxStore,
        messageId: String = "msg-100",
        subject: String = "Transaction Alert",
        amountCents: Long? = 2550L,
        postDate: String? = "20261220",
        status: CandidateStatus = CandidateStatus.PENDING,
        txKind: TransactionKind? = TransactionKind.CHARGE,
        matchedAccountGuid: String? = cardAccountGuid,
    ): StoredCandidate {
        val email = RawEmail(
            gmailAccount = "test@example.com",
            gmailMessageId = messageId,
            gmailThreadId = "thread-100",
            relayDocId = "doc-$messageId",
            sender = "alerts@bank.com",
            recipient = "test@example.com",
            subject = subject,
            receivedAt = "2026-12-20T12:00:00Z",
            rawPlainBody = "You spent $25.50 at Coffee Shop",
            rawHtmlBody = "<p>You spent $25.50 at Coffee Shop</p>",
            bodyTruncated = false,
        )
        val insertRes = store.insertRawIfAbsent(email, initialStatus = status)
        val id = when (insertRes) {
            is com.ramitsuri.gnucashreports.intake.InsertResult.Inserted -> insertRes.id
            is com.ramitsuri.gnucashreports.intake.InsertResult.DuplicateSkipped -> insertRes.existingId
        }

        store.updateParsedFields(
            id,
            ParsedCandidateResult(
                status = status,
                parseConfidence = ParseConfidence.HIGH,
                parserId = "generic_v1",
                parseError = null,
                txKind = txKind,
                matchedAccountGuid = matchedAccountGuid,
                matchedAccountMatcherId = "matcher-1",
                amountCents = amountCents,
                postDate = postDate,
                rawMerchant = "Coffee Shop",
                suggestedDescription = "Coffee Shop",
                suggestedSourceAccountGuid = matchedAccountGuid,
                suggestedDestinationAccountGuid = expensesAccountGuid,
            ),
        )
        return store.getById(id)!!
    }

    @Test
    fun testInboxSummaryDisabledWhenUnconfigured() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(config.file)
        val writer = LedgerWriter(config.file)
        val regenerator = ReportRegenerator(config, CoroutineScope(Dispatchers.Default))

        application {
            apiModule(
                config = config,
                reader = reader,
                writer = writer,
                reportRegenerator = regenerator,
                intakeService = null,
                intakeStore = null,
                intakeConfig = EmailIntakeConfig(enabled = false),
            )
        }

        val summaryRes = client.get("/api/inbox/summary")
        assertEquals(HttpStatusCode.OK, summaryRes.status)
        val summary = json.decodeFromString<InboxSummaryResponse>(summaryRes.bodyAsText())
        assertEquals(false, summary.enabled)
        assertEquals(0, summary.unreviewedCount)

        val syncRes = client.post("/api/inbox/sync")
        assertEquals(HttpStatusCode.Conflict, syncRes.status)
        val error = json.decodeFromString<ErrorResponse>(syncRes.bodyAsText())
        assertEquals("INTAKE_DISABLED", error.error)
    }

    @Test
    fun testInboxSummaryCountsAndFilters() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(config.file)
        val writer = LedgerWriter(config.file)
        val regenerator = ReportRegenerator(config, CoroutineScope(Dispatchers.Default))
        val store = StagingInboxStore(tempInboxFile.absolutePath)
        val intakeConfig = EmailIntakeConfig(
            enabled = true,
            inboxDbPath = tempInboxFile.absolutePath,
            fuzzyDuplicateWindowDays = 3,
            accountMatchers = listOf(
                AccountMatcherConfig(
                    "m-card",
                    cardAccountGuid,
                    "Credit Card",
                    AccountKind.CREDIT_CARD,
                ),
                AccountMatcherConfig(
                    "m-chk",
                    checkingAccountGuid,
                    "Checking Account",
                    AccountKind.CHECKING,
                ),
            ),
        )

        createSampleCandidate(store, messageId = "m1", status = CandidateStatus.PENDING)
        createSampleCandidate(store, messageId = "m2", status = CandidateStatus.NEEDS_ATTENTION)
        val approvedCand =
            createSampleCandidate(store, messageId = "m3", status = CandidateStatus.PENDING)
        store.beginApproving(approvedCand.id, "tx-app-100")
        store.markApproved(approvedCand.id, "tx-app-100")
        val dismissedCand =
            createSampleCandidate(store, messageId = "m4", status = CandidateStatus.PENDING)
        store.markDismissed(dismissedCand.id, DismissReason.MANUAL)

        val fakeRelay = FakeRelayClient()
        val intakeService = EmailIntakeService(
            config = intakeConfig,
            store = store,
            relayClient = fakeRelay,
        )

        application {
            apiModule(
                config = config,
                reader = reader,
                writer = writer,
                reportRegenerator = regenerator,
                intakeService = intakeService,
                intakeStore = store,
                intakeConfig = intakeConfig,
            )
        }

        val summaryRes = client.get("/api/inbox/summary")
        assertEquals(HttpStatusCode.OK, summaryRes.status)
        val summary = json.decodeFromString<InboxSummaryResponse>(summaryRes.bodyAsText())
        assertEquals(true, summary.enabled)
        assertEquals(1, summary.pendingCount)
        assertEquals(1, summary.needsAttentionCount)
        assertEquals(2, summary.unreviewedCount)
        assertEquals(1, summary.approvedCount)
        assertEquals(1, summary.dismissedCount)

        val unreviewedRes = client.get("/api/inbox?status=unreviewed")
        assertEquals(HttpStatusCode.OK, unreviewedRes.status)
        val unreviewedList = json.decodeFromString<InboxCandidatesResponse>(
            unreviewedRes.bodyAsText(),
        )
        assertEquals(2, unreviewedList.totalCount)
        assertEquals(2, unreviewedList.items.size)

        val pendingRes = client.get("/api/inbox?status=pending")
        assertEquals(HttpStatusCode.OK, pendingRes.status)
        val pendingList = json.decodeFromString<InboxCandidatesResponse>(pendingRes.bodyAsText())
        assertEquals(1, pendingList.totalCount)

        val approvedRes = client.get("/api/inbox?status=approved")
        assertEquals(HttpStatusCode.OK, approvedRes.status)
        val approvedList = json.decodeFromString<InboxCandidatesResponse>(approvedRes.bodyAsText())
        assertEquals(1, approvedList.totalCount)
    }

    @Test
    fun testGetCandidateDetailAndNotFound() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(config.file)
        val writer = LedgerWriter(config.file)
        val regenerator = ReportRegenerator(config, CoroutineScope(Dispatchers.Default))
        val store = StagingInboxStore(tempInboxFile.absolutePath)
        val intakeConfig = EmailIntakeConfig(enabled = true)

        val cand = createSampleCandidate(store, messageId = "msg-detail-1")

        application {
            apiModule(
                config = config,
                reader = reader,
                writer = writer,
                reportRegenerator = regenerator,
                intakeService = null,
                intakeStore = store,
                intakeConfig = intakeConfig,
            )
        }

        val detailRes = client.get("/api/inbox/${cand.id}")
        assertEquals(HttpStatusCode.OK, detailRes.status)
        val detail = json.decodeFromString<CandidateDetailDto>(detailRes.bodyAsText())
        assertEquals(cand.id, detail.id)
        assertEquals("msg-detail-1", detail.gmailMessageId)
        assertTrue(detail.rawPlainBody.contains("Coffee Shop"))

        val missingRes = client.get("/api/inbox/99999")
        assertEquals(HttpStatusCode.NotFound, missingRes.status)
    }

    @Test
    fun testFuzzyDuplicateAndTransferPairDetection() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(config.file)
        val writer = LedgerWriter(config.file)
        val regenerator = ReportRegenerator(config, CoroutineScope(Dispatchers.Default))
        val store = StagingInboxStore(tempInboxFile.absolutePath)
        val intakeConfig = EmailIntakeConfig(
            enabled = true,
            fuzzyDuplicateWindowDays = 3,
            accountMatchers = listOf(
                AccountMatcherConfig(
                    "m-card",
                    cardAccountGuid,
                    "Credit Card",
                    AccountKind.CREDIT_CARD,
                ),
                AccountMatcherConfig(
                    "m-chk",
                    checkingAccountGuid,
                    "Checking Account",
                    AccountKind.CHECKING,
                ),
            ),
        )

        val ledgerTxGuid = "77777777777777777777777777777777"
        writer.commitTransaction(
            TransactionDraft(
                guid = ledgerTxGuid,
                currencyGuid = usdCurrencyGuid,
                num = "",
                postDate = "2026-12-20 00:00:00",
                enterDate = "2026-12-20 00:00:00",
                description = "Ledger Coffee Shop",
                splits = listOf(
                    SplitDraft(
                        guid = "77777777777777777777777777777771",
                        accountGuid = cardAccountGuid,
                        valueNum = 2550L,
                    ),
                    SplitDraft(
                        guid = "77777777777777777777777777777772",
                        accountGuid = expensesAccountGuid,
                        valueNum = -2550L,
                    ),
                ),
            ),
            reader,
        )

        val cand1 = createSampleCandidate(
            store,
            messageId = "m-chk-out",
            subject = "Withdrawal",
            amountCents = 10000L,
            postDate = "20261220",
            status = CandidateStatus.PENDING,
            txKind = TransactionKind.WITHDRAWAL,
            matchedAccountGuid = checkingAccountGuid,
        )

        val cand2 = createSampleCandidate(
            store,
            messageId = "m-cc-in",
            subject = "Payment Received",
            amountCents = 10000L,
            postDate = "20261220",
            status = CandidateStatus.PENDING,
            txKind = TransactionKind.TRANSFER,
            matchedAccountGuid = cardAccountGuid,
        )

        val cand3 = createSampleCandidate(
            store,
            messageId = "m-coffee",
            subject = "Coffee Shop",
            amountCents = 2550L,
            postDate = "20261220",
            status = CandidateStatus.PENDING,
            txKind = TransactionKind.CHARGE,
            matchedAccountGuid = cardAccountGuid,
        )

        application {
            apiModule(
                config = config,
                reader = reader,
                writer = writer,
                reportRegenerator = regenerator,
                intakeService = null,
                intakeStore = store,
                intakeConfig = intakeConfig,
            )
        }

        val detailRes3 = client.get("/api/inbox/${cand3.id}")
        assertEquals(HttpStatusCode.OK, detailRes3.status)
        val detail3 = json.decodeFromString<CandidateDetailDto>(detailRes3.bodyAsText())
        assertEquals(1, detail3.duplicateMatches.size)
        assertEquals(ledgerTxGuid, detail3.duplicateMatches[0].txGuid)
        assertEquals("exact_account", detail3.duplicateMatches[0].matchKind)

        val detailRes1 = client.get("/api/inbox/${cand1.id}")
        assertEquals(HttpStatusCode.OK, detailRes1.status)
        val detail1 = json.decodeFromString<CandidateDetailDto>(detailRes1.bodyAsText())
        val related1 = detail1.relatedCandidates.find { it.candidateId == cand2.id }
        assertNotNull(related1)
        assertEquals("possible_transfer_pair", related1.relation)
    }

    @Test
    fun testApproveCandidateProtocolAndDismissCounterpart() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(config.file)
        val writer = LedgerWriter(config.file)
        val regenerator = ReportRegenerator(config, CoroutineScope(Dispatchers.Default))
        val store = StagingInboxStore(tempInboxFile.absolutePath)
        val intakeConfig = EmailIntakeConfig(enabled = true)

        val cand1 = createSampleCandidate(store, messageId = "m-app-1", amountCents = 5000L)
        val cand2 = createSampleCandidate(store, messageId = "m-app-2", amountCents = 5000L)

        application {
            apiModule(
                config = config,
                reader = reader,
                writer = writer,
                reportRegenerator = regenerator,
                intakeService = null,
                intakeStore = store,
                intakeConfig = intakeConfig,
            )
        }

        val draft = TransactionDraftDto(
            postDate = "2026-12-20 00:00:00",
            description = "Approved Coffee Purchase",
            splits = listOf(
                SplitDraftDto(accountGuid = cardAccountGuid, valueNum = 5000L),
                SplitDraftDto(accountGuid = expensesAccountGuid, valueNum = -5000L),
            ),
        )

        val req = InboxApproveRequest(
            transaction = draft,
            dismissCandidateIds = listOf(cand2.id, 999999L),
        )

        val approveRes = client.post("/api/inbox/${cand1.id}/approve") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(InboxApproveRequest.serializer(), req))
        }

        assertEquals(HttpStatusCode.OK, approveRes.status)
        val approveBody = json.decodeFromString<InboxApproveResponse>(approveRes.bodyAsText())
        assertEquals("approved", approveBody.candidate.status)
        assertNotNull(approveBody.ledgerTxGuid)
        assertEquals(listOf(cand2.id), approveBody.dismissedCandidateIds)

        val updatedCand2 = store.getById(cand2.id)!!
        assertEquals(CandidateStatus.DISMISSED, updatedCand2.status)
        assertEquals(DismissReason.TRANSFER_COUNTERPART, updatedCand2.dismissReason)

        assertTrue(reader.transactionExists(approveBody.ledgerTxGuid))

        val doubleApproveRes = client.post("/api/inbox/${cand1.id}/approve") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(InboxApproveRequest.serializer(), req))
        }
        assertEquals(HttpStatusCode.Conflict, doubleApproveRes.status)
        val err = json.decodeFromString<ErrorResponse>(doubleApproveRes.bodyAsText())
        assertEquals("INVALID_CANDIDATE_STATE", err.error)
    }

    @Test
    fun testApproveUnbalancedTransactionRevertsCandidateStatus() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(config.file)
        val writer = LedgerWriter(config.file)
        val regenerator = ReportRegenerator(config, CoroutineScope(Dispatchers.Default))
        val store = StagingInboxStore(tempInboxFile.absolutePath)
        val intakeConfig = EmailIntakeConfig(enabled = true)

        val cand =
            createSampleCandidate(
                store,
                messageId = "m-unbalanced",
                status = CandidateStatus.PENDING,
            )

        application {
            apiModule(
                config = config,
                reader = reader,
                writer = writer,
                reportRegenerator = regenerator,
                intakeService = null,
                intakeStore = store,
                intakeConfig = intakeConfig,
            )
        }

        val unbalancedDraft = TransactionDraftDto(
            postDate = "2026-12-20 00:00:00",
            description = "Unbalanced Transaction",
            splits = listOf(
                SplitDraftDto(accountGuid = cardAccountGuid, valueNum = 5000L),
                SplitDraftDto(accountGuid = expensesAccountGuid, valueNum = -4000L),
            ),
        )

        val req = InboxApproveRequest(transaction = unbalancedDraft)

        val approveRes = client.post("/api/inbox/${cand.id}/approve") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(InboxApproveRequest.serializer(), req))
        }

        assertEquals(HttpStatusCode.BadRequest, approveRes.status)
        val err = json.decodeFromString<ErrorResponse>(approveRes.bodyAsText())
        assertEquals("UNBALANCED_TRANSACTION", err.error)

        val revertedCand = store.getById(cand.id)!!
        assertEquals(CandidateStatus.PENDING, revertedCand.status)
        assertEquals(null, revertedCand.pendingLedgerTxGuid)
    }

    @Test
    fun testDismissAndReparseEndpoints() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(config.file)
        val writer = LedgerWriter(config.file)
        val regenerator = ReportRegenerator(config, CoroutineScope(Dispatchers.Default))
        val store = StagingInboxStore(tempInboxFile.absolutePath)
        val intakeConfig = EmailIntakeConfig(enabled = true)

        val cand =
            createSampleCandidate(store, messageId = "m-dismiss", status = CandidateStatus.PENDING)

        application {
            apiModule(
                config = config,
                reader = reader,
                writer = writer,
                reportRegenerator = regenerator,
                intakeService = null,
                intakeStore = store,
                intakeConfig = intakeConfig,
            )
        }

        val dismissReq = InboxDismissRequest(reason = "duplicate")
        val dismissRes = client.post("/api/inbox/${cand.id}/dismiss") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(InboxDismissRequest.serializer(), dismissReq))
        }
        assertEquals(HttpStatusCode.OK, dismissRes.status)
        val dismissedDto = json.decodeFromString<CandidateDetailDto>(dismissRes.bodyAsText())
        assertEquals("dismissed", dismissedDto.status)
        assertEquals("duplicate", dismissedDto.dismissReason)

        val reDismissRes = client.post("/api/inbox/${cand.id}/dismiss") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(InboxDismissRequest.serializer(), dismissReq))
        }
        assertEquals(HttpStatusCode.Conflict, reDismissRes.status)

        val reparseRes = client.post("/api/inbox/${cand.id}/reparse")
        assertEquals(HttpStatusCode.Conflict, reparseRes.status)
    }

    @Test
    fun testStartupRecovery() {
        val store = StagingInboxStore(tempInboxFile.absolutePath)
        val reader = LedgerReader(tempDbFile.absolutePath)
        val writer = LedgerWriter(tempDbFile.absolutePath)

        val committedGuid = "88888888888888888888888888888888"
        writer.commitTransaction(
            TransactionDraft(
                guid = committedGuid,
                currencyGuid = usdCurrencyGuid,
                num = "",
                postDate = "2026-12-20 00:00:00",
                enterDate = "2026-12-20 00:00:00",
                description = "Committed Tx",
                splits = listOf(
                    SplitDraft(
                        guid = "88888888888888888888888888888881",
                        accountGuid = cardAccountGuid,
                        valueNum = 1000L,
                    ),
                    SplitDraft(
                        guid = "88888888888888888888888888888882",
                        accountGuid = expensesAccountGuid,
                        valueNum = -1000L,
                    ),
                ),
            ),
            reader,
        )

        val candA =
            createSampleCandidate(store, messageId = "stuck-a", status = CandidateStatus.PENDING)
        store.beginApproving(candA.id, committedGuid)

        val missingGuid = "99999999999999999999999999999999"
        val candB =
            createSampleCandidate(store, messageId = "stuck-b", status = CandidateStatus.PENDING)
        store.beginApproving(candB.id, missingGuid)

        recoverStuckApproving(store, reader)

        val recoveredA = store.getById(candA.id)!!
        assertEquals(CandidateStatus.APPROVED, recoveredA.status)
        assertEquals(committedGuid, recoveredA.ledgerTxGuid)

        val recoveredB = store.getById(candB.id)!!
        assertEquals(CandidateStatus.PENDING, recoveredB.status)
        assertEquals(null, recoveredB.pendingLedgerTxGuid)
    }

    @Test
    fun testApproveRejectsApprovingAndMissingCandidates() = testApplication {
        val config = createConfig()
        val reader = LedgerReader(config.file)
        val writer = LedgerWriter(config.file)
        val regenerator = ReportRegenerator(config, CoroutineScope(Dispatchers.Default))
        val store = StagingInboxStore(tempInboxFile.absolutePath)
        val intakeConfig = EmailIntakeConfig(enabled = true)

        val cand =
            createSampleCandidate(
                store,
                messageId = "m-in-flight",
                status = CandidateStatus.PENDING,
            )
        store.beginApproving(cand.id, "77777777777777777777777777777777")

        application {
            apiModule(
                config = config,
                reader = reader,
                writer = writer,
                reportRegenerator = regenerator,
                intakeService = null,
                intakeStore = store,
                intakeConfig = intakeConfig,
            )
        }

        val req = InboxApproveRequest(
            transaction = TransactionDraftDto(
                postDate = "2026-12-20 00:00:00",
                description = "Concurrent Approve",
                splits = listOf(
                    SplitDraftDto(accountGuid = cardAccountGuid, valueNum = -1000L),
                    SplitDraftDto(accountGuid = expensesAccountGuid, valueNum = 1000L),
                ),
            ),
        )

        val conflictRes = client.post("/api/inbox/${cand.id}/approve") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(InboxApproveRequest.serializer(), req))
        }
        assertEquals(HttpStatusCode.Conflict, conflictRes.status)
        assertEquals(
            "INVALID_CANDIDATE_STATE",
            json.decodeFromString<ErrorResponse>(conflictRes.bodyAsText()).error,
        )

        val missingRes = client.post("/api/inbox/999999/approve") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(InboxApproveRequest.serializer(), req))
        }
        assertEquals(HttpStatusCode.NotFound, missingRes.status)
    }
}
