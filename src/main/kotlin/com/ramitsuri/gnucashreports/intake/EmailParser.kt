@file:Suppress("ktlint:standard:max-line-length")

package com.ramitsuri.gnucashreports.intake

interface EmailParser {
    val id: String
    fun supports(email: RawEmail): Boolean
    fun parse(email: RawEmail, matchers: List<AccountMatcherConfig>): ParsedEmailCandidate?
}

data class ParsedEmailCandidate(
    val txKind: TransactionKind?,
    val amountCents: Long?,
    val postDate: String?,
    val rawMerchant: String?,
    val matchedMatcher: AccountMatcherConfig?,
    val confidence: ParseConfidence,
    val parseError: String? = null,
)
