package dev.mirutime.app.features.book.data

import android.content.Context
import android.content.SharedPreferences
import dev.mirutime.data.library.bookKeyInstallId
import dev.mirutime.data.library.bookKeyUrl
import dev.mirutime.data.library.libraryBookKey
import java.net.URI
import java.net.URLDecoder

// Maps a bookUrl to the plugin (sourceId) that serves it, plus its display
// title. The book route carries only the bookUrl, and the shell header reads a
// title synchronously, so both need a lookup that survives process death:
// Android restores the navigation back stack after the process is killed.
// Populated by Finder when a catalogue/search page is mapped and by the book
// provider on load.
object PluginBookIndex {
    // Plugin searches run concurrently; every map/prefs access goes through this
    // lock. SharedPreferences reads are in-memory and apply() only enqueues the
    // disk write, so nothing slow is held under the lock.
    private val lock = Any()
    private val sourceByBook = LinkedHashMap<String, String>()
    private val titleByBook = LinkedHashMap<String, String>()
    private val ambiguousRawUrls = LinkedHashSet<String>()
    private var prefs: SharedPreferences? = null

    fun attach(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            prefs = context.applicationContext.getSharedPreferences(PrefsName, Context.MODE_PRIVATE)
        }
    }

    fun put(bookUrl: String, sourceId: String) {
        if (bookUrl.isBlank() || sourceId.isBlank()) return
        synchronized(lock) {
            val previous = sourceByBook[bookUrl] ?: prefs?.getString("$SourcePrefix$bookUrl", null)
            if (isRawUrl(bookUrl) && !previous.isNullOrBlank() && previous != sourceId) {
                markAmbiguousLocked(bookUrl)
            }
            boundedPut(sourceByBook, bookUrl, sourceId)
            prefs?.edit()?.putString("$SourcePrefix$bookUrl", sourceId)?.apply()
        }
    }

    fun sourceFor(bookUrl: String): String? = synchronized(lock) {
        sourceByBook[bookUrl] ?: prefs?.getString("$SourcePrefix$bookUrl", null)
    }

    // A route may carry an opaque BookKey. Its embedded installId is the
    // source, so a cold index still resolves the right plugin.
    fun sourceForBook(bookKey: String): String? =
        sourceFor(bookKey) ?: bookKeyInstallId(bookKey)

    fun putTitle(bookUrl: String, title: String) {
        if (bookUrl.isBlank() || title.isBlank()) return
        synchronized(lock) {
            boundedPut(titleByBook, bookUrl, title)
            prefs?.edit()?.putString("$TitlePrefix$bookUrl", title)?.apply()
        }
    }

    /** True when a raw URL itself is already recorded as ambiguous. */
    fun isAmbiguousTitle(bookUrl: String): Boolean = synchronized(lock) {
        if (!isRawUrl(bookUrl)) return false
        ambiguousRawUrls.contains(bookUrl) ||
            prefs?.getBoolean("$AmbiguousPrefix$bookUrl", false) == true
    }

    private fun isRawUrl(bookUrl: String): Boolean = bookKeyUrl(bookUrl) == bookUrl

    private fun markAmbiguousLocked(bookUrl: String) {
        if (ambiguousRawUrls.size >= MaxEntries) {
            ambiguousRawUrls.firstOrNull()?.let { oldest ->
                ambiguousRawUrls.remove(oldest)
                prefs?.edit()?.remove("$AmbiguousPrefix$oldest")?.apply()
            }
        }
        ambiguousRawUrls += bookUrl
        prefs?.edit()?.putBoolean("$AmbiguousPrefix$bookUrl", true)?.apply()
    }

    fun titleFor(bookUrl: String): String? = synchronized(lock) {
        titleByBook[bookUrl] ?: prefs?.getString("$TitlePrefix$bookUrl", null)
    }

    /**
     * Indexed title only (never a URL fallback): checks the route value, its
     * decoded URL and the library key for the known source.
     */
    fun titleForBook(bookUrl: String): String? {
        if (bookUrl.isBlank()) return null
        if (isAmbiguousTitle(bookUrl)) return null
        titleFor(bookUrl)?.takeIf { it.isNotBlank() }?.let { return it }
        val actualUrl = bookKeyUrl(bookUrl)
        if (actualUrl != bookUrl) {
            if (isAmbiguousTitle(actualUrl)) return null
            titleFor(actualUrl)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        val installId = sourceForBook(bookUrl) ?: return null
        val key = libraryBookKey(installId, actualUrl)
        if (key == bookUrl) return null
        return titleFor(key)?.takeIf { it.isNotBlank() }
    }

    // Synchronous header/screen title: the cached plugin title wins; a miss
    // falls back to a readable URL label, never a synthesized "Untitled".
    fun displayTitle(bookUrl: String): String {
        val actualUrl = bookKeyUrl(bookUrl)
        return titleFor(bookUrl)?.takeIf { it.isNotBlank() }
            ?: titleFor(actualUrl)?.takeIf { it.isNotBlank() }
            ?: urlDisplayTitle(actualUrl).ifBlank {
                actualUrl.substringAfter("://").ifBlank { actualUrl }
            }
    }

    // Test seam / full reset.
    fun clear() = synchronized(lock) {
        sourceByBook.clear()
        titleByBook.clear()
        ambiguousRawUrls.clear()
        prefs?.edit()?.clear()?.apply()
    }

    // Caller must hold [lock].
    private fun boundedPut(map: LinkedHashMap<String, String>, key: String, value: String) {
        if (key !in map && map.size >= MaxEntries) {
            map.keys.firstOrNull()?.let(map::remove)
        }
        map[key] = value
    }
}

private const val PrefsName = "plugin_book_index"
private const val SourcePrefix = "s:"
private const val TitlePrefix = "t:"
private const val AmbiguousPrefix = "a:"
private const val MaxEntries = 500

// Last readable path segment of an http(s) URL: decoded, separators turned
// into spaces. Empty for local/content/file URLs (they have no useful slug).
internal fun urlDisplayTitle(url: String): String {
    val scheme = url.substringBefore(':', "").lowercase()
    if (scheme != "http" && scheme != "https") return ""
    val uri = runCatching { URI(url) }.getOrNull() ?: return ""
    val segment = uri.path.orEmpty()
        .split('/')
        .lastOrNull { it.isNotBlank() }
        ?: return uri.host.orEmpty()
    val label = runCatching { URLDecoder.decode(segment, "UTF-8") }
        .getOrDefault(segment)
        .replace('-', ' ')
        .replace('_', ' ')
        .trim()
    return label.ifBlank { uri.host.orEmpty() }
}
