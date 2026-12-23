package com.ramitsuri.gnucashreports.intake

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HtmlNormalizerTest {

    @Test
    fun `test script, style, and comments stripping`() {
        val html = """
            <html>
            <head>
                <style>
                    body { background: red; }
                </style>
                <script type="text/javascript">
                    console.log("hello");
                </script>
            </head>
            <body>
                <!-- HTML Comment -->
                <p>Transaction Amount: $42.50</p>
            </body>
            </html>
        """.trimIndent()

        val normalized = HtmlNormalizer.normalizeHtml(html)
        assertTrue(normalized.contains("Transaction Amount: $42.50"), "Should contain amount")
        assertTrue(!normalized.contains("background: red"), "Should not contain style")
        assertTrue(!normalized.contains("console.log"), "Should not contain script")
        assertTrue(!normalized.contains("HTML Comment"), "Should not contain HTML comment")
    }

    @Test
    fun `test block tags converted to newlines and entities decoded`() {
        val html = """
            <div>Purchase &amp; Details</div>
            <p>Merchant: Trader Joe&#39;s<br/>Amount: &dollar;15.20</p>
            <table>
                <tr><td>Date</td><td>2026-12-21</td></tr>
            </table>
        """.trimIndent()

        val lines = HtmlNormalizer.toLines(html)
        assertTrue(lines.any { it.contains("Purchase & Details") }, "Should decode &amp;")
        assertTrue(lines.any { it.contains("Trader Joe's") }, "Should decode &#39;")
        assertTrue(lines.any { it.contains("Amount:") }, "Should separate lines on br")
        assertTrue(
            lines.any {
                it.contains("Date")
            } && lines.any { it.contains("2026-12-21") },
            "Should separate table cells/rows",
        )
    }

    @Test
    fun `test extractLines prefers plain text when dollar amount present`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg1",
            relayDocId = "doc1",
            sender = "alerts@bank.com",
            subject = "Alert: Purchase of $25.00",
            receivedAt = "2026-12-21T10:00:00Z",
            rawPlainBody = "You spent $25.00 at Coffee Shop.",
            rawHtmlBody = "<html><body>You spent <b>$25.00</b> at Coffee Shop.</body></html>",
        )

        val lines = HtmlNormalizer.extractLines(email)
        assertEquals("Alert: Purchase of $25.00", lines[0], "Line 0 should be subject")
        assertTrue(
            lines.contains("You spent $25.00 at Coffee Shop."),
            "Should prefer plain text lines",
        )
    }

    @Test
    fun `test extractLines falls back to html text when plain body is empty`() {
        val email = RawEmail(
            gmailAccount = "test@gmail.com",
            gmailMessageId = "msg1",
            relayDocId = "doc1",
            sender = "alerts@bank.com",
            subject = "Alert: Purchase",
            receivedAt = "2026-12-21T10:00:00Z",
            rawPlainBody = "",
            rawHtmlBody = "<div>Amount: $10.00</div><div>Merchant: Bakery</div>",
        )

        val lines = HtmlNormalizer.extractLines(email)
        assertEquals("Alert: Purchase", lines[0])
        assertTrue(lines.contains("Amount: $10.00"), "Should contain html derived line")
        assertTrue(lines.contains("Merchant: Bakery"), "Should contain html derived line")
    }
}
