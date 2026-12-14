package dev.mirutime.glossary

/**
 * Lightweight offline morphology clustering.
 *
 * Groups regular case/affix inflections (e.g. Cyrillic cases, Turkish apostrophe
 * suffixes, English possessives/plurals) under one canonical `voteGroupKey`
 * without requiring heavy external NLP dictionaries, while enforcing a strict
 * minimum stem length (`>= 3`) so short words like `Дух`/`Духовный` or
 * `King`/`Kingdom` are never merged.
 */
object MorphologyCluster {
    private const val MIN_STEM_LENGTH = 3
    private val ApostropheChars = charArrayOf('\'', '\u2019', '\u02BC')

    private val TurkishApostropheSuffix = Regex(
        "['’ʼ](?:[ny]?[ıiuü]n|[ny]?[ıiuü]|[ny]?[ae]|n?d[ae]n?|l[ae]r(?:[ıi]?[mn]?)?)$",
        RegexOption.IGNORE_CASE,
    )
    private val EnglishPossessive = Regex("['’ʼ]s?$", RegexOption.IGNORE_CASE)
    private val OuterPunctuation = Regex("^[\\p{P}\\p{S}\\s]+|[\\p{P}\\p{S}\\s]+$")
    private val Whitespace = Regex("\\s+")

    // Longest-first Russian/Slavic nominal endings (1–2 chars, or 3-char oblique plural).
    private val CyrillicSuffixes = listOf(
        "ями", "ами", "ого", "его", "ому", "ему", "ыми", "ими",
        "ов", "ев", "ей", "ам", "ям", "ах", "ях", "ом", "ем", "ой", "ей", "ую", "юю",
        "а", "я", "у", "ю", "ы", "и", "е", "о",
    )

    private val LatinSuffixes = listOf("es", "s")

    fun voteGroupKey(text: String, targetLang: String): String {
        val clean = OuterPunctuation.replace(sanitizeTermText(text), "")
        if (clean.isEmpty()) return ""
        val primaryLang = normalizeLanguageTag(targetLang).substringBefore('-')

        val stripped = when (primaryLang) {
            "tr" -> TurkishApostropheSuffix.replace(clean, "")
            "en" -> EnglishPossessive.replace(clean, "")
            else -> clean.trimEnd(*ApostropheChars)
        }

        val tokens = stripped.lowercase().split(Whitespace).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return clean.lowercase()

        val clustered = tokens.mapIndexed { index, token ->
            val isLast = index == tokens.lastIndex
            stemToken(token, primaryLang, isHeadOrTail = isLast || tokens.size <= 2)
        }
        return clustered.joinToString(" ")
    }

    private fun stemToken(token: String, primaryLang: String, isHeadOrTail: Boolean): String {
        if (token.any { it.isCjkLike() }) return token
        if (token.length < 4) return token

        val hasCyrillic = token.any { it in '\u0400'..'\u04FF' }
        val hasLatin = token.any { it in 'a'..'z' }

        if (hasCyrillic) {
            for (suffix in CyrillicSuffixes) {
                if (token.endsWith(suffix)) {
                    val stemLen = token.length - suffix.length
                    // Guard against collapsing derivational adjectives (Дух -> Духовный)
                    // or short roots: require stem >= 3 and only trim 1-2 char case endings
                    // unless word is clearly long (>= 7).
                    if (stemLen >= MIN_STEM_LENGTH && (suffix.length <= 2 || token.length >= 7)) {
                        return token.substring(0, stemLen)
                    }
                }
            }
            // Russian/Ukrainian soft sign is not a case ending, but it is the only
            // difference between surface forms such as "Юнь" and "Юня" after ending
            // stripping. Keep the stem comparison tolerant of it.
            if (token.endsWith("ь") && token.length - 1 >= MIN_STEM_LENGTH) {
                return token.dropLast(1)
            }
            return token
        }

        if (hasLatin && isHeadOrTail) {
            if (primaryLang == "tr") {
                val noApostrophe = TurkishApostropheSuffix.replace(token, "")
                if (noApostrophe.length >= MIN_STEM_LENGTH) return noApostrophe
            }
            for (suffix in LatinSuffixes) {
                if (token.endsWith(suffix)) {
                    val stemLen = token.length - suffix.length
                    if (stemLen >= MIN_STEM_LENGTH + 1) {
                        return token.substring(0, stemLen)
                    }
                }
            }
        }
        return token
    }
}
