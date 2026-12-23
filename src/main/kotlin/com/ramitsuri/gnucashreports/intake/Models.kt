package com.ramitsuri.gnucashreports.intake

import java.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class AccountKind(val value: String) {
    @SerialName("credit_card")
    CREDIT_CARD("credit_card"),

    @SerialName("checking")
    CHECKING("checking"),

    @SerialName("savings")
    SAVINGS("savings"),
    ;

    companion object {
        fun fromValue(value: String): AccountKind? = entries.firstOrNull { it.value == value }
    }
}

@Serializable
enum class CandidateStatus(val value: String) {
    @SerialName("pending")
    PENDING("pending"),

    @SerialName("needs_attention")
    NEEDS_ATTENTION("needs_attention"),

    @SerialName("approving")
    APPROVING("approving"),

    @SerialName("approved")
    APPROVED("approved"),

    @SerialName("dismissed")
    DISMISSED("dismissed"),
    ;

    companion object {
        fun fromValue(value: String): CandidateStatus? = entries.firstOrNull { it.value == value }
    }
}

@Serializable
enum class ParseConfidence(val value: String) {
    @SerialName("high")
    HIGH("high"),

    @SerialName("medium")
    MEDIUM("medium"),

    @SerialName("low")
    LOW("low"),

    @SerialName("failed")
    FAILED("failed"),
    ;

    companion object {
        fun fromValue(value: String): ParseConfidence? = entries.firstOrNull { it.value == value }
    }
}

@Serializable
enum class TransactionKind(val value: String) {
    @SerialName("charge")
    CHARGE("charge"),

    @SerialName("refund")
    REFUND("refund"),

    @SerialName("deposit")
    DEPOSIT("deposit"),

    @SerialName("withdrawal")
    WITHDRAWAL("withdrawal"),

    @SerialName("transfer")
    TRANSFER("transfer"),
    ;

    companion object {
        fun fromValue(value: String): TransactionKind? = entries.firstOrNull { it.value == value }
    }
}

@Serializable
enum class DismissReason(val value: String) {
    @SerialName("duplicate")
    DUPLICATE("duplicate"),

    @SerialName("not_a_transaction")
    NOT_A_TRANSACTION("not_a_transaction"),

    @SerialName("transfer_counterpart")
    TRANSFER_COUNTERPART("transfer_counterpart"),

    @SerialName("manual")
    MANUAL("manual"),
    ;

    companion object {
        fun fromValue(value: String): DismissReason? = entries.firstOrNull { it.value == value }
    }
}

enum class StatusFilter(val sqlClause: String) {
    UNREVIEWED("status IN ('pending', 'needs_attention')"),
    PENDING("status = 'pending'"),
    NEEDS_ATTENTION("status = 'needs_attention'"),
    APPROVED("status = 'approved'"),
    DISMISSED("status = 'dismissed'"),
    ALL(""),
}

data class RawEmail(
    val gmailAccount: String,
    val gmailMessageId: String,
    val gmailThreadId: String? = null,
    val relayDocId: String,
    val sender: String,
    val recipient: String? = null,
    val subject: String,
    val receivedAt: String,
    val rawPlainBody: String = "",
    val rawHtmlBody: String = "",
    val bodyTruncated: Boolean = false,
)

data class StoredCandidate(
    val id: Long,
    val gmailAccount: String,
    val gmailMessageId: String,
    val gmailThreadId: String?,
    val relayDocId: String,
    val sender: String,
    val recipient: String?,
    val subject: String,
    val receivedAt: String,
    val ingestedAt: String,
    val rawPlainBody: String,
    val rawHtmlBody: String,
    val bodyTruncated: Boolean,
    val status: CandidateStatus,
    val parseConfidence: ParseConfidence?,
    val parserId: String?,
    val parseError: String?,
    val txKind: TransactionKind?,
    val matchedAccountGuid: String?,
    val matchedAccountMatcherId: String?,
    val amountCents: Long?,
    val postDate: String?,
    val rawMerchant: String?,
    val suggestedDescription: String?,
    val suggestedSourceAccountGuid: String?,
    val suggestedDestinationAccountGuid: String?,
    val alternateSuggestionsJson: String?,
    val pendingLedgerTxGuid: String?,
    val ledgerTxGuid: String?,
    val dismissReason: DismissReason?,
    val reviewedAt: String?,
)

data class ParsedCandidateResult(
    val status: CandidateStatus,
    val parseConfidence: ParseConfidence? = null,
    val parserId: String? = null,
    val parseError: String? = null,
    val txKind: TransactionKind? = null,
    val matchedAccountGuid: String? = null,
    val matchedAccountMatcherId: String? = null,
    val amountCents: Long? = null,
    val postDate: String? = null,
    val rawMerchant: String? = null,
    val suggestedDescription: String? = null,
    val suggestedSourceAccountGuid: String? = null,
    val suggestedDestinationAccountGuid: String? = null,
    val alternateSuggestionsJson: String? = null,
)

sealed interface InsertResult {
    data class Inserted(val id: Long) : InsertResult
    data class DuplicateSkipped(val existingId: Long) : InsertResult
}

data class StatusCounts(
    val pending: Int,
    val needsAttention: Int,
    val approving: Int,
    val approved: Int,
    val dismissed: Int,
    val total: Int,
)

data class IntakeRunRecord(
    val id: Long = 0,
    val startedAt: String = Instant.now().toString(),
    val finishedAt: String? = null,
    val trigger: String,
    val fetchedCount: Int = 0,
    val insertedCount: Int = 0,
    val duplicateSkippedCount: Int = 0,
    val parseFailedCount: Int = 0,
    val deletedFromRelayCount: Int = 0,
    val errorMessage: String? = null,
)

data class IntakeRunStats(
    val finishedAt: String = Instant.now().toString(),
    val fetchedCount: Int = 0,
    val insertedCount: Int = 0,
    val duplicateSkippedCount: Int = 0,
    val parseFailedCount: Int = 0,
    val deletedFromRelayCount: Int = 0,
    val errorMessage: String? = null,
)

class InvalidCandidateStateException(message: String) : IllegalStateException(message)
