package dev.mirutime.app.features.glossary.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowRightAlt
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.mirutime.app.MiruApp
import dev.mirutime.app.R
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.app.features.settings.data.SettingsLanguages
import dev.mirutime.app.features.settings.ui.uiLanguageName
import dev.mirutime.core.log.MiruLog
import dev.mirutime.uikit.AppBottomSheet
import dev.mirutime.uikit.LocalMiruExtraColors
import dev.mirutime.uikit.MiruActionRow
import dev.mirutime.uikit.MiruInlineField
import dev.mirutime.uikit.MiruPairButton
import dev.mirutime.uikit.MiruPickerRow
import dev.mirutime.uikit.MiruRowDivider
import dev.mirutime.uikit.MiruSearchBar
import dev.mirutime.uikit.MiruSize
import dev.mirutime.uikit.MiruSpace
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class LanguageSide { SOURCE, TARGET }

/**
 * A shared glossary born empty, from the hub's Shared tab: the name the rows
 * carry, the pair it applies to, and the book whose title and cover it borrows.
 * The pair defaults to what the app is translating already, so the common case
 * is a name and Save.
 */
@Composable
internal fun NewSharedGlossarySheet(
    onClose: () -> Unit,
    onCreated: (Long) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val app = remember(context) { context.applicationContext as MiruApp }
    val repo = app.glossaryRepository
    val uiScope = rememberCoroutineScope()

    var name by remember { mutableStateOf("") }
    var source by remember {
        mutableStateOf(
            normalizedLanguage(AppSettings.translationRecentPairs.firstOrNull()?.source)
                .ifEmpty { normalizedLanguage(AppSettings.globalSource) },
        )
    }
    var target by remember {
        mutableStateOf(
            normalizedLanguage(AppSettings.translationRecentPairs.firstOrNull()?.target)
                .ifEmpty { normalizedLanguage(AppSettings.globalTarget) }
                .ifEmpty { "ru" },
        )
    }
    var linkedBook by remember { mutableStateOf<BookPick?>(null) }
    var pickingLanguage by remember { mutableStateOf<LanguageSide?>(null) }
    var pickingBook by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    val canSave = !busy &&
        name.isNotBlank() &&
        source.isNotBlank() &&
        target.isNotBlank() &&
        source != target

    fun save() {
        if (!canSave) return
        val link = linkedBook?.url
        busy = true
        failed = false
        uiScope.launch {
            try {
                val created = withContext(Dispatchers.IO) {
                    repo.createGlobalGlossary(name.trim(), source, target, link)
                }
                MiruLog.event("glossary", "shared-glossary-create", "linked" to (link != null))
                onCreated(created.glossaryId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                MiruLog.w("glossary", "event=shared-create-failed error=${err::class.simpleName}")
                Toast.makeText(context, resources.getString(R.string.gl_save_failed), Toast.LENGTH_SHORT).show()
                failed = true
            } finally {
                busy = false
            }
        }
    }

    AppBottomSheet(
        title = stringResource(R.string.gl_new_shared),
        description = stringResource(R.string.gl_new_shared_desc),
        onClose = { if (!busy) onClose() },
        doneLabel = stringResource(R.string.gl_save),
        doneEnabled = canSave,
        doneBusy = busy,
        closeEnabled = !busy,
        closeLabel = stringResource(R.string.gl_cancel),
        onDone = { save() },
        compact = true,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(MiruSpace.Xs)) {
            if (failed) {
                Text(
                    text = stringResource(R.string.gl_save_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            MiruInlineField(
                value = name,
                onValueChange = { name = it; failed = false },
                placeholder = stringResource(R.string.gl_name_label),
                contentDescription = stringResource(R.string.gl_name_label),
                isError = failed && name.isBlank(),
            )
            // The pair reads like every other pair in the app; picking stacks
            // the language list on top of this sheet.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
                modifier = Modifier.fillMaxWidth(),
            ) {
                MiruPairButton(
                    caption = stringResource(R.string.st_tr_source),
                    label = languageLabel(source),
                    onClick = { pickingLanguage = LanguageSide.SOURCE },
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowRightAlt,
                    contentDescription = null,
                    tint = LocalMiruExtraColors.current.muted,
                    modifier = Modifier.size(MiruSize.Indicator),
                )
                MiruPairButton(
                    caption = stringResource(R.string.st_tr_target),
                    label = languageLabel(target),
                    onClick = { pickingLanguage = LanguageSide.TARGET },
                    modifier = Modifier.weight(1f),
                )
            }
            if (source.isNotBlank() && source == target) {
                Text(
                    text = stringResource(R.string.st_pt_pair_same),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            MiruRowDivider()
            MiruActionRow(
                icon = Icons.Filled.Link,
                title = stringResource(R.string.gl_link_book),
                subtitle = linkedBook?.title ?: stringResource(R.string.gl_link_book_desc),
                onClick = { pickingBook = true },
            )
            linkedBook?.let { book ->
                MiruActionRow(
                    icon = Icons.Filled.LinkOff,
                    title = stringResource(R.string.gl_unlink_book),
                    subtitle = book.title,
                    onClick = { linkedBook = null },
                )
            }
        }
    }

    pickingLanguage?.let { side ->
        LanguageChoiceSheet(
            title = stringResource(
                if (side == LanguageSide.SOURCE) R.string.st_tr_source else R.string.st_tr_target,
            ),
            selected = if (side == LanguageSide.SOURCE) source else target,
            onClose = { pickingLanguage = null },
            onPick = { code ->
                if (side == LanguageSide.SOURCE) source = code else target = code
                pickingLanguage = null
            },
        )
    }

    if (pickingBook) {
        BookPickerSheet(
            title = stringResource(R.string.gl_link_choose),
            selectedUrl = linkedBook?.url,
            onClose = { pickingBook = false },
            onPick = { book ->
                linkedBook = book
                // A book written in one language seeds the pair; a picked
                // language stays when the book does not name one.
                normalizedLanguage(book.originLanguage).takeIf { it.isNotEmpty() }
                    ?.let { source = it }
                pickingBook = false
            },
        )
    }
}

@Composable
private fun languageLabel(code: String): String =
    if (code.isBlank()) stringResource(R.string.st_tr_not_set) else uiLanguageName(code)

/** The translation languages as one searchable list, on top of the form. */
@Composable
private fun LanguageChoiceSheet(
    title: String,
    selected: String,
    onPick: (String) -> Unit,
    onClose: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val needle = query.trim()
    val languages = SettingsLanguages.translation.filter {
        needle.isEmpty() ||
            uiLanguageName(it).contains(needle, ignoreCase = true) ||
            it.contains(needle, ignoreCase = true)
    }
    AppBottomSheet(
        title = title,
        description = "",
        onClose = onClose,
        compact = true,
        contentScrollable = false,
        stickyHeader = {
            MiruSearchBar(
                value = query,
                onValueChange = { query = it },
                placeholder = stringResource(R.string.st_pt_lang_search),
                onClear = { query = "" },
                plate = false,
            )
        },
    ) {
        LazyColumn(modifier = Modifier.fillMaxWidth()) {
            items(languages, key = { it }) { code ->
                MiruPickerRow(
                    title = uiLanguageName(code),
                    meta = code.uppercase(),
                    selected = code == selected,
                    onClick = { onPick(code) },
                )
            }
        }
    }
}
