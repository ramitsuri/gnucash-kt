package com.ramitsuri.gnucashreports.intake

import java.io.File
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class EmailIntakeConfig(
    val enabled: Boolean = false,
    @SerialName("inbox_db_path")
    val inboxDbPath: String = "input/staging_inbox.sqlite",
    @SerialName("poll_interval_seconds")
    val pollIntervalSeconds: Long = 900,
    @SerialName("fuzzy_duplicate_window_days")
    val fuzzyDuplicateWindowDays: Int = 3,
    val firebase: FirebaseConfig = FirebaseConfig(),
    @SerialName("account_matchers")
    val accountMatchers: List<AccountMatcherConfig> = emptyList(),
)

@Serializable
data class FirebaseConfig(
    @SerialName("project_id")
    val projectId: String = "",
    @SerialName("database_id")
    val databaseId: String = "(default)",
    val collection: String = "incoming_emails",
    @SerialName("service_account_key_path")
    val serviceAccountKeyPath: String = "input/firebase-server-key.json",
)

@Serializable
data class AccountMatcherConfig(
    val id: String,
    @SerialName("ledger_account_guid")
    val ledgerAccountGuid: String,
    @SerialName("display_name")
    val displayName: String,
    val kind: AccountKind,
    @SerialName("sender_contains")
    val senderContains: List<String> = emptyList(),
    @SerialName("subject_contains")
    val subjectContains: List<String> = emptyList(),
    @SerialName("body_contains")
    val bodyContains: List<String> = emptyList(),
    val last4: String? = null,
)

object EmailIntakeConfigLoader {
    private val json = Json { ignoreUnknownKeys = true }

    fun load(configPath: String? = System.getenv("EMAIL_INTAKE_CONFIG_PATH")): EmailIntakeConfig {
        val path = configPath ?: "input/email_intake.json"
        val file = File(path)
        if (!file.exists()) {
            return EmailIntakeConfig(enabled = false)
        }
        val content = file.readText()
        val config = json.decodeFromString<EmailIntakeConfig>(content)
        if (config.enabled) {
            validate(config)
        }
        return config
    }

    private fun validate(config: EmailIntakeConfig) {
        require(config.firebase.projectId.isNotBlank()) {
            "firebase.project_id must not be blank when email intake is enabled"
        }
        require(config.firebase.serviceAccountKeyPath.isNotBlank()) {
            "firebase.service_account_key_path must not be blank when email intake is enabled"
        }
        require(config.pollIntervalSeconds >= 60) {
            "poll_interval_seconds must be >= 60, got ${config.pollIntervalSeconds}"
        }
        require(config.fuzzyDuplicateWindowDays >= 0) {
            "fuzzy_duplicate_window_days must be >= 0, got ${config.fuzzyDuplicateWindowDays}"
        }
    }
}
