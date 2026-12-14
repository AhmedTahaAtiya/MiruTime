package dev.mirutime.app.features.glossary.data

import dev.mirutime.glossary.GlossaryPack
import dev.mirutime.glossary.GlossaryPackTerm
import dev.mirutime.glossary.TermCategory
import dev.mirutime.glossary.normalizeLanguageTag
import dev.mirutime.glossary.sanitizeTermText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

sealed interface PackParseResult {
    data class Ok(val pack: GlossaryPack, val warnings: List<String>) : PackParseResult
    data class Err(val reason: PackError) : PackParseResult
}

enum class PackError {
    EMPTY,
    INVALID_JSON,
    MISSING_FROM,
    MISSING_TO,
    NO_TERMS,
}

/**
 * Glossary pack v1 (ADR §6): one language pair per file,
 * `{"glossary":1,"name","from","to","book"?,"terms":{source: translation | {t,v,c,g,n}}}`.
 *
 * Parsed through [JsonElement] rather than a DTO so a malformed term row is a
 * warning instead of a whole-file failure.
 */
object GlossaryImportExport {

    private val CategoryCodes = mapOf(
        "char" to TermCategory.CHARACTER,
        "place" to TermCategory.PLACE,
        "org" to TermCategory.ORGANIZATION,
        "rank" to TermCategory.RANK,
        "item" to TermCategory.ITEM,
        "skill" to TermCategory.TECHNIQUE,
        "concept" to TermCategory.CONCEPT,
        "other" to TermCategory.OTHER,
    )

    fun parse(raw: String): PackParseResult {
        if (raw.isBlank()) return PackParseResult.Err(PackError.EMPTY)
        val root = runCatching { Json.parseToJsonElement(raw) }.getOrNull()
        if (root !is JsonObject) return PackParseResult.Err(PackError.INVALID_JSON)

        val from = normalizeLanguageTag(root.stringOrNull("from"))
        if (from.isEmpty()) return PackParseResult.Err(PackError.MISSING_FROM)
        val to = normalizeLanguageTag(root.stringOrNull("to"))
        if (to.isEmpty()) return PackParseResult.Err(PackError.MISSING_TO)
        val termsObject = root["terms"] as? JsonObject
            ?: return PackParseResult.Err(PackError.NO_TERMS)

        val warnings = ArrayList<String>()
        val terms = ArrayList<GlossaryPackTerm>(termsObject.size)
        for ((rawSource, value) in termsObject) {
            val term = parseTerm(rawSource, value, warnings) ?: continue
            terms += term
        }
        if (terms.isEmpty()) return PackParseResult.Err(PackError.NO_TERMS)

        val name = root.stringOrNull("name")?.trim().orEmpty().ifEmpty { "Glossary" }
        // A non-string or blank book reference is ignored, never fatal.
        val book = root.stringOrNull("book")?.trim()?.takeIf { it.isNotEmpty() }
        return PackParseResult.Ok(
            GlossaryPack(name = name, from = from, to = to, terms = terms, book = book),
            warnings,
        )
    }

    fun encode(pack: GlossaryPack): String = buildJsonObject {
        put("glossary", 1)
        put("name", pack.name)
        put("from", pack.from)
        put("to", pack.to)
        pack.book?.trim()?.takeIf { it.isNotEmpty() }?.let { put("book", it) }
        put(
            "terms",
            buildJsonObject {
                for (term in pack.terms) {
                    val source = sanitizeTermText(term.source)
                    val translation = sanitizeTermText(term.translation)
                    if (source.isEmpty() || translation.isEmpty()) continue
                    val variants = term.variants.map(::sanitizeTermText)
                        .filter { it.isNotEmpty() && it != translation }
                        .distinct()
                    val note = term.note?.let(::sanitizeTermText)?.takeIf { it.isNotEmpty() }
                    val category = term.category?.let(::categoryCode)
                    val gender = term.gender?.let(::sanitizeTermText)?.takeIf { it.isNotEmpty() }
                    if (variants.isEmpty() && note == null && category == null && gender == null) {
                        put(source, translation)
                    } else {
                        put(
                            source,
                            buildJsonObject {
                                put("t", translation)
                                if (variants.isNotEmpty()) {
                                    put("v", JsonArray(variants.map { JsonPrimitive(it) }))
                                }
                                if (category != null) put("c", category)
                                if (gender != null) put("g", gender)
                                if (note != null) put("n", note)
                            },
                        )
                    }
                }
            },
        )
    }.toString()

    private fun parseTerm(
        rawSource: String,
        value: JsonElement,
        warnings: MutableList<String>,
    ): GlossaryPackTerm? {
        val source = sanitizeTermText(rawSource)
        if (source.isEmpty()) {
            warnings += "skipped a blank source"
            return null
        }
        when (value) {
            is JsonPrimitive -> {
                if (!value.isString) {
                    warnings += "skipped '$source': translation is not a string"
                    return null
                }
                val translation = sanitizeTermText(value.content)
                if (translation.isEmpty()) {
                    warnings += "skipped '$source': no translation"
                    return null
                }
                return GlossaryPackTerm(source = source, translation = translation)
            }
            is JsonObject -> {
                val translation = sanitizeTermText(value.stringOrNull("t").orEmpty())
                if (translation.isEmpty()) {
                    warnings += "skipped '$source': no translation"
                    return null
                }
                val variants = (value["v"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }
                    .map(::sanitizeTermText)
                    .filter { it.isNotEmpty() && it != translation }
                    .distinct()
                val rawCategory = value.stringOrNull("c")?.trim()?.lowercase()
                val category = rawCategory?.let { CategoryCodes[it] }
                if (rawCategory != null && category == null) {
                    warnings += "unknown category '$rawCategory' for '$source'"
                }
                val note = value.stringOrNull("n")?.let(::sanitizeTermText)?.takeIf { it.isNotEmpty() }
                val gender = value.stringOrNull("g")?.let(::sanitizeTermText)?.takeIf { it.isNotEmpty() }
                return GlossaryPackTerm(
                    source = source,
                    translation = translation,
                    variants = variants,
                    category = category,
                    gender = gender,
                    note = note,
                )
            }
            else -> {
                warnings += "skipped '$source': translation is neither a string nor an object"
                return null
            }
        }
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun categoryCode(category: TermCategory): String =
        CategoryCodes.entries.first { it.value == category }.key
}
