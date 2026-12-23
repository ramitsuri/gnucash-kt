package com.ramitsuri.gnucashreports.intake

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EmailIntakeConfigTest {

    @Test
    fun testLoad_returnsDisabled_whenFileDoesNotExist() {
        val nonExistentPath = "build/tmp/non_existent_config_${System.currentTimeMillis()}.json"
        val config = EmailIntakeConfigLoader.load(nonExistentPath)
        assertFalse(config.enabled)
    }

    @Test
    fun testLoad_decodesValidJsonWithDefaults() {
        val tempFile = File.createTempFile("email_intake_test_", ".json")
        tempFile.deleteOnExit()
        tempFile.writeText(
            """
            {
              "enabled": true,
              "firebase": {
                "project_id": "test-project",
                "service_account_key_path": "input/key.json"
              }
            }
            """.trimIndent(),
        )

        val config = EmailIntakeConfigLoader.load(tempFile.absolutePath)
        assertTrue(config.enabled)
        assertEquals("input/staging_inbox.sqlite", config.inboxDbPath)
        assertEquals(900L, config.pollIntervalSeconds)
        assertEquals(3, config.fuzzyDuplicateWindowDays)
        assertEquals("test-project", config.firebase.projectId)
        assertEquals("(default)", config.firebase.databaseId)
        assertEquals("incoming_emails", config.firebase.collection)
        assertEquals("input/key.json", config.firebase.serviceAccountKeyPath)
        assertTrue(config.accountMatchers.isEmpty())
    }

    @Test
    fun testLoad_decodesFullJsonWithAccountMatchers() {
        val tempFile = File.createTempFile("email_intake_test_full_", ".json")
        tempFile.deleteOnExit()
        tempFile.writeText(
            """
            {
              "enabled": true,
              "inbox_db_path": "custom/db.sqlite",
              "poll_interval_seconds": 300,
              "fuzzy_duplicate_window_days": 5,
              "firebase": {
                "project_id": "my-project",
                "database_id": "custom-db",
                "collection": "custom_emails",
                "service_account_key_path": "custom/key.json"
              },
              "account_matchers": [
                {
                  "id": "chase-sapphire",
                  "ledger_account_guid": "12345678901234567890123456789012",
                  "display_name": "Chase Sapphire",
                  "kind": "credit_card",
                  "sender_contains": ["chase.com"],
                  "subject_contains": ["Alert"],
                  "body_contains": ["Sapphire"],
                  "last4": "1234"
                },
                {
                  "id": "checking-1",
                  "ledger_account_guid": "98765432109876543210987654321098",
                  "display_name": "Checking Account",
                  "kind": "checking"
                }
              ]
            }
            """.trimIndent(),
        )

        val config = EmailIntakeConfigLoader.load(tempFile.absolutePath)
        assertTrue(config.enabled)
        assertEquals("custom/db.sqlite", config.inboxDbPath)
        assertEquals(300L, config.pollIntervalSeconds)
        assertEquals(5, config.fuzzyDuplicateWindowDays)
        assertEquals("my-project", config.firebase.projectId)
        assertEquals("custom-db", config.firebase.databaseId)
        assertEquals("custom_emails", config.firebase.collection)
        assertEquals("custom/key.json", config.firebase.serviceAccountKeyPath)
        assertEquals(2, config.accountMatchers.size)

        val matcher1 = config.accountMatchers[0]
        assertEquals("chase-sapphire", matcher1.id)
        assertEquals("12345678901234567890123456789012", matcher1.ledgerAccountGuid)
        assertEquals("Chase Sapphire", matcher1.displayName)
        assertEquals(AccountKind.CREDIT_CARD, matcher1.kind)
        assertEquals(listOf("chase.com"), matcher1.senderContains)
        assertEquals(listOf("Alert"), matcher1.subjectContains)
        assertEquals(listOf("Sapphire"), matcher1.bodyContains)
        assertEquals("1234", matcher1.last4)

        val matcher2 = config.accountMatchers[1]
        assertEquals("checking-1", matcher2.id)
        assertEquals(AccountKind.CHECKING, matcher2.kind)
        assertTrue(matcher2.senderContains.isEmpty())
        assertTrue(matcher2.subjectContains.isEmpty())
        assertTrue(matcher2.bodyContains.isEmpty())
        assertNull(matcher2.last4)
    }

    @Test
    fun testLoad_validatesFieldsWhenEnabled() {
        fun createConfig(
            projectId: String = "proj",
            keyPath: String = "path",
            pollInterval: Long = 900,
            fuzzyWindow: Int = 3,
        ): String {
            val file = File.createTempFile("email_intake_val_", ".json")
            file.deleteOnExit()
            file.writeText(
                """
                {
                  "enabled": true,
                  "poll_interval_seconds": $pollInterval,
                  "fuzzy_duplicate_window_days": $fuzzyWindow,
                  "firebase": {
                    "project_id": "$projectId",
                    "service_account_key_path": "$keyPath"
                  }
                }
                """.trimIndent(),
            )
            return file.absolutePath
        }

        assertFailsWith<IllegalArgumentException> {
            EmailIntakeConfigLoader.load(createConfig(projectId = ""))
        }
        assertFailsWith<IllegalArgumentException> {
            EmailIntakeConfigLoader.load(createConfig(keyPath = ""))
        }
        assertFailsWith<IllegalArgumentException> {
            EmailIntakeConfigLoader.load(createConfig(pollInterval = 59))
        }
        assertFailsWith<IllegalArgumentException> {
            EmailIntakeConfigLoader.load(createConfig(fuzzyWindow = -1))
        }
    }
}
