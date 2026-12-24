package com.ramitsuri.gnucashreports.ledger

import java.util.UUID

data class LedgerAccount(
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
) {
    val isRootAccount: Boolean
        get() {
            if (accountType.equals("ROOT", ignoreCase = true)) return true
            val trimmedName = name.trim()
            val isRootName = trimmedName.equals("Root Account", ignoreCase = true)
            if (trimmedName.isEmpty() || isRootName) return true
            val isRootType = accountType.equals("ROOT", ignoreCase = true)
            val isUuidOrRoot = accountType.isEmpty() || isRootType || isUuidString(trimmedName)
            if (parentGuid == null && isUuidOrRoot) {
                return true
            }
            return false
        }

    val isUuidOnlyAccount: Boolean
        get() {
            val trimmedName = name.trim()
            if (trimmedName.isEmpty() || isUuidString(trimmedName)) return true
            val trimmedPath = fullPath.trim()
            if (trimmedPath.isNotEmpty()) {
                if (isUuidString(trimmedPath)) return true
                val components = trimmedPath.split(":").map { it.trim() }
                if (components.isNotEmpty() && components.all { isUuidString(it) }) return true
            }
            return false
        }

    val isOrphanOrImbalance: Boolean
        get() {
            val lowerName = name.trim().lowercase()
            val lowerPath = fullPath.trim().lowercase()
            if (lowerName.startsWith("orphan") || lowerName.startsWith("imbalance")) return true
            val components = lowerPath.split(":").map { it.trim() }
            return components.any { it.startsWith("orphan") || it.startsWith("imbalance") }
        }

    fun isSelectableAccount(allowPlaceholder: Boolean = false): Boolean {
        val placeholderOk = allowPlaceholder || !placeholder
        return placeholderOk &&
            !hidden &&
            !isRootAccount &&
            !isUuidOnlyAccount &&
            !isOrphanOrImbalance &&
            name.trim().isNotEmpty()
    }

    val isSelectable: Boolean
        get() = isSelectableAccount(allowPlaceholder = false)

    val signMultiplier: Long
        get() = when (accountType.uppercase()) {
            "CREDIT", "LIABILITY", "PAYABLE", "INCOME", "EQUITY" -> -1L
            else -> 1L
        }

    companion object {
        fun isUuidString(str: String): Boolean {
            val trimmed = str.trim()
            if (trimmed.length == 32 && trimmed.all { it.isLetterOrDigit() }) {
                // Check if valid hex digits
                if (trimmed.all { (it in '0'..'9') || (it in 'a'..'f') || (it in 'A'..'F') }) {
                    return true
                }
            }
            if (trimmed.length == 36) {
                try {
                    UUID.fromString(trimmed)
                    return true
                } catch (_: IllegalArgumentException) {
                    return false
                }
            }
            return false
        }
    }
}

data class LedgerSplit(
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

data class CanonicalTransaction(
    val guid: String,
    val postDate: String,
    val enterDate: String,
    val num: String = "",
    val description: String = "",
    val splits: List<LedgerSplit> = emptyList(),
)

data class AccountTransactionRecord(
    val txGuid: String,
    val postDate: String,
    val enterDate: String,
    val num: String = "",
    val description: String,
    val netAmount: Long,
    val runningBalance: Long,
    val reconcileState: String = "n",
    val splits: List<LedgerSplit> = emptyList(),
    val isMultiSplit: Boolean = false,
    val transferAccountDisplay: String = "",
) {
    val displayDate: String
        get() {
            val trimmed = postDate.trim()
            return if (trimmed.length >= 10) trimmed.substring(0, 10) else trimmed
        }
}

data class AccountBalanceSummary(
    val totalBalance: Long,
    val clearedBalance: Long,
    val reconciledBalance: Long,
    val totalTransactions: Int,
)

data class LedgerIntegrityReport(
    val totalTransactions: Int,
    val unbalancedTransactions: Int,
    val singleSplitTransactions: Int,
) {
    val isHealthy: Boolean
        get() = unbalancedTransactions == 0 && singleSplitTransactions == 0
}

sealed interface LockState {
    data object Unlocked : LockState
    data class Locked(val hostname: String, val pid: Long) : LockState
    data class Stale(val hostname: String, val pid: Long) : LockState
}

data class MerchantHistoryItem(
    val description: String,
    val expenseAccountGuid: String,
    val expenseAccountName: String,
    var count: Int,
    var lastUsedDate: String,
)

data class HistoricalDescriptionItem(
    val description: String,
    val sourceAccountGuid: String? = null,
    val destinationAccountGuid: String? = null,
    var lastUsedDate: String = "",
    var lastAmountCents: Long? = null,
    var count: Int = 1,
) {
    val id: String
        get() = "$description|${sourceAccountGuid ?: ""}|${destinationAccountGuid ?: ""}"
}

data class HistoryIndex(
    val merchantMap: Map<String, List<MerchantHistoryItem>>,
    val descriptionItems: List<HistoricalDescriptionItem>,
)

data class MerchantMatchResult(
    val matchedMerchant: String,
    val suggestedDescription: String,
    val suggestedExpenseAccountGuid: String,
    val alternateDescriptions: List<String> = emptyList(),
)

data class SplitDraft(
    val guid: String = generateGuid(),
    val accountGuid: String,
    val memo: String = "",
    val action: String = "",
    val reconcileState: String = "n",
    val valueNum: Long,
    val valueDenom: Long = 100L,
    val quantityNum: Long = valueNum,
    val quantityDenom: Long = 100L,
) {
    companion object {
        fun generateGuid(): String = UUID.randomUUID().toString().replace("-", "").lowercase()
    }
}

data class TransactionDraft(
    val guid: String = generateGuid(),
    val currencyGuid: String,
    val num: String = "",
    val postDate: String,
    val enterDate: String = "",
    val description: String,
    val splits: List<SplitDraft> = emptyList(),
) {
    val isBalanced: Boolean
        get() = splits.size >= 2 && splits.sumOf { it.valueNum } == 0L

    val isValid: Boolean
        get() = isBalanced && description.trim().isNotEmpty() && currencyGuid.trim().isNotEmpty()

    companion object {
        fun generateGuid(): String = UUID.randomUUID().toString().replace("-", "").lowercase()

        fun createCreditCardTransaction(
            postDate: String,
            description: String,
            cardAccountGuid: String,
            expenseAccountGuid: String,
            amountCents: Long,
            currencyGuid: String,
            commodityScu: Int = 100,
        ): TransactionDraft {
            val denom = commodityScu.toLong()
            return TransactionDraft(
                guid = generateGuid(),
                currencyGuid = currencyGuid,
                postDate = postDate,
                description = description,
                splits = listOf(
                    SplitDraft(
                        accountGuid = expenseAccountGuid,
                        memo = "",
                        valueNum = amountCents,
                        valueDenom = denom,
                    ),
                    SplitDraft(
                        accountGuid = cardAccountGuid,
                        memo = "",
                        valueNum = -amountCents,
                        valueDenom = denom,
                    ),
                ),
            )
        }

        fun createManualTransaction(
            postDate: String,
            description: String,
            sourceAccountGuid: String,
            destinationAccountGuid: String,
            amountCents: Long,
            currencyGuid: String,
            commodityScu: Int = 100,
        ): TransactionDraft {
            val denom = commodityScu.toLong()
            return TransactionDraft(
                guid = generateGuid(),
                currencyGuid = currencyGuid,
                postDate = postDate,
                description = description,
                splits = listOf(
                    SplitDraft(
                        accountGuid = destinationAccountGuid,
                        memo = "",
                        valueNum = amountCents,
                        valueDenom = denom,
                    ),
                    SplitDraft(
                        accountGuid = sourceAccountGuid,
                        memo = "",
                        valueNum = -amountCents,
                        valueDenom = denom,
                    ),
                ),
            )
        }

        fun createInvestmentGainTransaction(
            postDate: String,
            description: String,
            incomeAccountGuid: String,
            gainsAccountGuid: String,
            deltaCents: Long,
            currencyGuid: String,
            commodityScu: Int = 100,
        ): TransactionDraft {
            val denom = commodityScu.toLong()
            return TransactionDraft(
                guid = generateGuid(),
                currencyGuid = currencyGuid,
                postDate = postDate,
                description = description,
                splits = listOf(
                    SplitDraft(
                        accountGuid = incomeAccountGuid,
                        memo = "",
                        valueNum = -deltaCents,
                        valueDenom = denom,
                    ),
                    SplitDraft(
                        accountGuid = gainsAccountGuid,
                        memo = "",
                        valueNum = deltaCents,
                        valueDenom = denom,
                    ),
                ),
            )
        }
    }
}

sealed class LedgerException(message: String, cause: Throwable? = null) : Exception(message, cause)

class DatabaseLockedException(val hostname: String, val pid: Long) :
    LedgerException("Database is locked by process $pid on host $hostname")

class DuplicateGuidConflictException(val guid: String) :
    LedgerException("Transaction with GUID '$guid' already exists with conflicting data")

class InvalidTransactionException(message: String) :
    LedgerException(message)

class InvalidAccountException(message: String) :
    LedgerException(message)

class DuplicateAccountException(message: String) :
    LedgerException(message)

class CycleDetectedException(message: String) :
    LedgerException(message)

class AccountNotEmptyException(message: String) :
    LedgerException(message)

class NotFoundException(message: String) :
    LedgerException(message)

class LedgerIntegrityFailedException(message: String) :
    LedgerException(message)
