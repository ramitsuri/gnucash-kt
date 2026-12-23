@file:Suppress("ktlint:standard:max-line-length")

package com.ramitsuri.gnucashreports.intake

import com.ramitsuri.gnucashreports.ledger.HistoricalIndexBuilder
import com.ramitsuri.gnucashreports.ledger.HistoryIndex
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.regex.Pattern
import kotlin.math.roundToLong

class GenericFinancialEmailParser(
    val historyIndex: HistoryIndex? = null,
) : EmailParser {

    override val id: String = "generic_fallback"

    override fun supports(email: RawEmail): Boolean = true

    override fun parse(
        email: RawEmail,
        matchers: List<AccountMatcherConfig>,
    ): ParsedEmailCandidate {
        val lines = HtmlNormalizer.extractLines(email)

        // 1. Account Matcher Scoring
        val matchedMatcher = scoreMatchers(email, lines, matchers)

        // 2. Amount Extraction
        val (amountCents, fromBalanceLine) = extractAmountCents(lines)

        // 3. Date Extraction
        val postDate = extractDate(lines, email.receivedAt)

        // 4. txKind Inference
        val fullText = (email.subject + "\n" + lines.joinToString("\n")).lowercase(Locale.ROOT)
        val txKind = inferTxKind(matchedMatcher, fullText)

        // 5. Merchant Extraction
        val rawMerchant = extractMerchant(lines, email, matchedMatcher)

        // 6. Validation Gate & Confidence
        val isValid = amountCents != null && amountCents > 0 && postDate != null && matchedMatcher != null && txKind != null

        val confidence: ParseConfidence
        val parseError: String?

        if (isValid) {
            confidence = when {
                fromBalanceLine -> ParseConfidence.LOW
                (matchedMatcher.last4 != null || matchedMatcher.senderContains.isNotEmpty()) && rawMerchant != null -> ParseConfidence.HIGH
                else -> ParseConfidence.MEDIUM
            }
            parseError = null
        } else {
            confidence = ParseConfidence.FAILED
            parseError = when {
                amountCents == null -> "Could not extract transaction amount"
                matchedMatcher == null -> "Could not match account"
                txKind == null -> "Could not determine transaction type"
                postDate == null -> "Could not extract transaction date"
                else -> "Unrecognized transaction email format"
            }
        }

        return ParsedEmailCandidate(
            txKind = txKind,
            amountCents = amountCents,
            postDate = postDate,
            rawMerchant = rawMerchant,
            matchedMatcher = matchedMatcher,
            confidence = confidence,
            parseError = parseError,
        )
    }

    private data class MatcherScore(
        val matcher: AccountMatcherConfig,
        // Priority order: 4 = sender + (last4 or explicit), 3 = last4, 2 = explicit, 1 = fallback
        val priority: Int,
        val maxKeywordLength: Int,
        val totalMatchedLength: Int,
        val matchedKeywordsCount: Int,
    )

    private fun scoreMatchers(
        email: RawEmail,
        lines: List<String>,
        matchers: List<AccountMatcherConfig>,
    ): AccountMatcherConfig? {
        val scores = mutableListOf<MatcherScore>()
        val fullTextLower = (email.subject + "\n" + lines.joinToString("\n")).lowercase(Locale.ROOT)
        val senderLower = email.sender.lowercase(Locale.ROOT)

        for (matcher in matchers) {
            val senderMatched = matcher.senderContains.any { kw ->
                kw.isNotBlank() && senderLower.contains(kw.lowercase(Locale.ROOT))
            }

            val last4Matched = if (!matcher.last4.isNullOrBlank()) {
                val l4 = matcher.last4.trim()
                val last4Pattern =
                    Regex(
                        """(?i)(?:ending\s+in|ending|card|account|acct|x|\*|\.{2,}|#)\s*${Pattern.quote(
                            l4,
                        )}\b""",
                    )
                last4Pattern.containsMatchIn(fullTextLower)
            } else {
                false
            }

            val explicitKeywords = (matcher.subjectContains + matcher.bodyContains)
                .map { it.trim().lowercase(Locale.ROOT) }
                .filter { it.isNotBlank() }

            val matchedExplicit = explicitKeywords.filter { fullTextLower.contains(it) }
            val explicitMatched = matchedExplicit.isNotEmpty()

            val fallbackKeywords = mutableListOf<String>()
            val nameLower = matcher.displayName.trim().lowercase(Locale.ROOT)
            if (nameLower.isNotBlank() && !explicitKeywords.contains(nameLower)) {
                fallbackKeywords.add(nameLower)
            }
            for (word in nameLower.split(Regex("\\s+"))) {
                if (word.length >= 4 && !explicitKeywords.contains(word) && !fallbackKeywords.contains(word)) {
                    fallbackKeywords.add(word)
                }
            }
            val matchedFallback = fallbackKeywords.filter { fullTextLower.contains(it) }
            val fallbackMatched = matchedFallback.isNotEmpty()

            val allMatched = (matchedExplicit + matchedFallback).toSet()

            val priority = when {
                senderMatched && (last4Matched || explicitMatched) -> 4
                last4Matched -> 3
                explicitMatched -> 2
                fallbackMatched -> 1
                else -> 0
            }

            if (priority > 0) {
                val maxLen = allMatched.maxOfOrNull { it.length } ?: 0
                val totalLen = allMatched.sumOf { it.length }
                scores.add(
                    MatcherScore(
                        matcher = matcher,
                        priority = priority,
                        maxKeywordLength = maxLen,
                        totalMatchedLength = totalLen,
                        matchedKeywordsCount = allMatched.size,
                    ),
                )
            }
        }

        return scores.sortedWith { a, b ->
            if (a.priority != b.priority) {
                b.priority.compareTo(a.priority)
            } else if (a.maxKeywordLength != b.maxKeywordLength) {
                b.maxKeywordLength.compareTo(a.maxKeywordLength)
            } else if (a.totalMatchedLength != b.totalMatchedLength) {
                b.totalMatchedLength.compareTo(a.totalMatchedLength)
            } else {
                b.matchedKeywordsCount.compareTo(a.matchedKeywordsCount)
            }
        }.firstOrNull()?.matcher
    }

    private data class AmountCandidate(
        val cents: Long,
        val isBalanceLine: Boolean,
        val score: Double,
    )

    private fun extractAmountCents(lines: List<String>): Pair<Long?, Boolean> {
        val balanceKeywords = listOf(
            "available credit",
            "new balance",
            "current balance",
            "minimum payment",
            "credit limit",
            "statement balance",
            "remaining balance",
        )

        val candidates = mutableListOf<AmountCandidate>()

        for ((i, line) in lines.withIndex()) {
            val lower = line.lowercase(Locale.ROOT)
            val cents = parseAmountCentsFromLine(line) ?: continue
            if (cents <= 0) continue

            val isBalanceLine = balanceKeywords.any { lower.contains(it) }
            var score = 1.0 - (i * 0.01)

            if (lower.contains("total") || lower.contains("amount") || lower.contains("charge") ||
                lower.contains("purchase") || lower.contains("payment") || lower.contains("deposit") ||
                lower.contains("withdrawal") || lower.contains("spent") || lower.contains("transaction") ||
                lower.contains("debited") || lower.contains("credited")
            ) {
                score += 5.0
            }
            if (lower.contains("$")) {
                score += 2.0
            }
            if (i == 0) {
                score += 3.0
            }

            candidates.add(
                AmountCandidate(cents = cents, isBalanceLine = isBalanceLine, score = score),
            )
        }

        val nonBalanceCandidates = candidates.filter { !it.isBalanceLine }
        if (nonBalanceCandidates.isNotEmpty()) {
            val best = nonBalanceCandidates.maxByOrNull { it.score }
            return Pair(best?.cents, false)
        }

        val bestBalance = candidates.maxByOrNull { it.score }
        return Pair(bestBalance?.cents, true)
    }

    private fun parseAmountCentsFromLine(text: String): Long? {
        val dollarPattern =
            Regex("""(?:\$\s*)((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\.[0-9]{2})?)""")
        val dollarMatches = dollarPattern.findAll(text)
        for (match in dollarMatches) {
            val matchedStr = match.groupValues[1].replace(",", "")
            matchedStr.toDoubleOrNull()?.let { return (it * 100).roundToLong() }
        }

        val decimalPattern =
            Regex("""(?:^|[\s(\-])((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)\.[0-9]{2})(?:[\s).,]|\$)""")
        val decimalMatches = decimalPattern.findAll(text)
        for (match in decimalMatches) {
            val matchedStr = match.groupValues[1].replace(",", "")
            matchedStr.toDoubleOrNull()?.let { return (it * 100).roundToLong() }
        }

        return null
    }

    private enum class ParsedDateType(val priority: Int) {
        RELATIVE_TODAY(0),
        RELATIVE_YESTERDAY(1),
        EXPLICIT_NO_YEAR(2),
        EXPLICIT_WITH_YEAR(3),
        LABELED_TRANSACTION_DATE(4),
    }

    private data class DateCandidate(
        val YYYYMMDD: String,
        val type: ParsedDateType,
    )

    private fun receivedLocalDate(receivedAt: String): LocalDate = try {
        Instant.parse(receivedAt).atZone(ZoneId.systemDefault()).toLocalDate()
    } catch (_: Exception) {
        LocalDate.now()
    }

    private fun isValidDateParts(year: String, month: String, day: String): Boolean {
        val y = year.toIntOrNull() ?: return false
        val m = month.toIntOrNull() ?: return false
        val d = day.toIntOrNull() ?: return false
        return try {
            LocalDate.of(y, m, d)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun extractDate(lines: List<String>, receivedAt: String): String? {
        val receivedDate = receivedLocalDate(receivedAt)

        val candidates = mutableListOf<DateCandidate>()

        for ((i, line) in lines.withIndex()) {
            val trimmed = line.trim()
            val lower = trimmed.lowercase(Locale.ROOT)
            val isLabeled = lower.contains("date:") || lower.contains("dated:") ||
                lower.contains("date and time") || lower.contains("transaction date") ||
                (lower.contains("on ") && lower.contains(" at ")) ||
                (i > 0 && isDateLabelLine(lines[i - 1]))

            // 1. ISO "YYYY-MM-DD"
            val isoPattern = Regex("""\b(\d{4})-(\d{1,2})-(\d{1,2})\b""")
            isoPattern.find(trimmed)?.let { match ->
                val y = match.groupValues[1]
                val m = match.groupValues[2].padStart(2, '0')
                val d = match.groupValues[3].padStart(2, '0')
                if (isValidDateParts(y, m, d)) {
                    val type = if (isLabeled) ParsedDateType.LABELED_TRANSACTION_DATE else ParsedDateType.EXPLICIT_WITH_YEAR
                    candidates.add(DateCandidate("$y$m$d", type))
                }
            }

            // 2. Month Name + Day + Optional Year
            val monthNames =
                listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
            for ((idx, mName) in monthNames.withIndex()) {
                val monthPattern =
                    Regex("""\b(?i)$mName[a-z]*\.?[\s\-]+(\d{1,2})\b(?:[\s,\-/]+(\d{4})\b)?""")
                monthPattern.find(trimmed)?.let { match ->
                    val day = match.groupValues[1].padStart(2, '0')
                    val month = (idx + 1).toString().padStart(2, '0')
                    val yearGroup = match.groupValues[2]
                    val hasYear = yearGroup.isNotBlank()
                    val year = if (hasYear) yearGroup else receivedDate.year.toString()
                    if (isValidDateParts(year, month, day)) {
                        val type = if (isLabeled) ParsedDateType.LABELED_TRANSACTION_DATE else if (hasYear) ParsedDateType.EXPLICIT_WITH_YEAR else ParsedDateType.EXPLICIT_NO_YEAR
                        candidates.add(DateCandidate("$year$month$day", type))
                    }
                }

                val dayMonthPattern =
                    Regex("""\b(\d{1,2})[\s\-]+(?i)$mName[a-z]*\.?(?:[\s,\-/]+(\d{4})\b)?""")
                dayMonthPattern.find(trimmed)?.let { match ->
                    val day = match.groupValues[1].padStart(2, '0')
                    val month = (idx + 1).toString().padStart(2, '0')
                    val yearGroup = match.groupValues[2]
                    val hasYear = yearGroup.isNotBlank()
                    val year = if (hasYear) yearGroup else receivedDate.year.toString()
                    if (isValidDateParts(year, month, day)) {
                        val type = if (isLabeled) ParsedDateType.LABELED_TRANSACTION_DATE else if (hasYear) ParsedDateType.EXPLICIT_WITH_YEAR else ParsedDateType.EXPLICIT_NO_YEAR
                        candidates.add(DateCandidate("$year$month$day", type))
                    }
                }
            }

            // 3. MM/DD/YYYY or MM/DD/YY (or MM/DD when labeled)
            val slashPattern = Regex("""\b(\d{1,2})/(\d{1,2})(?:/(\d{2,4}))?\b""")
            slashPattern.find(trimmed)?.let { match ->
                val hasYear = match.groupValues[3].isNotBlank()
                if (hasYear || isLabeled) {
                    val m = match.groupValues[1].padStart(2, '0')
                    val d = match.groupValues[2].padStart(2, '0')
                    val yearPart = match.groupValues[3]
                    val y = when {
                        !hasYear -> receivedDate.year.toString()
                        yearPart.length == 2 -> "20$yearPart"
                        else -> yearPart
                    }
                    if (isValidDateParts(y, m, d)) {
                        val type = if (isLabeled) ParsedDateType.LABELED_TRANSACTION_DATE else if (hasYear) ParsedDateType.EXPLICIT_WITH_YEAR else ParsedDateType.EXPLICIT_NO_YEAR
                        candidates.add(DateCandidate("$y$m$d", type))
                    }
                }
            }

            // 4. Yesterday / Today
            if (lower.contains("yesterday")) {
                val yest = receivedDate.minusDays(1).format(DateTimeFormatter.ofPattern("yyyyMMdd"))
                candidates.add(DateCandidate(yest, ParsedDateType.RELATIVE_YESTERDAY))
            }
            if (lower.contains("today")) {
                val today = receivedDate.format(DateTimeFormatter.ofPattern("yyyyMMdd"))
                candidates.add(DateCandidate(today, ParsedDateType.RELATIVE_TODAY))
            }
        }

        val bestCandidate = candidates.maxByOrNull { it.type.priority }
        return bestCandidate?.YYYYMMDD ?: receivedDate.format(DateTimeFormatter.ofPattern("yyyyMMdd"))
    }

    private fun isDateLabelLine(line: String): Boolean {
        val lower = line.lowercase(Locale.ROOT).trim()
        return lower == "date:" || lower == "date" || lower == "transaction date:" || lower == "transaction date"
    }

    private fun inferTxKind(
        matcher: AccountMatcherConfig?,
        fullTextLower: String,
    ): TransactionKind? {
        if (matcher != null) {
            when (matcher.kind) {
                AccountKind.CREDIT_CARD -> {
                    if (fullTextLower.contains("refund") || fullTextLower.contains("credit issued") ||
                        fullTextLower.contains("return") || fullTextLower.contains("statement credit") ||
                        fullTextLower.contains("credited to your card")
                    ) {
                        return TransactionKind.REFUND
                    }
                    if (fullTextLower.contains("payment received") || fullTextLower.contains("thank you for your payment") ||
                        fullTextLower.contains("autopay") || fullTextLower.contains("payment posted") ||
                        fullTextLower.contains("credit card payment")
                    ) {
                        return TransactionKind.TRANSFER
                    }
                    return TransactionKind.CHARGE
                }
                AccountKind.CHECKING, AccountKind.SAVINGS -> {
                    if (fullTextLower.contains("direct deposit") || fullTextLower.contains("deposit") ||
                        fullTextLower.contains("payroll") || fullTextLower.contains("interest paid") ||
                        fullTextLower.contains("you received") || fullTextLower.contains("received money") ||
                        fullTextLower.contains("incoming") || fullTextLower.contains("refund")
                    ) {
                        return TransactionKind.DEPOSIT
                    }
                    if (fullTextLower.contains("transfer") || fullTextLower.contains("payment to") ||
                        fullTextLower.contains("autopay") || fullTextLower.contains("bill pay")
                    ) {
                        return TransactionKind.TRANSFER
                    }
                    return TransactionKind.WITHDRAWAL
                }
            }
        }

        return when {
            fullTextLower.contains("refund") || fullTextLower.contains("credited") -> TransactionKind.REFUND
            fullTextLower.contains("deposit") || fullTextLower.contains("payroll") || fullTextLower.contains("interest paid") -> TransactionKind.DEPOSIT
            fullTextLower.contains("transfer") || fullTextLower.contains("bill pay") -> TransactionKind.TRANSFER
            fullTextLower.contains("purchase") || fullTextLower.contains("charge") || fullTextLower.contains("spent") -> TransactionKind.CHARGE
            fullTextLower.contains("withdrawal") || fullTextLower.contains("debited") -> TransactionKind.WITHDRAWAL
            else -> null
        }
    }

    private fun extractMerchant(
        lines: List<String>,
        email: RawEmail,
        matcher: AccountMatcherConfig?,
    ): String? {
        val stopWords = setOf(
            "your", "our", "my", "the", "a", "an", "this", "that", "it",
            "you", "me", "us", "them", "him", "her",
            "account", "card", "credit", "debit", "bank", "notification",
            "alert", "email", "purchase", "charge", "payment", "order",
            "details", "information", "statement", "home", "view",
            "pm", "am", "today", "yesterday", "requested",
        )

        val labelKeywords =
            listOf("where:", "location:", "merchant:", "payee:", "store:", "description:", "to:")

        // Phase 1a: Label-only line
        val receivedDateStr = receivedLocalDate(email.receivedAt)
            .format(DateTimeFormatter.ofPattern("yyyyMMdd"))
        for (i in lines.indices) {
            val lower = lines[i].lowercase(Locale.ROOT).trim()
            if (labelKeywords.any { lower == it || lower == it.dropLast(1) }) {
                if (i + 1 < lines.size) {
                    val nextText = lines[i + 1].trim()
                    if (nextText.isNotBlank() && !nextText.contains("@") &&
                        parseAmountCentsFromLine(nextText) == null &&
                        extractDate(listOf(nextText), email.receivedAt) == receivedDateStr
                    ) {
                        val cleaned = cleanMerchantName(nextText)
                        if (cleaned.isNotBlank()) return cleaned
                    }
                }
            }
        }

        // Phase 1b & 1c: Single line and adjacent line pattern matching
        for (i in lines.indices) {
            val extracted = extractMerchantFromText(lines[i], stopWords)
            if (extracted != null) {
                val cleaned = cleanMerchantName(extracted)
                if (cleaned.isNotBlank()) return cleaned
            }

            if (i + 1 < lines.size) {
                val combined = lines[i] + " " + lines[i + 1]
                val extractedCombined = extractMerchantFromText(combined, stopWords)
                if (extractedCombined != null) {
                    val cleaned = cleanMerchantName(extractedCombined)
                    if (cleaned.isNotBlank()) return cleaned
                }
            }
        }

        // Phase 2: Historical index scan if available
        if (historyIndex != null) {
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.contains("@") || trimmed.contains("http") || trimmed.contains("www.")) continue
                val cleaned = cleanMerchantName(trimmed)
                val match = HistoricalIndexBuilder.matchMerchant(cleaned, historyIndex)
                if (match != null) {
                    return cleaned
                }
            }
        }

        // Phase 3: Isolated line candidate ranking
        val noiseKeywords = listOf(
            "total", "amount", "pending", "approved", "card ending",
            "account ending", "transaction details", "view details",
            "statement", "credit card", "payment", "subtotal", "tax",
            "sign in", "to me", "hours ago", "authorized", "purchase",
            "charged", "we're notifying", "as requested",
            "transaction", "present", "not present", "during", "exceeds",
            "alert limit", "withdrawal", "direct debit", "from your account",
            "ending in", "date and time",
        )

        for (line in lines) {
            val lower = line.lowercase(Locale.ROOT).trim()
            if (lower.length < 3) continue
            if (lower.contains("@") || lower.contains("http") || lower.contains("www.")) continue
            if (noiseKeywords.any { lower.contains(it) }) continue
            if (parseAmountCentsFromLine(line) != null) continue
            if (matcher != null && (lower.contains(matcher.displayName.lowercase(Locale.ROOT)) || (matcher.last4 != null && lower.contains(matcher.last4)))) continue

            val cleaned = cleanMerchantName(line)
            if (cleaned.isNotBlank()) {
                return cleaned
            }
        }

        return null
    }

    private fun extractMerchantFromText(text: String, stopWords: Set<String>): String? {
        val prepositionPatterns = listOf(
            """(?i)\bwhere:\s*([^,\n\r]+)""",
            """(?i)\blocation:\s*([^,\n\r]+)""",
            """(?i)\bmerchant:\s*([^,\n\r]+)""",
            """(?i)\bpayee:\s*([^,\n\r]+)""",
            """(?i)\bstore:\s*([^,\n\r]+)""",
            """(?i)\bdescription:\s*([^,\n\r]+)""",
            """(?i)\bto:\s*([^,\n\r]+)""",
            """(?i)\bat\s+([A-Z0-9\*\.\&\/'\-]{2,}(?:\s+[A-Z0-9\*\.\&\/'\-]+)*?)(?:,|\s+a\b|\s+in\b|\s+on\b|\s+was\b|\s+for\b|\s+ending\b|\s+card\b|\s+account\b|\.|\$|$)""",
            """(?i)\bto\s+([A-Z0-9\*\.\&\/'\-]{2,}(?:\s+[A-Z0-9\*\.\&\/'\-]+)*?)(?:,|\s+a\b|\s+in\b|\s+on\b|\s+was\b|\s+for\b|\s+ending\b|\s+card\b|\s+account\b|\.|\$|$)""",
            """(?i)\bfrom\s+([A-Z0-9\*\.\&\/'\-]{2,}(?:\s+[A-Z0-9\*\.\&\/'\-]+)*?)(?:,|\s+a\b|\s+in\b|\s+on\b|\s+was\b|\s+for\b|\s+ending\b|\s+card\b|\s+account\b|\.|\$|$)""",
        )

        val bankAccountKeywords = listOf(
            "account ending", "card ending", "ending in", "ending", "account #", "account",
            "checking", "savings", "withdrawal", "deposit", "direct debit",
            "from your account", "your card", "my card", "your account", "my account",
        )

        for (patternStr in prepositionPatterns) {
            val pattern = Regex(patternStr)
            val match = pattern.find(text) ?: continue
            if (match.groupValues.size > 1) {
                var candidate = match.groupValues[1].trim()
                candidate = candidate.trimEnd('.', ',', ';', '!', '?')

                for (trailing in listOf("today", "yesterday")) {
                    if (candidate.lowercase(Locale.ROOT).endsWith(" " + trailing)) {
                        candidate = candidate.substring(0, candidate.length - trailing.length - 1).trim()
                    }
                }

                val lower = candidate.lowercase(Locale.ROOT)
                if (bankAccountKeywords.any { lower.contains(it) }) continue
                val words = lower.split(Regex("\\s+"))
                if (words.all { stopWords.contains(it) || bankAccountKeywords.contains(it) }) continue
                if (lower.isNotBlank() && lower.length >= 2 && !stopWords.contains(lower) && !lower.contains("@")) {
                    return candidate
                }
            }
        }
        return null
    }

    companion object {
        fun stripPOSPrefix(text: String): String {
            val pattern = Regex("""^(?i)(?:tst|toast)\s*\*?\s*""")
            return text.replace(pattern, "").trim()
        }

        fun toSentenceCase(text: String): String {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return ""

            val letters = trimmed.filter { it.isLetter() }
            val isAllCaps = letters.isNotEmpty() && letters.all { it.isUpperCase() }
            val isAllLower = letters.isNotEmpty() && letters.all { it.isLowerCase() }

            if (isAllCaps || isAllLower) {
                return trimmed.first().uppercaseChar() + trimmed.drop(1).lowercase(Locale.ROOT)
            }

            return trimmed.first().uppercaseChar() + trimmed.drop(1)
        }

        fun cleanMerchantName(text: String): String {
            val stripped = stripPOSPrefix(text)
            if (stripped != text) {
                return toSentenceCase(stripped)
            }
            return toSentenceCase(stripped)
        }
    }
}
