package dev.mirutime.glossary

/** One word as produced by an offline platform segmenter. */
data class TermToken(
    val text: String,
    val start: Int,
    val end: Int,
    val pos: String? = null,
)

/** Platform boundary source (ICU/BreakIterator, Kuromoji/Nori, or a test stub). */
fun interface TermSegmenter {
    fun tokenize(text: String, language: String): List<TermToken>
}

/** Fallback used by JVM tests and when no platform segmenter is available. */
object RegexTermSegmenter : TermSegmenter {
    private val words = Regex("[\\p{L}\\p{N}]+")

    override fun tokenize(text: String, language: String): List<TermToken> =
        words.findAll(text).map { m -> TermToken(m.value, m.range.first, m.range.last + 1) }.toList()
}
