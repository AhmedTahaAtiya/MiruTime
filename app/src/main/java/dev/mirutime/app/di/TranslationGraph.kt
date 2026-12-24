package dev.mirutime.app.di

import android.content.Context
import android.os.Build
import dev.mirutime.app.di.host.AndroidSystemInfo
import dev.mirutime.app.di.host.AppCookieStore
import dev.mirutime.app.di.host.MiruCoreLogger
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.app.features.settings.data.sanitizeReasoningEffortForLog
import dev.mirutime.app.features.translation.data.LocalNetworkAccess
import dev.mirutime.app.features.translation.data.TranslationSettingsSnapshot
import dev.mirutime.app.features.translation.data.resolveProviderConfigs
import dev.mirutime.app.features.translation.data.translationEndpointError
import dev.mirutime.app.features.translation.data.translationUrlError
import dev.mirutime.core.api.ContentType
import dev.mirutime.core.api.PluginMetadata
import dev.mirutime.core.api.SUPPORTED_PLUGIN_API
import dev.mirutime.core.network.PluginHttpClient
import dev.mirutime.core.network.cf.CfGate
import dev.mirutime.core.log.MiruLog
import dev.mirutime.translator.BatchTranslationRequest
import dev.mirutime.translator.CoreTranslationHttpClient
import dev.mirutime.translator.LanguageCode
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationError
import dev.mirutime.translator.TranslationEventListener
import dev.mirutime.translator.TranslationManager
import dev.mirutime.translator.TranslationManagerImpl
import dev.mirutime.translator.TranslationOperationKind
import dev.mirutime.translator.TranslationRequestMeta
import dev.mirutime.translator.TranslationUnit
import dev.mirutime.translator.statusCode
import dev.mirutime.core.api.Outcome
import io.ktor.client.engine.HttpClientEngine
import kotlin.time.Duration.Companion.seconds

private const val SOURCE_ID = "translation"

// `gate` is the process-wide CfGate owned by PluginGraph: translation only
// reads cooldown state, it never solves (no solver is wired below). The cookie
// store is the same process-wide WebView-backed one the plugin client uses, so
// a provider host only ever sees cookies scoped to its own domain.
class TranslationGraph(
    context: Context,
    gate: CfGate,
    engine: HttpClientEngine,
    private val eventListener: TranslationEventListener? = null,
) {
    private val appContext = context.applicationContext
    private val cookieStore = AppCookieStore.get()

    // The HTTP client is independent of provider settings; only the manager's
    // provider configs have to be rebuilt.
    // `engine` is PluginGraph.plainEngine (system DNS): the OpenAI-compatible
    // provider may point at a user-run local server (Ollama/LM Studio on
    // 10.0.2.2 or 192.168.x), which SafeDns would reject. The plugin engine
    // keeps the address gate.
    private val http: CoreTranslationHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CoreTranslationHttpClient(
            PluginHttpClient(
                metadata = TRANSLATION_METADATA,
                systemInfo = AndroidSystemInfo,
                cookieStore = cookieStore,
                logger = MiruCoreLogger,
                engine = engine,
                gate = gate,
                // A non-streaming LLM answer arrives in one silent read: match
                // the user timeout slider ceiling (600s) so high-reasoning runs
                // are not cut short before withProviderTimeout fires.
                socketTimeoutMillis = 600_000,
            ),
            sourceId = SOURCE_ID,
            // One transport guard covers batch, metadata, title and detection:
            // a LAN endpoint without the grant or a public http base URL fails
            // before Ktor's retries/timeouts instead of surfacing a timeout.
            preflight = ::endpointError,
        )
    }

    private fun endpointError(url: String) = translationUrlError(
        url = url,
        openAiBaseUrl = AppSettings.openAiBaseUrl,
        compatibleBaseUrl = AppSettings.openAiCompatibleBaseUrl,
        sdkInt = Build.VERSION.SDK_INT,
        granted = LocalNetworkAccess.isGranted(appContext),
    )

    private data class Cached(
        val snapshot: TranslationSettingsSnapshot,
        val manager: TranslationManager,
    )

    @Volatile
    private var cached: Cached? = null

    /**
     * Current manager. Rebuilt only when the settings snapshot changes (key,
     * model, budget, concurrency), never per request: callers take it at the
     * start of a browser/reader session and keep it for that session.
     */
    val manager: TranslationManager
        get() {
            cached?.let { if (it.snapshot == settingsSnapshot()) return it.manager }
            return synchronized(this) {
                // Re-read inside the lock: another thread may have published a
                // newer snapshot while this one was waiting, and publishing a
                // manager paired with the older one would silently regress it.
                val snapshot = settingsSnapshot()
                val current = cached
                if (current != null && current.snapshot == snapshot) {
                    current.manager
                } else {
                    TranslationManagerImpl(
                        http = http,
                        configs = resolveProviderConfigs(snapshot),
                        eventListener = eventListener,
                    ).also {
                        cached = Cached(snapshot, it)
                        MiruLog.event(
                            "translation",
                            "manager-rebuild",
                            "geminiEffort" to sanitizeReasoningEffortForLog(snapshot.geminiReasoningEffort),
                            "openAiEffort" to sanitizeReasoningEffortForLog(snapshot.openAiReasoningEffort),
                            "compatibleEffort" to sanitizeReasoningEffortForLog(snapshot.openAiCompatibleReasoningEffort),
                            "anthropicEffort" to sanitizeReasoningEffortForLog(snapshot.anthropicReasoningEffort),
                        )
                    }
                }
            }
        }

    /**
     * Whether the provider has at least one configured key. Resolved through
     * the same provider configs the manager uses: a config exists for every
     * provider, so its presence alone means nothing.
     */
    fun hasApiKey(provider: ProviderId): Boolean =
        resolveProviderConfigs(settingsSnapshot())
            .firstOrNull { it.provider == provider }
            ?.apiKeys?.isNotEmpty() == true

    /**
     * Whether [provider] can translate right now. `OPENAI_COMPATIBLE` accepts
     * keyless local servers (Ollama / LM Studio / proxies) as long as base URL
     * and model are filled and pass the endpoint security check. For other
     * providers, delegates to [hasApiKey].
     */
    fun isProviderConfigured(provider: ProviderId): Boolean {
        if (provider == ProviderId.OPENAI_COMPATIBLE) {
            val snapshot = settingsSnapshot()
            val baseUrl = snapshot.openAiCompatibleBaseUrl.trim()
            val model = snapshot.openAiCompatibleModel.trim()
            if (baseUrl.isEmpty() || model.isEmpty()) return false
            return translationEndpointError(
                provider = ProviderId.OPENAI_COMPATIBLE,
                baseUrl = baseUrl,
                sdkInt = Build.VERSION.SDK_INT,
                granted = LocalNetworkAccess.isGranted(appContext),
            ) == null
        }
        return hasApiKey(provider)
    }

    /**
     * Sends a single lightweight probe request through the real HTTP client
     * (preserving endpoint preflight checks and translation logs) with
     * `maxAttempts = 1` and without mutating the cached manager's key cooldowns.
     */
    suspend fun testProvider(
        provider: ProviderId,
        source: LanguageCode,
        target: LanguageCode,
    ): Outcome<Pair<String, Long>> {
        val snapshot = settingsSnapshot()
        val configs = resolveProviderConfigs(snapshot).map { cfg ->
            if (cfg.provider == provider) {
                cfg.copy(
                    maxAttempts = 1,
                    timeout = snapshot.timeoutSeconds.coerceAtLeast(15).seconds,
                    budgetedHttpTimeout = true,
                )
            } else {
                cfg
            }
        }
        val probeManager = TranslationManagerImpl(
            http = http,
            configs = configs,
            eventListener = eventListener,
        )
        MiruLog.event(
            "translation",
            "provider-test-start",
            "provider" to provider.name,
            "pair" to "${source.value}->${target.value}",
        )
        val startedNs = System.nanoTime()
        val outcome = probeManager.translateBatch(
            BatchTranslationRequest(
                bookId = 0L,
                chapterKey = "provider-test",
                units = listOf(TranslationUnit(id = "test", text = "Hello, world!")),
                source = source,
                target = target,
                provider = provider,
                meta = TranslationRequestMeta(
                    sessionId = "test-${System.currentTimeMillis()}",
                    kind = TranslationOperationKind.TEST,
                ),
            ),
        )
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        return when (outcome) {
            is Outcome.Ok -> {
                val translated = outcome.value.translations["test"].orEmpty().trim()
                if (translated.isBlank()) {
                    MiruLog.event(
                        "translation",
                        "provider-test-done",
                        "provider" to provider.name,
                        "ok" to false,
                        "ms" to elapsedMs,
                        "error" to "EmptyResponse",
                    )
                    Outcome.Err(TranslationError.InvalidResponse(provider, "empty test translation"))
                } else {
                    MiruLog.event(
                        "translation",
                        "provider-test-done",
                        "provider" to provider.name,
                        "ok" to true,
                        "ms" to elapsedMs,
                    )
                    Outcome.Ok(translated to elapsedMs)
                }
            }
            is Outcome.Err -> {
                val trErr = outcome.error as? TranslationError
                MiruLog.event(
                    "translation",
                    "provider-test-done",
                    "provider" to provider.name,
                    "ok" to false,
                    "ms" to elapsedMs,
                    "status" to (trErr?.statusCode ?: -1),
                    "error" to (outcome.error::class.simpleName ?: "error"),
                )
                outcome
            }
        }
    }
}

private fun settingsSnapshot() = TranslationSettingsSnapshot(
    googlePaKeys = AppSettings.googlePaKeys,
    geminiKeys = AppSettings.geminiKeys,
    geminiModel = AppSettings.geminiModel,
    geminiReasoningEffort = AppSettings.geminiReasoningEffort,
    openAiKeys = AppSettings.openAiKeys,
    openAiModel = AppSettings.openAiModel,
    openAiBaseUrl = AppSettings.openAiBaseUrl,
    openAiReasoningEffort = AppSettings.openAiReasoningEffort,
    openAiCompatibleKeys = AppSettings.openAiCompatibleKeys,
    openAiCompatibleModel = AppSettings.openAiCompatibleModel,
    openAiCompatibleBaseUrl = AppSettings.openAiCompatibleBaseUrl,
    openAiCompatibleReasoningEffort = AppSettings.openAiCompatibleReasoningEffort,
    openAiCompatibleResponseFormat = AppSettings.openAiCompatibleResponseFormat,
    openAiCompatibleExtraBody = AppSettings.openAiCompatibleExtraBody,
    openAiCompatibleHeaders = AppSettings.openAiCompatibleHeaders,
    openAiCompatibleResponsePath = AppSettings.openAiCompatibleResponsePath,
    anthropicKeys = AppSettings.anthropicKeys,
    anthropicModel = AppSettings.anthropicModel,
    anthropicReasoningEffort = AppSettings.anthropicReasoningEffort,
    deeplKeys = AppSettings.deeplKeys,
    yandexCloudKeys = AppSettings.yandexCloudKeys,
    yandexCloudFolderId = AppSettings.yandexCloudFolderId,
    maxOutputTokens = AppSettings.maxOutputTokens,
    timeoutSeconds = AppSettings.timeoutSeconds,
    maxAttempts = AppSettings.maxAttempts,
    maxCharsPerRequest = AppSettings.maxCharsPerRequest,
    chunkConcurrency = AppSettings.chunkConcurrency,
)

private val TRANSLATION_METADATA = PluginMetadata(
    id = SOURCE_ID,
    name = "Translation",
    baseUrl = "https://translate.googleapis.com",
    contentType = ContentType.NOVEL,
    language = "en",
    api = SUPPORTED_PLUGIN_API,
    version = "1.0.0",
    sha256 = "",
)
