package dev.mirutime.translator.internal

import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationError
import dev.mirutime.translator.TranslationEventListener
import dev.mirutime.translator.TranslationFailure
import dev.mirutime.translator.TranslationLogEvent
import dev.mirutime.translator.TranslationLogOutcome
import dev.mirutime.translator.TranslationOperationKind
import dev.mirutime.translator.TranslationRequestMeta
import dev.mirutime.translator.maskApiKey
import dev.mirutime.translator.redactedMessage
import dev.mirutime.translator.sanitizeLogTitle
import dev.mirutime.translator.sanitizeLogTitles
import dev.mirutime.translator.statusCode
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Per-request metadata passed from providers to [KeyedHttpExecutor] for logging. */
internal data class ExecutionLogContext(
    val meta: TranslationRequestMeta?,
    val units: Int = 0,
    val chars: Int = 0,
)

@OptIn(ExperimentalTime::class)
private val logProcessPrefix: String by lazy {
    val ts = Clock.System.now().toEpochMilliseconds().toString(36)
    val rnd = kotlin.random.Random.nextInt(0x1000, 0xFFFF).toString(16)
    "$ts-$rnd"
}

private val requestIdMutex = Mutex()
private var requestIdCounter = 0L

internal suspend fun nextLogRequestId(): String = requestIdMutex.withLock {
    requestIdCounter += 1
    "req-$logProcessPrefix-$requestIdCounter"
}

@OptIn(ExperimentalTime::class)
internal fun emitPreExecutorFailure(
    listener: TranslationEventListener?,
    meta: TranslationRequestMeta?,
    provider: ProviderId,
    model: String?,
    host: String?,
    units: Int,
    chars: Int,
    error: TranslationError,
) {
    if (listener == null) return
    val resolvedMeta = meta ?: TranslationRequestMeta(
        sessionId = "pre-${Clock.System.now().toEpochMilliseconds()}",
        kind = TranslationOperationKind.CHAPTER,
    )
    runCatching {
        listener.onEvent(
            TranslationLogEvent(
                requestId = "${resolvedMeta.sessionId}-pre-${kotlin.random.Random.nextInt(0x1000, 0xFFFF).toString(16)}",
                sessionId = resolvedMeta.sessionId,
                kind = resolvedMeta.kind,
                timestampMs = Clock.System.now().toEpochMilliseconds(),
                provider = provider,
                model = model,
                keyLabel = null,
                host = host,
                units = units,
                chars = chars,
                attempt = 1,
                httpStatus = error.statusCode,
                attemptDurationMs = 0L,
                totalDurationMs = 0L,
                outcome = if ((error as? TranslationError.Network)?.isTimeout == true) {
                    TranslationLogOutcome.TIMEOUT
                } else {
                    TranslationLogOutcome.FAILED
                },
                error = error.redactedMessage,
                isFinal = true,
                bookTitle = sanitizeLogTitle(resolvedMeta.bookTitle),
                bookTitles = sanitizeLogTitles(resolvedMeta.bookTitles),
                bookCount = resolvedMeta.bookCount,
                chapterTitle = sanitizeLogTitle(resolvedMeta.chapterTitle),
                chapterIndex = resolvedMeta.chapterIndex,
                pageIndex = resolvedMeta.pageIndex,
                pageIndexes = resolvedMeta.pageIndexes,
            ),
        )
    }
}

@OptIn(ExperimentalTime::class)
internal class KeyedHttpExecutor(
    private val keys: KeyRotator,
    private val provider: ProviderId,
    private val maxAttempts: Int,
    private val keyCooldown: Boolean = true,
    /** Maps endpoint-specific failure statuses to terminal typed errors. */
    private val mapFailure: ((status: Int, body: String) -> TranslationError?)? = null,
    /**
     * Allows sending requests without an API key (local Ollama / LM Studio / proxies).
     * Passes `key = null` to `request` and fails fast on HTTP 401/403.
     */
    private val allowKeylessAuth: Boolean = false,
    /** Suppresses synthetic `"public"` key labels from logs while preserving retry behavior. */
    private val keylessLogging: Boolean = false,
    /** Built-in fallback key that must not appear in logs as a user key. */
    private val syntheticKey: String? = null,
    private val eventListener: TranslationEventListener? = null,
    private val logModel: String? = null,
    private val logHost: String? = null,
    private val secrets: Collection<String> = emptyList(),
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    suspend fun <T> execute(
        request: suspend (key: String?) -> HttpResponse,
        parse: suspend (HttpResponse) -> T,
        /**
         * A line-count mismatch is deterministic for HTML providers: the same
         * body yields the same count. Those callers recover by bisecting the
         * chunk, so retrying here would multiply requests (maxAttempts per
         * bisection node) before the fallback even starts.
         */
        retryTruncated: Boolean = true,
        logContext: ExecutionLogContext? = null,
    ): T {
        val log = RequestLog(logContext)
        val totalAttempts = maxAttempts.coerceAtLeast(1)
        var lastError: TranslationError? = null
        var attempt = 0

        while (attempt < totalAttempts) {
            var serverRetryAfter: Duration? = null
            val rotated: RotatedKey?
            val key: String?
            if (allowKeylessAuth) {
                rotated = null
                key = null
            } else {
                rotated = keys.nextKey()
                if (rotated == null) {
                    val keyError = TranslationError.Auth(provider, "no usable API key")
                    val reportError = if (attempt == 0) lastError ?: keyError else keyError
                    lastError = lastError ?: keyError
                    log.emitFailure(
                        attempt = attempt + 1,
                        keyLabel = null,
                        error = reportError,
                        isFinal = true,
                        clearHttpStatus = attempt > 0,
                    )
                    break
                }
                key = rotated.key
            }
            val keyLabel = formatKeyLabel(rotated)
            val attemptNumber = attempt + 1
            val attemptStart = timeSource.markNow()
            log.emitRunning(attemptNumber, keyLabel)

            val response = try {
                request(key)
            } catch (e: CancellationException) {
                log.emitCancelled(attemptNumber, keyLabel, attemptStart)
                throw e
            } catch (e: TranslationFailure) {
                // A transport preflight already named the cause; retrying it
                // would turn an actionable error into a generic network one.
                if (e.preflight) {
                    log.emitFailure(attemptNumber, keyLabel, e.error, isFinal = true, attemptStart = attemptStart)
                    throw e
                }
                lastError = e.error
                val isFinal = attempt + 1 >= totalAttempts
                log.emitFailure(attemptNumber, keyLabel, e.error, isFinal = isFinal, attemptStart = attemptStart)
                attempt++
                if (attempt < totalAttempts) delayOrCancel(backoff(attempt), log, attemptNumber, keyLabel, attemptStart)
                continue
            } catch (e: Throwable) {
                val timeout = e.isTimeoutError()
                val detail = sanitizeErrorDetail(e.message, secrets).ifBlank {
                    if (timeout) "request timed out" else "network error"
                }
                val error = TranslationError.Network(provider, detail, isTimeout = timeout)
                lastError = error
                val isFinal = attempt + 1 >= totalAttempts
                log.emitFailure(attemptNumber, keyLabel, error, isFinal = isFinal, attemptStart = attemptStart)
                attempt++
                if (attempt < totalAttempts) delayOrCancel(backoff(attempt), log, attemptNumber, keyLabel, attemptStart)
                continue
            }

            if (response.status.isSuccess()) {
                if (key != null) keys.reset(key)
                try {
                    val result = parse(response)
                    log.emitSuccess(attemptNumber, keyLabel, response.status.value, attemptStart)
                    return result
                } catch (e: CancellationException) {
                    log.emitCancelled(attemptNumber, keyLabel, attemptStart)
                    throw e
                } catch (e: TranslationFailure) {
                    val willRetry = retryTruncated &&
                        e.error is TranslationError.Truncated &&
                        attempt + 1 < totalAttempts
                    log.emitFailure(
                        attemptNumber,
                        keyLabel,
                        e.error,
                        isFinal = !willRetry,
                        httpStatusOverride = response.status.value,
                        attemptStart = attemptStart,
                    )
                    if (!retryTruncated || e.error !is TranslationError.Truncated) throw e
                    lastError = e.error
                } catch (_: Throwable) {
                    // Never expose raw parser exception messages: JsonDecodingException
                    // can embed snippets of translated chapter text.
                    val error = TranslationError.InvalidResponse(provider, "malformed provider response")
                    log.emitFailure(
                        attemptNumber,
                        keyLabel,
                        error,
                        isFinal = true,
                        httpStatusOverride = response.status.value,
                        attemptStart = attemptStart,
                    )
                    throw TranslationFailure(error)
                }

                attempt++
                if (attempt < totalAttempts) delayOrCancel(backoff(attempt), log, attemptNumber, keyLabel, attemptStart)
                continue
            }

            val rawBody = try {
                response.bodyAsText().take(2_000)
            } catch (e: CancellationException) {
                log.emitCancelled(attemptNumber, keyLabel, attemptStart)
                throw e
            } catch (_: Throwable) {
                ""
            }
            val statusCode = response.status.value
            val body = sanitizeErrorDetail(rawBody, secrets)
            mapFailure?.invoke(statusCode, rawBody)?.let { mapped ->
                log.emitFailure(
                    attemptNumber,
                    keyLabel,
                    mapped,
                    isFinal = true,
                    httpStatusOverride = statusCode,
                    attemptStart = attemptStart,
                )
                throw TranslationFailure(mapped)
            }
            var retryImmediately = false
            var failFast = false
            when (statusCode) {
                400 -> {
                    if (isInvalidKey(rawBody)) {
                        lastError = TranslationError.Auth(provider, body, httpStatus = statusCode)
                        if (allowKeylessAuth) {
                            failFast = true
                        } else if (key != null && keyCooldown) {
                            keys.coolDown(key, AUTH_COOLDOWN)
                            if (keys.availableCount() == 0) failFast = true
                        }
                    } else {
                        val err = TranslationError.InvalidRequest(
                            provider,
                            "HTTP 400: $body",
                            httpStatus = statusCode,
                        )
                        log.emitFailure(attemptNumber, keyLabel, err, isFinal = true, attemptStart = attemptStart)
                        throw TranslationFailure(err)
                    }
                }

                401, 403 -> {
                    if (isQuotaBody(rawBody)) {
                        val err = TranslationError.Quota(provider, body, httpStatus = statusCode)
                        log.emitFailure(attemptNumber, keyLabel, err, isFinal = true, attemptStart = attemptStart)
                        throw TranslationFailure(err)
                    }
                    lastError = TranslationError.Auth(provider, body, httpStatus = statusCode)
                    if (allowKeylessAuth) {
                        failFast = true
                    } else if (key != null && keyCooldown) {
                        keys.coolDown(key, AUTH_COOLDOWN)
                        if (keys.availableCount() == 0) failFast = true
                    }
                }

                429 -> {
                    if (isQuotaBody(rawBody)) {
                        val err = TranslationError.Quota(provider, body, httpStatus = statusCode)
                        log.emitFailure(attemptNumber, keyLabel, err, isFinal = true, attemptStart = attemptStart)
                        throw TranslationFailure(err)
                    }
                    val retryAfter = response.headers[HttpHeaders.RetryAfter]
                        ?.toLongOrNull()
                        ?.seconds
                    lastError = TranslationError.RateLimited(
                        provider,
                        retryAfter,
                        body,
                        httpStatus = statusCode,
                    )
                    if (key != null && keyCooldown) {
                        val hasAnotherKey = keys.availableCount() > 1
                        if (retryAfter != null) {
                            keys.coolDown(
                                key,
                                if (hasAnotherKey) retryAfter else retryAfter.coerceAtMost(MAX_RETRY_DELAY),
                            )
                            retryImmediately = hasAnotherKey
                        } else if (hasAnotherKey) {
                            keys.coolDown(key, backoff(attempt + 1))
                            retryImmediately = true
                        }
                    }
                }

                in 500..599 -> {
                    val headerRetryAfter = response.headers[HttpHeaders.RetryAfter]
                        ?.toLongOrNull()
                        ?.seconds
                    serverRetryAfter = (headerRetryAfter ?: geminiRetryDelay(rawBody))
                        ?.coerceAtMost(MAX_RETRY_DELAY)
                    lastError = TranslationError.Server(provider, statusCode, body)
                }

                // DeepL signals an exhausted character quota with 456.
                456 -> {
                    val err = TranslationError.Quota(provider, body, httpStatus = statusCode)
                    log.emitFailure(attemptNumber, keyLabel, err, isFinal = true, attemptStart = attemptStart)
                    throw TranslationFailure(err)
                }

                else -> {
                    val err = TranslationError.InvalidRequest(
                        provider,
                        "HTTP $statusCode: $body",
                        httpStatus = statusCode,
                    )
                    log.emitFailure(attemptNumber, keyLabel, err, isFinal = true, attemptStart = attemptStart)
                    throw TranslationFailure(err)
                }
            }

            val isFinal = failFast || attempt + 1 >= totalAttempts
            log.emitFailure(
                attemptNumber,
                keyLabel,
                lastError,
                isFinal = isFinal,
                httpStatusOverride = statusCode,
                attemptStart = attemptStart,
            )
            if (failFast) {
                throw TranslationFailure(lastError)
            }

            attempt++
            if (attempt >= totalAttempts) break
            if (retryImmediately) continue
            val hintedDelay = serverRetryAfter
            delayOrCancel(
                if (hintedDelay != null) {
                    hintedDelay.coerceIn(backoff(attempt), MAX_RETRY_DELAY)
                } else {
                    retryDelay(lastError, attempt)
                },
                log,
                attemptNumber,
                keyLabel,
                attemptStart,
            )
        }

        throw TranslationFailure(lastError ?: TranslationError.Auth(provider, "no usable API key"))
    }

    private suspend fun delayOrCancel(
        duration: Duration,
        log: RequestLog,
        attemptNumber: Int,
        keyLabel: String?,
        attemptStart: TimeMark,
    ) {
        try {
            delay(duration)
        } catch (e: CancellationException) {
            log.emitCancelled(attemptNumber, keyLabel, attemptStart)
            throw e
        }
    }

    private fun formatKeyLabel(rotated: RotatedKey?): String? {
        if (rotated == null || keylessLogging) return null
        if (syntheticKey != null && rotated.key == syntheticKey) return null
        return maskApiKey(rotated.index, rotated.key)
    }

    private inner class RequestLog(private val context: ExecutionLogContext?) {
        private var requestId: String? = null
        private val started = timeSource.markNow()
        private val startedTimestampMs = if (eventListener != null) {
            Clock.System.now().toEpochMilliseconds()
        } else {
            0L
        }

        private suspend fun id(): String = requestId ?: nextLogRequestId().also { requestId = it }

        private fun sessionId(reqId: String): String =
            context?.meta?.sessionId ?: reqId

        private fun kind(): TranslationOperationKind =
            context?.meta?.kind ?: TranslationOperationKind.CHAPTER

        private fun host(): String? = logHost

        private fun bookTitle(): String? = sanitizeLogTitle(context?.meta?.bookTitle)

        private fun bookTitles(): List<String> = sanitizeLogTitles(context?.meta?.bookTitles)

        private fun bookCount(): Int? = context?.meta?.bookCount

        private fun chapterTitle(): String? = sanitizeLogTitle(context?.meta?.chapterTitle)

        private fun chapterIndex(): Int? = context?.meta?.chapterIndex

        private fun pageIndex(): Int? = context?.meta?.pageIndex

        private fun pageIndexes(): List<Int> = context?.meta?.pageIndexes.orEmpty()

        suspend fun emitRunning(attempt: Int, keyLabel: String?) {
            val listener = eventListener ?: return
            val reqId = id()
            runCatching {
                listener.onEvent(
                    TranslationLogEvent(
                        requestId = reqId,
                        sessionId = sessionId(reqId),
                        kind = kind(),
                        timestampMs = startedTimestampMs,
                        provider = provider,
                        model = logModel,
                        keyLabel = keyLabel,
                        host = host(),
                        units = context?.units ?: 0,
                        chars = context?.chars ?: 0,
                        attempt = attempt,
                        outcome = TranslationLogOutcome.RUNNING,
                        isFinal = false,
                        bookTitle = bookTitle(),
                        bookTitles = bookTitles(),
                        bookCount = bookCount(),
                        chapterTitle = chapterTitle(),
                        chapterIndex = chapterIndex(),
                        pageIndex = pageIndex(),
                        pageIndexes = pageIndexes(),
                    ),
                )
            }
        }

        suspend fun emitSuccess(attempt: Int, keyLabel: String?, httpStatus: Int, attemptStart: TimeMark) {
            val listener = eventListener ?: return
            val reqId = id()
            runCatching {
                listener.onEvent(
                    TranslationLogEvent(
                        requestId = reqId,
                        sessionId = sessionId(reqId),
                        kind = kind(),
                        timestampMs = startedTimestampMs,
                        provider = provider,
                        model = logModel,
                        keyLabel = keyLabel,
                        host = host(),
                        units = context?.units ?: 0,
                        chars = context?.chars ?: 0,
                        attempt = attempt,
                        httpStatus = httpStatus,
                        attemptDurationMs = attemptStart.elapsedNow().inWholeMilliseconds,
                        totalDurationMs = started.elapsedNow().inWholeMilliseconds,
                        outcome = TranslationLogOutcome.SUCCESS,
                        isFinal = true,
                        bookTitle = bookTitle(),
                        bookTitles = bookTitles(),
                        bookCount = bookCount(),
                        chapterTitle = chapterTitle(),
                        chapterIndex = chapterIndex(),
                        pageIndex = pageIndex(),
                        pageIndexes = pageIndexes(),
                    ),
                )
            }
        }

        suspend fun emitCancelled(attempt: Int, keyLabel: String?, attemptStart: TimeMark) {
            val listener = eventListener ?: return
            withContext(NonCancellable) {
                val reqId = id()
                runCatching {
                    listener.onEvent(
                        TranslationLogEvent(
                            requestId = reqId,
                            sessionId = sessionId(reqId),
                            kind = kind(),
                            timestampMs = startedTimestampMs,
                            provider = provider,
                            model = logModel,
                            keyLabel = keyLabel,
                            host = host(),
                            units = context?.units ?: 0,
                            chars = context?.chars ?: 0,
                            attempt = attempt,
                            attemptDurationMs = attemptStart.elapsedNow().inWholeMilliseconds,
                            totalDurationMs = started.elapsedNow().inWholeMilliseconds,
                            outcome = TranslationLogOutcome.CANCELLED,
                            error = "cancelled",
                            isFinal = true,
                            bookTitle = bookTitle(),
                            bookTitles = bookTitles(),
                            bookCount = bookCount(),
                            chapterTitle = chapterTitle(),
                            chapterIndex = chapterIndex(),
                            pageIndex = pageIndex(),
                            pageIndexes = pageIndexes(),
                        ),
                    )
                }
            }
        }

        suspend fun emitFailure(
            attempt: Int,
            keyLabel: String?,
            error: TranslationError,
            isFinal: Boolean,
            httpStatusOverride: Int? = null,
            clearHttpStatus: Boolean = false,
            attemptStart: TimeMark? = null,
        ) {
            val listener = eventListener ?: return
            val reqId = id()
            val outcome = if ((error as? TranslationError.Network)?.isTimeout == true) {
                TranslationLogOutcome.TIMEOUT
            } else {
                TranslationLogOutcome.FAILED
            }
            val status = if (clearHttpStatus) null else httpStatusOverride ?: error.statusCode
            runCatching {
                listener.onEvent(
                    TranslationLogEvent(
                        requestId = reqId,
                        sessionId = sessionId(reqId),
                        kind = kind(),
                        timestampMs = startedTimestampMs,
                        provider = provider,
                        model = logModel,
                        keyLabel = keyLabel,
                        host = host(),
                        units = context?.units ?: 0,
                        chars = context?.chars ?: 0,
                        attempt = attempt,
                        httpStatus = status,
                        attemptDurationMs = attemptStart?.elapsedNow()?.inWholeMilliseconds,
                        totalDurationMs = started.elapsedNow().inWholeMilliseconds,
                        outcome = outcome,
                        error = error.redactedMessage,
                        isFinal = isFinal,
                        bookTitle = bookTitle(),
                        bookTitles = bookTitles(),
                        bookCount = bookCount(),
                        chapterTitle = chapterTitle(),
                        chapterIndex = chapterIndex(),
                        pageIndex = pageIndex(),
                        pageIndexes = pageIndexes(),
                    ),
                )
            }
        }
    }

    private fun retryDelay(error: TranslationError?, attempt: Int): Duration =
        when (error) {
            is TranslationError.RateLimited ->
                error.retryAfter?.coerceAtMost(MAX_RETRY_DELAY) ?: backoff(attempt)
            else -> backoff(attempt)
        }

    private fun isInvalidKey(body: String): Boolean =
        INVALID_KEY_MARKERS.any { body.contains(it, ignoreCase = true) }

    private fun geminiRetryDelay(rawBody: String): Duration? = runCatching {
        val root = Json.parseToJsonElement(rawBody.trim()).jsonObject
        val error = root["error"] as? JsonObject ?: return@runCatching null
        val details = error["details"] as? JsonArray ?: return@runCatching null
        details.asSequence()
            .mapNotNull { it as? JsonObject }
            .mapNotNull { (it["retryDelay"] as? JsonPrimitive)?.contentOrNull }
            .firstNotNullOfOrNull(::parseRetryDelay)
    }.getOrNull()

    private fun parseRetryDelay(value: String): Duration? =
        RETRY_DELAY_PATTERN.matchEntire(value.trim())
            ?.groupValues?.get(1)
            ?.toDoubleOrNull()
            ?.let { (it * 1000).toLong().milliseconds }

    private fun backoff(attempt: Int): Duration =
        (500L * (1 shl (attempt.coerceIn(1, 6) - 1))).milliseconds
            .coerceAtMost(MAX_BACKOFF)

    private companion object {
        val AUTH_COOLDOWN = 1.hours
        val MAX_BACKOFF = 15.seconds
        val MAX_RETRY_DELAY = 30.seconds
        val RETRY_DELAY_PATTERN = Regex("""^(\d+(?:\.\d+)?)s$""")
        val INVALID_KEY_MARKERS = listOf(
            "api_key_invalid",
            "api key not valid",
            "invalid api key",
            "permission_denied",
        )
    }
}
