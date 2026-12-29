package dev.mirutime.feature.reader.ui

import android.content.Context
import android.graphics.Typeface
import androidx.compose.ui.text.font.AndroidFont
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontLoadingStrategy
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import dev.mirutime.core.log.MiruLog
import java.io.File
import java.io.FileNotFoundException
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** MIME types accepted by the custom font picker (TTF/OTF/ZIP). */
val ReaderFontMimeTypes: Array<String> = arrayOf(
    "font/ttf",
    "font/otf",
    "application/x-font-ttf",
    "application/x-font-otf",
    "application/vnd.ms-opentype",
    "application/font-sfnt",
    "application/zip",
    "application/x-zip-compressed",
    "application/x-zip",
    "application/octet-stream",
)

/** Resolved reading or app font; [customLoaded] is true only for a usable custom file. */
data class ResolvedFont(val family: FontFamily, val customLoaded: Boolean)

// A FontListFontFamily entry that serves an already loaded Typeface. Using
// Font(file) would defer the disk read to the first frame's loadBlocking;
// FontFamily(Typeface) would ignore weight/style and skip Compose synthesis.
private class PreloadedTypefaceFont(
    val preloadedTypeface: Typeface,
    override val weight: FontWeight,
    override val style: FontStyle = FontStyle.Normal,
) : AndroidFont(
    FontLoadingStrategy.Blocking,
    PreloadedTypefaceLoader,
    FontVariation.Settings(weight, style),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PreloadedTypefaceFont) return false
        return preloadedTypeface == other.preloadedTypeface &&
            weight == other.weight &&
            style == other.style
    }

    override fun hashCode(): Int {
        var result = preloadedTypeface.hashCode()
        result = 31 * result + weight.hashCode()
        result = 31 * result + style.hashCode()
        return result
    }

    override fun toString(): String =
        "PreloadedTypefaceFont(weight=$weight, style=$style)"
}

private object PreloadedTypefaceLoader : AndroidFont.TypefaceLoader {
    override fun loadBlocking(context: Context, font: AndroidFont): Typeface? =
        (font as? PreloadedTypefaceFont)?.preloadedTypeface

    override suspend fun awaitLoad(context: Context, font: AndroidFont): Typeface? =
        (font as? PreloadedTypefaceFont)?.preloadedTypeface
}

/**
 * Reader font choices: the three generic families plus every family the
 * device declares in its fonts.xml files. Android has no public API that
 * returns system family names together with a renderable Typeface, so the
 * families are read from the same XML files the platform uses.
 *
 * System choices are stored with a [SystemPrefix] so a stale key from another
 * device can never be mistaken for a built-in family.
 */
object ReaderFontCatalog {
    private const val SystemPrefix = "sys:"

    private val GenericKeys = listOf("serif", "sans-serif", "monospace")

    // Only used when no fonts.xml could be read; these are the platform names
    // that exist on stock Android and are resolved by Typeface.create().
    private val FallbackKeys = listOf(
        "serif",
        "sans-serif",
        "monospace",
        "sans-serif-condensed",
        "sans-serif-light",
        "sans-serif-medium",
        "sans-serif-black",
        "sans-serif-thin",
        "casual",
        "cursive",
        "serif-monospace",
        "sans-serif-smallcaps",
    )

    private val KnownLabels = mapOf(
        "serif" to "Serif",
        "sans-serif" to "Sans Serif",
        "monospace" to "Monospace",
    )

    private val FontXmlPaths = listOf(
        "/system/etc/fonts.xml",
        "/system_ext/etc/fonts.xml",
        "/product/etc/fonts.xml",
        "/vendor/etc/fonts.xml",
        "/odm/etc/fonts.xml",
        "/data/fonts/files/fonts.xml",
    )

    private val FamilyRegex = Regex("""<family\b[^>]*\bname\s*=\s*["']([^"']+)["']""")
    private val AliasRegex = Regex("""<alias\b[^>]*\bname\s*=\s*["']([^"']+)["']""")

    @Volatile
    private var cached: List<String>? = null

    /** The three built-in choices shown before the system list finishes loading. */
    fun legacyOptions(): List<String> = GenericKeys

    fun systemKey(name: String): String = "$SystemPrefix$name"

    fun systemName(key: String): String? = knownSystemName(key, cached)

    /**
     * Once the catalog is loaded, a key from another device is unknown and
     * must fall back to Serif instead of Typeface.create's silent default.
     */
    internal fun knownSystemName(key: String, known: List<String>?): String? {
        if (!key.startsWith(SystemPrefix)) return null
        if (known != null && key !in known) return null
        return key.removePrefix(SystemPrefix).takeIf { it.isNotBlank() }
    }

    /** Maps old saved keys onto the canonical family names. */
    fun canonicalKey(key: String): String {
        if (key.startsWith(SystemPrefix)) return key
        return when (key.lowercase(Locale.ROOT)) {
            "sans" -> "sans-serif"
            "mono" -> "monospace"
            else -> key
        }
    }

    fun displayName(key: String): String {
        val raw = systemName(key) ?: canonicalKey(key)
        KnownLabels[raw]?.let { return it }
        return raw
            .split(' ', '-', '_')
            .filter { it.isNotEmpty() }
            .joinToString(" ") { word ->
                word.replaceFirstChar { char ->
                    if (char.isLowerCase()) char.titlecase(Locale.ROOT) else char.toString()
                }
            }
    }

    suspend fun load(): List<String> = withContext(Dispatchers.IO) {
        cached?.let { return@withContext it }
        val parsed = FontXmlPaths.flatMap { path ->
            runCatching { parseFamilyNames(File(path).readText()) }
                .onFailure { error ->
                    // Optional vendor paths are absent on many devices.
                    if (error !is FileNotFoundException) {
                        MiruLog.w(
                            "reader",
                            "font-xml failed path=$path class=${error::class.simpleName}",
                        )
                    }
                }
                .getOrDefault(emptyList())
        }
        val names = mergeNames(parsed)
        val keys = names.map { name -> if (name in GenericKeys) name else systemKey(name) }
        cached = keys
        MiruLog.event("reader", "font-catalog", "families" to keys.size)
        keys
    }

    /**
     * Resolves a stored font key. A preloaded custom file wins; otherwise the
     * generic/system key decides, and an unknown or stale key falls back to
     * [fallback] instead of Typeface.create's silent default face.
     *
     * Never touches disk: call [preloadCustomFont] before relying on a custom path.
     */
    fun resolveFont(
        key: String,
        customFontPath: String? = null,
        fallback: FontFamily = FontFamily.Serif,
    ): ResolvedFont {
        if (customFontPath != null) {
            cachedCustomFontFamily(customFontPath)?.let { return ResolvedFont(it, customLoaded = true) }
        }
        val family = when (canonicalKey(key)) {
            "sans", "sans-serif" -> FontFamily.SansSerif
            "mono", "monospace" -> FontFamily.Monospace
            "serif" -> FontFamily.Serif
            else -> systemName(key)?.let(::systemFontFamily) ?: fallback
        }
        return ResolvedFont(family, customLoaded = false)
    }

    /** Family only; the reader keeps its Serif fallback. */
    fun fontFamily(
        key: String,
        customFontPath: String? = null,
        fallback: FontFamily = FontFamily.Serif,
    ): FontFamily = resolveFont(key, customFontPath, fallback).family

    // Weights the UI and reader actually request. DeviceFontFamilyName keeps
    // the family in Compose's resolver so Android picks the real weight and
    // Compose can synthesize the missing ones instead of reusing one Typeface.
    private val UiFontWeights = listOf(
        FontWeight.Normal,
        FontWeight.Medium,
        FontWeight.SemiBold,
        FontWeight.Bold,
    )

    private val systemFontCache = mutableMapOf<String, FontFamily>()

    private fun systemFontFamily(name: String): FontFamily = synchronized(systemFontCache) {
        if (systemFontCache.size >= 8) systemFontCache.clear()
        systemFontCache.getOrPut(name) {
            val familyName = DeviceFontFamilyName(name)
            FontFamily(UiFontWeights.map { weight -> Font(familyName, weight = weight) })
        }
    }

    // Cache the loaded file font by path only: every import stores a unique
    // UUID path and replacing the font deletes the old file, so a path never
    // changes contents. An unreadable or missing file caches null and falls
    // back to the chosen built-in family instead of crashing the reader.
    private val customFontCache = mutableMapOf<String, FontFamily?>()

    private fun cachedCustomFontFamily(path: String): FontFamily? =
        synchronized(customFontCache) { customFontCache[path] }

    /** Loads and caches a custom font off the main thread for [resolveFont]. */
    suspend fun preloadCustomFont(path: String?): FontFamily? {
        val family = path?.let { withContext(Dispatchers.IO) { loadCustomFontFamily(it) } }
        if (path != null) {
            MiruLog.event("reader", "font-preload", "loaded" to (family != null))
        }
        return family
    }

    private fun loadCustomFontFamily(path: String): FontFamily? {
        return synchronized(customFontCache) {
            if (customFontCache.containsKey(path)) return@synchronized customFontCache[path]
            val file = File(path)
            // Validate/read the file once on the IO thread; the descriptor
            // serves the already loaded Typeface so the frame never reads it
            // again. Typeface.Builder.build() returns null for an unreadable
            // file; createFromFile() silently returns Typeface.DEFAULT instead.
            // A single custom file leaves Medium as Normal and lets Compose
            // synthesize Bold for weights >= SemiBold — the accepted limit of
            // one user-provided file.
            val typeface = if (file.isFile) {
                runCatching { Typeface.Builder(file).build() }.getOrNull()
            } else {
                null
            }
            val family = typeface?.let {
                FontFamily(PreloadedTypefaceFont(it, FontWeight.Normal))
            }
            if (customFontCache.size >= 8) customFontCache.clear()
            customFontCache[path] = family
            family
        }
    }

    internal fun parseFamilyNames(xml: String): List<String> {
        val families = FamilyRegex.findAll(xml).map { it.groupValues[1] }
        val aliases = AliasRegex.findAll(xml).map { it.groupValues[1] }
        return dedupe((families + aliases).mapNotNull(::normalizeName).toList())
    }

    internal fun mergeNames(parsed: List<String>): List<String> {
        var names = dedupe(GenericKeys + parsed.mapNotNull(::normalizeName))
        if (names.size <= GenericKeys.size) {
            names = dedupe(names + FallbackKeys)
        }
        val generic = GenericKeys.filter { it in names }
        val rest = names
            .filterNot { it in GenericKeys }
            .sortedWith(String.CASE_INSENSITIVE_ORDER)
        return generic + rest
    }

    private fun normalizeName(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return canonicalKey(trimmed)
    }

    private fun dedupe(names: List<String>): List<String> {
        val seen = mutableSetOf<String>()
        return names.filter { seen.add(it.lowercase(Locale.ROOT)) }
    }
}
