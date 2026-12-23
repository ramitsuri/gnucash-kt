package com.ramitsuri.gnucashreports.intake

import com.ramitsuri.gnucashreports.ledger.AccountTransactionRecord
import com.ramitsuri.gnucashreports.ledger.LedgerSplit
import kotlin.test.Test
import kotlin.test.assertEquals

class CandidateMatcherTest {

    private val detector = DuplicateAndTransferDetector()

    @Test
    fun `test findLedgerDuplicates matches exact account and same amount date`() {
        val candidate = StoredCandidate(
            id = 1,
            gmailAccount = "a@b.com",
            gmailMessageId = "m1",
            gmailThreadId = null,
            relayDocId = "r1",
            sender = "s",
            recipient = null,
            subject = "sub",
            receivedAt = "2026-12-21T10:00:00Z",
            ingestedAt = "2026-12-21T10:00:00Z",
            rawPlainBody = "",
            rawHtmlBody = "",
            bodyTruncated = false,
            status = CandidateStatus.PENDING,
            parseConfidence = ParseConfidence.HIGH,
            parserId = "p1",
            parseError = null,
            txKind = TransactionKind.CHARGE,
            matchedAccountGuid = "card-guid",
            matchedAccountMatcherId = "m1",
            amountCents = 4250L,
            postDate = "20261221",
            rawMerchant = "Coffee",
            suggestedDescription = "Coffee",
            suggestedSourceAccountGuid = "card-guid",
            suggestedDestinationAccountGuid = "exp-guid",
            alternateSuggestionsJson = null,
            pendingLedgerTxGuid = null,
            ledgerTxGuid = null,
            dismissReason = null,
            reviewedAt = null,
        )

        val matchingRecord = AccountTransactionRecord(
            txGuid = "tx-100",
            postDate = "2026-12-21 00:00:00",
            enterDate = "2026-12-21 00:00:00",
            description = "Coffee Shop",
            netAmount = 4250L,
            runningBalance = 10000L,
            splits = listOf(
                LedgerSplit(
                    guid = "s1",
                    txGuid = "tx-100",
                    accountGuid = "card-guid",
                    accountName = "Credit Card",
                    valueNum = -4250L,
                ),
            ),
        )

        val matches = detector.findLedgerDuplicates(
            candidate = candidate,
            ledgerTransactions = listOf(matchingRecord),
            windowDays = 3,
        )

        assertEquals(1, matches.size)
        assertEquals("tx-100", matches[0].txGuid)
        assertEquals("exact_account", matches[0].matchKind)
        assertEquals(4250L, matches[0].amountCents)
    }

    @Test
    fun `test findRelatedCandidates detects possible transfer pair`() {
        val checkingCandidate = StoredCandidate(
            id = 10,
            gmailAccount = "a@b.com",
            gmailMessageId = "m10",
            gmailThreadId = null,
            relayDocId = "r10",
            sender = "bank",
            recipient = null,
            subject = "Withdrawal",
            receivedAt = "2026-12-21T10:00:00Z",
            ingestedAt = "2026-12-21T10:00:00Z",
            rawPlainBody = "",
            rawHtmlBody = "",
            bodyTruncated = false,
            status = CandidateStatus.PENDING,
            parseConfidence = ParseConfidence.HIGH,
            parserId = "p1",
            parseError = null,
            txKind = TransactionKind.WITHDRAWAL,
            matchedAccountGuid = "checking-guid",
            matchedAccountMatcherId = "m-chk",
            amountCents = 15000L,
            postDate = "20261221",
            rawMerchant = "Credit Card Payment",
            suggestedDescription = "Payment to CC",
            suggestedSourceAccountGuid = "checking-guid",
            suggestedDestinationAccountGuid = null,
            alternateSuggestionsJson = null,
            pendingLedgerTxGuid = null,
            ledgerTxGuid = null,
            dismissReason = null,
            reviewedAt = null,
        )

        val ccPaymentCandidate = StoredCandidate(
            id = 11,
            gmailAccount = "a@b.com",
            gmailMessageId = "m11",
            gmailThreadId = null,
            relayDocId = "r11",
            sender = "chase",
            recipient = null,
            subject = "Payment Received",
            receivedAt = "2026-12-21T10:00:00Z",
            ingestedAt = "2026-12-21T10:00:00Z",
            rawPlainBody = "",
            rawHtmlBody = "",
            bodyTruncated = false,
            status = CandidateStatus.PENDING,
            parseConfidence = ParseConfidence.HIGH,
            parserId = "p1",
            parseError = null,
            txKind = TransactionKind.TRANSFER,
            matchedAccountGuid = "card-guid",
            matchedAccountMatcherId = "m-card",
            amountCents = 15000L,
            postDate = "20261221",
            rawMerchant = "Payment Thank You",
            suggestedDescription = "Payment Received",
            suggestedSourceAccountGuid = null,
            suggestedDestinationAccountGuid = "card-guid",
            alternateSuggestionsJson = null,
            pendingLedgerTxGuid = null,
            ledgerTxGuid = null,
            dismissReason = null,
            reviewedAt = null,
        )

        val matchers = listOf(
            AccountMatcherConfig("m-chk", "checking-guid", "Checking", AccountKind.CHECKING),
            AccountMatcherConfig("m-card", "card-guid", "Credit Card", AccountKind.CREDIT_CARD),
        )

        val related = detector.findRelatedCandidates(
            target = checkingCandidate,
            allActiveCandidates = listOf(checkingCandidate, ccPaymentCandidate),
            windowDays = 3,
            matcherConfigs = matchers,
        )

        assertEquals(1, related.size)
        assertEquals(11L, related[0].candidateId)
        assertEquals("possible_transfer_pair", related[0].relation)
    }
}
