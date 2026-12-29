package dev.mirutime.app.features.glossary.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.mirutime.app.R
import dev.mirutime.core.log.MiruLog
import dev.mirutime.data.library.GlossaryRepository
import dev.mirutime.glossary.GlossaryScope
import dev.mirutime.glossary.TermCategory
import dev.mirutime.glossary.TranslationOrigin
import dev.mirutime.glossary.sanitizeTermText
import dev.mirutime.uikit.MiruChipFlow
import dev.mirutime.uikit.MiruFilterChip
import dev.mirutime.uikit.MiruInlineField
import dev.mirutime.uikit.MiruSpace
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One term being edited, for both containers: the inline row of a glossary
 * list and the sheet a reader tap opens. The fields and the write policy live
 * here so the two containers never drift; each one only decides where the
 * editor sits and who owns the Save button.
 *
 * Saving is explicit, never per keystroke: a rename rewrites the term's uid
 * (`upsertTerm` + delete of the old row) and "only this book" copies the term
 * into another glossary, so a live save would thrash the database and the
 * reader's underlines while the user is still typing.
 */
internal class TermEditorState(
    private val repo: GlossaryRepository,
    private val scope: CoroutineScope,
    private val bookId: Long?,
    val targetLang: String,
    private val termUid: String?,
    private val createGlossaryId: Long?,
    initial: TermRecord?,
    /** A candidate's source the user tapped "add" on; empty for a blank term. */
    initialSource: String? = null,
    /** The candidate's translation, already used by the book's chapters. */
    initialTranslation: String? = null,
    /** The candidate's other spellings; a creating editor starts with them. */
    initialVariants: List<String> = emptyList(),
    /** Source language used if a new term creates the book glossary on save. */
    private val createSourceLanguage: String? = null,
    private val onClose: () -> Unit,
) {
    val isCreating: Boolean = termUid == null

    var record by mutableStateOf(initial)
        private set
    var loading by mutableStateOf(termUid != null && initial == null)
        private set
    var loadFailed by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    // A failed write leaves the fields as typed so the user can retry.
    var failed by mutableStateOf(false)

    var source by mutableStateOf(initial?.term?.canonicalOriginal ?: initialSource.orEmpty())
    var translation by mutableStateOf(initial?.preferred ?: initialTranslation.orEmpty())
    var category by mutableStateOf(categoryOf(initial?.term?.category))
    var gender by mutableStateOf(initial?.term?.gender.orEmpty())
    var note by mutableStateOf(initial?.term?.note.orEmpty())
    var onlyThisBook by mutableStateOf(false)
    var addedVariants by mutableStateOf(if (isCreating) initialVariants else emptyList<String>())
    var variantInput by mutableStateOf("")
    var confirmDelete by mutableStateOf(false)

    /** A shared term edited from a book can stay shared or fork into the book. */
    val canPickScope: Boolean
        get() = !isCreating && bookId != null && record?.glossary?.scope == GlossaryScope.GLOBAL.name

    val canSave: Boolean
        get() = !busy &&
            targetLang.isNotBlank() &&
            sanitizeTermText(source).isNotEmpty() &&
            sanitizeTermText(translation).isNotEmpty() &&
            (!isCreating || createGlossaryId != null || bookId != null)

    /** The spellings the reader already knows, preferred one included. */
    val variants: List<String>
        get() = (record?.variants.orEmpty() + addedVariants +
            listOfNotNull(sanitizeTermText(translation).takeIf { it.isNotEmpty() }))
            .filter { it.isNotBlank() }
            .distinct()

    suspend fun load() {
        val uid = termUid ?: return
        loading = true
        loadFailed = false
        val loaded = withContext(Dispatchers.IO) {
            runCatching { repo.findTerm(uid, targetLang) }
                .onFailure {
                    MiruLog.w("glossary", "event=term-editor-load-failed error=${it::class.simpleName}")
                }
                .getOrNull()
        }
        record = loaded
        loadFailed = loaded == null
        if (loaded != null) {
            source = loaded.term.canonicalOriginal
            translation = loaded.preferred.orEmpty()
            category = categoryOf(loaded.term.category)
            gender = loaded.term.gender.orEmpty()
            note = loaded.term.note.orEmpty()
            onlyThisBook = false
        }
        loading = false
    }

    /** [close] is false for the picks that belong to an open editor. */
    private fun write(close: Boolean = true, block: suspend GlossaryRepository.() -> Unit) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try {
                withContext(Dispatchers.IO) { repo.block() }
                MiruLog.event("glossary", "term-editor-write", "bookId" to bookId, "create" to isCreating)
                if (close) onClose()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                MiruLog.w("glossary", "event=term-editor-write-failed error=${err::class.simpleName}")
                failed = true
            } finally {
                busy = false
            }
        }
    }

    fun save() {
        if (!canSave) return
        val cleanSource = sanitizeTermText(source)
        val cleanTranslation = sanitizeTermText(translation)
        val localCategory = category
        val localGender = gender.trim().ifEmpty { null }
        val localNote = note.trim().ifEmpty { null }
        write {
            val targetId = targetGlossaryId() ?: return@write
            val loaded = record
            val edited = loaded?.takeIf { targetId == it.glossary.glossaryId }
            val uid = if (loaded != null && edited == null) {
                // "Only this book" on a shared term: a book copy carries the change.
                ensureShadow(
                    bookGlossaryId = targetId,
                    record = loaded,
                    targetLang = targetLang,
                    source = cleanSource,
                    category = localCategory,
                    gender = localGender,
                    note = localNote,
                )
            } else if (edited != null && sanitizeTermText(edited.term.canonicalOriginal) != cleanSource) {
                val renamed = upsertTerm(
                    glossaryId = targetId,
                    source = cleanSource,
                    category = localCategory,
                    gender = localGender,
                    note = localNote,
                    caseSensitive = edited.term.caseSensitive,
                    origin = TranslationOrigin.USER,
                    ignored = edited.term.ignored,
                )
                edited.variants.forEach { addVariant(renamed, targetLang, it, TranslationOrigin.USER) }
                if (renamed != edited.term.termUid) deleteTerm(edited.term.termUid)
                renamed
            } else {
                upsertTerm(
                    glossaryId = targetId,
                    source = cleanSource,
                    category = localCategory,
                    gender = localGender,
                    note = localNote,
                    caseSensitive = edited?.term?.caseSensitive ?: caseSensitiveFor(cleanSource),
                    origin = TranslationOrigin.USER,
                    ignored = edited?.term?.ignored ?: false,
                )
            }
            setPreferred(uid, targetLang, cleanTranslation, TranslationOrigin.USER)
            // A creating editor holds its spellings until Save; nothing was
            // written while the sheet stayed open.
            if (isCreating) {
                addedVariants.forEach { addVariant(uid, targetLang, it, TranslationOrigin.USER) }
            }
        }
    }

    fun pickPreferred(text: String) {
        val clean = sanitizeTermText(text)
        if (clean.isEmpty()) return
        translation = clean
        // A creating term writes nothing before Save.
        val loaded = record ?: return
        // A variant chosen under "Only this book" belongs to the book copy, not
        // to the shared term every other book reads.
        write(close = false) {
            val targetId = targetGlossaryId() ?: return@write
            val uid = if (targetId == loaded.glossary.glossaryId) {
                loaded.term.termUid
            } else {
                ensureShadow(targetId, loaded, targetLang)
            }
            setPreferred(uid, targetLang, clean, TranslationOrigin.USER)
        }
    }

    fun addVariant() {
        val text = sanitizeTermText(variantInput)
        if (text.isEmpty() || busy) return
        variantInput = ""
        addedVariants = addedVariants + text
        // A creating term writes nothing before Save.
        val uid = termUid ?: return
        write(close = false) { addVariant(uid, targetLang, text, TranslationOrigin.USER) }
    }

    fun ignore(bookOnly: Boolean) {
        val loaded = record ?: return
        write {
            when {
                loaded.glossary.scope == GlossaryScope.BOOK.name -> setIgnored(loaded.term.termUid, true)
                bookOnly && bookId != null -> {
                    val bookGlossaryId = ensureBookGlossary(bookId).glossaryId
                    upsertTerm(
                        glossaryId = bookGlossaryId,
                        source = loaded.term.canonicalOriginal,
                        category = categoryOf(loaded.term.category),
                        gender = loaded.term.gender,
                        note = loaded.term.note,
                        caseSensitive = loaded.term.caseSensitive,
                        origin = TranslationOrigin.USER,
                        ignored = true,
                    )
                }
                else -> setIgnored(loaded.term.termUid, true)
            }
        }
    }

    fun unignore() {
        val uid = record?.term?.termUid ?: return
        write { setIgnored(uid, false) }
    }

    fun delete() {
        val uid = termUid ?: return
        if (!confirmDelete) {
            confirmDelete = true
            return
        }
        write { deleteTerm(uid) }
    }

    /** Where a save lands: the shared term, or this book's copy of it. */
    private suspend fun GlossaryRepository.targetGlossaryId(): Long? = when {
        isCreating -> createGlossaryId
            ?: bookId?.let { ensureBookGlossary(it, createSourceLanguage).glossaryId }
        record == null -> null
        onlyThisBook && bookId != null -> ensureBookGlossary(bookId).glossaryId
        else -> record?.glossary?.glossaryId
    }
}

/**
 * The editor's fields, actions and errors, without any container chrome: the
 * list row shows it under the collapsed line, the sheet shows it under its
 * title. Save belongs to the container (the sheet's Done, the row's footer).
 */
@Composable
internal fun TermEditorBody(
    state: TermEditorState,
    modifier: Modifier = Modifier,
) {
    val record = state.record
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(MiruSpace.Xs),
    ) {
        if (state.failed) {
            Text(
                text = stringResource(R.string.gl_save_failed),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (record?.term?.ignored == true) {
            GlossaryHint(stringResource(R.string.gl_ignored_hint))
        }

        // Original and translation sit side by side: the pair is the term, and
        // a second line would be the dead space this list is meant to avoid.
        Row(
            horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
            modifier = Modifier.fillMaxWidth(),
        ) {
            MiruInlineField(
                value = state.source,
                onValueChange = { state.source = it; state.failed = false },
                placeholder = stringResource(R.string.gl_source_label),
                contentDescription = stringResource(R.string.gl_source_label),
                isError = state.failed && state.source.isBlank(),
                modifier = Modifier.weight(1f),
            )
            MiruInlineField(
                value = state.translation,
                onValueChange = { state.translation = it; state.failed = false },
                placeholder = stringResource(R.string.gl_translation_label),
                contentDescription = stringResource(R.string.gl_translation_label),
                isError = state.failed && state.translation.isBlank(),
                modifier = Modifier.weight(1f),
            )
        }

        if (state.canPickScope) {
            MiruChipFlow(modifier = Modifier.fillMaxWidth()) {
                MiruFilterChip(
                    selected = state.onlyThisBook,
                    onClick = { state.onlyThisBook = true },
                    label = stringResource(R.string.gl_scope_book),
                    touchTarget = CompactChipTouch,
                )
                MiruFilterChip(
                    selected = !state.onlyThisBook,
                    onClick = { state.onlyThisBook = false },
                    label = stringResource(R.string.gl_scope_everywhere),
                    touchTarget = CompactChipTouch,
                )
            }
        }

        if (record != null || state.variants.isNotEmpty()) {
            // The preferred translation stays in the list so the chosen one is
            // visible; the rest are spellings the reader also knows. A new term
            // starts with the ones its candidate already carried.
            if (state.variants.isNotEmpty()) {
                MiruChipFlow(modifier = Modifier.fillMaxWidth()) {
                    state.variants.forEach { variant ->
                        MiruFilterChip(
                            selected = variant == sanitizeTermText(state.translation),
                            onClick = { state.pickPreferred(variant) },
                            label = variant,
                            enabled = !state.busy,
                            touchTarget = CompactChipTouch,
                        )
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MiruSpace.Xs),
                modifier = Modifier.fillMaxWidth(),
            ) {
                MiruInlineField(
                    value = state.variantInput,
                    onValueChange = { state.variantInput = it },
                    placeholder = stringResource(R.string.gl_variant_add_hint),
                    contentDescription = stringResource(R.string.gl_variant_add),
                    modifier = Modifier.weight(1f),
                )
                MiruFilterChip(
                    selected = false,
                    onClick = { state.addVariant() },
                    label = "+ " + stringResource(R.string.gl_variant_add),
                    enabled = !state.busy && state.variantInput.isNotBlank(),
                    touchTarget = CompactChipTouch,
                )
            }
        }

        MiruChipFlow(modifier = Modifier.fillMaxWidth()) {
            TermCategory.entries.forEach { option ->
                MiruFilterChip(
                    selected = state.category == option,
                    onClick = {
                        state.category = if (state.category == option) null else option
                    },
                    label = stringResource(categoryLabel(option)),
                    touchTarget = CompactChipTouch,
                )
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(MiruSpace.S),
            modifier = Modifier.fillMaxWidth(),
        ) {
            MiruInlineField(
                value = state.note,
                onValueChange = { state.note = it },
                placeholder = stringResource(R.string.gl_note),
                contentDescription = stringResource(R.string.gl_note_hint),
                modifier = Modifier.weight(2f),
            )
            MiruInlineField(
                value = state.gender,
                onValueChange = { state.gender = it },
                placeholder = stringResource(R.string.gl_gender),
                contentDescription = stringResource(R.string.gl_gender_hint),
                modifier = Modifier.weight(1f),
            )
        }
        // A filled gender is the model's guess from the scene, not a fact.
        if (state.gender.isNotBlank()) {
            GlossaryHint(stringResource(R.string.gl_gender_model_hint))
        }

        MiruChipFlow(modifier = Modifier.fillMaxWidth()) {
            if (record != null) {
                when {
                    record.term.ignored -> MiruFilterChip(
                        selected = false,
                        onClick = { state.unignore() },
                        label = stringResource(R.string.gl_unignore),
                        enabled = !state.busy,
                        touchTarget = CompactChipTouch,
                    )
                    state.canPickScope -> {
                        MiruFilterChip(
                            selected = false,
                            onClick = { state.ignore(bookOnly = true) },
                            label = stringResource(R.string.gl_ignore_book),
                            enabled = !state.busy,
                            touchTarget = CompactChipTouch,
                        )
                        MiruFilterChip(
                            selected = false,
                            onClick = { state.ignore(bookOnly = false) },
                            label = stringResource(R.string.gl_ignore_everywhere),
                            enabled = !state.busy,
                            touchTarget = CompactChipTouch,
                        )
                    }
                    else -> MiruFilterChip(
                        selected = false,
                        onClick = { state.ignore(bookOnly = false) },
                        label = stringResource(R.string.gl_ignore),
                        enabled = !state.busy,
                        touchTarget = CompactChipTouch,
                    )
                }
                // Two taps, the second one worded as the question it answers.
                MiruFilterChip(
                    selected = state.confirmDelete,
                    onClick = { state.delete() },
                    label = stringResource(
                        if (state.confirmDelete) R.string.gl_delete_sure else R.string.gl_delete,
                    ),
                    enabled = !state.busy,
                    touchTarget = CompactChipTouch,
                )
            }
        }
        if (record != null && state.confirmDelete) {
            Text(
                text = stringResource(
                    if (state.canPickScope) {
                        R.string.gl_delete_confirm_global
                    } else {
                        R.string.gl_delete_confirm
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** The book-scoped copy that overrides a shared term for one book. */
private suspend fun GlossaryRepository.ensureShadow(
    bookGlossaryId: Long,
    record: TermRecord,
    targetLang: String,
    source: String = record.term.canonicalOriginal,
    category: TermCategory? = categoryOf(record.term.category),
    gender: String? = record.term.gender,
    note: String? = record.term.note,
): String {
    val uid = upsertTerm(
        glossaryId = bookGlossaryId,
        source = source,
        category = category,
        gender = gender,
        note = note,
        caseSensitive = record.term.caseSensitive,
        origin = TranslationOrigin.USER,
        ignored = false,
    )
    // The shadow must keep the shared term's spellings, or this book would
    // silently lose underlines the other books still have.
    record.variants.forEach { addVariant(uid, targetLang, it, TranslationOrigin.USER) }
    return uid
}
