package dev.mirutime.translator.provider

import dev.mirutime.translator.LanguageCode
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationError
import dev.mirutime.translator.TranslationEventListener
import dev.mirutime.translator.TranslationFailure
import dev.mirutime.translator.TranslationHttpClient
import dev.mirutime.translator.TranslationLogEvent
import dev.mirutime.translator.TranslationLogOutcome
import dev.mirutime.translator.TranslationOperationKind
import dev.mirutime.translator.TranslationProviderConfig
import dev.mirutime.translator.internal.ExecutionLogContext
import dev.mirutime.translator.internal.KeyRotator
import dev.mirutime.translator.internal.KeyedHttpExecutor
import dev.mirutime.translator.internal.ProviderRequest
import dev.mirutime.translator.internal.ProviderResult
import dev.mirutime.translator.internal.TextChunk
import dev.mirutime.translator.internal.TranslationProvider
import dev.mirutime.translator.internal.applyChunkWithFallback
import dev.mirutime.translator.internal.boundedMap
import dev.mirutime.translator.internal.cappedMaxChars
import dev.mirutime.translator.internal.chunkUnits
import dev.mirutime.translator.internal.extractHost
import dev.mirutime.translator.internal.formUrlEncode
import dev.mirutime.translator.internal.isQuotaBody
import dev.mirutime.translator.internal.isTimeoutError
import dev.mirutime.translator.internal.nextLogRequestId
import dev.mirutime.translator.internal.sanitizeErrorDetail
import dev.mirutime.translator.internal.splitToBudget
import dev.mirutime.translator.internal.throttledTranslator
import dev.mirutime.translator.internal.urlWithQuery
import dev.mirutime.translator.internal.validateChunkLines
import dev.mirutime.translator.internal.withProviderTimeout
import dev.mirutime.translator.TranslationRequestMeta
import dev.mirutime.translator.redactedMessage
import dev.mirutime.translator.sanitizeLogTitle
import dev.mirutime.translator.sanitizeLogTitles
import dev.mirutime.translator.statusCode
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.TimeSource

@OptIn(ExperimentalTime::class)
internal class GoogleFreeProvider(
    private val http: TranslationHttpClient,
    config: TranslationProviderConfig,
    private val timeSource: TimeSource,
    private val eventListener: TranslationEventListener? = null,
) : TranslationProvider {
    override val id: ProviderId = ProviderId.GOOGLE_FREE

    private val endpoint = config.baseUrl?.trimEnd('/')
        ?: "https://translate.googleapis.com/translate_a/single"
    private val logHost = extractHost(endpoint)
    private val timeout = config.timeout
    private val timeoutMs = if (config.budgetedHttpTimeout) timeout.inWholeMilliseconds else null
    private val maxChars = cappedMaxChars(config.maxCharsPerRequest, MAX_CHARS)
    private val concurrency = config.chunkConcurrency.coerceIn(1, 32)
    private val keys = KeyRotator(listOf("public"), timeSource = timeSource)
    // Keyless endpoint: rate limiting must never turn the synthetic key into a cooldown lock.
    private val executor = KeyedHttpExecutor(
        keys = keys,
        provider = id,
        maxAttempts = config.maxAttempts,
        keyCooldown = false,
        keylessLogging = true,
        eventListener = eventListener,
        logHost = logHost,
        timeSource = timeSource,
    )

    override suspend fun translate(request: ProviderRequest): ProviderResult {
        val plan = splitToBudget(request.units, maxChars, id)
        // Isolate multiline units so embedded newlines cannot shift adjacent
        // single-line titles/labels inside a newline-delimited chunk.
        val chunks = chunkUnits(plan.units, maxChars, "\n") { unit ->
            '\n' in unit.text || '\r' in unit.text
        }
        val translate: suspend (TextChunk) -> String = throttledTranslator(concurrency, 1_000) { chunk ->
            translateChunk(chunk, request)
        }
        // A chunk whose line count does not match is bisected, so one malformed
        // (e.g. CJK) chunk cannot fail the whole batch.
        val merged = if (concurrency == 1) {
            buildMap {
                chunks.forEach { chunk ->
                    putAll(
                        applyChunkWithFallback(
                            chunk = chunk,
                            units = plan.units,
                            provider = id,
                            separatorRegex = NEWLINE,
                            translateChunk = translate,
                        ),
                    )
                }
            }
        } else {
            val results = boundedMap(chunks, concurrency) { chunk ->
                applyChunkWithFallback(
                    chunk = chunk,
                    units = plan.units,
                    provider = id,
                    separatorRegex = NEWLINE,
                    translateChunk = translate,
                )
            }
            buildMap { results.forEach { putAll(it) } }
        }
        return ProviderResult(plan.restore(merged), model = null)
    }

    private suspend fun translateChunk(
        chunk: TextChunk,
        request: ProviderRequest,
    ): String = executor.execute(
        request = { _ ->
            withProviderTimeout(id, timeout) {
                if (chunk.text.length <= 500) {
                    getChunk(chunk.text, request.source, request.target)
                } else {
                    postChunk(chunk.text, request.source, request.target)
                }
            }
        },
        parse = { response ->
            val raw = parseBody(response.bodyAsText())
            validateChunkLines(raw, chunk, id, NEWLINE)
            raw
        },
        // The caller bisects a mismatched chunk, so a retry here would only
        // repeat the same deterministic body and multiply the request count.
        retryTruncated = false,
        logContext = ExecutionLogContext(request.meta, chunk.indices.size, chunk.text.length),
    )

    override suspend fun detect(text: String, meta: TranslationRequestMeta?): LanguageCode? {
        if (text.isBlank()) return null

        val sample = text.take(200)
        val reqId = if (eventListener != null) nextLogRequestId() else null
        val started = timeSource.markNow()
        val startedTs = if (eventListener != null) Clock.System.now().toEpochMilliseconds() else 0L
        fun emitDetect(outcome: TranslationLogOutcome, status: Int? = null, error: String? = null, isFinal: Boolean) {
            val listener = eventListener ?: return
            val idValue = reqId ?: return
            runCatching {
                listener.onEvent(
                    TranslationLogEvent(
                        requestId = idValue,
                        sessionId = meta?.sessionId ?: idValue,
                        kind = TranslationOperationKind.DETECT,
                        timestampMs = startedTs,
                        provider = id,
                        host = logHost,
                        units = 1,
                        chars = sample.length,
                        attempt = 1,
                        httpStatus = status,
                        attemptDurationMs = if (isFinal) started.elapsedNow().inWholeMilliseconds else null,
                        totalDurationMs = if (isFinal) started.elapsedNow().inWholeMilliseconds else null,
                        outcome = outcome,
                        error = error,
                        isFinal = isFinal,
                        bookTitle = sanitizeLogTitle(meta?.bookTitle),
                        bookTitles = sanitizeLogTitles(meta?.bookTitles),
                        bookCount = meta?.bookCount,
                        chapterTitle = sanitizeLogTitle(meta?.chapterTitle),
                        chapterIndex = meta?.chapterIndex,
                        pageIndex = meta?.pageIndex,
                        pageIndexes = meta?.pageIndexes.orEmpty(),
                    ),
                )
            }
        }
        emitDetect(TranslationLogOutcome.RUNNING, isFinal = false)

        val (response, body) = try {
            val resp = withProviderTimeout(id, timeout) {
                http.get(
                    urlWithQuery(
                        endpoint,
                        listOf(
                            "client" to "gtx",
                            "sl" to "auto",
                            "tl" to "en",
                            "dt" to "t",
                            "q" to sample,
                        ),
                    ),
                    timeoutMs = timeoutMs,
                )
            }
            resp to resp.bodyAsText()
        } catch (e: CancellationException) {
            emitDetect(TranslationLogOutcome.CANCELLED, error = "cancelled", isFinal = true)
            throw e
        } catch (e: TranslationFailure) {
            val isTimeout = (e.error as? TranslationError.Network)?.isTimeout == true
            emitDetect(
                if (isTimeout) TranslationLogOutcome.TIMEOUT else TranslationLogOutcome.FAILED,
                status = e.error.statusCode,
                error = e.error.redactedMessage,
                isFinal = true,
            )
            throw e
        } catch (e: Throwable) {
            val timeoutErr = e.isTimeoutError()
            val detail = sanitizeErrorDetail(e.message).ifBlank {
                if (timeoutErr) "request timed out" else "network error"
            }
            val err = TranslationError.Network(id, detail, isTimeout = timeoutErr)
            emitDetect(
                if (timeoutErr) TranslationLogOutcome.TIMEOUT else TranslationLogOutcome.FAILED,
                error = err.redactedMessage,
                isFinal = true,
            )
            throw TranslationFailure(err)
        }

        if (!response.status.isSuccess()) {
            val err = detectFailure(response, body)
            emitDetect(
                TranslationLogOutcome.FAILED,
                status = response.status.value,
                error = err.redactedMessage,
                isFinal = true,
            )
            throw TranslationFailure(err)
        }

        val value = runCatching {
            Json.parseToJsonElement(body).jsonArray.getOrNull(2)?.jsonPrimitive?.contentOrNull
        }.getOrNull() ?: run {
            val err = TranslationError.InvalidResponse(id, "language detection failed")
            emitDetect(TranslationLogOutcome.FAILED, status = response.status.value, error = err.redactedMessage, isFinal = true)
            throw TranslationFailure(err)
        }

        return try {
            val parsed = LanguageCode.parse(value)
            emitDetect(TranslationLogOutcome.SUCCESS, status = response.status.value, isFinal = true)
            parsed
        } catch (_: IllegalArgumentException) {
            val err = TranslationError.InvalidResponse(id, "invalid detected language")
            emitDetect(TranslationLogOutcome.FAILED, status = response.status.value, error = err.redactedMessage, isFinal = true)
            throw TranslationFailure(err)
        }
    }

    private fun detectFailure(response: HttpResponse, body: String): TranslationError {
        val statusCode = response.status.value
        val message = sanitizeErrorDetail(body)
        return when (statusCode) {
            429 -> if (isQuotaBody(body)) {
                TranslationError.Quota(id, message, httpStatus = statusCode)
            } else {
                TranslationError.RateLimited(
                    id,
                    response.headers[HttpHeaders.RetryAfter]?.toLongOrNull()?.seconds,
                    message,
                    httpStatus = statusCode,
                )
            }

            401, 403 -> if (isQuotaBody(body)) {
                TranslationError.Quota(id, message, httpStatus = statusCode)
            } else {
                TranslationError.Auth(id, message, httpStatus = statusCode)
            }

            in 500..599 -> TranslationError.Server(id, statusCode, message)
            else -> TranslationError.InvalidResponse(
                id,
                "HTTP $statusCode: $message",
            )
        }
    }

    private suspend fun getChunk(
        text: String,
        source: LanguageCode?,
        target: LanguageCode,
    ): HttpResponse = http.get(
        urlWithQuery(
            endpoint,
            listOf(
                "client" to "gtx",
                "sl" to (source?.value ?: "auto"),
                "tl" to target.value,
                "dt" to "t",
                "q" to text,
            ),
        ),
        timeoutMs = timeoutMs,
    )

    private suspend fun postChunk(
        text: String,
        source: LanguageCode?,
        target: LanguageCode,
    ): HttpResponse = http.post(
        url = endpoint,
        body = formUrlEncode(
            listOf(
                "client" to "gtx",
                "sl" to (source?.value ?: "auto"),
                "tl" to target.value,
                "dt" to "t",
                "q" to text,
            ),
        ),
        contentType = ContentType.Application.FormUrlEncoded.toString(),
        timeoutMs = timeoutMs,
    )

    private fun parseBody(body: String): String {
        val lines = runCatching {
            Json.parseToJsonElement(body).jsonArray.getOrNull(0)?.jsonArray
        }.getOrNull() ?: throw TranslationFailure(
            TranslationError.InvalidResponse(id, "unexpected Google Free response"),
        )

        val translated = buildString {
            for (line in lines) {
                append(line.jsonArray.getOrNull(0)?.jsonPrimitive?.contentOrNull.orEmpty())
            }
        }

        return translated.takeIf { it.isNotBlank() }
            ?: throw TranslationFailure(
                TranslationError.InvalidResponse(id, "empty Google Free translation"),
            )
    }

    private companion object {
        const val MAX_CHARS = 8_000
        val NEWLINE = Regex("\\r?\\n")
    }
}
