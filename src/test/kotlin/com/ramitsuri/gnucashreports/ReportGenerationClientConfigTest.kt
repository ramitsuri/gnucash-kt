package com.ramitsuri.gnucashreports

import com.ramitsuri.gnucashreports.generator.CurrentBalancesGenerator
import com.ramitsuri.gnucashreports.generator.InfoGenerator
import com.ramitsuri.gnucashreports.generator.NetWorthReportGenerator
import com.ramitsuri.gnucashreports.generator.NormalReportGenerator
import com.ramitsuri.gnucashreports.generator.SavingsRateReportGenerator
import com.ramitsuri.gnucashreports.model.ClientConfig
import com.ramitsuri.gnucashreports.model.CurrentBalance
import com.ramitsuri.gnucashreports.model.Info
import com.ramitsuri.gnucashreports.model.report.Config
import com.ramitsuri.gnucashreports.model.report.MonthYear
import com.ramitsuri.gnucashreports.model.report.ReportsByYear
import com.ramitsuri.gnucashreports.model.report.TransactionsByMonthYear
import com.ramitsuri.gnucashreports.utils.CumulativeDeterminer
import com.ramitsuri.gnucashreports.writer.ClientConfigWriter
import com.ramitsuri.gnucashreports.writer.CurrentBalancesWriter
import com.ramitsuri.gnucashreports.writer.InfoWriter
import com.ramitsuri.gnucashreports.writer.ReportWriter
import com.ramitsuri.gnucashreports.writer.TransactionsWriter
import java.io.File
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.datetime.Month

class ReportGenerationClientConfigTest {

    private lateinit var tempLedgerFile: File

    @BeforeTest
    fun setUp() {
        tempLedgerFile = File.createTempFile("test_report_gen_client_config_", ".gnucash")
        val ddl = """
            CREATE TABLE accounts (
                guid TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                account_type TEXT NOT NULL,
                commodity_guid TEXT,
                commodity_scu INTEGER DEFAULT 100,
                non_std_scu INTEGER DEFAULT 0,
                parent_guid TEXT,
                code TEXT,
                description TEXT,
                hidden INTEGER DEFAULT 0,
                placeholder INTEGER DEFAULT 0
            );
            CREATE TABLE transactions (
                guid TEXT PRIMARY KEY,
                currency_guid TEXT NOT NULL,
                num TEXT,
                post_date TEXT NOT NULL,
                enter_date TEXT NOT NULL,
                description TEXT
            );
            CREATE TABLE splits (
                guid TEXT PRIMARY KEY,
                tx_guid TEXT NOT NULL,
                account_guid TEXT NOT NULL,
                memo TEXT,
                action TEXT,
                reconcile_state TEXT DEFAULT 'n',
                reconcile_date TEXT DEFAULT '1970-01-01 00:00:00',
                value_num INTEGER NOT NULL,
                value_denom INTEGER DEFAULT 100,
                quantity_num INTEGER NOT NULL,
                quantity_denom INTEGER DEFAULT 100,
                lot_guid TEXT
            );
            INSERT INTO accounts VALUES ('root_id', 'Root Account', 'ROOT', NULL, 100, 0, '', NULL, NULL, 0, 0);
            INSERT INTO accounts VALUES ('asset_id', 'Assets', 'ASSET', NULL, 100, 0, 'root_id', NULL, NULL, 0, 0);
            INSERT INTO accounts VALUES ('bank_id', 'Checking', 'BANK', NULL, 100, 0, 'asset_id', NULL, NULL, 0, 0);
        """.trimIndent()
        DriverManager.getConnection("jdbc:sqlite:${tempLedgerFile.absolutePath}").use { conn ->
            conn.createStatement().use { stmt ->
                for (statement in ddl.split(";")) {
                    val trimmed = statement.trim()
                    if (trimmed.isNotEmpty()) {
                        stmt.execute(trimmed)
                    }
                }
            }
        }
    }

    @AfterTest
    fun tearDown() {
        tempLedgerFile.delete()
    }

    @Test
    fun writesClientConfigAlongsideInfoOnNormalIncrementalAndFullRuns() {
        val customClientConfig = ClientConfig(
            excludedTopExpenseAccounts = listOf("Expenses:Apartment Rent", "Expenses:Other"),
            topExpensesLimit = 7,
            recentTransactionsLimit = 4,
        )
        val config = Config(
            file = tempLedgerFile.absolutePath,
            assetsRootAccount = "Assets",
            expenseRootAccount = "Expenses",
            incomeRootAccount = "Income",
            liabilitiesRootAccount = "Liabilities",
            reports = emptyList(),
            recentTransactionsOnly = false,
            txGroupConfig = Config.TxGroupConfig(daysInPastToInclude = 90, txGroups = emptyList()),
            accountBalances = emptyList(),
            clientConfig = customClientConfig,
        )

        val scenarios = listOf(
            Triple("normal", MonthYear(year = 2019, month = Month.JANUARY), false),
            Triple("incremental", MonthYear(year = 2026, month = Month.DECEMBER), true),
            Triple("fullRegen", MonthYear(year = 1970, month = Month.JANUARY), false),
        )

        for ((label, outputSince, clearEmptyOverrideMonth) in scenarios) {
            val events = mutableListOf<String>()
            var writtenClientConfig: ClientConfig? = null
            val determiner = CumulativeDeterminer(
                expensesRootAccount = config.expenseRootAccount,
                incomeRootAccount = config.incomeRootAccount,
                assetsRootAccount = config.assetsRootAccount,
                liabilitiesRootAccount = config.liabilitiesRootAccount,
            )
            val noOpReportWriter = object : ReportWriter {
                override fun write(reportsByYear: ReportsByYear) {}
            }
            val noOpTxWriter = object : TransactionsWriter {
                override fun write(transactionsByMonthYear: TransactionsByMonthYear) {}
            }
            val noOpBalancesWriter = object : CurrentBalancesWriter {
                override fun write(currentBalances: List<CurrentBalance>) {}
            }

            run(
                config = config,
                extractSince = if (label == "normal") {
                    outputSince
                } else {
                    MonthYear(year = 1970, month = Month.JANUARY)
                },
                outputSince = outputSince,
                clearEmptyOverrideMonth = clearEmptyOverrideMonth,
                transactionsWriter = noOpTxWriter,
                normalReportGenerator = NormalReportGenerator(noOpReportWriter, determiner),
                netWorthReportGenerator = NetWorthReportGenerator(noOpReportWriter),
                savingsRateReportGenerator = SavingsRateReportGenerator(noOpReportWriter),
                currentBalancesGenerator = CurrentBalancesGenerator(noOpBalancesWriter, determiner),
                infoGenerator = InfoGenerator(
                    infoWriter = object : InfoWriter {
                        override fun write(info: Info) {
                            events.add("info")
                        }
                    },
                ),
                clientConfigWriter = object : ClientConfigWriter {
                    override fun write(clientConfig: ClientConfig) {
                        writtenClientConfig = clientConfig
                        events.add("client_config")
                    }
                },
                cumulativeDeterminer = determiner,
            )

            assertEquals(customClientConfig, writtenClientConfig, "Mismatch for scenario $label")
            assertEquals(
                listOf("info", "client_config"),
                events,
                "Order mismatch for scenario $label",
            )
        }
    }
}
