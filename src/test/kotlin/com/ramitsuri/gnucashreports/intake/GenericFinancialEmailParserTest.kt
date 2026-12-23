package com.ramitsuri.gnucashreports.intake

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GenericFinancialEmailParserTest {

    private val parser = GenericFinancialEmailParser()

    private val chaseCcMatcher = AccountMatcherConfig(
        id = "chase-sapphire",
        ledgerAccountGuid = "chase-guid-123",
        displayName = "Chase Sapphire",
        kind = AccountKind.CREDIT_CARD,
        senderContains = listOf("chase.com"),
        last4 = "1234",
    )

    private val mainCheckingMatcher = AccountMatcherConfig(
        id = "main-checking",
        ledgerAccountGuid = "checking-guid-567",
        displayName = "Main Checking",
        kind = AccountKind.CHECKING,
        senderContains = listOf("mybank.com"),
        last4 = "5678",
    )

    private val matchers = listOf(chaseCcMatcher, mainCheckingMatcher)

    @Test
    fun `test credit card charge email parsing`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg1",
            relayDocId = "doc1",
            sender = "no-reply@chase.com",
            subject = "Your Chase Sapphire card ending in 1234",
            receivedAt = "2026-12-21T16:45:12Z",
            rawPlainBody = """
                Transaction Details:
                Merchant: Blue Bottle Coffee
                Amount: $42.50
                Date: 2026-12-21
                Card ending in 1234
            """.trimIndent(),
        )

        val candidate = parser.parse(email, matchers)
        assertNotNull(candidate)
        assertEquals(TransactionKind.CHARGE, candidate.txKind)
        assertEquals(4250L, candidate.amountCents)
        assertEquals("20261221", candidate.postDate)
        assertEquals("Blue Bottle Coffee", candidate.rawMerchant)
        assertEquals(chaseCcMatcher.id, candidate.matchedMatcher?.id)
        assertEquals(ParseConfidence.HIGH, candidate.confidence)
        assertNull(candidate.parseError)
    }

    @Test
    fun `test credit card refund email parsing`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg2",
            relayDocId = "doc2",
            sender = "no-reply@chase.com",
            subject = "Refund received on card ending in 1234",
            receivedAt = "2026-12-21T16:45:12Z",
            rawPlainBody = """
                A refund of $19.99 was credited to your card.
                Merchant: Amazon.com
                Date: Nov 15, 2026
            """.trimIndent(),
        )

        val candidate = parser.parse(email, matchers)
        assertNotNull(candidate)
        assertEquals(TransactionKind.REFUND, candidate.txKind)
        assertEquals(1999L, candidate.amountCents)
        assertEquals("20261115", candidate.postDate)
        assertEquals("Amazon.com", candidate.rawMerchant)
        assertEquals(chaseCcMatcher.id, candidate.matchedMatcher?.id)
        assertEquals(ParseConfidence.HIGH, candidate.confidence)
    }

    @Test
    fun `test credit card payment received (transfer) parsing`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg3",
            relayDocId = "doc3",
            sender = "alerts@chase.com",
            subject = "Payment received for card ending 1234",
            receivedAt = "2026-12-21T16:45:12Z",
            rawPlainBody = """
                Thank you for your payment of $150.00.
                Date: 2026-12-20
            """.trimIndent(),
        )

        val candidate = parser.parse(email, matchers)
        assertNotNull(candidate)
        assertEquals(TransactionKind.TRANSFER, candidate.txKind)
        assertEquals(15000L, candidate.amountCents)
        assertEquals("20261220", candidate.postDate)
        assertEquals(chaseCcMatcher.id, candidate.matchedMatcher?.id)
    }

    @Test
    fun `test checking withdrawal parsing`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg4",
            relayDocId = "doc4",
            sender = "alerts@mybank.com",
            subject = "Account alert for checking 5678",
            receivedAt = "2026-12-21T16:45:12Z",
            rawPlainBody = """
                Withdrawal of $75.00 at Electric Utility on 2026-12-19 from account ending 5678.
            """.trimIndent(),
        )

        val candidate = parser.parse(email, matchers)
        assertNotNull(candidate)
        assertEquals(TransactionKind.WITHDRAWAL, candidate.txKind)
        assertEquals(7500L, candidate.amountCents)
        assertEquals("20261219", candidate.postDate)
        assertEquals(mainCheckingMatcher.id, candidate.matchedMatcher?.id)
    }

    @Test
    fun `test paycheck direct deposit parsing`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg5",
            relayDocId = "doc5",
            sender = "alerts@mybank.com",
            subject = "Direct deposit received",
            receivedAt = "2026-12-21T16:45:12Z",
            rawPlainBody = """
                Direct deposit of $2,500.00 from Acme Corp credited to checking x5678.
                Date: 2026-12-20
            """.trimIndent(),
        )

        val candidate = parser.parse(email, matchers)
        assertNotNull(candidate)
        assertEquals(TransactionKind.DEPOSIT, candidate.txKind)
        assertEquals(250000L, candidate.amountCents)
        assertEquals("20261220", candidate.postDate)
        assertEquals(mainCheckingMatcher.id, candidate.matchedMatcher?.id)
    }

    @Test
    fun `test balance line trap skip`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg6",
            relayDocId = "doc6",
            sender = "alerts@chase.com",
            subject = "Card activity alert x1234",
            receivedAt = "2026-12-21T16:45:12Z",
            rawPlainBody = """
                Available credit: $5,000.00
                New balance: $1,234.56
                Purchase amount: $42.50 at Bakery
                Date: 2026-12-21
            """.trimIndent(),
        )

        val candidate = parser.parse(email, matchers)
        assertNotNull(candidate)
        assertEquals(
            4250L,
            candidate.amountCents,
            "Should pick purchase amount $42.50 instead of balance amounts",
        )
    }

    @Test
    fun `test POS prefix stripping TST star and TOAST star`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg7",
            relayDocId = "doc7",
            sender = "alerts@chase.com",
            subject = "Purchase at TST* Joe's Diner ending 1234",
            receivedAt = "2026-12-21T16:45:12Z",
            rawPlainBody = "Amount: $12.00 on 2026-12-21",
        )

        val candidate = parser.parse(email, matchers)
        assertNotNull(candidate)
        assertEquals("Joe's Diner", candidate.rawMerchant)
    }

    @Test
    fun `test unparseable promotional noise returns needs attention with parse error`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg8",
            relayDocId = "doc8",
            sender = "promos@chase.com",
            subject = "Earn 5x points on dining!",
            receivedAt = "2026-12-21T16:45:12Z",
            rawPlainBody = "Check out your new rewards catalog online.",
        )

        val candidate = parser.parse(email, matchers)
        assertNotNull(candidate)
        assertEquals(ParseConfidence.FAILED, candidate.confidence)
        assertNotNull(candidate.parseError)
        assertTrue(
            candidate.parseError!!.contains("amount") || candidate.parseError!!.contains("match"),
        )
    }

    @Test
    fun `test uncomma four digit amount parses full value`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg9",
            relayDocId = "doc9",
            sender = "alerts@chase.com",
            subject = "Your Chase Sapphire card ending in 1234",
            receivedAt = "2026-12-21T16:45:12Z",
            rawPlainBody = """
                Merchant: Rent Portal
                Amount: $1250.75
                Date: 2026-12-21
            """.trimIndent(),
        )

        val candidate = parser.parse(email, matchers)
        assertNotNull(candidate)
        assertEquals(125075L, candidate.amountCents)
    }

    @Test
    fun `test month and year alone does not parse as day 20`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg10",
            relayDocId = "doc10",
            sender = "alerts@chase.com",
            subject = "May 2026 alert for card ending in 1234",
            receivedAt = "2026-12-21T16:45:12Z",
            rawPlainBody = """
                Merchant: Coffee Shop
                Amount: $10.00
            """.trimIndent(),
        )

        val candidate = parser.parse(email, matchers)
        assertNotNull(candidate)
        assertEquals("20261221", candidate.postDate)
    }

    @Test
    fun `test balance line only amount gets LOW confidence`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg11",
            relayDocId = "doc11",
            sender = "alerts@chase.com",
            subject = "Account summary for card ending in 1234",
            receivedAt = "2026-12-21T16:45:12Z",
            rawPlainBody = """
                Merchant: Chase
                Current balance: $500.00
                Date: 2026-12-21
            """.trimIndent(),
        )

        val candidate = parser.parse(email, matchers)
        assertNotNull(candidate)
        assertEquals(50000L, candidate.amountCents)
        assertEquals(ParseConfidence.LOW, candidate.confidence)
    }
}
