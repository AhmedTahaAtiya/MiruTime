package dev.mirutime.translator.internal

import io.ktor.http.Parameters
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.formUrlEncode

internal fun urlWithQuery(base: String, params: List<Pair<String, String>>): String =
    URLBuilder(base).apply {
        for ((name, value) in params) parameters.append(name, value)
    }.buildString()

internal fun formUrlEncode(params: List<Pair<String, String>>): String =
    Parameters.build {
        for ((name, value) in params) append(name, value)
    }.formUrlEncode()

/** Extracts only the host (never scheme, path, or query string) for safe logging. */
internal fun extractHost(url: String?): String? {
    val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching { Url(trimmed).host.takeIf { it.isNotBlank() } }.getOrNull()
}
