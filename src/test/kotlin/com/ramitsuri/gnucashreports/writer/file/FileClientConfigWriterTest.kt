package com.ramitsuri.gnucashreports.writer.file

import com.ramitsuri.gnucashreports.model.ClientConfig
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class FileClientConfigWriterTest {

    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = File.createTempFile("test_client_config_writer_", "").apply {
            delete()
            mkdir()
        }
    }

    @AfterTest
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun writesAllDefaultFieldsAtomicallyWithWorldReadablePermissions() {
        val json = Json {
            prettyPrint = true
            allowStructuredMapKeys = true
        }
        val writer = FileClientConfigWriter(basePath = tempDir.absolutePath, json = json)

        writer.write(ClientConfig())

        val targetFile = File(tempDir, "client_config.json")
        assertTrue(targetFile.exists())
        val leftoverTmpFiles = tempDir.listFiles { _, name ->
            name.endsWith(".tmp")
        } ?: emptyArray()
        assertEquals(0, leftoverTmpFiles.size)

        val perms = Files.getPosixFilePermissions(targetFile.toPath())
        assertTrue(PosixFilePermission.GROUP_READ in perms)
        assertTrue(PosixFilePermission.OTHERS_READ in perms)

        val root = Json.parseToJsonElement(targetFile.readText()).jsonObject
        assertEquals(
            listOf("Expenses:Apartment Rent"),
            root.getValue("excluded_top_expense_accounts")
                .jsonArray
                .map { it.jsonPrimitive.content },
        )
        assertEquals("Cash", root.getValue("cash_group_name").jsonPrimitive.content)
        assertEquals(
            "Credit Cards",
            root.getValue("credit_cards_group_name").jsonPrimitive.content,
        )
        assertEquals("Retirement", root.getValue("retirement_group_name").jsonPrimitive.content)
        assertEquals("Travel", root.getValue("travel_group_name").jsonPrimitive.content)
        assertEquals(5, root.getValue("top_expenses_limit").jsonPrimitive.int)
        assertEquals(3, root.getValue("recent_transactions_limit").jsonPrimitive.int)
    }

    @Test
    fun overwritesExistingClientConfigWithCustomValues() {
        val json = Json {
            prettyPrint = true
            allowStructuredMapKeys = true
        }
        val writer = FileClientConfigWriter(basePath = tempDir.absolutePath, json = json)
        val targetFile = File(tempDir, "client_config.json")
        targetFile.writeText("""{"top_expenses_limit": 1}""")

        val customConfig = ClientConfig(
            excludedTopExpenseAccounts = listOf("Expenses:Rent", "Expenses:Taxes"),
            cashGroupName = "Liquid Cash",
            creditCardsGroupName = "Cards",
            retirementGroupName = "Goals",
            travelGroupName = "Trips",
            topExpensesLimit = 8,
            recentTransactionsLimit = 10,
        )
        writer.write(customConfig)

        val decoded = Json.decodeFromString<ClientConfig>(targetFile.readText())
        assertEquals(customConfig, decoded)
    }
}
