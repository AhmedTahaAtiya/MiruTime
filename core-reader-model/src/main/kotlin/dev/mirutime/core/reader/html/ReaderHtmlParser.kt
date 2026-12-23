package dev.mirutime.core.reader.html

import dev.mirutime.app.features.reader.document.BlockId
import dev.mirutime.app.features.reader.document.BlockKind
import dev.mirutime.app.features.reader.document.ReaderBlock as DocumentBlock
import dev.mirutime.app.features.reader.document.SentenceSplitter
import dev.mirutime.core.text.normalizeAngles
import java.net.URI

object ReaderHtmlParser {
    private val blockTag = Regex(
        "(?is)<(h[1-3]|p|div|li)\\b[^>]*>(.*?)</\\1>",
    )

    // Real HTML tags carry a known name (boolean attributes included) or an
    // attribute with a value. A one-word literal like <Alice> is not a tag:
    // chat handles and LitRPG prose must survive and become ⟨Alice⟩.
    private val KNOWN_HTML_TAGS = listOf(
        "a", "abbr", "article", "aside", "audio", "b", "bdi", "bdo", "big", "blockquote",
        "body", "br", "caption", "center", "cite", "code", "col", "colgroup", "dd", "del",
        "details", "dfn", "div", "dl", "dt", "em", "figcaption", "figure", "font", "footer",
        "h1", "h2", "h3", "h4", "h5", "h6", "head", "header", "hr", "html", "i", "iframe",
        "img", "ins", "kbd", "li", "link", "main", "mark", "marquee", "meta", "nav", "nobr",
        "noscript", "ol", "p", "path", "picture", "pre", "q", "rp", "rt", "ruby", "s", "samp",
        "script", "section", "small", "source", "span", "strike", "strong", "style", "sub",
        "summary", "sup", "svg", "table", "tbody", "td", "tfoot", "th", "thead", "time",
        "title", "tr", "track", "tt", "u", "ul", "var", "video", "wbr",
    )
    private val knownTag = Regex("(?is)</?(?:${KNOWN_HTML_TAGS.joinToString("|")})\\b[^>]*>")
    private val closingTag = Regex("(?is)</[a-z][\\w:-]*\\s*>")
    private val attributedTag =
        Regex("(?is)<[a-z][\\w:-]*(?=\\s+[a-z_:][\\w:.-]*\\s*=)[^<>]*>")
    private val declaration = Regex("(?is)<[!?][^>]*>")

    private val scriptStyle = Regex("(?is)<(script|style)\\b[^>]*>.*?</\\1>")
    // A source newline or spaces next to <br> must not survive as a second
    // newline: that would turn one line break into a paragraph break.
    private val brTag = Regex("(?i)[ \\t]*\\r?\\n?[ \\t]*<br\\s*/?>[ \\t]*\\r?\\n?")
    private val entity = Regex("&(#x?[0-9a-fA-F]+|[a-zA-Z]+);")
    private val spaces = Regex("[ \\t\\u00A0]+")
    private val imgTag = Regex("(?is)<img\\b[^>]*>")
    private val srcAttr = Regex("(?is)\\bsrc\\s*=\\s*(?:[\"']([^\"']*)[\"']|([^\\s>]+))")
    private val lazySrcAttr = Regex(
        "(?is)\\b(?:data-src|data-original|data-lazy-src|data-actualsrc)\\s*=\\s*(?:[\"']([^\"']*)[\"']|([^\\s>]+))",
    )
    private val altAttr = Regex("(?is)\\balt\\s*=\\s*[\"']([^\"']*)[\"']")

    // One malformed EPUB paragraph can contain a whole chapter (a 1.4 MB <p>
    // was enough to OOM Compose TextLayout/semantics). Keep one Text bounded:
    // a single paragraph above this size is hard-wrapped at sentence or
    // whitespace boundaries so translation/TTS units stay meaningful.
    private const val MAX_BLOCK_CHARS = 4_000

    // Feeds that ship plain text (no <p>/<br>) hand a whole chapter over as one
    // segment, and a block holding several paragraphs breaks highlight, feed
    // follow and paragraph stepping. One block is one paragraph, so split on
    // blank lines first and hard-wrap only a paragraph that is still too big.
    private val paragraphBreak = Regex("\n[ \t\r]*\n")

    internal fun splitOversized(kind: String, text: String): List<Pair<String, String>> =
        text.split(paragraphBreak).flatMap { paragraph ->
            val trimmed = paragraph.trim()
            when {
                trimmed.isEmpty() -> emptyList()
                trimmed.length <= MAX_BLOCK_CHARS -> listOf(kind to trimmed)
                else -> hardWrap(kind, trimmed)
            }
        }

    private fun hardWrap(kind: String, text: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        var rest = text
        while (rest.length > MAX_BLOCK_CHARS) {
            val limit = MAX_BLOCK_CHARS
            var cut = rest.lastIndexOfAny(charArrayOf('.', '!', '?', '…', '\n'), startIndex = limit)
            if (cut < limit / 2) cut = rest.lastIndexOf(' ', startIndex = limit)
            if (cut < limit / 2) cut = limit
            if (cut < rest.length && (rest[cut] == '.' || rest[cut] == '!' || rest[cut] == '?' || rest[cut] == '…' || rest[cut] == '\n')) {
                cut += 1
            }
            val head = rest.substring(0, cut).trim()
            if (head.isNotEmpty()) out += kind to head
            rest = rest.substring(cut).trimStart()
        }
        if (rest.isNotEmpty()) out += kind to rest
        return out
    }

    private fun extractBlockSegments(cleanHtml: String): List<Pair<String, String>> {
        val matches = blockTag.findAll(cleanHtml).toList()
        if (matches.isEmpty()) return listOf("p" to cleanHtml)
        val segments = mutableListOf<Pair<String, String>>()
        var cursor = 0
        for (match in matches) {
            if (match.range.first > cursor) {
                val gap = cleanHtml.substring(cursor, match.range.first)
                if (clean(gap).isNotBlank() || imgTag.containsMatchIn(gap)) {
                    segments += "p" to gap
                }
            }
            val tag = match.groupValues[1].lowercase()
            val inner = match.groupValues[2]
            if (tag == "div" && blockTag.containsMatchIn(inner)) {
                segments += extractBlockSegments(inner)
            } else {
                segments += tag to inner
            }
            cursor = match.range.last + 1
        }
        if (cursor < cleanHtml.length) {
            val tail = cleanHtml.substring(cursor)
            if (clean(tail).isNotBlank() || imgTag.containsMatchIn(tail)) {
                segments += "p" to tail
            }
        }
        return segments
    }

    fun parse(html: String): List<ParsedBlock> {
        val cleanHtml = stripScriptStyle(html)
        val segments = extractBlockSegments(cleanHtml)
        val blocks = segments.mapNotNull { (tag, inner) ->
            val text = clean(inner)
            when {
                text.isBlank() -> null
                tag.startsWith("h") -> ParsedBlock.Heading(text)
                else -> ParsedBlock.Paragraph(text)
            }
        }
        val bounded = blocks.flatMap { block ->
            when (block) {
                is ParsedBlock.Heading -> splitOversized("h", block.text).map { ParsedBlock.Heading(it.second) }
                is ParsedBlock.Paragraph -> splitOversized("p", block.text).map { ParsedBlock.Paragraph(it.second) }
            }
        }
        return bounded
    }

    private data class RawBlock(
        val kind: BlockKind,
        val text: String,
        val imageRef: String? = null,
    )

    fun parseDocument(
        html: String,
        chapterUrl: String,
        transform: (String) -> String = { it },
    ): List<DocumentBlock> {
        val cleanHtml = stripScriptStyle(html)
        val raw = extractBlockSegments(cleanHtml).flatMap { (tag, inner) ->
            rawBlocks(tag, inner, chapterUrl)
        }
        val bounded = raw.flatMap { block ->
            if (block.imageRef != null) listOf(block)
            else splitOversized(
                if (block.kind == BlockKind.Heading) "h" else "p",
                block.text,
            ).map { (kind, text) ->
                block.copy(
                    kind = if (kind == "h") BlockKind.Heading else block.kind,
                    text = text,
                )
            }
        }
        return bounded.mapIndexed { index, block ->
            // User regex rules run before spans are computed so offsets always
            // describe the text that is actually rendered.
            val text = transform(block.text)
            DocumentBlock(
                id = BlockId(chapterUrl, index),
                kind = block.kind,
                original = text,
                imageRef = block.imageRef,
                sentences = if (block.kind == BlockKind.Image) emptyList() else SentenceSplitter.spans(text),
            )
        }
    }

    /** Splits one block's HTML into text and image blocks, preserving order. */
    private fun rawBlocks(tag: String, content: String, chapterUrl: String): List<RawBlock> {
        val images = imgTag.findAll(content).toList()
        if (images.isEmpty()) {
            val text = clean(content)
            return if (text.isBlank()) emptyList() else listOf(
                RawBlock(if (tag.startsWith("h")) BlockKind.Heading else BlockKind.Paragraph, text),
            )
        }
        val result = mutableListOf<RawBlock>()
        var cursor = 0
        val kind = if (tag.startsWith("h")) BlockKind.Heading else BlockKind.Paragraph
        images.forEach { image ->
            val before = clean(content.substring(cursor, image.range.first))
            if (before.isNotBlank()) result += RawBlock(kind, before)
            val tagText = image.value
            val src = extractImageSrc(tagText)
            if (src.isNotEmpty()) {
                val alt = altAttr.find(tagText)?.groupValues?.get(1)?.trim().orEmpty()
                result += RawBlock(BlockKind.Image, normalizeAngles(alt), resolveImageUrl(src, chapterUrl))
            }
            cursor = image.range.last + 1
        }
        val after = clean(content.substring(cursor))
        if (after.isNotBlank()) result += RawBlock(kind, after)
        return result
    }

    private fun extractImageSrc(tagText: String): String {
        val primary = srcAttr.find(tagText)?.let {
            (it.groupValues[1].ifEmpty { it.groupValues[2] }).replace("&amp;", "&").trim()
        }.orEmpty()
        if (primary.isNotEmpty() && !primary.startsWith("data:image/svg", ignoreCase = true)) {
            return primary
        }
        val lazy = lazySrcAttr.findAll(tagText)
            .map { (it.groupValues[1].ifEmpty { it.groupValues[2] }).replace("&amp;", "&").trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("data:image/svg", ignoreCase = true) }
        return lazy ?: primary
    }

    private fun resolveImageUrl(src: String, chapterUrl: String): String {
        if (src.startsWith("http://") || src.startsWith("https://") ||
            src.startsWith("data:") || src.startsWith("file:") || src.startsWith("content:")
        ) return src
        if (src.startsWith("//")) return "https:$src"
        if (!chapterUrl.startsWith("http://") && !chapterUrl.startsWith("https://")) return src
        return runCatching { URI(chapterUrl).resolve(src).toString() }.getOrDefault(src)
    }

    private fun stripScriptStyle(html: String): String =
        if (html.contains("<script", ignoreCase = true) || html.contains("<style", ignoreCase = true)) {
            scriptStyle.replace(html, " ")
        } else {
            html
        }

    private fun clean(raw: String): String {
        val withBreaks = if ('<' in raw) brTag.replace(raw, "\n") else raw
        val withoutTags = if ('<' in withBreaks) stripTags(withBreaks) else withBreaks
        val decoded = if ('&' in withoutTags) decodeEntities(withoutTags) else withoutTags
        return normalizeAngles(decoded)
            .lines()
            .joinToString("\n") { it.replace(spaces, " ").trim() }
            .trim()
    }

    private fun stripTags(text: String): String {
        val withoutDeclarations = declaration.replace(text, "")
        val withoutKnown = knownTag.replace(withoutDeclarations, "")
        val withoutClosing = closingTag.replace(withoutKnown, "")
        return attributedTag.replace(withoutClosing, "")
    }

    private fun decodeEntities(text: String): String = entity.replace(text) { match ->
        val value = match.groupValues[1]
        val decoded = when {
            value.startsWith("#x", ignoreCase = true) ->
                decodeCodePoint(value.drop(2).toIntOrNull(16))
            value.startsWith("#") ->
                decodeCodePoint(value.drop(1).toIntOrNull())
            else -> HtmlEntities.decode(value)
        }
        // An unknown reference must never reach TTS as "ampersand foo
        // semicolon": drop it, the whitespace pass then tidies the line.
        decoded ?: " "
    }

    private fun decodeCodePoint(codePoint: Int?): String? {
        if (codePoint == null) return null
        if (!Character.isValidCodePoint(codePoint)) return null
        if (codePoint in 0xD800..0xDFFF) return null
        if (codePoint < 0x20 && codePoint != 0x09 && codePoint != 0x0A && codePoint != 0x0D) return null
        if (codePoint in 0x7F..0x9F) return null
        if (codePoint in 0xFDD0..0xFDEF) return null
        val low = codePoint and 0xFFFF
        if (low == 0xFFFE || low == 0xFFFF) return null
        return StringBuilder().appendCodePoint(codePoint).toString()
    }
}
