package dev.mirutime.imageloader

import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.network.httpHeaders
import coil3.request.Options
import java.io.File
import okio.FileSystem
import okio.Path.Companion.toPath

/**
 * Local chapter image file resolved before hitting Coil's network lane or disk cache.
 * Served directly via [ImageSource] so bytes are neither duplicated into `image_cache`
 * nor copied through a heap `ByteArray`.
 */
data class LocalImageFile(
    val file: File,
    val mimeType: String?,
)

typealias LocalImagePort = suspend (url: String, headers: Map<String, String>) -> LocalImageFile?

internal class LocalImageFetcher(
    private val url: String,
    private val options: Options,
    private val localImage: LocalImagePort,
) : Fetcher {
    override suspend fun fetch(): FetchResult? {
        val headers = options.httpHeaders.asMap().mapValues { (_, values) ->
            values.joinToString(", ")
        }
        val local = localImage(url, headers) ?: return null
        return SourceFetchResult(
            source = ImageSource(
                file = local.file.absolutePath.toPath(),
                fileSystem = FileSystem.SYSTEM,
            ),
            mimeType = local.mimeType,
            dataSource = DataSource.DISK,
        )
    }

    class Factory(
        private val localImage: LocalImagePort,
    ) : Fetcher.Factory<Uri> {
        override fun create(
            data: Uri,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher? {
            val scheme = data.scheme ?: return null
            if (!scheme.equals("http", ignoreCase = true) &&
                !scheme.equals("https", ignoreCase = true)
            ) {
                return null
            }
            return LocalImageFetcher(data.toString(), options, localImage)
        }
    }
}
