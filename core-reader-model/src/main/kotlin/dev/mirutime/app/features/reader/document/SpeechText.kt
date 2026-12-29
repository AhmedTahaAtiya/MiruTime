package dev.mirutime.app.features.reader.document

/** Why a block is not worth speaking. Diagnostic surface for tests and logs. */
enum class NoiseReason {
    EMPTY,
    DECORATION,
    DIVIDER,
    STATUS_PANEL,
    CHAT_LOG,
    STATUS_LINE,
}

/**
 * Text-only speech filter: decides which blocks are pure noise (dividers,
 * frames, litRPG status panels, chat logs) and masks decoration/whitespace so
 * the engine never speaks symbols.
 *
 * [mask] keeps the original length: removed chars become spaces. Chunk offsets
 * therefore still point at the real characters in [ReaderBlock.original] (or in
 * the translated string), so TTS highlighting and stored cursors stay valid.
 */
object SpeechText {

    private const val ESC = '\u001B'
    private const val BEL = '\u0007'
    private const val CSI_C1 = '\u009B'
    private const val OSC_C1 = '\u009D'
    private const val DCS_C1 = '\u0090'
    private const val SOS_C1 = '\u0098'
    private const val ST_C1 = '\u009C'
    private const val PM_C1 = '\u009E'
    private const val APC_C1 = '\u009F'
    private const val KEYCAP = '\u20E3'
    private const val VS16 = '\uFE0F'

    /** Payload bound for OSC/DCS/etc., so a stray introducer never eats a paragraph. */
    private const val MAX_STRING_SEQUENCE = 512

    /** Null when the block carries something worth speaking. */
    fun noiseReason(text: String): NoiseReason? {
        // ANSI sequences must not break line/status/divider shapes. Only ANSI
        // is blanked here: masking emoji/symbols first would turn prose like
        // "He said: 5 😀" into a stat line and silence it.
        val lines = maskAnsiCopy(text).lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return NoiseReason.EMPTY
        if (lines.all { TextStructure.isDecorationOnly(it) }) return NoiseReason.DECORATION
        if (lines.all { TextStructure.isStatusDividerLine(it) || TextStructure.isRepeatedCharDivider(it) }) {
            return NoiseReason.DIVIDER
        }
        val contents = lines.map(::stripEdges).filter { it.isNotEmpty() }
        if (lines.size >= 2 && contents.isNotEmpty()) {
            val values = contents.map { TextStructure.strictStatusValue(it) }
            val hasNumber = values.any { value ->
                value != null && value.any { it.isDigit() || it == '/' || it == '%' }
            }
            if (values.all { it != null } && hasNumber) return NoiseReason.STATUS_PANEL
            if (contents.all { TextStructure.isLogPrefixLine(it) }) return NoiseReason.CHAT_LOG
        }
        if (lines.size == 1) {
            val value = contents.singleOrNull()
                ?.let { TextStructure.strictStatusValue(it) }
                ?: return null
            if (TextStructure.isStatValue(value)) return NoiseReason.STATUS_LINE
        }
        return null
    }

    fun isNoiseBlock(text: String): Boolean = noiseReason(text) != null

    /** Same-length copy with ANSI, silent code points, whitespace controls and edge decoration blanked. */
    fun mask(text: String): String {
        if (text.isEmpty()) return text
        val chars = text.toCharArray()
        // Order matters: ANSI/silent first so wrapped edge decoration is still stripped.
        maskSilent(chars)
        var start = 0
        while (start <= chars.size) {
            val newline = text.indexOf('\n', start)
            val end = if (newline < 0) chars.size else newline
            stripEdgeRun(chars, start, end, leading = true)
            stripEdgeRun(chars, start, end, leading = false)
            start = end + 1
        }
        for (index in chars.indices) {
            if (isWhitespaceControl(chars[index])) chars[index] = ' '
        }
        return String(chars)
    }

    private fun maskAnsiCopy(text: String): String {
        if (text.isEmpty()) return text
        val chars = text.toCharArray()
        maskAnsi(chars)
        return String(chars)
    }

    /** Blanks ANSI escape sequences and speech-silent code points in place. */
    private fun maskSilent(chars: CharArray) {
        maskAnsi(chars)
        var index = 0
        while (index < chars.size) {
            val keycap = keycapLength(chars, index)
            if (keycap > 0) {
                // Whole keycap sequence, leading digit/#/* included, else "1" is spoken.
                blank(chars, index, index + keycap)
                index += keycap
                continue
            }
            val codePoint = Character.codePointAt(chars, index)
            val count = Character.charCount(codePoint)
            if (TextStructure.isSpeechSilentCodePoint(codePoint)) {
                // A supplementary code point is two UTF-16 units; blank both to keep length.
                blank(chars, index, index + count)
            }
            index += count
        }
    }

    /** Length of `[0-9#*] FE0F? 20E3` starting at [index], or 0. */
    private fun keycapLength(chars: CharArray, index: Int): Int {
        val base = chars[index]
        if (base !in '0'..'9' && base != '#' && base != '*') return 0
        var next = index + 1
        if (next < chars.size && chars[next] == VS16) next++
        return if (next < chars.size && chars[next] == KEYCAP) next + 1 - index else 0
    }

    private fun maskAnsi(chars: CharArray) {
        var index = 0
        while (index < chars.size) {
            index = when (chars[index]) {
                ESC -> maskEscape(chars, index)
                CSI_C1 -> maskCsi(chars, index, index + 1)
                OSC_C1 -> maskStringSequence(chars, index, index + 1, belTerminated = true)
                DCS_C1, SOS_C1, PM_C1, APC_C1 ->
                    maskStringSequence(chars, index, index + 1, belTerminated = false)
                else -> index + 1
            }
        }
    }

    private fun maskEscape(chars: CharArray, start: Int): Int {
        val next = start + 1
        if (next >= chars.size) {
            blank(chars, start, next)
            return next
        }
        return when (chars[next]) {
            '[' -> maskCsi(chars, start, next + 1)
            ']' -> maskStringSequence(chars, start, next + 1, belTerminated = true)
            'P', 'X', '^', '_' -> maskStringSequence(chars, start, next + 1, belTerminated = false)
            else -> maskSingleEscape(chars, start, next)
        }
    }

    /** CSI: introducer + params 0x30..0x3F* + intermediates 0x20..0x2F* + final 0x40..0x7E. */
    private fun maskCsi(chars: CharArray, start: Int, scanFrom: Int): Int {
        var i = scanFrom
        while (i < chars.size && chars[i] in '\u0030'..'\u003F') i++
        while (i < chars.size && chars[i] in '\u0020'..'\u002F') i++
        if (i < chars.size && chars[i] in '\u0040'..'\u007E') {
            blank(chars, start, i + 1)
            return i + 1
        }
        // Incomplete/malformed: mask only the recognized prefix (never crosses \n or \r).
        blank(chars, start, i)
        return i
    }

    /** Single ESC: ESC + intermediates 0x20..0x2F* + final 0x30..0x7E; otherwise just ESC. */
    private fun maskSingleEscape(chars: CharArray, start: Int, scanFrom: Int): Int {
        var i = scanFrom
        while (i < chars.size && chars[i] in '\u0020'..'\u002F') i++
        if (i < chars.size && chars[i] in '\u0030'..'\u007E') {
            blank(chars, start, i + 1)
            return i + 1
        }
        blank(chars, start, scanFrom)
        return scanFrom
    }

    /** OSC/DCS/SOS/PM/APC payload until BEL (OSC only), ST, newline or the length limit. */
    private fun maskStringSequence(
        chars: CharArray,
        start: Int,
        scanFrom: Int,
        belTerminated: Boolean,
    ): Int {
        val limit = minOf(chars.size, start + MAX_STRING_SEQUENCE)
        var i = scanFrom
        while (i < limit) {
            val ch = chars[i]
            if (ch == '\n' || ch == '\r') break
            if (belTerminated && ch == BEL) {
                blank(chars, start, i + 1)
                return i + 1
            }
            if (ch == ST_C1) {
                blank(chars, start, i + 1)
                return i + 1
            }
            if (ch == ESC && i + 1 < limit && chars[i + 1] == '\\') {
                blank(chars, start, i + 2)
                return i + 2
            }
            i++
        }
        // Unclosed/stretched: mask only what was recognized before the break or limit.
        blank(chars, start, i)
        return i
    }

    private fun blank(chars: CharArray, from: Int, to: Int) {
        for (index in from until to) chars[index] = ' '
    }

    private fun stripEdges(line: String): String {
        val chars = line.toCharArray()
        stripEdgeRun(chars, 0, chars.size, leading = true)
        stripEdgeRun(chars, 0, chars.size, leading = false)
        return String(chars).trim()
    }

    private fun stripEdgeRun(chars: CharArray, from: Int, to: Int, leading: Boolean) {
        var start = from
        var end = to
        if (leading) {
            while (start < end && chars[start].isWhitespace()) start++
            var runEnd = start
            while (runEnd < end && TextStructure.isEdgeDecoration(chars[runEnd])) runEnd++
            if (isDecorationRun(chars, start, runEnd)) {
                for (index in start until runEnd) chars[index] = ' '
            }
        } else {
            while (end > start && chars[end - 1].isWhitespace()) end--
            var runStart = end
            while (runStart > start && TextStructure.isEdgeDecoration(chars[runStart - 1])) runStart--
            if (isDecorationRun(chars, runStart, end)) {
                for (index in runStart until end) chars[index] = ' '
            }
        }
    }

    /** Three or more decoration glyphs, or a single frame char wrapping a line. */
    private fun isDecorationRun(chars: CharArray, from: Int, to: Int): Boolean {
        val length = to - from
        if (length >= 3) return true
        return length == 1 && TextStructure.isFrameCodePoint(chars[from].code)
    }

    private fun isWhitespaceControl(ch: Char): Boolean = when (ch) {
        '\r', '\n', '\t', '\u00A0', '\u200B', '\u200C', '\u200D', '\uFEFF' -> true
        else -> false
    }
}
