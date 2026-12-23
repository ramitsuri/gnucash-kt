@file:Suppress("ktlint:standard:max-line-length")

package com.ramitsuri.gnucashreports.intake

import com.ramitsuri.gnucashreports.ledger.HistoricalIndexBuilder
import com.ramitsuri.gnucashreports.ledger.HistoryIndex
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class AlternateSuggestionDto(
    val description: String,
    val sourceAccountGuid: String? = null,
    val destinationAccountGuid: String? = null,
    val accountName: String? = null,
)

class EmailParserPipeline(
    val parsers: List<EmailParser> = listOf(GenericFinancialEmailParser()),
    val matchers: List<AccountMatcherConfig> = emptyList(),
) {

    fun process(email: RawEmail, historyIndex: HistoryIndex? = null): ParsedCandidateResult {
        val parser = parsers.firstOrNull { it.supports(email) }
            ?: return ParsedCandidateResult(
                status = CandidateStatus.NEEDS_ATTENTION,
                parseConfidence = ParseConfidence.FAILED,
                parseError = "No supported email parser found",
            )

        val effectiveParser = if (parser is GenericFinancialEmailParser && historyIndex != null && parser.historyIndex == null) {
            GenericFinancialEmailParser(historyIndex)
        } else {
            parser
        }
        val candidate = effectiveParser.parse(email, matchers)
            ?: return ParsedCandidateResult(
                status = CandidateStatus.NEEDS_ATTENTION,
                parseConfidence = ParseConfidence.FAILED,
                parserId = parser.id,
                parseError = "Could not parse email",
            )

        val matchedMatcher = candidate.matchedMatcher
        val matchedAccountGuid = matchedMatcher?.ledgerAccountGuid
        val rawMerchant = candidate.rawMerchant
        val txKind = candidate.txKind

        var suggestedDesc: String? = null
        var counterpartGuid: String? = null
        var transferSourceGuid: String? = null
        var transferDestGuid: String? = null
        val alternateList = mutableListOf<AlternateSuggestionDto>()

        if (!rawMerchant.isNullOrBlank() && historyIndex != null) {
            val normMerchant = HistoricalIndexBuilder.normalize(rawMerchant)
            if (txKind == TransactionKind.TRANSFER) {
                val descMatch = if (normMerchant.isNotEmpty()) {
                    historyIndex.descriptionItems.firstOrNull {
                        HistoricalIndexBuilder.normalize(it.description).contains(normMerchant)
                    }
                } else {
                    null
                }
                if (descMatch != null) {
                    suggestedDesc = descMatch.description
                    transferSourceGuid = descMatch.sourceAccountGuid
                    transferDestGuid = descMatch.destinationAccountGuid
                } else {
                    suggestedDesc = "${GenericFinancialEmailParser.toSentenceCase(rawMerchant)} - "
                }
            } else {
                val merchantMatch = HistoricalIndexBuilder.matchMerchant(rawMerchant, historyIndex)
                if (merchantMatch != null) {
                    suggestedDesc = merchantMatch.suggestedDescription
                    counterpartGuid = merchantMatch.suggestedExpenseAccountGuid
                    val historyItems = historyIndex.merchantMap[normMerchant]
                        ?: emptyList()
                    val altSeen = mutableSetOf<String>()
                    for (item in historyItems.take(5)) {
                        if (item.description != suggestedDesc && altSeen.add(item.description)) {
                            alternateList.add(
                                AlternateSuggestionDto(
                                    description = item.description,
                                    sourceAccountGuid = if (txKind == TransactionKind.REFUND || txKind == TransactionKind.DEPOSIT) item.expenseAccountGuid else matchedAccountGuid,
                                    destinationAccountGuid = if (txKind == TransactionKind.REFUND || txKind == TransactionKind.DEPOSIT) matchedAccountGuid else item.expenseAccountGuid,
                                    accountName = item.expenseAccountName,
                                ),
                            )
                        }
                    }
                    if (alternateList.isEmpty()) {
                        for (altDesc in merchantMatch.alternateDescriptions.take(5)) {
                            alternateList.add(AlternateSuggestionDto(description = altDesc))
                        }
                    }
                } else {
                    val descMatch = if (normMerchant.isNotEmpty()) {
                        historyIndex.descriptionItems.firstOrNull {
                            HistoricalIndexBuilder.normalize(it.description).contains(normMerchant)
                        }
                    } else {
                        null
                    }
                    if (descMatch != null) {
                        suggestedDesc = descMatch.description
                        counterpartGuid = when (txKind) {
                            TransactionKind.REFUND, TransactionKind.DEPOSIT -> descMatch.sourceAccountGuid
                            else -> descMatch.destinationAccountGuid
                        }
                    } else {
                        suggestedDesc = "${GenericFinancialEmailParser.toSentenceCase(rawMerchant)} - "
                    }
                }
            }
        } else if (!rawMerchant.isNullOrBlank()) {
            suggestedDesc = "${GenericFinancialEmailParser.toSentenceCase(rawMerchant)} - "
        } else if (email.subject.isNotBlank()) {
            suggestedDesc = email.subject.take(80)
        }

        val sourceGuid: String?
        val destGuid: String?

        when (txKind) {
            TransactionKind.CHARGE -> {
                sourceGuid = matchedAccountGuid
                destGuid = counterpartGuid
            }
            TransactionKind.REFUND -> {
                sourceGuid = counterpartGuid
                destGuid = matchedAccountGuid
            }
            TransactionKind.WITHDRAWAL -> {
                sourceGuid = matchedAccountGuid
                destGuid = counterpartGuid
            }
            TransactionKind.DEPOSIT -> {
                sourceGuid = counterpartGuid
                destGuid = matchedAccountGuid
            }
            TransactionKind.TRANSFER -> {
                if (matchedMatcher?.kind == AccountKind.CREDIT_CARD) {
                    destGuid = matchedAccountGuid
                    sourceGuid = transferSourceGuid?.takeIf { it != matchedAccountGuid }
                } else {
                    sourceGuid = matchedAccountGuid
                    destGuid = transferDestGuid?.takeIf { it != matchedAccountGuid }
                }
            }
            null -> {
                sourceGuid = matchedAccountGuid
                destGuid = counterpartGuid
            }
        }

        val alternatesJson = if (alternateList.isNotEmpty()) {
            Json.encodeToString(alternateList)
        } else {
            null
        }

        val hasRequiredFields = candidate.amountCents != null &&
            candidate.amountCents > 0 &&
            candidate.postDate != null &&
            matchedAccountGuid != null &&
            txKind != null

        val status = if (
            hasRequiredFields &&
            candidate.confidence != ParseConfidence.FAILED &&
            candidate.parseError == null
        ) {
            CandidateStatus.PENDING
        } else {
            CandidateStatus.NEEDS_ATTENTION
        }

        val effectiveParseError = candidate.parseError ?: when {
            status == CandidateStatus.PENDING -> null
            candidate.amountCents == null || candidate.amountCents <= 0 -> "Could not extract transaction amount"
            matchedAccountGuid == null -> "Could not match account"
            txKind == null -> "Could not determine transaction type"
            candidate.postDate == null -> "Could not extract transaction date"
            else -> "Unrecognized transaction email format"
        }

        return ParsedCandidateResult(
            status = status,
            parseConfidence = if (status == CandidateStatus.NEEDS_ATTENTION) ParseConfidence.FAILED else candidate.confidence,
            parserId = parser.id,
            parseError = effectiveParseError,
            txKind = txKind,
            matchedAccountGuid = matchedAccountGuid,
            matchedAccountMatcherId = matchedMatcher?.id,
            amountCents = candidate.amountCents,
            postDate = candidate.postDate,
            rawMerchant = rawMerchant,
            suggestedDescription = suggestedDesc,
            suggestedSourceAccountGuid = sourceGuid,
            suggestedDestinationAccountGuid = destGuid,
            alternateSuggestionsJson = alternatesJson,
        )
    }
}
