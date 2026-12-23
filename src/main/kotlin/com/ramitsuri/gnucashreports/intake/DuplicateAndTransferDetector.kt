@file:Suppress("ktlint:standard:max-line-length")

package com.ramitsuri.gnucashreports.intake

import com.ramitsuri.gnucashreports.ledger.AccountTransactionRecord
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlinx.serialization.Serializable

@Serializable
data class LedgerDuplicateMatchDto(
    val txGuid: String,
    val postDate: String,
    val description: String,
    val accountGuid: String,
    val accountName: String,
    val amountCents: Long,
    val matchKind: String,
)

@Serializable
data class RelatedCandidateDto(
    val candidateId: Long,
    val status: String,
    val postDate: String?,
    val txKind: String?,
    val matchedAccountGuid: String?,
    val matchedAccountName: String?,
    val suggestedDescription: String?,
    val relation: String,
)

class DuplicateAndTransferDetector {

    fun findLedgerDuplicates(
        candidate: StoredCandidate,
        ledgerTransactions: List<AccountTransactionRecord>,
        windowDays: Int = 3,
    ): List<LedgerDuplicateMatchDto> {
        val candAmount = candidate.amountCents ?: return emptyList()
        val candPostDate = candidate.postDate ?: return emptyList()
        if (candAmount <= 0) return emptyList()

        val dateRange = getDateRangeStrings(candPostDate, windowDays) ?: return emptyList()
        val (startDateStr, endDateStr) = dateRange

        val results = mutableListOf<LedgerDuplicateMatchDto>()

        for (tx in ledgerTransactions) {
            val txDateFormatted = tx.displayDate.replace("-", "")
            if (txDateFormatted < startDateStr || txDateFormatted > endDateStr) continue

            val amountMatches = tx.splits.filter { abs(it.valueNum) == candAmount }
            val matchingSplit = (
                candidate.matchedAccountGuid?.let { guid ->
                    amountMatches.find { it.accountGuid == guid }
                } ?: amountMatches.firstOrNull()
                ) ?: continue

            val isExactAccount = candidate.matchedAccountGuid != null &&
                tx.splits.any { it.accountGuid == candidate.matchedAccountGuid }

            val matchKind = if (isExactAccount) "exact_account" else "same_amount_date"

            results.add(
                LedgerDuplicateMatchDto(
                    txGuid = tx.txGuid,
                    postDate = tx.displayDate,
                    description = tx.description,
                    accountGuid = matchingSplit.accountGuid,
                    accountName = matchingSplit.accountName.ifBlank { matchingSplit.accountFullPath },
                    amountCents = candAmount,
                    matchKind = matchKind,
                ),
            )
        }

        return results.sortedWith(
            compareByDescending<LedgerDuplicateMatchDto> { it.matchKind == "exact_account" }
                .thenBy { calculateDateDeltaDays(candPostDate, it.postDate) },
        )
    }

    fun findRelatedCandidates(
        target: StoredCandidate,
        allActiveCandidates: List<StoredCandidate>,
        windowDays: Int = 3,
        matcherConfigs: List<AccountMatcherConfig> = emptyList(),
    ): List<RelatedCandidateDto> {
        val targetAmount = target.amountCents ?: return emptyList()
        val targetPostDate = target.postDate ?: return emptyList()
        if (targetAmount <= 0) return emptyList()

        val dateRange = getDateRangeStrings(targetPostDate, windowDays) ?: return emptyList()
        val (startDateStr, endDateStr) = dateRange

        val results = mutableListOf<RelatedCandidateDto>()

        for (other in allActiveCandidates) {
            if (other.id == target.id) continue
            if (other.amountCents != targetAmount) continue
            val otherPostDate = other.postDate ?: continue
            if (otherPostDate < startDateStr || otherPostDate > endDateStr) continue

            val isDifferentAccount = target.matchedAccountGuid != null &&
                other.matchedAccountGuid != null &&
                target.matchedAccountGuid != other.matchedAccountGuid

            val isTargetOutflow = target.txKind == TransactionKind.WITHDRAWAL ||
                (target.txKind == TransactionKind.TRANSFER && isOutflow(target, matcherConfigs))
            val isTargetInflow = target.txKind == TransactionKind.DEPOSIT ||
                target.txKind == TransactionKind.REFUND ||
                (target.txKind == TransactionKind.TRANSFER && isInflow(target, matcherConfigs))

            val isOtherOutflow = other.txKind == TransactionKind.WITHDRAWAL ||
                (other.txKind == TransactionKind.TRANSFER && isOutflow(other, matcherConfigs))
            val isOtherInflow = other.txKind == TransactionKind.DEPOSIT ||
                other.txKind == TransactionKind.REFUND ||
                (other.txKind == TransactionKind.TRANSFER && isInflow(other, matcherConfigs))

            val isTransferPair = isDifferentAccount &&
                ((isTargetOutflow && isOtherInflow) || (isTargetInflow && isOtherOutflow))

            val relation = if (isTransferPair) "possible_transfer_pair" else "possible_duplicate"

            val matchedName = matcherConfigs.find {
                it.ledgerAccountGuid == other.matchedAccountGuid
            }?.displayName
                ?: other.matchedAccountGuid ?: ""

            results.add(
                RelatedCandidateDto(
                    candidateId = other.id,
                    status = other.status.value,
                    postDate = other.postDate,
                    txKind = other.txKind?.value,
                    matchedAccountGuid = other.matchedAccountGuid,
                    matchedAccountName = matchedName,
                    suggestedDescription = other.suggestedDescription,
                    relation = relation,
                ),
            )
        }

        return results
    }

    private fun isOutflow(c: StoredCandidate, matcherConfigs: List<AccountMatcherConfig>): Boolean {
        if (c.txKind == TransactionKind.WITHDRAWAL || c.txKind == TransactionKind.CHARGE) return true
        val matcher = matcherConfigs.find { it.ledgerAccountGuid == c.matchedAccountGuid }
        return matcher?.kind == AccountKind.CHECKING || matcher?.kind == AccountKind.SAVINGS
    }

    private fun isInflow(c: StoredCandidate, matcherConfigs: List<AccountMatcherConfig>): Boolean {
        if (c.txKind == TransactionKind.DEPOSIT || c.txKind == TransactionKind.REFUND) return true
        val matcher = matcherConfigs.find { it.ledgerAccountGuid == c.matchedAccountGuid }
        return matcher?.kind == AccountKind.CREDIT_CARD
    }

    private fun getDateRangeStrings(YYYYMMDD: String, windowDays: Int): Pair<String, String>? {
        if (YYYYMMDD.length != 8) return null
        return try {
            val date = LocalDate.parse(YYYYMMDD, DateTimeFormatter.ofPattern("yyyyMMdd"))
            val start = date.minusDays(
                windowDays.toLong(),
            ).format(DateTimeFormatter.ofPattern("yyyyMMdd"))
            val end = date.plusDays(
                windowDays.toLong(),
            ).format(DateTimeFormatter.ofPattern("yyyyMMdd"))
            Pair(start, end)
        } catch (_: Exception) {
            null
        }
    }

    private fun calculateDateDeltaDays(candPostDate: String, matchPostDate: String): Long {
        val candClean = candPostDate.replace("-", "").take(8)
        val matchClean = matchPostDate.replace("-", "").take(8)
        return try {
            val d1 = LocalDate.parse(candClean, DateTimeFormatter.ofPattern("yyyyMMdd"))
            val d2 = LocalDate.parse(matchClean, DateTimeFormatter.ofPattern("yyyyMMdd"))
            abs(java.time.temporal.ChronoUnit.DAYS.between(d1, d2))
        } catch (_: Exception) {
            Long.MAX_VALUE
        }
    }
}
