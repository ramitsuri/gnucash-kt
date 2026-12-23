package com.ramitsuri.gnucashreports.intake

import java.io.File
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StagingInboxStoreTest {

    private lateinit var dbFile: File
    private lateinit var store: StagingInboxStore

    @BeforeTest
    fun setUp() {
        dbFile = File.createTempFile("staging_inbox_test_", ".sqlite")
        dbFile.deleteOnExit()
        store = StagingInboxStore(dbFile.absolutePath)
    }

    @AfterTest
    fun tearDown() {
        if (::dbFile.isInitialized && dbFile.exists()) {
            dbFile.delete()
        }
    }

    @Test
    fun testInit_createsSchemaAndIsIdempotent() {
        // Verify tables and meta entry exist
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { stmt ->
                val rsMeta = stmt.executeQuery(
                    "SELECT value FROM meta WHERE key = 'schema_version'",
                )
                assertTrue(rsMeta.next())
                assertEquals("1", rsMeta.getString("value"))

                val rsPragma = stmt.executeQuery("PRAGMA journal_mode")
                assertTrue(rsPragma.next())
                assertEquals("wal", rsPragma.getString(1).lowercase())
            }
        }

        // Re-init must be idempotent
        val store2 = StagingInboxStore(dbFile.absolutePath)
        assertNotNull(store2)
    }

    @Test
    fun testInsertRawIfAbsent_handlesDuplicatesAndDifferentAccounts() {
        val email1 = RawEmail(
            gmailAccount = "acc1@gmail.com",
            gmailMessageId = "msg1",
            relayDocId = "doc1",
            sender = "bank@chase.com",
            subject = "Alert",
            receivedAt = "2025-01-01T10:00:00Z",
            rawPlainBody = "Body",
        )

        val res1 = store.insertRawIfAbsent(email1)
        assertTrue(res1 is InsertResult.Inserted)
        val id1 = res1.id

        // Duplicate insert under same gmailAccount and gmailMessageId
        val res2 = store.insertRawIfAbsent(email1)
        assertTrue(res2 is InsertResult.DuplicateSkipped)
        assertEquals(id1, res2.existingId)

        // Same messageId under different gmailAccount
        val emailDifferentAcc = email1.copy(gmailAccount = "acc2@gmail.com")
        val res3 = store.insertRawIfAbsent(emailDifferentAcc)
        assertTrue(res3 is InsertResult.Inserted)
        assertTrue(res3.id != id1)
    }

    @Test
    fun testUpdateParsedFieldsAndGetById() {
        val email = RawEmail(
            gmailAccount = "acc@gmail.com",
            gmailMessageId = "msg10",
            relayDocId = "doc10",
            sender = "merchant@store.com",
            subject = "Receipt",
            receivedAt = "2025-01-02T12:00:00Z",
        )
        val insertRes = store.insertRawIfAbsent(email) as InsertResult.Inserted
        val candidateId = insertRes.id

        val initial = store.getById(candidateId)
        assertNotNull(initial)
        assertEquals(CandidateStatus.NEEDS_ATTENTION, initial.status)
        assertNull(initial.amountCents)

        val parsedResult = ParsedCandidateResult(
            status = CandidateStatus.PENDING,
            parseConfidence = ParseConfidence.HIGH,
            parserId = "chase-parser-1",
            parseError = null,
            txKind = TransactionKind.CHARGE,
            matchedAccountGuid = "guid-card-1",
            matchedAccountMatcherId = "chase-sapphire",
            amountCents = 4599L,
            postDate = "20250102",
            rawMerchant = "AMAZON.COM",
            suggestedDescription = "Amazon Purchase",
            suggestedSourceAccountGuid = "guid-card-1",
            suggestedDestinationAccountGuid = "guid-exp-1",
            alternateSuggestionsJson = "[]",
        )

        store.updateParsedFields(candidateId, parsedResult)

        val updated = store.getById(candidateId)
        assertNotNull(updated)
        assertEquals(CandidateStatus.PENDING, updated.status)
        assertEquals(ParseConfidence.HIGH, updated.parseConfidence)
        assertEquals("chase-parser-1", updated.parserId)
        assertEquals(TransactionKind.CHARGE, updated.txKind)
        assertEquals("guid-card-1", updated.matchedAccountGuid)
        assertEquals("chase-sapphire", updated.matchedAccountMatcherId)
        assertEquals(4599L, updated.amountCents)
        assertEquals("20250102", updated.postDate)
        assertEquals("AMAZON.COM", updated.rawMerchant)
        assertEquals("Amazon Purchase", updated.suggestedDescription)
        assertEquals("guid-card-1", updated.suggestedSourceAccountGuid)
        assertEquals("guid-exp-1", updated.suggestedDestinationAccountGuid)
    }

    @Test
    fun testListAndStatusFilteringAndCounts() {
        fun insertWithStatus(msgId: String, status: CandidateStatus, date: String) {
            val email = RawEmail(
                gmailAccount = "acc@gmail.com",
                gmailMessageId = msgId,
                relayDocId = "doc-$msgId",
                sender = "sender@test.com",
                subject = "Subj",
                receivedAt = date,
            )
            val res = store.insertRawIfAbsent(
                email,
                initialStatus = status,
            ) as InsertResult.Inserted
            if (status != CandidateStatus.NEEDS_ATTENTION) {
                store.updateParsedFields(res.id, ParsedCandidateResult(status = status))
            }
        }

        insertWithStatus("msg1", CandidateStatus.PENDING, "2025-01-01T10:00:00Z")
        insertWithStatus("msg2", CandidateStatus.NEEDS_ATTENTION, "2025-01-02T10:00:00Z")
        insertWithStatus("msg3", CandidateStatus.APPROVED, "2025-01-03T10:00:00Z")
        insertWithStatus("msg4", CandidateStatus.DISMISSED, "2025-01-04T10:00:00Z")

        val (unreviewedCount, unreviewedList) = store.list(StatusFilter.UNREVIEWED)
        assertEquals(2, unreviewedCount)
        assertEquals(2, unreviewedList.size)
        // Ordered by received_at DESC: msg2 comes before msg1
        assertEquals("msg2", unreviewedList[0].gmailMessageId)
        assertEquals("msg1", unreviewedList[1].gmailMessageId)

        val (pendingCount, _) = store.list(StatusFilter.PENDING)
        assertEquals(1, pendingCount)

        val (allCount, allList) = store.list(StatusFilter.ALL, limit = 2, offset = 0)
        assertEquals(4, allCount)
        assertEquals(2, allList.size)

        val activeList = store.listActiveForMatching()
        assertEquals(2, activeList.size)

        val counts = store.countsByStatus()
        assertEquals(1, counts.pending)
        assertEquals(1, counts.needsAttention)
        assertEquals(0, counts.approving)
        assertEquals(1, counts.approved)
        assertEquals(1, counts.dismissed)
        assertEquals(4, counts.total)
    }

    @Test
    fun testIntakeRunRecording() {
        val run = IntakeRunRecord(
            startedAt = "2025-01-01T00:00:00Z",
            trigger = "scheduled",
        )
        val runId = store.recordIntakeRun(run)
        assertTrue(runId > 0)

        val latest1 = store.latestIntakeRun()
        assertNotNull(latest1)
        assertEquals(runId, latest1.id)
        assertEquals("scheduled", latest1.trigger)
        assertNull(latest1.finishedAt)

        val stats = IntakeRunStats(
            finishedAt = "2025-01-01T00:01:00Z",
            fetchedCount = 10,
            insertedCount = 8,
            duplicateSkippedCount = 2,
            parseFailedCount = 0,
            deletedFromRelayCount = 10,
        )
        store.finishIntakeRun(runId, stats)

        val latest2 = store.latestIntakeRun()
        assertNotNull(latest2)
        assertEquals("2025-01-01T00:01:00Z", latest2.finishedAt)
        assertEquals(10, latest2.fetchedCount)
        assertEquals(8, latest2.insertedCount)
        assertEquals(2, latest2.duplicateSkippedCount)
    }

    @Test
    fun testBeginApproving_andRevertAndMarkApproved() {
        val email1 = RawEmail(
            gmailAccount = "acc@gmail.com",
            gmailMessageId = "msg20",
            relayDocId = "doc20",
            sender = "sender@test.com",
            subject = "Subj",
            receivedAt = "2025-01-01T10:00:00Z",
        )
        val email2 = RawEmail(
            gmailAccount = "acc@gmail.com",
            gmailMessageId = "msg21",
            relayDocId = "doc21",
            sender = "sender@test.com",
            subject = "Subj 2",
            receivedAt = "2025-01-01T10:01:00Z",
        )
        val id1 = (store.insertRawIfAbsent(email1) as InsertResult.Inserted).id
        val id2 = (store.insertRawIfAbsent(email2) as InsertResult.Inserted).id

        // Begin approving id1
        val approving1 = store.beginApproving(id1, candidateGuid = "guid-tx-1")
        assertEquals(CandidateStatus.APPROVING, approving1.status)
        assertEquals("guid-tx-1", approving1.pendingLedgerTxGuid)

        // Concurrent beginApproving while already APPROVING is rejected
        assertFailsWith<InvalidCandidateStateException> {
            store.beginApproving(
                id1,
                candidateGuid = "concurrent-guid-should-fail",
            )
        }

        // Transient revert keeps pendingLedgerTxGuid; retry beginApproving reuses it
        store.revertApproving(
            id1,
            restoreStatus = CandidateStatus.NEEDS_ATTENTION,
            clearPendingGuid = false,
        )
        val (approving1Retry, priorStatus) = store.beginApprovingWithPriorStatus(
            id1,
            candidateGuid = "new-guid-should-be-ignored",
        )
        assertEquals(CandidateStatus.NEEDS_ATTENTION, priorStatus)
        assertEquals("guid-tx-1", approving1Retry.pendingLedgerTxGuid)

        val stuck = store.listStuckApproving()
        assertEquals(1, stuck.size)
        assertEquals(id1, stuck[0].id)

        // Mark approved id1 and dismiss counterpart id2
        val dismissedIds = store.markApproved(
            id1,
            ledgerTxGuid = "final-ledger-guid",
            dismissCounterpartIds = listOf(id2, 99999L),
        )
        assertEquals(listOf(id2), dismissedIds)

        val approved1 = store.getById(id1)
        assertNotNull(approved1)
        assertEquals(CandidateStatus.APPROVED, approved1.status)
        assertEquals("final-ledger-guid", approved1.ledgerTxGuid)
        assertNotNull(approved1.reviewedAt)

        val dismissed2 = store.getById(id2)
        assertNotNull(dismissed2)
        assertEquals(CandidateStatus.DISMISSED, dismissed2.status)
        assertEquals(DismissReason.TRANSFER_COUNTERPART, dismissed2.dismissReason)
        assertNotNull(dismissed2.reviewedAt)

        // Cannot beginApproving an already APPROVED candidate
        assertFailsWith<InvalidCandidateStateException> {
            store.beginApproving(id1, candidateGuid = "guid-tx-2")
        }

        // Cannot beginApproving an already DISMISSED candidate
        assertFailsWith<InvalidCandidateStateException> {
            store.beginApproving(id2, candidateGuid = "guid-tx-2")
        }
    }

    @Test
    fun testMarkDismissed_andRevertApproving() {
        val email = RawEmail(
            gmailAccount = "acc@gmail.com",
            gmailMessageId = "msg30",
            relayDocId = "doc30",
            sender = "sender@test.com",
            subject = "Subj",
            receivedAt = "2025-01-01T10:00:00Z",
        )
        val id = (store.insertRawIfAbsent(email) as InsertResult.Inserted).id

        // Mark dismissed directly from NEEDS_ATTENTION
        store.markDismissed(id, reason = DismissReason.NOT_A_TRANSACTION)
        val dismissed = store.getById(id)
        assertNotNull(dismissed)
        assertEquals(CandidateStatus.DISMISSED, dismissed.status)
        assertEquals(DismissReason.NOT_A_TRANSACTION, dismissed.dismissReason)

        // Cannot markDismissed again when already DISMISSED
        assertFailsWith<InvalidCandidateStateException> {
            store.markDismissed(id, reason = DismissReason.MANUAL)
        }

        // Test revertApproving
        val email2 = RawEmail(
            gmailAccount = "acc@gmail.com",
            gmailMessageId = "msg31",
            relayDocId = "doc31",
            sender = "sender@test.com",
            subject = "Subj",
            receivedAt = "2025-01-01T10:00:00Z",
        )
        val id2 = (store.insertRawIfAbsent(email2) as InsertResult.Inserted).id
        store.beginApproving(id2, candidateGuid = "tx-guid-31")

        store.revertApproving(
            id2,
            restoreStatus = CandidateStatus.NEEDS_ATTENTION,
            clearPendingGuid = true,
        )
        val reverted = store.getById(id2)
        assertNotNull(reverted)
        assertEquals(CandidateStatus.NEEDS_ATTENTION, reverted.status)
        assertNull(reverted.pendingLedgerTxGuid)
    }
}
