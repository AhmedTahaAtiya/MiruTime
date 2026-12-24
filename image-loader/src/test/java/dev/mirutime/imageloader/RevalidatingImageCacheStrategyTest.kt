package dev.mirutime.imageloader

import coil3.annotation.ExperimentalCoilApi
import coil3.network.CacheStrategy
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.NetworkResponseBody
import coil3.request.Options
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoilApi::class)
class RevalidatingImageCacheStrategyTest {
    private val options = Options(android.content.ContextWrapper(null))
    private val request = NetworkRequest(url = "https://cdn.example/page.webp")

    @Test
    fun `no-store response skips disk cache when no prior cache entry is open`() = runTest {
        val response = NetworkResponse(
            code = 200,
            headers = NetworkHeaders.Builder()
                .set("Content-Type", "image/webp")
                .set("Cache-Control", "private, no-store")
                .build(),
            body = NetworkResponseBody(Buffer().write(byteArrayOf(1, 2, 3))),
        )

        val result = RevalidatingImageCacheStrategy.write(
            cacheResponse = null,
            networkRequest = request,
            networkResponse = response,
            options = options,
        )

        assertEquals(CacheStrategy.WriteResult.DISABLED, result)
    }

    @Test
    fun `no-store response closes prior cache snapshot with null body`() = runTest {
        val cached = NetworkResponse(
            code = 200,
            headers = NetworkHeaders.Builder().set("Content-Type", "image/webp").build(),
        )
        val response = NetworkResponse(
            code = 200,
            headers = NetworkHeaders.Builder()
                .set("Content-Type", "image/webp")
                .set("Cache-Control", "no-store")
                .build(),
            body = NetworkResponseBody(Buffer().write(byteArrayOf(1, 2, 3))),
        )

        val result = RevalidatingImageCacheStrategy.write(
            cacheResponse = cached,
            networkRequest = request,
            networkResponse = response,
            options = options,
        )

        assertNotNull(result.response)
        assertNull(result.response?.body)
    }
}
