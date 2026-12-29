package dev.mirutime.data.library

/**
 * Stable identity of a library work. One plugin can expose two different
 * novels under the same URL (it may transform the page), so URL alone is not
 * an identity: installId + URL is.
 *
 * UI/routes carry [libraryBookKey] as an opaque string. The data layer and the
 * plugin provider decode it back to installId + real URL at their boundaries.
 */
data class BookIdentity(val installId: String, val url: String)

internal const val LibraryBookKeyPrefix = "miru-book:v1:"

internal expect fun decodeLibraryBookKeyCore(key: String): BookIdentity?

internal expect fun encodeLibraryBookKeyCore(installId: String, url: String): String

fun libraryBookKey(installId: String, url: String): String {
    if (installId.isBlank() || url.startsWith(LibraryBookKeyPrefix)) return url
    return encodeLibraryBookKeyCore(installId, url)
}

fun decodeLibraryBookKey(key: String): BookIdentity? = decodeLibraryBookKeyCore(key)

fun bookKeyUrl(key: String): String = decodeLibraryBookKey(key)?.url ?: key

fun bookKeyInstallId(key: String): String? = decodeLibraryBookKey(key)?.installId
