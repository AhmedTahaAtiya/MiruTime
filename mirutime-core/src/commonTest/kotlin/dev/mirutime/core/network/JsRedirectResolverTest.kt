package dev.mirutime.core.network

import dev.mirutime.core.api.ContentType
import dev.mirutime.core.api.PluginMetadata
import dev.mirutime.core.host.FakeCookieStore
import dev.mirutime.core.host.FakeSystemInfo
import dev.mirutime.core.host.RecordingLogger
import dev.mirutime.core.network.security.SsrfBlockedException
import dev.mirutime.core.network.security.SsrfGuard
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Port of NoveLA's JsRedirectResolverTest (jsoup Document replaced by a
// raw-HTML + base-URL pair — commonMain has no HTML parser).
class JsRedirectResolverTest {

    @Test
    fun `html entity in redirect url is decoded`() {
        val html = """
            <html><body><script>
            window.location.href = '/login-email?next&#x3D;%2Fnovel%2Ffoo%2Fchapter-1';
            </script></body></html>
        """.trimIndent()

        val url = JsRedirectResolver.resolveRedirectUrl(html, "https://example.com/novel/foo/chapter-1")

        assertNotNull(url)
        assertEquals("https://example.com/login-email?next=%2Fnovel%2Ffoo%2Fchapter-1", url)
    }

    @Test
    fun `plain absolute js redirect is resolved`() {
        val html = """
            <html><body><script>
            window.location.href = "https://other.com/real";
            </script></body></html>
        """.trimIndent()

        assertEquals(
            "https://other.com/real",
            JsRedirectResolver.resolveRedirectUrl(html, "https://example.com/loading"),
        )
    }

    @Test
    fun `no redirect returns null`() {
        assertNull(
            JsRedirectResolver.resolveRedirectUrl(
                """<html><body><p>just text</p></body></html>""",
                "https://example.com/chapter-1",
            ),
        )
    }

    @Test
    fun `meta refresh with relative url is resolved`() {
        val html = """
            <html><head>
            <meta http-equiv="refresh" content="0;url=/real-page">
            </head><body></body></html>
        """.trimIndent()

        assertEquals(
            "https://example.com/real-page",
            JsRedirectResolver.resolveRedirectUrl(html, "https://example.com/novel/foo"),
        )
    }

    @Test
    fun `location assign form is resolved`() {
        val html = """
            <html><body><script>
            location.assign('https://other.com/real');
            </script></body></html>
        """.trimIndent()

        assertEquals(
            "https://other.com/real",
            JsRedirectResolver.resolveRedirectUrl(html, "https://example.com/loading"),
        )
    }

    @Test
    fun `self location form is resolved`() {
        val html = """
            <html><body><script>
            self.location = 'https://other.com/real';
            </script></body></html>
        """.trimIndent()

        assertEquals(
            "https://other.com/real",
            JsRedirectResolver.resolveRedirectUrl(html, "https://example.com/loading"),
        )
    }

    @Test
    fun `javascript target is skipped in meta refresh`() {
        val html = """<html><head><meta http-equiv="refresh" content="0;url=javascript:void(0)"></head></html>"""
        assertNull(JsRedirectResolver.resolveRedirectUrl(html, "https://example.com/x"))
    }

    // ScribbleHub's catalog page is a normal 200 content page whose inline
    // analytics contains `location = "..."`; following it corrupted the
    // request with a JSON-escaped query. A big page with text is not a wrapper.
    @Test
    fun `content page with inline location is not a redirect`() {
        val html = "<html><body><h1>Ranking</h1>" +
            "<p>${"real series content ".repeat(200)}</p>" +
            """<script>var x = location = "https://www.scribblehub.com/x?sort=1\u0026pg=";</script>""" +
            "</body></html>"
        assertNull(
            JsRedirectResolver.resolveRedirectUrl(html, "https://www.scribblehub.com/series-ranking/"),
        )
    }

    @Test
    fun `image-only chapter page with inline location is not a redirect`() {
        val html = """
            <html><body>
              <div id="reader"><img src="https://cdn.site/page-1.jpg"/><img src="https://cdn.site/page-2.jpg"/></div>
              <script>function next(){ window.location.href = "https://example.com/login"; }</script>
            </body></html>
        """.trimIndent()
        assertNull(JsRedirectResolver.resolveRedirectUrl(html, "https://example.com/chapter/1"))
    }

    @Test
    fun `unicode escaped query separator is decoded on wrapper redirect`() {
        val html = """<html><body><script>window.location.href = "https://other.com/x?a=1\u0026b=2";</script></body></html>"""
        assertEquals(
            "https://other.com/x?a=1&b=2",
            JsRedirectResolver.resolveRedirectUrl(html, "https://example.com/loading"),
        )
    }

    // ── redirect-flow wiring (RedirectFollower) ──────────────────────────────

    private val metadata = PluginMetadata(
        id = "dev.mirutime.demo",
        name = "Demo",
        baseUrl = "https://example.com",
        contentType = ContentType.NOVEL,
        language = "ru",
        api = 1,
        version = "0.1.0",
        sha256 = "abc",
    )

    private fun client(
        engine: MockEngine,
        logger: RecordingLogger = RecordingLogger(),
        guard: SsrfGuard? = null,
    ) = PluginHttpClient(
        metadata = metadata,
        systemInfo = FakeSystemInfo(),
        cookieStore = FakeCookieStore(),
        logger = logger,
        engine = engine,
        ssrfGuard = guard,
    )

    private fun htmlPage() = headersOf(HttpHeaders.ContentType, "text/html; charset=utf-8")

    @Test
    fun `meta refresh hop is followed with referer`() = runTest {
        var calls = 0
        var hopReferer: String? = null
        val engine = MockEngine { request ->
            calls++
            if (request.url.encodedPath == "/landing") {
                respond(
                    """<html><head><meta http-equiv="refresh" content="0;url=/real"></head></html>""",
                    HttpStatusCode.OK, htmlPage(),
                )
            } else {
                hopReferer = request.headers["Referer"]
                respond("final", HttpStatusCode.OK, htmlPage())
            }
        }

        val response = client(engine).get("demo", "https://example.com/landing")

        assertEquals("final", response.bodyAsText())
        assertEquals(2, calls)
        // NoveLA sets Referer: realUrl on the manual JS hop.
        assertEquals("https://example.com/landing", hopReferer)
    }

    @Test
    fun `js location hop is followed`() = runTest {
        var calls = 0
        val engine = MockEngine { request ->
            calls++
            if (request.url.encodedPath == "/loading") {
                respond(
                    """<html><body><script>window.location.href = "https://example.com/real";</script></body></html>""",
                    HttpStatusCode.OK, htmlPage(),
                )
            } else {
                respond("final", HttpStatusCode.OK, htmlPage())
            }
        }

        val response = client(engine).get("demo", "https://example.com/loading")

        assertEquals("final", response.bodyAsText())
        assertEquals(2, calls)
    }

    // The JS hop must not carry a caller's Authorization to another origin —
    // same hygiene as a 3xx hop.
    @Test
    fun `cross-origin js hop drops authorization`() = runTest {
        var hopAuthorization: String? = null
        var calls = 0
        val engine = MockEngine { request ->
            calls++
            if (request.url.host == "example.com") {
                respond(
                    """<html><body><script>window.location.href = "https://other.com/real";</script></body></html>""",
                    HttpStatusCode.OK, htmlPage(),
                )
            } else {
                hopAuthorization = request.headers[HttpHeaders.Authorization]
                respond("final", HttpStatusCode.OK, htmlPage())
            }
        }

        client(engine).get(
            "demo",
            "https://example.com/loading",
            headers = mapOf(HttpHeaders.Authorization to "Bearer SECRET"),
        )

        assertEquals(2, calls)
        assertNull(hopAuthorization)
    }

    // The same-origin counterpart: a JS hop inside one origin must keep the
    // caller's Authorization — an over-eager clear would silently break
    // authenticated single-origin flows and this side would not notice.
    @Test
    fun `same-origin js hop preserves authorization`() = runTest {
        var hopAuthorization: String? = null
        var calls = 0
        val engine = MockEngine { request ->
            calls++
            if (request.url.encodedPath == "/loading") {
                respond(
                    """<html><body><script>window.location.href = "/real";</script></body></html>""",
                    HttpStatusCode.OK, htmlPage(),
                )
            } else {
                hopAuthorization = request.headers[HttpHeaders.Authorization]
                respond("final", HttpStatusCode.OK, htmlPage())
            }
        }

        client(engine).get(
            "demo",
            "https://example.com/loading",
            headers = mapOf(HttpHeaders.Authorization to "Bearer SECRET"),
        )

        assertEquals(2, calls)
        assertEquals("Bearer SECRET", hopAuthorization)
    }

    // The JS hop re-validates SSRF exactly like a 3xx hop: blocked target is
    // logged as blocked=ssrf and never requested.
    @Test
    fun `ssrf js hop is logged and rejected`() = runTest {
        val logger = RecordingLogger()
        var calls = 0
        val engine = MockEngine {
            calls++
            respond(
                """<html><body><script>window.location.href = "http://127.0.0.1/secret?token=x";</script></body></html>""",
                HttpStatusCode.OK, htmlPage(),
            )
        }

        assertFailsWith<SsrfBlockedException> {
            client(engine, logger, SsrfGuard()).get("demo", "https://example.com/loading")
        }

        assertEquals(1, calls)
        val line = logger.lines.single { "event=redirect" in it }
        assertTrue("blocked=ssrf" in line, line)
        assertTrue("next=http://127.0.0.1/secret" in line, line)
        assertFalse("token" in line, line)
    }

    @Test
    fun `non-html body is never js-scanned`() = runTest {
        var calls = 0
        val engine = MockEngine {
            calls++
            respond("""window.location.href = "https://example.com/real";""")
        }

        val response = client(engine).get("demo", "https://example.com/loading")

        assertEquals(1, calls)
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `followRedirects false skips js hops`() = runTest {
        var calls = 0
        val engine = MockEngine {
            calls++
            respond(
                """<html><head><meta http-equiv="refresh" content="0;url=/real"></head></html>""",
                HttpStatusCode.OK, htmlPage(),
            )
        }

        client(engine).get("demo", "https://example.com/landing", followRedirects = false)

        assertEquals(1, calls)
    }
}
