package com.ramitsuri.gnucashreports.intake

import com.ramitsuri.gnucashreports.ledger.HistoricalDescriptionItem
import com.ramitsuri.gnucashreports.ledger.HistoryIndex
import com.ramitsuri.gnucashreports.ledger.MerchantHistoryItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EmailParserPipelineTest {

    private val cardAccountGuid = "card-guid-111"
    private val checkingAccountGuid = "checking-guid-222"
    private val groceryAccountGuid = "expense-guid-grocery"
    private val coffeeAccountGuid = "expense-guid-coffee"

    private val cardMatcher = AccountMatcherConfig(
        id = "chase-cc",
        ledgerAccountGuid = cardAccountGuid,
        displayName = "Chase Sapphire",
        kind = AccountKind.CREDIT_CARD,
        senderContains = listOf("chase.com"),
        last4 = "9999",
    )

    private val checkingMatcher = AccountMatcherConfig(
        id = "main-checking",
        ledgerAccountGuid = checkingAccountGuid,
        displayName = "Checking Account",
        kind = AccountKind.CHECKING,
        senderContains = listOf("bank.com"),
        last4 = "8888",
    )

    private val matchers = listOf(cardMatcher, checkingMatcher)

    private val historyIndex = HistoryIndex(
        merchantMap = mapOf(
            "blue bottle coffee" to listOf(
                MerchantHistoryItem(
                    description = "Blue Bottle Coffee - Coffee",
                    expenseAccountGuid = coffeeAccountGuid,
                    expenseAccountName = "Expenses:Coffee",
                    count = 5,
                    lastUsedDate = "2026-12-15",
                ),
            ),
            "trader joes" to listOf(
                MerchantHistoryItem(
                    description = "Trader Joe's - Groceries",
                    expenseAccountGuid = groceryAccountGuid,
                    expenseAccountName = "Expenses:Groceries",
                    count = 10,
                    lastUsedDate = "2026-12-18",
                ),
            ),
        ),
        descriptionItems = listOf(
            HistoricalDescriptionItem(
                description = "Trader Joe's - Groceries",
                sourceAccountGuid = cardAccountGuid,
                destinationAccountGuid = groceryAccountGuid,
                lastUsedDate = "2026-12-18",
                lastAmountCents = 4500,
                count = 10,
            ),
            HistoricalDescriptionItem(
                description = "Transfer to Chase Credit Card",
                sourceAccountGuid = checkingAccountGuid,
                destinationAccountGuid = cardAccountGuid,
                lastUsedDate = "2026-12-10",
                lastAmountCents = 15000,
                count = 3,
            ),
        ),
    )

    private val pipeline = EmailParserPipeline(
        parsers = listOf(GenericFinancialEmailParser(historyIndex)),
        matchers = matchers,
    )

    @Test
    fun `test charge split directions - card is source and expense is destination`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg1",
            relayDocId = "doc1",
            sender = "alerts@chase.com",
            subject = "Purchase alert on card 9999",
            receivedAt = "2026-12-21T10:00:00Z",
            rawPlainBody = "Amount: $4.50 at Blue Bottle Coffee on 2026-12-21",
        )

        val result = pipeline.process(email, historyIndex)
        assertEquals(CandidateStatus.PENDING, result.status)
        assertEquals(TransactionKind.CHARGE, result.txKind)
        assertEquals(cardAccountGuid, result.matchedAccountGuid)
        assertEquals(
            cardAccountGuid,
            result.suggestedSourceAccountGuid,
            "Charge source should be card account",
        )
        assertEquals(
            coffeeAccountGuid,
            result.suggestedDestinationAccountGuid,
            "Charge destination should be expense account",
        )
        assertEquals("Blue Bottle Coffee - Coffee", result.suggestedDescription)
    }

    @Test
    fun `test refund split directions - expense is source and card is destination`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg2",
            relayDocId = "doc2",
            sender = "alerts@chase.com",
            subject = "Refund posted on card 9999",
            receivedAt = "2026-12-21T10:00:00Z",
            rawPlainBody = "Refund of $15.00 from Trader Joe's credited to your card on 2026-12-21",
        )

        val result = pipeline.process(email, historyIndex)
        assertEquals(CandidateStatus.PENDING, result.status)
        assertEquals(TransactionKind.REFUND, result.txKind)
        assertEquals(cardAccountGuid, result.matchedAccountGuid)
        assertEquals(
            groceryAccountGuid,
            result.suggestedSourceAccountGuid,
            "Refund source should be historical counterpart",
        )
        assertEquals(
            cardAccountGuid,
            result.suggestedDestinationAccountGuid,
            "Refund destination should be card account",
        )
        assertEquals("Trader Joe's - Groceries", result.suggestedDescription)
    }

    @Test
    fun `test withdrawal split directions - checking is source and counterpart is destination`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg3",
            relayDocId = "doc3",
            sender = "alerts@bank.com",
            subject = "Withdrawal alert for checking 8888",
            receivedAt = "2026-12-21T10:00:00Z",
            rawPlainBody = "Withdrawal of $30.00 at Trader Joe's on 2026-12-21",
        )

        val result = pipeline.process(email, historyIndex)
        assertEquals(CandidateStatus.PENDING, result.status)
        assertEquals(TransactionKind.WITHDRAWAL, result.txKind)
        assertEquals(checkingAccountGuid, result.matchedAccountGuid)
        assertEquals(
            checkingAccountGuid,
            result.suggestedSourceAccountGuid,
            "Withdrawal source should be checking account",
        )
        assertEquals(
            groceryAccountGuid,
            result.suggestedDestinationAccountGuid,
            "Withdrawal destination should be historical counterpart",
        )
    }

    @Test
    fun `test deposit split directions - counterpart is source and checking is destination`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg4",
            relayDocId = "doc4",
            sender = "alerts@bank.com",
            subject = "Deposit received in checking 8888",
            receivedAt = "2026-12-21T10:00:00Z",
            rawPlainBody = "Deposit of $100.00 from Trader Joe's on 2026-12-21",
        )

        val result = pipeline.process(email, historyIndex)
        assertEquals(CandidateStatus.PENDING, result.status)
        assertEquals(TransactionKind.DEPOSIT, result.txKind)
        assertEquals(checkingAccountGuid, result.matchedAccountGuid)
        assertEquals(
            groceryAccountGuid,
            result.suggestedSourceAccountGuid,
            "Deposit source should be historical counterpart",
        )
        assertEquals(
            checkingAccountGuid,
            result.suggestedDestinationAccountGuid,
            "Deposit destination should be checking account",
        )
    }

    @Test
    fun `test transfer does not auto-suggest expenses account`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg5",
            relayDocId = "doc5",
            sender = "alerts@bank.com",
            subject = "Transfer alert for checking 8888",
            receivedAt = "2026-12-21T10:00:00Z",
            rawPlainBody = "Transfer of $200.00 to Unknown Entity on 2026-12-21",
        )

        val result = pipeline.process(email, historyIndex)
        assertEquals(CandidateStatus.PENDING, result.status)
        assertEquals(TransactionKind.TRANSFER, result.txKind)
        assertEquals(checkingAccountGuid, result.suggestedSourceAccountGuid)
        assertNull(
            result.suggestedDestinationAccountGuid,
            "Transfer should NOT auto-suggest an expense account",
        )
    }

    @Test
    fun `test transfer matches historical descriptionItems for counterpart account`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg6",
            relayDocId = "doc6",
            sender = "alerts@bank.com",
            subject = "Transfer alert for checking 8888",
            receivedAt = "2026-12-21T10:00:00Z",
            rawPlainBody = "Transfer of $200.00 to Chase Credit Card on 2026-12-21",
        )

        val result = pipeline.process(email, historyIndex)
        assertEquals(CandidateStatus.PENDING, result.status)
        assertEquals(TransactionKind.TRANSFER, result.txKind)
        assertEquals(checkingAccountGuid, result.suggestedSourceAccountGuid)
        assertEquals(cardAccountGuid, result.suggestedDestinationAccountGuid)
    }
}
