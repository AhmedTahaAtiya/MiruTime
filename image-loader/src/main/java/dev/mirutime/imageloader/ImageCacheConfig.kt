package dev.mirutime.imageloader

import java.io.File

// One place for the image cache bounds: the app has exactly one ImageLoader,
// so these numbers are the whole image-cache budget.
object ImageCacheConfig {
    const val DIR_NAME = "image_cache"
    // 24 MB is the bound the app shipped with; a change here is a product
    // decision, not a tuning knob. The cache moved from cacheDir to filesDir,
    // so the old installd cache-quota reason no longer binds, but the size and
    // the behaviour it produced stay identical.
    const val DISK_CACHE_BYTES = 24L * 1024 * 1024
    // 512 MB of covers on a 2 GB device was competing with a 900 MB engine; 12% keeps covers
    // warm without reserving a fifth of RAM for images the reader never revisits.
    const val MEMORY_CACHE_PERCENT = 0.12
    const val CROSSFADE_MS = 300
    // 2 bytes/pixel instead of 4: twice as many covers in the memory cache.
    const val RGB565 = true
    const val HARDWARE_BITMAPS = true

    // Durable on purpose: a cold start in airplane mode must still render the
    // covers/icons the last session loaded.
    fun cacheDir(filesDir: File): File = File(filesDir, DIR_NAME)

    // Only 2xx bodies belong in the image cache: a cached 404/text placeholder
    // would otherwise outlive every retry.
    fun isCacheableStatus(code: Int): Boolean = code in 200..299

    // Only real image bodies (or unknown Content-Type) belong in the cache;
    // HTML/text/JSON/XML error pages and AVIF (may be undecodable) must never
    // poison the image cache across retries.
    fun isCacheableContentType(contentType: String?): Boolean {
        val type = contentType?.substringBefore(';')?.trim()?.lowercase() ?: return true
        if (type.isEmpty()) return true
        if (type == "image/avif") return false
        if (type.startsWith("image/")) return true
        return type == "application/octet-stream"
    }
}
