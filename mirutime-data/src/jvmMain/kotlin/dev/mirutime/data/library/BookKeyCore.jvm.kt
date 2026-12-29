package dev.mirutime.data.library

import dev.mirutime.core.reader.decodeBookKey
import dev.mirutime.core.reader.libraryBookKey as coreLibraryBookKey

internal actual fun decodeLibraryBookKeyCore(key: String): BookIdentity? =
    decodeBookKey(key)?.let { BookIdentity(it.installId, it.url) }

internal actual fun encodeLibraryBookKeyCore(installId: String, url: String): String =
    coreLibraryBookKey(installId, url)
