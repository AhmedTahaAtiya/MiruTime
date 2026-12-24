package dev.mirutime.translator

import dev.mirutime.core.api.MiruError
import kotlin.time.Duration

sealed interface TranslationError : MiruError {
    data class Auth(
        val provider: ProviderId,
        val message: String? = null,
        val httpStatus: Int? = null,
    ) : TranslationError

    data class RateLimited(
        val provider: ProviderId,
        val retryAfter: Duration? = null,
        val message: String? = null,
        val httpStatus: Int? = null,
    ) : TranslationError

    data class Quota(
        val provider: ProviderId,
        val message: String? = null,
        val httpStatus: Int? = null,
    ) : TranslationError

    data class InvalidRequest(
        val provider: ProviderId?,
        val message: String,
        val httpStatus: Int? = null,
    ) : TranslationError

    data class ContentBlocked(
        val provider: ProviderId,
        val finishReason: String? = null,
    ) : TranslationError

    data class Truncated(
        val provider: ProviderId,
        val expected: Int,
        val actual: Int,
    ) : TranslationError

    data class InvalidResponse(
        val provider: ProviderId,
        val message: String,
    ) : TranslationError

    data class Network(
        val provider: ProviderId,
        val message: String? = null,
        val isTimeout: Boolean = false,
    ) : TranslationError

    data class Server(
        val provider: ProviderId,
        val status: Int,
        val message: String? = null,
    ) : TranslationError

    /** Android 17+ local-network grant is missing for a private endpoint. */
    data class LocalNetworkRequired(
        val provider: ProviderId,
    ) : TranslationError

    /** Plain HTTP is allowed only for a local-network endpoint. */
    data class CleartextNotAllowed(
        val provider: ProviderId,
    ) : TranslationError

    data object Cancelled : TranslationError
}

/** Numeric HTTP status attached to this error, when available. */
val TranslationError.statusCode: Int?
    get() = when (this) {
        is TranslationError.Server -> status
        is TranslationError.Auth -> httpStatus
        is TranslationError.RateLimited -> httpStatus
        is TranslationError.Quota -> httpStatus
        is TranslationError.InvalidRequest -> httpStatus
        else -> null
    }

/** Safe, already-redacted summary suitable for UI display and structured logs. */
val TranslationError.redactedMessage: String
    get() = when (this) {
        is TranslationError.Auth -> message?.takeIf { it.isNotBlank() } ?: "authentication failed"
        is TranslationError.RateLimited -> message?.takeIf { it.isNotBlank() } ?: "rate limited"
        is TranslationError.Quota -> message?.takeIf { it.isNotBlank() } ?: "quota exceeded"
        is TranslationError.InvalidRequest -> message.takeIf { it.isNotBlank() } ?: "invalid request"
        is TranslationError.ContentBlocked -> finishReason?.takeIf { it.isNotBlank() } ?: "content blocked"
        is TranslationError.Truncated -> "expected $expected, got $actual"
        is TranslationError.InvalidResponse -> message.takeIf { it.isNotBlank() } ?: "invalid response"
        is TranslationError.Network -> message?.takeIf { it.isNotBlank() }
            ?: if (isTimeout) "request timed out" else "network error"
        is TranslationError.Server -> message?.takeIf { it.isNotBlank() } ?: "HTTP $status"
        is TranslationError.LocalNetworkRequired -> "local network permission required"
        is TranslationError.CleartextNotAllowed -> "HTTPS required for public endpoint"
        TranslationError.Cancelled -> "cancelled"
    }

internal class TranslationFailure(
    val error: TranslationError,
    // True when a transport preflight rejected the request before any I/O.
    // Unlike a provider failure, an executor must not retry it as network.
    val preflight: Boolean = false,
) : Exception(error.toString())
