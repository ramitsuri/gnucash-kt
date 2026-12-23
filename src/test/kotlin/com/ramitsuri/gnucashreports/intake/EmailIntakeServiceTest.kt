package com.ramitsuri.gnucashreports.intake

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest

class EmailIntakeServiceTest {

    private lateinit var dbFile: File
    private lateinit var store: StagingInboxStore

    @BeforeTest
    fun setUp() {
        dbFile = File.createTempFile("staging_inbox_test_", ".sqlite")
        store = StagingInboxStore(dbFile.absolutePath)
    }

    @AfterTest
    fun tearDown() {
        dbFile.delete()
    }

    private class FakeRelayClient : FirestoreRelayClient {
        val docs = mutableListOf<FirestoreEmailDocument>()
        val deletedDocNames = mutableListOf<String>()
        var failListWith: Exception? = null
        var failDeleteWith: Exception? = null

        override suspend fun listIncomingEmails(): List<FirestoreEmailDocument> {
            failListWith?.let { throw it }
            return docs.toList()
        }

        override suspend fun deleteDocument(documentName: String) {
            failDeleteWith?.let { throw it }
            deletedDocNames.add(documentName)
            docs.removeIf { it.documentName == documentName }
        }
    }

    @Test
    fun `syncOnce throws IntakeDisabledException when config disabled`() = runTest {
        val config = EmailIntakeConfig(enabled = false)
        val relayClient = FakeRelayClient()
        val service = EmailIntakeService(config, store, relayClient)

        assertFailsWith<IntakeDisabledException> {
            service.syncOnce(IntakeTrigger.MANUAL)
        }
    }

    @Test
    fun `syncOnce processes valid document parses and deletes from relay after commit`() = runTest {
        val matcher = AccountMatcherConfig(
            id = "chase-card",
            ledgerAccountGuid = "guid-chase-cc",
            displayName = "Chase Card",
            kind = AccountKind.CREDIT_CARD,
            senderContains = listOf("chase.com"),
        )
        val config = EmailIntakeConfig(
            enabled = true,
            accountMatchers = listOf(matcher),
        )
        val docName = "projects/p/databases/(default)/documents/incoming_emails/doc1"
        val relayClient = FakeRelayClient().apply {
            docs.add(
                FirestoreEmailDocument(
                    documentName = docName,
                    docId = "doc1",
                    gmailAccount = "user@gmail.com",
                    messageId = "msg1",
                    sender = "alerts@chase.com",
                    subject = "Your Chase purchase of $42.50",
                    receivedAt = "2026-12-21T16:00:00Z",
                    rawPlainBody = "You spent $42.50 at Coffee Shop",
                ),
            )
        }

        val service = EmailIntakeService(config, store, relayClient)

        val result = service.syncOnce(IntakeTrigger.MANUAL)
        assertEquals(1, result.fetched)
        assertEquals(1, result.inserted)
        assertEquals(0, result.duplicatesSkipped)
        assertEquals(0, result.parseFailed)
        assertEquals(1, result.deletedFromRelay)
        assertNull(result.errorMessage)

        val candidate = store.getById(1)
        assertNotNull(candidate)
        assertEquals("user@gmail.com", candidate.gmailAccount)
        assertEquals("msg1", candidate.gmailMessageId)
        assertEquals(CandidateStatus.PENDING, candidate.status)
        assertEquals(4250L, candidate.amountCents)
        assertEquals("guid-chase-cc", candidate.matchedAccountGuid)

        assertEquals(listOf(docName), relayClient.deletedDocNames)
    }

    @Test
    fun `syncOnce handles failed relay delete by retaining local row`() = runTest {
        val config = EmailIntakeConfig(enabled = true)
        val docName = "projects/p/databases/(default)/documents/incoming_emails/doc1"
        val relayClient = FakeRelayClient().apply {
            docs.add(
                FirestoreEmailDocument(
                    documentName = docName,
                    docId = "doc1",
                    gmailAccount = "user@gmail.com",
                    messageId = "msg1",
                    sender = "alerts@bank.com",
                    subject = "Alert",
                    receivedAt = "2026-12-21T16:00:00Z",
                    rawPlainBody = "Body",
                ),
            )
        }

        val service = EmailIntakeService(config, store, relayClient)

        relayClient.failDeleteWith = RuntimeException("Network timeout deleting doc")
        val result1 = service.syncOnce(IntakeTrigger.SCHEDULED)

        assertEquals(1, result1.fetched)
        assertEquals(1, result1.inserted)
        assertEquals(0, result1.deletedFromRelay)
        val err1 = result1.errorMessage
        assertNotNull(err1)
        assertTrue(err1.contains("Network timeout deleting doc"))

        val candidate1 = store.getById(1)
        assertNotNull(candidate1)

        relayClient.failDeleteWith = null
        val result2 = service.syncOnce(IntakeTrigger.SCHEDULED)

        assertEquals(1, result2.fetched)
        assertEquals(0, result2.inserted)
        assertEquals(1, result2.duplicatesSkipped)
        assertEquals(1, result2.deletedFromRelay)
        assertNull(result2.errorMessage)

        val (total, list) = store.list(StatusFilter.ALL)
        assertEquals(1, total)
        assertEquals(1, list.size)
    }

    @Test
    fun `syncOnce skips malformed documents from relay deletion and reports error`() = runTest {
        val config = EmailIntakeConfig(enabled = true)
        val docName = "projects/p/databases/(default)/documents/incoming_emails/doc_bad"
        val relayClient = FakeRelayClient().apply {
            docs.add(
                FirestoreEmailDocument(
                    documentName = docName,
                    docId = "doc_bad",
                    gmailAccount = "",
                    messageId = "",
                    subject = "Malformed Doc",
                ),
            )
        }

        val service = EmailIntakeService(config, store, relayClient)
        val result = service.syncOnce(IntakeTrigger.SCHEDULED)

        assertEquals(1, result.fetched)
        assertEquals(0, result.inserted)
        assertEquals(1, result.parseFailed)
        assertEquals(0, result.deletedFromRelay)
        val err = result.errorMessage
        assertNotNull(err)
        assertTrue(err.contains("Malformed email document"))

        assertEquals(1, relayClient.docs.size)
        assertTrue(relayClient.deletedDocNames.isEmpty())
    }

    @Test
    fun `syncOnce handles network failure listing emails without crashing`() = runTest {
        val config = EmailIntakeConfig(enabled = true)
        val relayClient = FakeRelayClient().apply {
            failListWith = RuntimeException("Firestore connection error")
        }

        val service = EmailIntakeService(config, store, relayClient)
        val result = service.syncOnce(IntakeTrigger.MANUAL)

        assertEquals(0, result.fetched)
        assertEquals(0, result.inserted)
        val err = result.errorMessage
        assertNotNull(err)
        assertTrue(err.contains("Firestore connection error"))
        assertEquals(err, service.lastSyncError)
    }

    @Test
    fun `syncOnce serializes overlapping calls using Mutex`() = runTest {
        val config = EmailIntakeConfig(enabled = true)
        val relayClient = FakeRelayClient().apply {
            docs.add(
                FirestoreEmailDocument(
                    documentName = "projects/p/databases/(default)/documents/incoming_emails/doc1",
                    docId = "doc1",
                    gmailAccount = "user@gmail.com",
                    messageId = "msg1",
                    subject = "Alert",
                ),
            )
        }

        val service = EmailIntakeService(config, store, relayClient)

        val deferred1 = async { service.syncOnce(IntakeTrigger.MANUAL) }
        val deferred2 = async { service.syncOnce(IntakeTrigger.SCHEDULED) }

        val res1 = deferred1.await()
        val res2 = deferred2.await()

        val totalFetched = res1.fetched + res2.fetched
        val totalInserted = res1.inserted + res2.inserted
        val totalSkipped = res1.duplicatesSkipped + res2.duplicatesSkipped

        assertEquals(1, totalFetched)
        assertEquals(1, totalInserted)
        assertEquals(0, totalSkipped)
        assertFalse(service.isSyncing)
    }

    @Test
    fun `reparseCandidate updates parsed fields for pending candidates`() = runTest {
        val matcher = AccountMatcherConfig(
            id = "chase-card",
            ledgerAccountGuid = "guid-chase-cc",
            displayName = "Chase Card",
            kind = AccountKind.CREDIT_CARD,
            senderContains = listOf("chase.com"),
        )
        val config = EmailIntakeConfig(
            enabled = true,
            accountMatchers = listOf(matcher),
        )
        val relayClient = FakeRelayClient()
        val service = EmailIntakeService(config, store, relayClient)

        val rawEmail = RawEmail(
            gmailAccount = "user@gmail.com",
            gmailMessageId = "msg100",
            relayDocId = "doc100",
            sender = "alerts@chase.com",
            subject = "Your Chase purchase of $99.99",
            receivedAt = "2026-12-21T18:00:00Z",
            rawPlainBody = "You spent $99.99 at Store",
        )
        val insertResult = store.insertRawIfAbsent(rawEmail, CandidateStatus.NEEDS_ATTENTION)
        val id = (insertResult as InsertResult.Inserted).id

        val updated = service.reparseCandidate(id)
        assertEquals(CandidateStatus.PENDING, updated.status)
        assertEquals(9999L, updated.amountCents)
        assertEquals("guid-chase-cc", updated.matchedAccountGuid)
    }

    @Test
    fun `syncOnce retries parsing for unparsed duplicate row before deleting`() = runTest {
        val matcher = AccountMatcherConfig(
            id = "chase-card",
            ledgerAccountGuid = "guid-chase-cc",
            displayName = "Chase Card",
            kind = AccountKind.CREDIT_CARD,
            senderContains = listOf("chase.com"),
        )
        val config = EmailIntakeConfig(
            enabled = true,
            accountMatchers = listOf(matcher),
        )
        val rawEmail = RawEmail(
            gmailAccount = "user@gmail.com",
            gmailMessageId = "msg-unparsed-dup",
            relayDocId = "doc-unparsed-dup",
            sender = "alerts@chase.com",
            subject = "Your Chase purchase of $18.25",
            receivedAt = "2026-12-21T18:00:00Z",
            rawPlainBody = "You spent $18.25 at Bakery",
        )
        val insertedId = (
            store.insertRawIfAbsent(
                rawEmail,
                CandidateStatus.NEEDS_ATTENTION,
            ) as InsertResult.Inserted
            ).id
        val docName = "projects/p/databases/(default)/documents/incoming_emails/doc-unparsed-dup"
        val relayClient = FakeRelayClient().apply {
            docs.add(
                FirestoreEmailDocument(
                    documentName = docName,
                    docId = "doc-unparsed-dup",
                    gmailAccount = rawEmail.gmailAccount,
                    messageId = rawEmail.gmailMessageId,
                    sender = rawEmail.sender,
                    subject = rawEmail.subject,
                    receivedAt = rawEmail.receivedAt,
                    rawPlainBody = rawEmail.rawPlainBody,
                ),
            )
        }

        val service = EmailIntakeService(config, store, relayClient)
        val res = service.syncOnce(IntakeTrigger.MANUAL)

        assertEquals(1, res.duplicatesSkipped)
        assertEquals(1, res.deletedFromRelay)
        val recovered = store.getById(insertedId)!!
        assertEquals(CandidateStatus.PENDING, recovered.status)
        assertEquals(1825L, recovered.amountCents)
        assertNotNull(recovered.parserId)
    }
}
