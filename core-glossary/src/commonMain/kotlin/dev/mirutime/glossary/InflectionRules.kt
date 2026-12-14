package dev.mirutime.glossary

enum class TurkishCaseSuffix {
    ACCUSATIVE,
    DATIVE,
    LOCATIVE,
    ABLATIVE,
    GENITIVE,
    INSTRUMENTAL,
    PLURAL,
}

/**
 * Validated morphological inflection rules.
 *
 * Covers Russian/Ukrainian case endings, Turkish vowel harmony and apostrophe
 * suffixes, and the regular number/possessive suffixes of the Latin-script
 * targets (English, Spanish, Portuguese, French, German, Dutch, Italian).
 * Languages outside that list return `false` rather than guessing unvalidated
 * endings: Arabic breaks plurals by changing the stem (`كتاب` -> `كتب`) and is
 * left to observed surfaces instead.
 */
object InflectionRules {
    private val TurkishVowels = setOf('a', 'e', 'ı', 'i', 'o', 'ö', 'u', 'ü')
    private val FrontVowels = setOf('e', 'i', 'ö', 'ü')
    private val RoundedVowels = setOf('o', 'ö', 'u', 'ü')
    private val UnroundedFront = setOf('e', 'i')
    private val UnroundedBack = setOf('a', 'ı')
    private val RoundedBack = setOf('o', 'u')
    private val VoicelessConsonants = setOf('f', 's', 't', 'k', 'ç', 'ş', 'h', 'p')
    private val ApostropheRegex = Regex("['’ʼ]")

    private val TurkishCaseEndings = setOf(
        // Accusative / 3sg possessive
        "ı", "i", "u", "ü", "yı", "yi", "yu", "yü", "nı", "ni", "nu", "nü", "sı", "si", "su", "sü",
        // Dative
        "a", "e", "ya", "ye", "na", "ne",
        // Locative
        "da", "de", "ta", "te", "nda", "nde",
        // Ablative
        "dan", "den", "tan", "ten", "ndan", "nden",
        // Genitive
        "ın", "in", "un", "ün", "nın", "nin", "nun", "nün",
        // Instrumental
        "la", "le", "yla", "yle",
        // Plural + optional basic case
        "lar", "ler", "ları", "leri", "lara", "lere", "larda", "lerde", "lardan", "lerden", "ların", "lerin",
    )

    /** Regular number/possessive suffixes that are safe to accept as a guess. */
    private val SimpleSuffixEndings: Map<String, Set<String>> = mapOf(
        // Possessive `'s` and the plural `-s`/`-es`.
        "en" to setOf("s", "es", "'s", "\u2019s"),
        "es" to setOf("s", "es"),
        "pt" to setOf("s", "es"),
        // French plurals are `-s` or `-x`; internal changes (`cheval` -> `chevaux`)
        // stay uncovered.
        "fr" to setOf("s", "x"),
        // German plurals (Wikipedia: -e/-en/-er/-s/-n, or nothing), the
        // genitive `-(e)s`, and `-nen` for feminine `-in` nouns; Dutch plural
        // is `-en` or `-s`.
        "de" to setOf("s", "es", "n", "en", "e", "er", "nen"),
        "nl" to setOf("s", "en"),
        // Italian plurals drop the final vowel first (`spada` -> `spade`), and
        // `-ca`/`-ga` keep a hard `h` (`amica` -> `amiche`).
        "it" to setOf("e", "i", "he", "che", "ghe"),
    )

    /** Languages whose inflections this object can validate. */
    val InflectedLanguages: Set<String> =
        setOf("ru", "uk", "tr") + SimpleSuffixEndings.keys

    private val Whitespace = Regex("\\s+")

    /** Stem used for substring matching when the full form is not present. */
    fun stemFor(baseForm: String, targetLang: String): String {
        val clean = sanitizeTermText(baseForm).trim().lowercase()
        val lang = normalizeLanguageTag(targetLang).substringBefore('-')
        if (lang == "ru" || lang == "uk") return russianStems(clean).lastOrNull() ?: clean
        return simpleStem(clean, lang)
    }

    /** Italian plurals attach to the stem left after the final vowel. */
    private fun simpleStem(clean: String, lang: String): String {
        if (lang != "it") return clean
        val last = clean.lastOrNull() ?: return clean
        return if (last in ItalianVowels && clean.length > 3) clean.dropLast(1) else clean
    }

    private val ItalianVowels = setOf('a', 'e', 'i', 'o')

    fun isValidInflectedSurface(
        baseForm: String,
        surface: String,
        targetLang: String,
    ): Boolean {
        val cleanBase = sanitizeTermText(baseForm).trim()
        val cleanSurface = sanitizeTermText(surface).trim()
        if (cleanBase.isEmpty() || cleanSurface.isEmpty()) return false

        val lang = normalizeLanguageTag(targetLang).substringBefore('-')
        if (lang == "ru" || lang == "uk") {
            return isValidRussianInflectedSurface(cleanBase, cleanSurface)
        }
        if (lang in SimpleSuffixEndings) {
            return isValidSimpleInflectedSurface(cleanBase, cleanSurface, lang)
        }
        if (lang != "tr") return false

        val lowerBase = turkishLower(cleanBase)
        val lowerSurface = turkishLower(cleanSurface)
        if (lowerSurface == lowerBase) return true

        val stems = candidateStems(lowerBase)
        for (stem in stems) {
            if (!lowerSurface.startsWith(stem)) continue
            val tail = lowerSurface.substring(stem.length)
            if (tail.isEmpty()) return true
            val hasApostrophe = tail.first() in charArrayOf('\'', '\u2019', '\u02BC')
            val suffix = if (hasApostrophe) tail.drop(1) else tail
            if (suffix.isEmpty() || suffix !in TurkishCaseEndings) continue
            // Consonant softening only occurs without apostrophe before vowel-initial suffixes.
            val softened = stem != lowerBase
            if (softened && (hasApostrophe || suffix.first() !in TurkishVowels)) continue
            if (isHarmonicTurkishSuffix(lowerBase, suffix)) return true
        }
        return false
    }

    fun formatTurkishApostropheSuffix(
        baseForm: String,
        suffix: TurkishCaseSuffix,
    ): String {
        val clean = sanitizeTermText(baseForm).trim()
        if (clean.isEmpty()) return clean
        val lower = turkishLower(clean)
        val lastChar = lower.last()
        val endsInVowel = lastChar in TurkishVowels
        val lastVowel = lastVowelOf(lower) ?: 'e'
        val isFront = lastVowel in FrontVowels
        val highVowel = highHarmonyVowel(lastVowel)
        val lowVowel = if (isFront) 'e' else 'a'
        val endsVoiceless = !endsInVowel && lastChar in VoicelessConsonants

        val ending = when (suffix) {
            TurkishCaseSuffix.ACCUSATIVE -> if (endsInVowel) "y$highVowel" else "$highVowel"
            TurkishCaseSuffix.DATIVE -> if (endsInVowel) "y$lowVowel" else "$lowVowel"
            TurkishCaseSuffix.LOCATIVE -> "${if (endsVoiceless) 't' else 'd'}$lowVowel"
            TurkishCaseSuffix.ABLATIVE -> "${if (endsVoiceless) 't' else 'd'}${lowVowel}n"
            TurkishCaseSuffix.GENITIVE -> if (endsInVowel) "n${highVowel}n" else "${highVowel}n"
            TurkishCaseSuffix.INSTRUMENTAL -> if (endsInVowel) "yl$lowVowel" else "l$lowVowel"
            TurkishCaseSuffix.PLURAL -> "l${lowVowel}r"
        }
        return "$clean'$ending"
    }

    private val RussianEndings = setOf(
        "а", "я", "у", "ю", "е", "ы", "и", "о",
        "ой", "ей", "ом", "ем", "ах", "ях", "ам", "ям",
        "ов", "ев", "ий", "ый", "ая", "ое", "ые", "ие",
        "ого", "его", "ому", "ему", "ыми", "ими", "ью", "ия", "ию",
    )

    /**
     * Endings safe to guess for a *form not seen in the text*: singular cases
     * only. Plural genitive (`-ов`) and adjectival endings turn a name into a
     * different word (`Иван` inside `Иванов`), which the reader must not
     * underline.
     */
    private val RussianGuessedEndings = setOf(
        "а", "я", "у", "ю", "е", "ы", "и", "о",
        "ой", "ей", "ом", "ем", "ью",
    )

    /**
     * Strict check for a surface the glossary has never observed: the tail must
     * be a singular case ending. Observed variants keep using
     * [isValidInflectedSurface], which accepts plurals.
     */
    fun isValidGuessedSurface(
        baseForm: String,
        surface: String,
        targetLang: String,
    ): Boolean {
        val lang = normalizeLanguageTag(targetLang).substringBefore('-')
        // Turkish validation is already suffix-exact, so a guessed surface uses
        // the same rules; without this the stem matcher compiled nothing usable.
        if (lang == "tr") return isValidInflectedSurface(baseForm, surface, targetLang)
        if (lang in SimpleSuffixEndings) {
            return isValidSimpleInflectedSurface(
                sanitizeTermText(baseForm).trim(),
                sanitizeTermText(surface).trim(),
                lang,
            )
        }
        if (lang != "ru" && lang != "uk") return false
        val b = sanitizeTermText(baseForm).trim().lowercase()
        val s = sanitizeTermText(surface).trim().lowercase()
        if (b.isEmpty() || s.isEmpty()) return false
        if (b == s) return true
        val bt = b.split(Regex("\\s+"))
        val st = s.split(Regex("\\s+"))
        if (bt.size != st.size) return false
        return bt.indices.all { i -> russianTokenMatches(bt[i], st[i], RussianGuessedEndings) }
    }

    /**
     * Conservative Russian/Ukrainian surface check: same token count, and every
     * token either equals the base token or is the base stem plus a known case
     * ending. Soft sign is treated as part of the stem (`Юнь` ~ `Юня`).
     */
    private fun isValidRussianInflectedSurface(base: String, surface: String): Boolean {
        val b = base.lowercase().trim()
        val s = surface.lowercase().trim()
        if (b.isEmpty() || s.isEmpty()) return false
        if (b == s) return true
        val bt = b.split(Regex("\\s+"))
        val st = s.split(Regex("\\s+"))
        if (bt.size != st.size) return false
        return bt.indices.all { i -> russianTokenMatches(bt[i], st[i], RussianEndings) }
    }

    /**
     * Same token count, every token but the last identical, and the last one is
     * the base stem plus a known number/possessive suffix.
     */
    private fun isValidSimpleInflectedSurface(
        base: String,
        surface: String,
        lang: String,
    ): Boolean {
        val endings = SimpleSuffixEndings[lang] ?: return false
        val b = base.lowercase()
        val s = surface.lowercase()
        if (b.isEmpty() || s.isEmpty()) return false
        if (b == s) return true
        val bt = b.split(Whitespace).filter { it.isNotBlank() }
        val st = s.split(Whitespace).filter { it.isNotBlank() }
        if (bt.size != st.size) return false
        return bt.indices.all { i -> simpleTokenMatches(bt[i], st[i], lang, endings) }
    }

    /** One token: identical, or the base stem plus a known suffix. */
    private fun simpleTokenMatches(
        base: String,
        surface: String,
        lang: String,
        endings: Set<String>,
    ): Boolean {
        if (base == surface) return true
        val stem = simpleStem(base, lang)
        if (stem.isEmpty() || !surface.startsWith(stem)) return false
        return surface.substring(stem.length) in endings
    }

    private fun russianTokenMatches(
        base: String,
        surface: String,
        endings: Set<String>,
    ): Boolean {
        if (base == surface) return true
        for (stem in russianStems(base)) {
            if (stem.length < 3 && base.length > 3) continue
            if (stem.length < 2 || !surface.startsWith(stem)) continue
            val tail = surface.substring(stem.length)
            if (tail.isEmpty() || tail in endings) return true
        }
        return false
    }

    /**
     * Russian nouns drop their final vowel (`Медуза` -> `Медуз-ы`) and feminine
     * forms swap it; stems are tried longest first.
     */
    private fun russianStems(base: String): List<String> {
        val stems = ArrayList<String>(3)
        stems += base
        if (base.endsWith("ь")) stems += base.dropLast(1)
        val last = base.lastOrNull()
        if (last != null && last in RussianVowels && base.length > 3) stems += base.dropLast(1)
        return stems
    }

    private val RussianVowels = setOf('а', 'я', 'о', 'е', 'ы', 'и', 'у', 'ю')

    private fun candidateStems(lowerBase: String): List<String> {
        val list = ArrayList<String>(2)
        list += lowerBase
        val softened = softenFinalStop(lowerBase)
        if (softened != lowerBase) list += softened
        return list
    }

    private fun softenFinalStop(stem: String): String {
        if (stem.length < 2) return stem
        val softenedLast = when (stem.last()) {
            'p' -> 'b'
            'ç' -> 'c'
            't' -> 'd'
            'k' -> 'ğ'
            else -> return stem
        }
        return stem.dropLast(1) + softenedLast
    }

    private fun isHarmonicTurkishSuffix(lowerBase: String, suffix: String): Boolean {
        val lastBaseChar = lowerBase.last()
        val lastBaseVowel = lastVowelOf(lowerBase) ?: return true
        val baseFront = lastBaseVowel in FrontVowels
        val firstSuffixVowel = suffix.firstOrNull { it in TurkishVowels } ?: return true
        val suffixFront = firstSuffixVowel in FrontVowels
        if (baseFront != suffixFront) return false

        val c0 = suffix.first()
        val endsInVowel = lastBaseChar in TurkishVowels
        // Buffer letters and bare vowel-initial suffixes must match stem finality:
        // y/s/n-genitive buffers only attach to vowel-final stems; bare vowel-initial
        // suffixes only attach to consonant-final stems; bare nouns take y-acc, not n-acc.
        if (c0 == 'y' && !endsInVowel) return false
        if (c0 == 's' && !endsInVowel) return false
        if (c0 == 'n') {
            if (!endsInVowel) return false
            if (suffix in setOf("nı", "ni", "nu", "nü")) return false
        }
        if (c0 in TurkishVowels && endsInVowel) return false

        // Consonant assimilation check for d/t-initial suffixes without possessive buffer.
        if (c0 == 't' && (endsInVowel || lastBaseChar !in VoicelessConsonants)) {
            return false
        }
        if (c0 == 'd' && lastBaseChar in VoicelessConsonants) {
            return false
        }
        // High-vowel harmony check when suffix starts with (or buffer +) high vowel.
        val expectedHigh = highHarmonyVowel(lastBaseVowel)
        val unbuffered = if (suffix.length >= 2 && suffix[0] in charArrayOf('y', 'n', 's') && suffix[1] in TurkishVowels) {
            suffix[1]
        } else if (suffix[0] in TurkishVowels) {
            suffix[0]
        } else {
            null
        }
        if (unbuffered != null && unbuffered in setOf('ı', 'i', 'u', 'ü')) {
            return unbuffered == expectedHigh
        }
        return true
    }

    private fun highHarmonyVowel(lastVowel: Char): Char = when (lastVowel) {
        in UnroundedBack -> 'ı'
        in UnroundedFront -> 'i'
        in RoundedBack -> 'u'
        else -> 'ü'
    }

    private fun lastVowelOf(lower: String): Char? =
        lower.lastOrNull { it in TurkishVowels }

    private fun turkishLower(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            sb.append(
                when (ch) {
                    'I' -> 'ı'
                    'İ' -> 'i'
                    else -> ch.lowercaseChar()
                },
            )
        }
        return ApostropheRegex.replace(sb.toString(), "'")
    }
}
