package com.ramitsuri.gnucashreports.api

import com.ramitsuri.gnucashreports.intake.AccountMatcherConfig
import com.ramitsuri.gnucashreports.intake.LedgerDuplicateMatchDto
import com.ramitsuri.gnucashreports.intake.RelatedCandidateDto
import com.ramitsuri.gnucashreports.intake.StoredCandidate
import com.ramitsuri.gnucashreports.ledger.AccountBalanceSummary
import com.ramitsuri.gnucashreports.ledger.AccountTransactionRecord
import com.ramitsuri.gnucashreports.ledger.CanonicalTransaction
import com.ramitsuri.gnucashreports.ledger.HistoricalDescriptionItem
import com.ramitsuri.gnucashreports.ledger.HistoryIndex
import com.ramitsuri.gnucashreports.ledger.LedgerAccount
import com.ramitsuri.gnucashreports.ledger.LedgerIntegrityReport
import com.ramitsuri.gnucashreports.ledger.LedgerReader
import com.ramitsuri.gnucashreports.ledger.LedgerSplit
import com.ramitsuri.gnucashreports.ledger.LockState
import com.ramitsuri.gnucashreports.ledger.MerchantHistoryItem
import kotlinx.serialization.Serializable

@Serializable
data class HealthResponse(
    val status: String,
    val integrityHealthy: Boolean,
    val lastReportRegenAt: String? = null,
    val reportDirty: Boolean,
    val lockState: String,
)

@Serializable
data class IntegrityResponse(
    val totalTransactions: Int,
    val unbalancedTransactions: Int,
    val singleSplitTransactions: Int,
    val isHealthy: Boolean,
)

fun LedgerIntegrityReport.toResponse(): IntegrityResponse = IntegrityResponse(
    totalTransactions = totalTransactions,
    unbalancedTransactions = unbalancedTransactions,
    singleSplitTransactions = singleSplitTransactions,
    isHealthy = isHealthy,
)

@Serializable
data class LockResponse(
    val state: String,
    val hostname: String? = null,
    val pid: Long? = null,
)

fun LockState.toResponse(): LockResponse = when (this) {
    is LockState.Unlocked -> LockResponse(state = "unlocked")
    is LockState.Locked -> LockResponse(state = "locked", hostname = hostname, pid = pid)
    is LockState.Stale -> LockResponse(state = "stale", hostname = hostname, pid = pid)
}

val LockState.asString: String
    get() = when (this) {
        is LockState.Unlocked -> "unlocked"
        is LockState.Locked -> "locked"
        is LockState.Stale -> "stale"
    }

@Serializable
data class ClearStaleLockResponse(
    val cleared: Boolean,
)

@Serializable
data class RegenerateReportsRequest(
    val fullRegen: Boolean = false,
    val since: String? = null,
)

@Serializable
data class RegenerateReportsResponse(
    val status: String,
    val fullRegen: Boolean,
    val since: String? = null,
)

@Serializable
data class CreateBackupResponse(
    val path: String,
    val sizeBytes: Long,
)

@Serializable
data class LedgerAccountDto(
    val guid: String,
    val name: String,
    val accountType: String,
    val commodityGuid: String = "",
    val commodityScu: Int = 100,
    val parentGuid: String? = null,
    val code: String = "",
    val description: String = "",
    val placeholder: Boolean = false,
    val hidden: Boolean = false,
    val fullPath: String = "",
    val displayName: String = "",
    val isSelectable: Boolean = true,
)

fun LedgerAccount.toDto(): LedgerAccountDto = LedgerAccountDto(
    guid = guid,
    name = name,
    accountType = accountType,
    commodityGuid = commodityGuid,
    commodityScu = commodityScu,
    parentGuid = parentGuid,
    code = code,
    description = description,
    placeholder = placeholder,
    hidden = hidden,
    fullPath = fullPath,
    displayName = displayName,
    isSelectable = isSelectable,
)

@Serializable
data class AccountBalanceDto(
    val accountGuid: String,
    val balanceCents: Long,
    val recursive: Boolean,
)

@Serializable
data class AccountSummaryDto(
    val totalBalance: Long,
    val clearedBalance: Long,
    val reconciledBalance: Long,
    val totalTransactions: Int,
)

fun AccountBalanceSummary.toDto(): AccountSummaryDto = AccountSummaryDto(
    totalBalance = totalBalance,
    clearedBalance = clearedBalance,
    reconciledBalance = reconciledBalance,
    totalTransactions = totalTransactions,
)

@Serializable
data class LedgerSplitDto(
    val guid: String,
    val txGuid: String,
    val accountGuid: String,
    val accountName: String = "",
    val accountFullPath: String = "",
    val memo: String = "",
    val action: String = "",
    val reconcileState: String = "n",
    val valueNum: Long,
    val valueDenom: Long = 100,
    val quantityNum: Long = valueNum,
    val quantityDenom: Long = 100,
)

fun LedgerSplit.toDto(): LedgerSplitDto = LedgerSplitDto(
    guid = guid,
    txGuid = txGuid,
    accountGuid = accountGuid,
    accountName = accountName,
    accountFullPath = accountFullPath,
    memo = memo,
    action = action,
    reconcileState = reconcileState,
    valueNum = valueNum,
    valueDenom = valueDenom,
    quantityNum = quantityNum,
    quantityDenom = quantityDenom,
)

@Serializable
data class AccountTransactionDto(
    val txGuid: String,
    val postDate: String,
    val enterDate: String,
    val num: String = "",
    val description: String,
    val netAmount: Long,
    val runningBalance: Long,
    val reconcileState: String = "n",
    val splits: List<LedgerSplitDto> = emptyList(),
    val isMultiSplit: Boolean = false,
    val transferAccountDisplay: String = "",
    val displayDate: String = "",
)

fun AccountTransactionRecord.toDto(): AccountTransactionDto = AccountTransactionDto(
    txGuid = txGuid,
    postDate = postDate,
    enterDate = enterDate,
    num = num,
    description = description,
    netAmount = netAmount,
    runningBalance = runningBalance,
    reconcileState = reconcileState,
    splits = splits.map { it.toDto() },
    isMultiSplit = isMultiSplit,
    transferAccountDisplay = transferAccountDisplay,
    displayDate = displayDate,
)

@Serializable
data class AccountTransactionsResponse(
    val totalCount: Int,
    val items: List<AccountTransactionDto>,
)

@Serializable
data class CanonicalTransactionDto(
    val guid: String,
    val postDate: String,
    val enterDate: String,
    val num: String = "",
    val description: String = "",
    val splits: List<LedgerSplitDto> = emptyList(),
)

fun CanonicalTransaction.toDto(): CanonicalTransactionDto = CanonicalTransactionDto(
    guid = guid,
    postDate = postDate,
    enterDate = enterDate,
    num = num,
    description = description,
    splits = splits.map { it.toDto() },
)

@Serializable
data class TransactionChangesResponse(
    val epoch: String,
    val latestSeq: Long,
    val fullSyncRequired: Boolean,
    val upserted: List<CanonicalTransactionDto>,
    val deletedGuids: List<String>,
)

@Serializable
data class ResetSyncResponse(
    val epoch: String,
    val latestSeq: Long,
)

@Serializable
data class SplitDraftDto(
    val guid: String? = null,
    val accountGuid: String,
    val memo: String = "",
    val action: String = "",
    val reconcileState: String = "n",
    val valueNum: Long,
    val valueDenom: Long = 100L,
    val quantityNum: Long? = null,
    val quantityDenom: Long = 100L,
)

@Serializable
data class TransactionDraftDto(
    val guid: String? = null,
    val currencyGuid: String? = null,
    val num: String = "",
    val postDate: String,
    val enterDate: String = "",
    val description: String,
    val splits: List<SplitDraftDto> = emptyList(),
)

@Serializable
data class BatchTransactionsRequest(
    val transactions: List<TransactionDraftDto>,
)

@Serializable
data class BatchTransactionsResponse(
    val count: Int,
    val txGuids: List<String>,
)

@Serializable
data class DeleteTransactionResponse(
    val deleted: Boolean,
    val guid: String,
)

@Serializable
data class DuplicateCheckResponse(
    val count: Int,
)

@Serializable
data class MerchantHistoryItemDto(
    val description: String,
    val expenseAccountGuid: String,
    val expenseAccountName: String,
    val count: Int,
    val lastUsedDate: String,
)

fun MerchantHistoryItem.toDto(): MerchantHistoryItemDto = MerchantHistoryItemDto(
    description = description,
    expenseAccountGuid = expenseAccountGuid,
    expenseAccountName = expenseAccountName,
    count = count,
    lastUsedDate = lastUsedDate,
)

@Serializable
data class HistoricalDescriptionItemDto(
    val description: String,
    val sourceAccountGuid: String? = null,
    val destinationAccountGuid: String? = null,
    val lastUsedDate: String = "",
    val lastAmountCents: Long? = null,
    val count: Int = 1,
)

fun HistoricalDescriptionItem.toDto(): HistoricalDescriptionItemDto = HistoricalDescriptionItemDto(
    description = description,
    sourceAccountGuid = sourceAccountGuid,
    destinationAccountGuid = destinationAccountGuid,
    lastUsedDate = lastUsedDate,
    lastAmountCents = lastAmountCents,
    count = count,
)

@Serializable
data class HistoryIndexResponse(
    val merchantMap: Map<String, List<MerchantHistoryItemDto>>,
    val descriptionItems: List<HistoricalDescriptionItemDto>,
)

fun HistoryIndex.toResponse(): HistoryIndexResponse = HistoryIndexResponse(
    merchantMap = merchantMap.mapValues { entry -> entry.value.map { it.toDto() } },
    descriptionItems = descriptionItems.map { it.toDto() },
)

@Serializable
data class CreateAccountRequest(
    val name: String,
    val accountType: String,
    val parentGuid: String,
    val code: String? = null,
    val description: String? = null,
    val placeholder: Boolean? = null,
    val hidden: Boolean? = null,
)

@Serializable
data class UpdateAccountRequest(
    val name: String,
    val parentGuid: String,
    val code: String? = null,
    val description: String? = null,
    val placeholder: Boolean,
    val hidden: Boolean,
)

@Serializable
data class DeleteAccountResponse(
    val deleted: Boolean,
    val guid: String,
)

@Serializable
data class InboxSummaryResponse(
    val enabled: Boolean,
    val pendingCount: Int,
    val needsAttentionCount: Int,
    val unreviewedCount: Int,
    val approvedCount: Int,
    val dismissedCount: Int,
    val lastSyncAt: String? = null,
    val lastSyncError: String? = null,
    val isSyncing: Boolean = false,
    val pollIntervalSeconds: Long = 900,
)

@Serializable
data class CandidateSummaryDto(
    val id: Long,
    val gmailAccount: String,
    val relayDocId: String,
    val sender: String,
    val recipient: String? = null,
    val subject: String,
    val receivedAt: String,
    val ingestedAt: String,
    val status: String,
    val parseConfidence: String? = null,
    val parserId: String? = null,
    val parseError: String? = null,
    val txKind: String? = null,
    val matchedAccountGuid: String? = null,
    val matchedAccountName: String? = null,
    val matchedAccountMatcherId: String? = null,
    val amountCents: Long? = null,
    val postDate: String? = null,
    val rawMerchant: String? = null,
    val suggestedDescription: String? = null,
    val suggestedSourceAccountGuid: String? = null,
    val suggestedDestinationAccountGuid: String? = null,
    val alternateSuggestionsJson: String? = null,
    val pendingLedgerTxGuid: String? = null,
    val ledgerTxGuid: String? = null,
    val dismissReason: String? = null,
    val reviewedAt: String? = null,
    val duplicateMatches: List<LedgerDuplicateMatchDto> = emptyList(),
    val relatedCandidates: List<RelatedCandidateDto> = emptyList(),
)

@Serializable
data class CandidateDetailDto(
    val id: Long,
    val gmailAccount: String,
    val gmailMessageId: String,
    val gmailThreadId: String? = null,
    val relayDocId: String,
    val sender: String,
    val recipient: String? = null,
    val subject: String,
    val receivedAt: String,
    val ingestedAt: String,
    val rawPlainBody: String,
    val rawHtmlBody: String,
    val bodyTruncated: Boolean,
    val status: String,
    val parseConfidence: String? = null,
    val parserId: String? = null,
    val parseError: String? = null,
    val txKind: String? = null,
    val matchedAccountGuid: String? = null,
    val matchedAccountName: String? = null,
    val matchedAccountMatcherId: String? = null,
    val amountCents: Long? = null,
    val postDate: String? = null,
    val rawMerchant: String? = null,
    val suggestedDescription: String? = null,
    val suggestedSourceAccountGuid: String? = null,
    val suggestedDestinationAccountGuid: String? = null,
    val alternateSuggestionsJson: String? = null,
    val pendingLedgerTxGuid: String? = null,
    val ledgerTxGuid: String? = null,
    val dismissReason: String? = null,
    val reviewedAt: String? = null,
    val duplicateMatches: List<LedgerDuplicateMatchDto> = emptyList(),
    val relatedCandidates: List<RelatedCandidateDto> = emptyList(),
)

@Serializable
data class InboxCandidatesResponse(
    val totalCount: Int,
    val items: List<CandidateSummaryDto>,
)

@Serializable
data class InboxSyncResultDto(
    val fetched: Int,
    val inserted: Int,
    val duplicatesSkipped: Int,
    val parseFailed: Int,
    val deletedFromRelay: Int,
    val errorMessage: String? = null,
)

@Serializable
data class InboxApproveRequest(
    val transaction: TransactionDraftDto,
    val dismissCandidateIds: List<Long> = emptyList(),
)

@Serializable
data class InboxApproveResponse(
    val candidate: CandidateDetailDto,
    val ledgerTxGuid: String,
    val dismissedCandidateIds: List<Long> = emptyList(),
)

@Serializable
data class InboxDismissRequest(
    val reason: String? = "manual",
)

fun StoredCandidate.toSummaryDto(
    matchedAccountName: String? = null,
    duplicateMatches: List<LedgerDuplicateMatchDto> = emptyList(),
    relatedCandidates: List<RelatedCandidateDto> = emptyList(),
): CandidateSummaryDto = CandidateSummaryDto(
    id = id,
    gmailAccount = gmailAccount,
    relayDocId = relayDocId,
    sender = sender,
    recipient = recipient,
    subject = subject,
    receivedAt = receivedAt,
    ingestedAt = ingestedAt,
    status = status.value,
    parseConfidence = parseConfidence?.value,
    parserId = parserId,
    parseError = parseError,
    txKind = txKind?.value,
    matchedAccountGuid = matchedAccountGuid,
    matchedAccountName = matchedAccountName ?: matchedAccountGuid,
    matchedAccountMatcherId = matchedAccountMatcherId,
    amountCents = amountCents,
    postDate = postDate,
    rawMerchant = rawMerchant,
    suggestedDescription = suggestedDescription,
    suggestedSourceAccountGuid = suggestedSourceAccountGuid,
    suggestedDestinationAccountGuid = suggestedDestinationAccountGuid,
    alternateSuggestionsJson = alternateSuggestionsJson,
    pendingLedgerTxGuid = pendingLedgerTxGuid,
    ledgerTxGuid = ledgerTxGuid,
    dismissReason = dismissReason?.value,
    reviewedAt = reviewedAt,
    duplicateMatches = duplicateMatches,
    relatedCandidates = relatedCandidates,
)

fun StoredCandidate.toDetailDto(
    matchedAccountName: String? = null,
    duplicateMatches: List<LedgerDuplicateMatchDto> = emptyList(),
    relatedCandidates: List<RelatedCandidateDto> = emptyList(),
): CandidateDetailDto = CandidateDetailDto(
    id = id,
    gmailAccount = gmailAccount,
    gmailMessageId = gmailMessageId,
    gmailThreadId = gmailThreadId,
    relayDocId = relayDocId,
    sender = sender,
    recipient = recipient,
    subject = subject,
    receivedAt = receivedAt,
    ingestedAt = ingestedAt,
    rawPlainBody = rawPlainBody,
    rawHtmlBody = rawHtmlBody,
    bodyTruncated = bodyTruncated,
    status = status.value,
    parseConfidence = parseConfidence?.value,
    parserId = parserId,
    parseError = parseError,
    txKind = txKind?.value,
    matchedAccountGuid = matchedAccountGuid,
    matchedAccountName = matchedAccountName ?: matchedAccountGuid,
    matchedAccountMatcherId = matchedAccountMatcherId,
    amountCents = amountCents,
    postDate = postDate,
    rawMerchant = rawMerchant,
    suggestedDescription = suggestedDescription,
    suggestedSourceAccountGuid = suggestedSourceAccountGuid,
    suggestedDestinationAccountGuid = suggestedDestinationAccountGuid,
    alternateSuggestionsJson = alternateSuggestionsJson,
    pendingLedgerTxGuid = pendingLedgerTxGuid,
    ledgerTxGuid = ledgerTxGuid,
    dismissReason = dismissReason?.value,
    reviewedAt = reviewedAt,
    duplicateMatches = duplicateMatches,
    relatedCandidates = relatedCandidates,
)

fun resolveAccountName(
    accountGuid: String?,
    matcherConfigs: List<AccountMatcherConfig>,
    reader: LedgerReader,
): String? {
    if (accountGuid.isNullOrBlank()) return null
    val matcher = matcherConfigs.find { it.ledgerAccountGuid == accountGuid }
    if (matcher != null) return matcher.displayName
    return try {
        val accounts = reader.fetchAccounts()
        val match = accounts.find { it.guid == accountGuid }
        match?.displayName?.ifBlank { match.name } ?: accountGuid
    } catch (_: Exception) {
        accountGuid
    }
}
