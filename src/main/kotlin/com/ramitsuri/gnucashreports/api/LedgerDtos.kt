package com.ramitsuri.gnucashreports.api

import com.ramitsuri.gnucashreports.ledger.AccountBalanceSummary
import com.ramitsuri.gnucashreports.ledger.AccountTransactionRecord
import com.ramitsuri.gnucashreports.ledger.HistoricalDescriptionItem
import com.ramitsuri.gnucashreports.ledger.HistoryIndex
import com.ramitsuri.gnucashreports.ledger.LedgerAccount
import com.ramitsuri.gnucashreports.ledger.LedgerIntegrityReport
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
