package dev.mirutime.core.text

// Most plugins return plain text (now possibly containing <img ...> tags from
// html_text), while some return full chapter HTML with block tags. Preserve
// real HTML verbatim; wrap plain text segments around standalone <img> tags so
// paragraph breaks, escaping, translation and TTS stay accurate.
private val HtmlNonImageTag = Regex(
    "(?is)<(p|div|br|h[1-6]|li|ul|ol|section|blockquote|figure|figcaption|span|em|strong|i|b)\\b[^>]*>",
)
private val ImgTag = Regex("(?is)<img\\b[^>]*>")

fun chapterHtml(text: String): String {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return ""
    if (HtmlNonImageTag.containsMatchIn(trimmed)) return trimmed
    if (!ImgTag.containsMatchIn(trimmed)) return textToParagraphHtml(text)
    return buildString {
        var cursor = 0
        for (match in ImgTag.findAll(trimmed)) {
            if (match.range.first > cursor) {
                append(textToParagraphHtml(trimmed.substring(cursor, match.range.first)))
            }
            append("<p>")
            append(match.value)
            append("</p>")
            cursor = match.range.last + 1
        }
        if (cursor < trimmed.length) {
            append(textToParagraphHtml(trimmed.substring(cursor)))
        }
    }
}

// Plugin chapter text is usually PLAIN TEXT (no HTML). The reader parses block
// tags, so emit one <p> per paragraph: newlines (single or blank-line runs)
// split, raw text is escaped so a literal "<" or "&" cannot inject markup.
fun textToParagraphHtml(text: String): String {
    if (text.isBlank()) return ""
    val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
    return normalized.split(Regex("\n+"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString("") { "<p>${escapeHtml(it)}</p>" }
}

// Local parsers (EPUB/FB2/TXT) put one paragraph per block and a <br> as a lone
// newline inside it, so only a blank line starts a paragraph and a lone newline
// stays a line break. Same rule the EPUB exporter uses.
fun localTextToParagraphHtml(text: String): String {
    if (text.isBlank()) return ""
    val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
    return normalized.split(Regex("\n\\s*\n"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString("") { "<p>${escapeHtml(it).replace("\n", "<br/>")}</p>" }
}

private fun escapeHtml(text: String): String = text
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
