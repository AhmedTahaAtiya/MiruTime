package dev.mirutime.app.features.reader.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechTextTest {

    // --- Noise detection -------------------------------------------------

    @Test
    fun `decorative dividers are not spoken`() {
        val dividers = listOf(
            "***",
            "******",
            "===",
            "----",
            "──────",
            "━━━━━━",
            "═════",
            "* * *",
            "• • •",
            "╔══════════╗",
            "💀💀💀",
        )
        dividers.forEach { assertTrue("expected noise: $it", SpeechText.isNoiseBlock(it)) }
    }

    @Test
    fun `litrpg status panels are not spoken`() {
        val panels = listOf(
            "Name: Kaito\nLevel: 12\nHP: 120/150",
            "Имя: Кайто\nУровень: 12\nHP: 120 / 150",
            "生命值: 120\n魔法值: 30",
            "╔════════════╗\n║ HP: 120    ║\n╚════════════╝",
            "HP: 120 / MP: 30\nAttack: 14 / Defense: 9",
        )
        panels.forEach { assertTrue("expected noise: $it", SpeechText.isNoiseBlock(it)) }
    }

    @Test
    fun `chat and log blocks are not spoken`() {
        val logs = listOf(
            "[12:34] Alice: hi\n[12:35] Bob: yo",
            "<Alice> hi there\n<Bob> hello",
            "⟨Alice⟩ hi there\n⟨Bob⟩ hello",
            "**Alice** hi\n**Bob** hello",
        )
        logs.forEach { assertTrue("expected noise: $it", SpeechText.isNoiseBlock(it)) }
    }

    @Test
    fun `single status lines are skipped only when they are stats`() {
        assertEquals(NoiseReason.STATUS_LINE, SpeechText.noiseReason("HP: 120 / MP: 30"))
        assertEquals(NoiseReason.STATUS_LINE, SpeechText.noiseReason("Уровень: 12"))
        assertNull(SpeechText.noiseReason("Том 2: Начало"))
        assertNull(SpeechText.noiseReason("Часть 1: Побег"))
        assertNull(SpeechText.noiseReason("Chapter 5: The Return"))
    }

    @Test
    fun `prose is always spoken`() {
        val prose = listOf(
            "Она остановилась. Ветер стих.",
            "He said: run.",
            "Поле: зелёное, трава высокая.",
            "— Не шути, — сказал он.",
            "Глава 1",
            "Шёл дождь.\nОн шёл всю ночь.",
            "HP was low, but he kept going.",
            "1\n2\n3",
        )
        prose.forEach {
            assertFalse("must stay speech: $it", SpeechText.isNoiseBlock(it))
            assertNull(SpeechText.noiseReason(it))
        }
    }

    @Test
    fun `framed prose is not skipped`() {
        val framed = "╔══════╗\n║ Он вошёл в комнату. ║\n╚══════╝"
        assertNull(SpeechText.noiseReason(framed))
    }

    // --- Masking ---------------------------------------------------------

    @Test
    fun `mask keeps length and character positions`() {
        val text = "*** Hello. ***"
        val masked = SpeechText.mask(text)

        assertEquals(text.length, masked.length)
        assertEquals("    Hello.    ", masked)
        assertEquals(text.indexOf("Hello"), masked.indexOf("Hello"))
    }

    @Test
    fun `mask blanks newlines and edge frames`() {
        assertEquals("a b", SpeechText.mask("a\nb"))
        assertEquals("a  b", SpeechText.mask("a\r\nb"))
        assertEquals("  HP: 120  ", SpeechText.mask("║ HP: 120 ║"))
    }

    @Test
    fun `mask leaves plain prose untouched`() {
        assertEquals("Hello world.", SpeechText.mask("Hello world."))
        assertEquals("— Не шути.", SpeechText.mask("— Не шути."))
    }

    // --- Speech-silent code points and ANSI ------------------------------

    private fun codePoints(vararg values: Int): String {
        val builder = StringBuilder()
        values.forEach { builder.appendCodePoint(it) }
        return builder.toString()
    }

    private fun assertMasked(input: String, expected: String) {
        val masked = SpeechText.mask(input)
        assertEquals("length must be preserved for: $input", input.length, masked.length)
        assertEquals("masked mismatch", expected, masked)
    }

    @Test
    fun `emoji variants in the middle of a sentence are masked`() {
        val grin = codePoints(0x1F600)
        val family = codePoints(0x1F468, 0x200D, 0x1F469, 0x200D, 0x1F467)
        val tone = codePoints(0x1F44D, 0x1F3FD)
        val flag = codePoints(0x1F1FA, 0x1F1F8)
        val mahjong = codePoints(0x1F004)
        val keycap = "1\uFE0F\u20E3"
        val bareKeycap = "1\u20E3"

        assertEquals("Привет    мир.", SpeechText.mask("Привет $grin мир."))
        assertMasked("Привет $grin мир.", "Привет " + " ".repeat(grin.length) + " мир.")
        assertMasked("A${family}B", "A" + " ".repeat(family.length) + "B")
        assertMasked("A${tone}B", "A" + " ".repeat(tone.length) + "B")
        assertMasked("A${flag}B", "A" + " ".repeat(flag.length) + "B")
        assertMasked("A${mahjong}B", "A  B")
        assertMasked("A${keycap}B", "A" + " ".repeat(keycap.length) + "B")
        assertMasked("A${bareKeycap}B", "A" + " ".repeat(bareKeycap.length) + "B")
        assertMasked(keycap, " ".repeat(keycap.length))
        assertTrue(SpeechText.mask(keycap).isBlank())
    }

    @Test
    fun `BMP emoji pictographs frames and arrows are masked`() {
        val bmpEmoji = "\u00A9\u00AE\u2122\u2139\u24C2\u203C\u2049\u3030\u303D\u3297\u3299\u2934\u2935"
        assertMasked("A${bmpEmoji}B", "A" + " ".repeat(bmpEmoji.length) + "B")

        val symbols = "\u2605\u25C6\u231A\u23F0\u2192\u27F6\u27F0\u2900\u2B00\u2500\u2591\u2702\u2728"
        assertMasked("A${symbols}B", "A" + " ".repeat(symbols.length) + "B")
    }

    @Test
    fun `variation selectors after CJK leave a space without shifting positions`() {
        // Length-preserving compromise: the selector becomes a space, not dropped.
        val masked = SpeechText.mask("漢\uFE0F字")
        assertEquals(3, masked.length)
        assertEquals("漢 字", masked)
        assertEquals('漢', masked[0])
        assertEquals('字', masked[2])
    }

    @Test
    fun `invisible and control characters are masked`() {
        assertMasked("a\u0000\u0001\u0007\u001Fb", "a" + " ".repeat(4) + "b")
        assertMasked("a\u007F\u0085\u008Fb", "a" + " ".repeat(3) + "b")
        assertMasked("сло\u00ADво", "сло во")
        val silent = listOf(
            "\u034F", "\u061C", "\u115F", "\u1160", "\u180B", "\u180E",
            "\u200B", "\u200C", "\u200D", "\u200E", "\u200F",
            "\u2028", "\u202A", "\u202C", "\u202E",
            "\u2060", "\u2066", "\u2069",
            "\u3164", "\uFEFF", "\uFFA0",
        )
        silent.forEach { ch -> assertMasked("A${ch}B", "A B") }
        assertMasked("a\tb\nc\rd", "a b c d")
        assertMasked("a\u00A0b", "a b")
    }

    @Test
    fun `unpaired surrogates are masked one unit each`() {
        assertMasked("a\uD800b", "a b")
        assertMasked("a\uDC00b", "a b")
        assertMasked("A\uD800\uD800B", "A  B")
    }

    @Test
    fun `ANSI CSI sequences are masked length-preserving`() {
        assertMasked("\u001B[31mRed\u001B[0m", "     Red    ")
        assertMasked("\u009B31mRed\u009B0m", "    Red   ")
        assertEquals("Red", SpeechText.mask("\u001B[31mRed\u001B[0m").trim())
    }

    @Test
    fun `ANSI OSC and DCS sequences stop at ST or newline`() {
        assertMasked("\u001B]0;title\u0007Text", " ".repeat(10) + "Text")

        val oscSt = "\u001B]8;;https://example.test\u001B\\Text"
        assertEquals(oscSt.length, SpeechText.mask(oscSt).length)
        assertEquals("Text", SpeechText.mask(oscSt).trim())

        val dcs = "\u001BPpayload\u001B\\Text"
        assertEquals(dcs.length, SpeechText.mask(dcs).length)
        assertEquals("Text", SpeechText.mask(dcs).trim())

        listOf("\u001BP", "\u001BX", "\u001B^", "\u001B_").forEach { introducer ->
            val input = "A${introducer}payload\u001B\\B"
            assertMasked(input, "A" + " ".repeat(introducer.length + "payload".length + 2) + "B")
        }

        val c1 = "\u009D0;title\u009C\u0090payload\u009CText"
        assertEquals(c1.length, SpeechText.mask(c1).length)
        assertEquals("Text", SpeechText.mask(c1).trim())
    }

    @Test
    fun `C1 SOS PM and APC payloads are masked until ST`() {
        listOf("\u0098", "\u009E", "\u009F").forEach { c1 ->
            val stC1 = "A${c1}payload\u009CB"
            assertMasked(stC1, "A" + " ".repeat(c1.length + "payload".length + 1) + "B")
            val escSt = "A${c1}payload\u001B\\B"
            assertMasked(escSt, "A" + " ".repeat(c1.length + "payload".length + 2) + "B")
            val unclosed = "A${c1}payload\nB"
            val masked = SpeechText.mask(unclosed)
            assertEquals(unclosed.length, masked.length)
            assertEquals("A" + " ".repeat(c1.length + "payload".length + 1) + "B", masked)
        }
    }

    @Test
    fun `unclosed OSC does not swallow the rest of the paragraph`() {
        val text = "\u001B]0;title\nText остаётся."
        val masked = SpeechText.mask(text)
        assertEquals(text.length, masked.length)
        assertEquals(" ".repeat(10) + "Text остаётся.", masked)

        // Bounded: a long unclosed payload is masked only up to the limit.
        val long = "\u001B]" + "a".repeat(600)
        val maskedLong = SpeechText.mask(long)
        assertEquals(long.length, maskedLong.length)
        assertEquals(" ".repeat(512) + "a".repeat(long.length - 512), maskedLong)
    }

    @Test
    fun `single ESC follows escape grammar without eating the next char when invalid`() {
        assertMasked("\u001B(BText", "   Text")
        assertMasked("abc\u001B", "abc ")
        assertMasked("a\u001B\tb", "a  b")
        assertMasked("a\u001Bbc", "a  c") // ESC + 'b' is a two-byte escape sequence
    }

    @Test
    fun `edge decoration wrapped in ANSI is still stripped`() {
        val text = "\u001B[31m*** Text ***\u001B[0m"
        val masked = SpeechText.mask(text)
        assertEquals(text.length, masked.length)
        assertEquals("Text", masked.trim())
        assertEquals(text.indexOf("Text"), masked.indexOf("Text"))
    }

    @Test
    fun `noise detection ignores ANSI and silent characters`() {
        assertEquals(
            NoiseReason.STATUS_PANEL,
            SpeechText.noiseReason("\u001B[1mHP: 120\u001B[0m\nMP: 30"),
        )
        assertEquals(
            NoiseReason.DIVIDER,
            SpeechText.noiseReason("\u001B[31m....\u001B[0m"),
        )
        assertTrue(SpeechText.isNoiseBlock("\u001B[31m---\u001B[0m"))
        assertEquals(
            NoiseReason.CHAT_LOG,
            SpeechText.noiseReason("\u001B[2m[12:34] Alice: hi\u001B[0m\n[12:35] Bob: yo"),
        )
        assertEquals(
            NoiseReason.STATUS_LINE,
            SpeechText.noiseReason("\u001B[33mHP: 120 / MP: 30\u001B[0m"),
        )
    }

    @Test
    fun `prose with trailing symbol after a number stays spoken`() {
        listOf("Он сказал: 5 😀", "Ответ: 42 →", "Уровень: 12 ©").forEach { text ->
            assertNull("must stay speech: $text", SpeechText.noiseReason(text))
            assertFalse("must stay speech: $text", SpeechText.isNoiseBlock(text))
        }
        assertMasked("Он сказал: 5 😀", "Он сказал: 5   ")
    }

    @Test
    fun `malformed CSI and string-sequence edge cases stay bounded`() {
        assertMasked("\u001B[31\nText", "     Text")
        assertMasked("\u001B[31Пtext", "    Пtext")
        assertMasked("\u001B]0;title\u009CText", " ".repeat(10) + "Text")
        assertMasked("\u001B]0;a\u001B[31mb\u0007Text", " ".repeat(12) + "Text")
        assertMasked("\u001BPpay\u0007load\u001B\\Text", " ".repeat(12) + "Text")
    }

    @Test
    fun `keycap masks only complete sequences`() {
        assertMasked("A#B", "A#B")
        assertMasked("A*B", "A*B")
        assertMasked("A1\uFE0FB", "A1 B")
        assertMasked("A#\uFE0F\u20E3B", "A" + " ".repeat(3) + "B")
        assertMasked("A*\u20E3B", "A  B")
    }

    @Test
    fun `emoji-only blocks are masked and in-range decoration is skipped`() {
        val mahjong = "\uD83C\uDC04" // U+1F004, outside DECORATIVE_RANGES
        assertEquals("  ", SpeechText.mask(mahjong))
        assertNull(SpeechText.noiseReason(mahjong))
        assertTrue(SpeechText.mask("😀✨").isBlank())
        assertEquals(NoiseReason.DECORATION, SpeechText.noiseReason("😀✨"))
    }

    @Test
    fun `ordinary text punctuation math CJK and Arabic are untouched`() {
        val samples = listOf(
            "Привет, мир! Глава 1: «Начало» — (2026).",
            "Он замолчал… И ушёл.",
            "Hello, world! It's 42 \"quoted\" — fine...",
            "∑ x ≤ ∞ ∈ ℝ, ∀ y: 2200–22FF",
            "你好，世界！「引用」漢字仮名",
            "한국어 텍스트",
            "مرحبا بالعالم",
            "م" + "\u064F" + "ح" + "\u064E" + "م" + "\u0651" + "\u064E" + "د",
        )
        samples.forEach { text ->
            assertEquals("must stay unchanged: $text", text, SpeechText.mask(text))
        }
    }
}
