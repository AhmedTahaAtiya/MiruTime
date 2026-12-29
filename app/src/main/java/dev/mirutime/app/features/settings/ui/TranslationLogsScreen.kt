package dev.mirutime.app.features.settings.ui

import android.content.ClipData
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mirutime.app.MiruApp
import dev.mirutime.app.R
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.app.features.translation.data.TranslationLogEntry
import dev.mirutime.app.features.translation.data.TranslationLogStore
import dev.mirutime.app.features.translation.data.TranslationLogUiState
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationLogOutcome
import dev.mirutime.translator.TranslationOperationKind
import dev.mirutime.translator.sanitizeLogGenres
import dev.mirutime.translator.sanitizeLogTitle
import dev.mirutime.translator.sanitizeLogTitles
import dev.mirutime.uikit.AppBottomSheet
import dev.mirutime.uikit.ChipOption
import dev.mirutime.uikit.ChipRow
import dev.mirutime.uikit.LocalMiruExtraColors
import dev.mirutime.uikit.MiruCard
import dev.mirutime.uikit.MiruCompactButton
import dev.mirutime.uikit.MiruIconButton
import dev.mirutime.uikit.MiruRadius
import dev.mirutime.uikit.MiruRowDivider
import dev.mirutime.uikit.MiruSearchBar
import dev.mirutime.uikit.MiruSearchDebounceMillis
import dev.mirutime.uikit.MiruSectionCard
import dev.mirutime.uikit.MiruSize
import dev.mirutime.uikit.MiruSpace
import dev.mirutime.uikit.SettingsPage
import dev.mirutime.uikit.SettingsSwitchRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class LogFilter {
    ALL,
    RUNNING,
    SUCCESS,
    FAILED,
    TIMEOUT,
}

private sealed interface LogsSheet {
    data class EntryDetails(val requestId: String, val fallback: TranslationLogEntry) : LogsSheet
    data object Settings : LogsSheet
    data object ConfirmClear : LogsSheet
}

private fun applyLogSettings(
    store: TranslationLogStore,
    enabledProviders: Set<ProviderId>,
    maxEntries: Int = AppSettings.translationLogMaxEntries,
) {
    val canonical = ProviderId.entries
        .filter { it in enabledProviders }
        .map { it.name }
        .toSet()
    val limit = maxEntries.coerceIn(TranslationLogStore.MIN_ENTRIES, TranslationLogStore.MAX_LIMIT)
    AppSettings.translationLogEnabledProviders = canonical
    AppSettings.translationLogMaxEntries = limit
    store.updateLoggingSettings(
        enabledProviders = ProviderId.entries.filter { it.name in canonical }.toSet(),
        maxEntries = limit,
    )
}

@Composable
fun TranslationLogsScreen(contentPadding: PaddingValues) {
    val context = LocalContext.current
    val app = context.applicationContext as MiruApp
    val store = app.translationLogStore
    val uiState by store.state.collectAsState()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val extra = LocalMiruExtraColors.current
    val locale = uiLocale()

    var pausedSnapshot by remember { mutableStateOf<List<TranslationLogEntry>?>(null) }
    var filter by remember { mutableStateOf(LogFilter.ALL) }
    var rawQuery by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var activeSheet by remember { mutableStateOf<LogsSheet?>(null) }
    val enabledProviderNames = AppSettings.translationLogEnabledProviders
    val enabledProviders = ProviderId.entries
        .filter { it.name in enabledProviderNames }
        .toSet()
    val loggingDisabled = enabledProviders.isEmpty()
    val maxEntries = AppSettings.translationLogMaxEntries

    LaunchedEffect(rawQuery) {
        if (rawQuery.isBlank()) {
            query = ""
        } else {
            delay(MiruSearchDebounceMillis)
            query = rawQuery.trim()
        }
    }

    val isLoading = uiState is TranslationLogUiState.Loading
    val isError = uiState is TranslationLogUiState.Error
    val liveEntries = when (val state = uiState) {
        TranslationLogUiState.Loading -> emptyList()
        is TranslationLogUiState.Ready -> state.entries
        is TranslationLogUiState.Error -> state.liveEntries
    }
    val entries = (pausedSnapshot ?: liveEntries).take(maxEntries)
    val filtered = remember(entries, filter, query) {
        entries.filter { entry ->
            val matchesFilter = when (filter) {
                LogFilter.ALL -> true
                LogFilter.RUNNING -> entry.outcome == TranslationLogOutcome.RUNNING.name
                LogFilter.SUCCESS -> entry.outcome == TranslationLogOutcome.SUCCESS.name
                LogFilter.FAILED -> entry.outcome == TranslationLogOutcome.FAILED.name ||
                    entry.outcome == TranslationLogOutcome.CANCELLED.name
                LogFilter.TIMEOUT -> entry.outcome == TranslationLogOutcome.TIMEOUT.name
            }
            val matchesQuery = query.isBlank() || buildList {
                add(entry.provider)
                entry.model?.let(::add)
                add(entry.kind)
                entry.keyLabel?.let(::add)
                entry.host?.let(::add)
                entry.error?.let(::add)
                add(entry.outcome)
                add(entry.sessionId)
                entry.bookTitle?.let(::add)
                addAll(entry.bookTitles)
                entry.chapterTitle?.let(::add)
                entry.chapterIndex?.let { add(it.toString()) }
                entry.pageIndex?.let {
                    add(it.toString())
                    add((it + 1).toString())
                }
                entry.pageIndexes.forEach {
                    add(it.toString())
                    add((it + 1).toString())
                }
                entry.translatedBookTitle?.let(::add)
                addAll(entry.translatedBookTitles)
                entry.translatedStatus?.let(::add)
                addAll(entry.translatedGenres)
                addAll(entry.translatedChapterSamples)
                entry.translatedChapterCount?.let { add(it.toString()) }
            }.any { it.contains(query, ignoreCase = true) }
            matchesFilter && matchesQuery
        }
    }

    SettingsPage(contentPadding) {
        if (loggingDisabled) {
            item(key = "logging_disabled") {
                MiruSectionCard(
                    title = stringResource(R.string.st_tr_logs_disabled_title),
                    description = stringResource(R.string.st_tr_logs_disabled_desc),
                    contentPadding = PaddingValues(horizontal = MiruSpace.L, vertical = MiruSpace.M),
                ) {
                    MiruCompactButton(
                        label = stringResource(R.string.st_tr_logs_open_settings),
                        icon = Icons.Filled.Settings,
                        onClick = { activeSheet = LogsSheet.Settings },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        item(key = "controls") {
            Column(verticalArrangement = Arrangement.spacedBy(MiruSpace.S)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
                ) {
                    MiruSearchBar(
                        value = rawQuery,
                        onValueChange = { rawQuery = it },
                        placeholder = stringResource(R.string.st_tr_logs_search_hint),
                        modifier = Modifier.weight(1f),
                    )
                    MiruIconButton(
                        icon = Icons.Filled.Settings,
                        contentDescription = stringResource(R.string.st_tr_logs_settings),
                        onClick = { activeSheet = LogsSheet.Settings },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
                ) {
                    MiruCompactButton(
                        label = stringResource(
                            if (pausedSnapshot == null) R.string.st_tr_logs_pause else R.string.st_tr_logs_resume,
                        ),
                        icon = if (pausedSnapshot == null) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        selected = pausedSnapshot != null,
                        enabled = !isLoading,
                        onClick = {
                            pausedSnapshot = if (pausedSnapshot == null) liveEntries else null
                        },
                        modifier = Modifier.weight(1f),
                    )
                    MiruCompactButton(
                        label = stringResource(R.string.st_data_clear),
                        icon = Icons.Filled.DeleteOutline,
                        ink = MaterialTheme.colorScheme.error,
                        enabled = isError || entries.isNotEmpty() || liveEntries.isNotEmpty(),
                        onClick = { activeSheet = LogsSheet.ConfirmClear },
                        modifier = Modifier.weight(1f),
                    )
                }
                ChipRow(
                    options = listOf(
                        ChipOption(LogFilter.ALL.name, stringResource(R.string.st_tr_log_filter_all)),
                        ChipOption(LogFilter.RUNNING.name, stringResource(R.string.st_tr_log_running)),
                        ChipOption(LogFilter.SUCCESS.name, stringResource(R.string.st_tr_log_success)),
                        ChipOption(LogFilter.FAILED.name, stringResource(R.string.st_tr_log_failed)),
                        ChipOption(LogFilter.TIMEOUT.name, stringResource(R.string.st_tr_log_timeout)),
                    ),
                    selectedIds = setOf(filter.name),
                    onToggle = { id -> filter = LogFilter.valueOf(id) },
                    contentPadding = PaddingValues(0.dp),
                )
            }
        }

        when (uiState) {
            TranslationLogUiState.Loading -> item(key = "loading") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = MiruSpace.Xl),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        strokeWidth = MiruSpace.Xxs,
                        color = extra.accent,
                        modifier = Modifier.size(MiruSize.Indicator),
                    )
                }
            }

            is TranslationLogUiState.Error -> item(key = "error") {
                MiruSectionCard(
                    title = stringResource(R.string.st_tr_logs_load_error),
                    description = stringResource(R.string.st_tr_logs_load_error_desc),
                    contentPadding = PaddingValues(horizontal = MiruSpace.L, vertical = MiruSpace.M),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
                    ) {
                        MiruCompactButton(
                            label = stringResource(R.string.st_tr_logs_retry),
                            onClick = { store.retryLoad() },
                            modifier = Modifier.weight(1f),
                        )
                        MiruCompactButton(
                            label = stringResource(R.string.st_data_clear),
                            icon = Icons.Filled.DeleteOutline,
                            ink = MaterialTheme.colorScheme.error,
                            onClick = { activeSheet = LogsSheet.ConfirmClear },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            is TranslationLogUiState.Ready -> {
                if (filtered.isEmpty()) {
                    val hasEntries = entries.isNotEmpty()
                    item(key = "empty") {
                        MiruSectionCard(
                            title = stringResource(
                                when {
                                    hasEntries -> R.string.st_tr_logs_no_matches_title
                                    loggingDisabled -> R.string.st_tr_logs_disabled_empty_title
                                    else -> R.string.st_tr_logs_empty_title
                                },
                            ),
                            description = stringResource(
                                when {
                                    hasEntries -> R.string.st_tr_logs_no_matches_desc
                                    loggingDisabled -> R.string.st_tr_logs_disabled_empty_desc
                                    else -> R.string.st_tr_logs_empty_desc
                                },
                            ),
                            contentPadding = PaddingValues(horizontal = MiruSpace.L, vertical = MiruSpace.M),
                        ) {}
                    }
                } else {
                    items(filtered, key = { it.requestId }) { entry ->
                        MiruCard(
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(0.dp),
                        ) {
                            LogEntryRow(
                                entry = entry,
                                locale = locale,
                                onClick = {
                                    activeSheet = LogsSheet.EntryDetails(entry.requestId, entry)
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    when (val sheet = activeSheet) {
        is LogsSheet.EntryDetails -> {
            val entry = liveEntries.firstOrNull { it.requestId == sheet.requestId }
                ?: entries.firstOrNull { it.requestId == sheet.requestId }
                ?: sheet.fallback
            val report = remember(entry) { formatSanitizedLogReport(entry) }
            val providerName = providerLabel(entry.provider)
            val kindName = operationKindLabel(entry.kind)
            val timeText = remember(entry.timestampMs, locale) {
                formatLogTimestamp(entry.timestampMs, locale)
            }
            AppBottomSheet(
                title = "$providerName${entry.model?.let { " · $it" }.orEmpty()}",
                description = "$kindName · $timeText · ${formatCompactDuration(entry.durationMs, locale)}",
                onClose = { activeSheet = null },
                doneLabel = stringResource(R.string.st_tr_logs_copy),
                onDone = {
                    scope.launch {
                        clipboard.setClipEntry(
                            ClipEntry(ClipData.newPlainText("translation-log", report)),
                        )
                    }
                    Toast.makeText(context, R.string.st_copied, Toast.LENGTH_SHORT).show()
                },
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(MiruSpace.S)) {
                    DetailLine(stringResource(R.string.st_tr_logs_status), outcomeLabel(entry.outcome))
                    entry.bookTitle?.takeIf { it.isNotBlank() }?.let {
                        DetailLine(stringResource(R.string.st_tr_logs_book), it)
                    }
                    if (entry.bookTitles.isNotEmpty()) {
                        DetailLine(
                            stringResource(R.string.st_tr_logs_books),
                            buildString {
                                append(entry.bookTitles.joinToString(", "))
                                entry.bookCount?.takeIf { it > entry.bookTitles.size }?.let {
                                    append(" +${it - entry.bookTitles.size}")
                                }
                            },
                        )
                    }
                    entry.chapterTitle?.takeIf { it.isNotBlank() }?.let {
                        DetailLine(stringResource(R.string.st_tr_logs_chapter), it)
                    }
                    entry.chapterIndex?.let {
                        DetailLine(stringResource(R.string.st_tr_logs_chapter_number), it.toString())
                    }
                    entry.pageIndex?.let {
                        DetailLine(stringResource(R.string.st_tr_logs_page), (it + 1).toString())
                    }
                    entry.pageIndexes.takeIf { it.isNotEmpty() }?.let { pages ->
                        DetailLine(
                            stringResource(R.string.st_tr_logs_pages),
                            pages.joinToString(", ") { (it + 1).toString() },
                        )
                    }
                    entry.translatedBookTitle?.takeIf { it.isNotBlank() }?.let {
                        DetailLine(stringResource(R.string.st_tr_logs_translated_book), it)
                    }
                    entry.translatedBookTitles.takeIf { it.isNotEmpty() }?.let { titles ->
                        DetailLine(
                            stringResource(R.string.st_tr_logs_translated_books),
                            buildString {
                                append(titles.joinToString(", "))
                                entry.bookCount?.takeIf { it > titles.size }?.let {
                                    append(" +${it - titles.size}")
                                }
                            },
                        )
                    }
                    entry.translatedStatus?.takeIf { it.isNotBlank() }?.let {
                        DetailLine(stringResource(R.string.st_tr_logs_translated_status), it)
                    }
                    entry.translatedGenres.takeIf { it.isNotEmpty() }?.let { genres ->
                        DetailLine(
                            stringResource(R.string.st_tr_logs_translated_genres),
                            genres.joinToString(", "),
                        )
                    }
                    entry.translatedChapterSamples.takeIf { it.isNotEmpty() }?.let { chapters ->
                        DetailLine(
                            stringResource(R.string.st_tr_logs_translated_chapters),
                            buildString {
                                append(chapters.joinToString("; "))
                                entry.translatedChapterCount?.takeIf { it > chapters.size }?.let {
                                    append(" +${it - chapters.size}")
                                }
                            },
                        )
                    }
                    entry.httpStatus?.let { DetailLine("HTTP", it.toString()) }
                    entry.host?.let { DetailLine(stringResource(R.string.st_tr_logs_host), it) }
                    entry.keyLabel?.let { DetailLine(stringResource(R.string.st_tr_logs_key), it) }
                    DetailLine(
                        stringResource(R.string.st_tr_logs_payload),
                        stringResource(R.string.st_tr_logs_payload_fmt, entry.units, entry.chars),
                    )
                    DetailLine(stringResource(R.string.st_tr_logs_session), entry.sessionId)
                    entry.error?.takeIf { it.isNotBlank() }?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(MiruRadius.Control))
                                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                .padding(MiruSpace.S),
                        )
                    }
                    if (entry.attempts.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.st_tr_logs_attempts),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(top = MiruSpace.S),
                        )
                        entry.attempts.forEach { attempt ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(MiruRadius.Control))
                                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                    .padding(MiruSpace.S),
                                horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = buildString {
                                            append("${attempt.attempt}. ")
                                            append(outcomeLabel(attempt.outcome))
                                            attempt.httpStatus?.let { append(" · HTTP $it") }
                                            attempt.keyLabel?.let { append(" · $it") }
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = outcomeColor(attempt.outcome),
                                    )
                                    attempt.error?.takeIf { it.isNotBlank() }?.let { err ->
                                        Text(
                                            text = err,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = extra.muted,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Text(
                                    text = formatCompactDuration(attempt.durationMs, locale),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = extra.muted,
                                )
                            }
                        }
                    }
                }
            }
        }

        LogsSheet.Settings -> {
            val allEnabled = enabledProviders.size == ProviderId.entries.size
            val noneEnabled = enabledProviders.isEmpty()
            AppBottomSheet(
                title = stringResource(R.string.st_tr_logs_settings),
                description = stringResource(R.string.st_tr_logs_settings_desc),
                onClose = { activeSheet = null },
                closeLabel = stringResource(R.string.st_cancel),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(MiruSpace.S)) {
                    Text(
                        text = stringResource(R.string.st_tr_logs_limit),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.st_tr_logs_limit_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.muted,
                    )
                    ChipRow(
                        options = TranslationLogStore.MAX_ENTRY_OPTIONS.map { option ->
                            ChipOption(option.toString(), option.toString())
                        },
                        selectedIds = setOf(maxEntries.toString()),
                        onToggle = { id ->
                            val limit = id.toIntOrNull() ?: return@ChipRow
                            applyLogSettings(store, enabledProviders, limit)
                        },
                        contentPadding = PaddingValues(0.dp),
                    )
                    MiruRowDivider()
                    Text(
                        text = stringResource(
                            R.string.st_tr_logs_providers_fmt,
                            enabledProviders.size,
                            ProviderId.entries.size,
                        ),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MiruCompactButton(
                            label = stringResource(R.string.st_tr_logs_disable_all),
                            selected = noneEnabled,
                            enabled = !noneEnabled,
                            onClick = { applyLogSettings(store, emptySet()) },
                            modifier = Modifier.weight(1f),
                        )
                        MiruCompactButton(
                            label = stringResource(R.string.st_tr_logs_enable_all),
                            selected = allEnabled,
                            enabled = !allEnabled,
                            onClick = { applyLogSettings(store, ProviderId.entries.toSet()) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (noneEnabled) {
                        Text(
                            text = stringResource(R.string.st_tr_logs_disabled_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = extra.muted,
                        )
                    }
                    ProviderId.entries.forEach { provider ->
                        SettingsSwitchRow(
                            title = providerLabel(provider.name),
                            checked = provider in enabledProviders,
                            onChange = { checked ->
                                val next = if (checked) {
                                    enabledProviders + provider
                                } else {
                                    enabledProviders - provider
                                }
                                applyLogSettings(store, next)
                            },
                            horizontalPadding = 0.dp,
                        )
                        if (provider != ProviderId.entries.last()) {
                            MiruRowDivider()
                        }
                    }
                }
            }
        }

        LogsSheet.ConfirmClear -> AppBottomSheet(
            title = stringResource(R.string.st_tr_logs_clear_title),
            description = stringResource(R.string.st_tr_logs_clear_desc),
            onClose = { activeSheet = null },
            closeLabel = stringResource(R.string.st_cancel),
            doneLabel = stringResource(R.string.st_data_clear),
            doneDanger = true,
            onDone = {
                activeSheet = null
                pausedSnapshot = null
                scope.launch { store.clear() }
            },
        ) {}

        null -> Unit
    }
}

@Composable
private fun LogEntryRow(
    entry: TranslationLogEntry,
    locale: Locale,
    onClick: () -> Unit,
) {
    val extra = LocalMiruExtraColors.current
    val tint = outcomeColor(entry.outcome)
    val providerName = providerLabel(entry.provider)
    val kindName = operationKindLabel(entry.kind)
    val timeText = remember(entry.timestampMs, locale) {
        formatLogTimestamp(entry.timestampMs, locale)
    }
    val bookText = logBookSummary(entry)
    val chapterText = logChapterSummary(entry)
    val pageText = logPageSummary(entry)
    val translatedMetaText = logTranslatedMetaSummary(entry)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = MiruSize.Row)
            .clickable(onClick = onClick)
            .padding(horizontal = MiruSpace.L, vertical = MiruSpace.S),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MiruSpace.M),
    ) {
        Box(
            modifier = Modifier
                .size(MiruSpace.S)
                .clip(CircleShape)
                .background(tint),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(MiruSpace.Xs)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = buildString {
                        append(providerName)
                        entry.model?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                    },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = formatCompactDuration(entry.durationMs, locale),
                    style = MaterialTheme.typography.labelSmall,
                    color = extra.muted,
                )
            }
            Text(
                text = buildList {
                    add(timeText)
                    add(kindName)
                    entry.httpStatus?.let { add("HTTP $it") }
                    entry.host?.let { add(it) }
                    entry.keyLabel?.let { add(it) }
                }.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = extra.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            bookText?.let { book ->
                Text(
                    text = book,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            chapterText?.let { chapter ->
                Text(
                    text = chapter,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            pageText?.let { page ->
                Text(
                    text = page,
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            translatedMetaText?.let { meta ->
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            entry.error?.takeIf { it.isNotBlank() }?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = tint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    val extra = LocalMiruExtraColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(MiruSpace.M),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = extra.muted,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

private fun logBookSummary(entry: TranslationLogEntry): String? =
    entry.translatedBookTitle?.takeIf { it.isNotBlank() }
        ?: entry.translatedBookTitles.takeIf { it.isNotEmpty() }?.let { titles ->
            buildString {
                append(titles.joinToString(", "))
                entry.bookCount?.takeIf { it > titles.size }?.let { append(" +${it - titles.size}") }
            }
        }
        ?: entry.bookTitle?.takeIf { it.isNotBlank() }
        ?: entry.bookTitles.takeIf { it.isNotEmpty() }?.let { titles ->
            buildString {
                append(titles.joinToString(", "))
                entry.bookCount?.takeIf { it > titles.size }?.let { append(" +${it - titles.size}") }
            }
        }

private fun logChapterSummary(entry: TranslationLogEntry): String? = when {
    entry.chapterTitle?.isNotBlank() == true -> entry.chapterTitle
    entry.chapterIndex != null -> entry.chapterIndex.toString()
    else -> null
}

private fun logPageSummary(entry: TranslationLogEntry): String? = when {
    entry.pageIndexes.isNotEmpty() ->
        entry.pageIndexes.joinToString(", ") { (it + 1).toString() }
    entry.pageIndex != null -> (entry.pageIndex + 1).toString()
    else -> null
}

private fun logTranslatedMetaSummary(entry: TranslationLogEntry): String? = buildList {
    entry.translatedStatus?.takeIf { it.isNotBlank() }?.let { add(it) }
    if (entry.translatedGenres.isNotEmpty()) {
        add(entry.translatedGenres.joinToString(", "))
    }
    if (entry.translatedChapterSamples.isNotEmpty()) {
        add(entry.translatedChapterSamples.joinToString("; "))
    }
}.takeIf { it.isNotEmpty() }?.joinToString(" · ")

@Composable
private fun outcomeColor(outcome: String): Color = when (outcome) {
    TranslationLogOutcome.SUCCESS.name -> MaterialTheme.colorScheme.primary
    TranslationLogOutcome.FAILED.name -> MaterialTheme.colorScheme.error
    TranslationLogOutcome.TIMEOUT.name -> MaterialTheme.colorScheme.tertiary
    TranslationLogOutcome.CANCELLED.name -> LocalMiruExtraColors.current.muted
    else -> LocalMiruExtraColors.current.accent
}

@Composable
private fun outcomeLabel(outcome: String): String = stringResource(
    when (outcome) {
        TranslationLogOutcome.SUCCESS.name -> R.string.st_tr_log_success
        TranslationLogOutcome.FAILED.name -> R.string.st_tr_log_failed
        TranslationLogOutcome.TIMEOUT.name -> R.string.st_tr_log_timeout
        TranslationLogOutcome.CANCELLED.name -> R.string.st_tr_log_cancelled
        else -> R.string.st_tr_log_running
    },
)

@Composable
private fun operationKindLabel(kind: String): String = stringResource(
    when (kind) {
        TranslationOperationKind.CHAPTER.name -> R.string.st_tr_log_kind_chapter
        TranslationOperationKind.MANGA.name -> R.string.st_tr_log_kind_manga
        TranslationOperationKind.METADATA.name -> R.string.st_tr_log_kind_metadata
        TranslationOperationKind.TITLE.name -> R.string.st_tr_log_kind_title
        TranslationOperationKind.PAGE.name -> R.string.st_tr_log_kind_page
        TranslationOperationKind.TEST.name -> R.string.st_tr_log_kind_test
        TranslationOperationKind.DETECT.name -> R.string.st_tr_log_kind_detect
        else -> R.string.st_tr_log_kind_chapter
    },
)

internal fun formatLogTimestamp(
    timestampMs: Long,
    locale: Locale = Locale.getDefault(),
    zone: ZoneId = ZoneId.systemDefault(),
): String = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", locale)
    .withZone(zone)
    .format(Instant.ofEpochMilli(timestampMs))

internal fun formatSanitizedLogReport(entry: TranslationLogEntry): String = buildString {
    appendLine("provider=${entry.provider}")
    entry.model?.let { appendLine("model=$it") }
    appendLine("kind=${entry.kind}")
    appendLine("outcome=${entry.outcome}")
    appendLine("timestamp=${formatLogTimestamp(entry.timestampMs)}")
    entry.bookTitle?.let { title -> sanitizeLogTitle(title)?.let { appendLine("book=$it") } }
    sanitizeLogTitles(entry.bookTitles).takeIf { it.isNotEmpty() }?.let { titles ->
        appendLine("books=${titles.joinToString(", ")}")
        entry.bookCount?.takeIf { it > titles.size }?.let { appendLine("bookCount=$it") }
    } ?: entry.bookCount?.let { appendLine("bookCount=$it") }
    entry.chapterTitle?.let { title -> sanitizeLogTitle(title)?.let { appendLine("chapter=$it") } }
    entry.chapterIndex?.let { appendLine("chapterIndex=$it") }
    entry.pageIndex?.let { appendLine("page=${it + 1}") }
    entry.pageIndexes.takeIf { it.isNotEmpty() }?.let { pages ->
        appendLine("pages=${pages.joinToString(", ") { (it + 1).toString() }}")
    }
    entry.translatedBookTitle?.let { title ->
        sanitizeLogTitle(title)?.let { appendLine("translatedBook=$it") }
    }
    sanitizeLogTitles(entry.translatedBookTitles).takeIf { it.isNotEmpty() }?.let { titles ->
        appendLine("translatedBooks=${titles.joinToString(", ")}")
        entry.bookCount?.takeIf { it > titles.size }?.let { appendLine("translatedBookCount=$it") }
    }
    entry.translatedStatus?.let { status ->
        sanitizeLogTitle(status)?.let { appendLine("translatedStatus=$it") }
    }
    sanitizeLogGenres(entry.translatedGenres).takeIf { it.isNotEmpty() }?.let { genres ->
        appendLine("translatedGenres=${genres.joinToString(", ")}")
    }
    sanitizeLogTitles(entry.translatedChapterSamples).takeIf { it.isNotEmpty() }?.let { chapters ->
        appendLine("translatedChapters=${chapters.joinToString("; ")}")
    }
    entry.translatedChapterCount?.takeIf { it >= 0 }?.let {
        appendLine("translatedChapterCount=$it")
    }
    entry.httpStatus?.let { appendLine("httpStatus=$it") }
    entry.host?.let { appendLine("host=$it") }
    entry.keyLabel?.let { appendLine("key=$it") }
    appendLine("units=${entry.units} chars=${entry.chars}")
    appendLine("durationMs=${entry.durationMs ?: -1}")
    appendLine("sessionId=${entry.sessionId}")
    entry.error?.takeIf { it.isNotBlank() }?.let { appendLine("error=$it") }
    if (entry.attempts.isNotEmpty()) {
        appendLine("attempts:")
        entry.attempts.forEach { a ->
            append("  #${a.attempt} ${a.outcome}")
            a.httpStatus?.let { append(" http=$it") }
            a.keyLabel?.let { append(" key=$it") }
            a.durationMs?.let { append(" ms=$it") }
            a.error?.takeIf { it.isNotBlank() }?.let { append(" err=$it") }
            appendLine()
        }
    }
}.trimEnd()
