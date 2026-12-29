package dev.mirutime.core.reader

/**
 * Canonical identity of one book for session/route guards and log lookups.
 *
 * Routes carry either an opaque library BookKey (`miru-book:v1:<install>:<url>`)
 * or a raw URL. The same URL under two plugin installs is a different book, so
 * comparisons must keep the install id when the key carries one.
 */
private const val LIBRARY_BOOK_KEY_PREFIX = "miru-book:v1:"
private const val HEX = "0123456789abcdef"

data class DecodedBookKey(val installId: String, val url: String)

fun decodeBookKey(raw: String): DecodedBookKey? {
    if (!raw.startsWith(LIBRARY_BOOK_KEY_PREFIX)) return null
    val payload = raw.removePrefix(LIBRARY_BOOK_KEY_PREFIX)
    val sep = payload.indexOf(':')
    if (sep <= 0) return null
    val install = hexDecode(payload.substring(0, sep)) ?: return null
    val url = hexDecode(payload.substring(sep + 1)) ?: return null
    if (install.isBlank() || url.isBlank()) return null
    return DecodedBookKey(install, url)
}

fun bookKeyUrl(raw: String): String = decodeBookKey(raw)?.url ?: raw

fun bookKeyInstallId(raw: String): String? = decodeBookKey(raw)?.installId

fun libraryBookKey(installId: String, url: String): String {
    if (installId.isBlank() || url.startsWith(LIBRARY_BOOK_KEY_PREFIX)) return url
    return LIBRARY_BOOK_KEY_PREFIX + hexEncode(installId) + ":" + hexEncode(url)
}

/**
 * True when two route/document identifiers name the same book. A route key
 * matches the raw URL it encodes, while a shared URL under two install ids
 * stays distinct when both sides carry an install id.
 */
fun sameBookKey(first: String?, second: String?): Boolean {
    if (first.isNullOrBlank() || second.isNullOrBlank()) return false
    if (first == second) return true
    val a = decodeBookKey(first)
    val b = decodeBookKey(second)
    return when {
        a != null && b != null -> a.installId == b.installId && a.url == b.url
        a != null -> a.url == second
        b != null -> b.url == first
        else -> false
    }
}

private fun hexEncode(value: String): String = buildString(value.length * 2) {
    for (byte in value.encodeToByteArray()) {
        val v = byte.toInt() and 0xff
        append(HEX[v ushr 4])
        append(HEX[v and 0x0f])
    }
}

private fun hexDecode(value: String): String? {
    if (value.length % 2 != 0) return null
    val bytes = ByteArray(value.length / 2)
    for (index in bytes.indices) {
        val high = value[index * 2].hexDigit() ?: return null
        val low = value[index * 2 + 1].hexDigit() ?: return null
        bytes[index] = ((high shl 4) or low).toByte()
    }
    return bytes.toString(Charsets.UTF_8)
}

private fun Char.hexDigit(): Int? = when (this) {
    in '0'..'9' -> this - '0'
    in 'a'..'f' -> this - 'a' + 10
    in 'A'..'F' -> this - 'A' + 10
    else -> null
}
