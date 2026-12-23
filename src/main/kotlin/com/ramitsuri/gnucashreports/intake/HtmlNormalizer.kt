@file:Suppress("ktlint:standard:max-line-length")

package com.ramitsuri.gnucashreports.intake

import java.util.regex.Matcher
import java.util.regex.Pattern

object HtmlNormalizer {

    private val scriptPattern = Pattern.compile("(?i)<script.*?>.*?</script>", Pattern.DOTALL)
    private val stylePattern = Pattern.compile("(?i)<style.*?>.*?</style>", Pattern.DOTALL)
    private val commentPattern = Pattern.compile("<!--.*?-->", Pattern.DOTALL)

    private val blockTagsPattern = Pattern.compile(
        "(?i)</?(?:br|p|tr|td|div|li|h[1-6])\\b[^>]*>",
    )
    private val remainingTagsPattern = Pattern.compile("<[^>]+>")
    private val amountPattern = Regex("(?:\\$\\s*\\d+|\\b\\d+\\.\\d{2}\\b)")

    fun normalizeHtml(html: String): String {
        if (html.isBlank()) return ""

        var text = html
        text = scriptPattern.matcher(text).replaceAll("")
        text = stylePattern.matcher(text).replaceAll("")
        text = commentPattern.matcher(text).replaceAll("")

        text = blockTagsPattern.matcher(text).replaceAll("\n")
        text = remainingTagsPattern.matcher(text).replaceAll("")

        text = decodeEntities(text)
        return text
    }

    fun toLines(html: String): List<String> {
        val text = normalizeHtml(html)
        return text.split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    fun extractLines(email: RawEmail): List<String> {
        val plainLines = email.rawPlainBody.split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val htmlLines = toLines(email.rawHtmlBody)

        val plainHasAmount = plainLines.any { amountPattern.containsMatchIn(it) }

        val bodyLines = when {
            plainLines.isNotEmpty() && plainHasAmount -> plainLines
            htmlLines.isNotEmpty() -> htmlLines
            else -> plainLines
        }

        val result = mutableListOf<String>()
        if (email.subject.isNotBlank()) {
            result.add(email.subject.trim())
        }
        result.addAll(bodyLines)
        return result
    }

    fun decodeEntities(input: String): String {
        if (!input.contains("&")) return input

        var s = input
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace("&dollar;", "$")

        val decimalEntityPattern = Pattern.compile("&#(\\d+);")
        val decMatcher = decimalEntityPattern.matcher(s)
        val decSb = StringBuffer()
        while (decMatcher.find()) {
            val code = decMatcher.group(1).toIntOrNull()
            if (code != null) {
                decMatcher.appendReplacement(
                    decSb,
                    Matcher.quoteReplacement(code.toChar().toString()),
                )
            } else {
                decMatcher.appendReplacement(decSb, decMatcher.group(0))
            }
        }
        decMatcher.appendTail(decSb)
        s = decSb.toString()

        val hexEntityPattern = Pattern.compile("(?i)&#x([0-9a-f]+);")
        val hexMatcher = hexEntityPattern.matcher(s)
        val hexSb = StringBuffer()
        while (hexMatcher.find()) {
            val code = hexMatcher.group(1).toIntOrNull(16)
            if (code != null) {
                hexMatcher.appendReplacement(
                    hexSb,
                    Matcher.quoteReplacement(code.toChar().toString()),
                )
            } else {
                hexMatcher.appendReplacement(hexSb, hexMatcher.group(0))
            }
        }
        hexMatcher.appendTail(hexSb)
        return hexSb.toString()
    }
}
