package dev.mirutime.app.features.settings.data

import android.content.SharedPreferences
import dev.mirutime.app.features.finder.domain.CatalogFilters
import dev.mirutime.app.features.finder.domain.CatalogSort
import dev.mirutime.app.features.finder.domain.FilterPreset
import dev.mirutime.app.features.finder.domain.LocalSources
import dev.mirutime.app.features.library.domain.CardStyle
import dev.mirutime.core.text.RegexRule
import dev.mirutime.core.text.RegexRuleScope
import dev.mirutime.translator.ProviderId
import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

// Values that must survive process death. Compose-only state (selection
// dialogs, scroll positions, ...) deliberately stays out of this class.
// Keys are the real persisted preference keys.
val defaultPromptPresets: List<Pair<String, String>> = listOf(
    "Literary" to "Translate {source_language} web novel text into {target_language}. Keep the author's voice, names and honorifics.",
    "Literal" to "Translate from {source_language} to {target_language} as literally as possible. Do not add or remove information.",
)

// The built-in local sources are pinned on a fresh install.
// Only a missing pref falls back here; an explicit empty list stays empty.
val defaultPinnedSources: List<String> = listOf(LocalSources.Books, LocalSources.Manga)

val defaultTranslationLogProviders: List<String> = ProviderId.entries.map { it.name }
const val DefaultTranslationLogMaxEntries: Int = 1000
const val MinTranslationLogMaxEntries: Int = 100
const val MaxTranslationLogMaxEntries: Int = 5000
// Per-plugin delays share this ceiling; the global download delay keeps its own.
const val MaxPluginDelayMs: Int = 10_000
// Additive jitter: default preserves the previous 25% spread, 0 disables it.
const val DefaultDelayJitterPercent: Int = 25
const val MaxDelayJitterPercent: Int = 50

internal fun canonicalTranslationLogProviders(values: Collection<String>): List<String> {
    val known = values.mapNotNull { raw -> ProviderId.from(raw)?.name }.toSet()
    return ProviderId.entries.map { it.name }.filter { it in known }
}

// ReaderStyle is intentionally absent: PrefsReaderConfigStore owns it in its
// own preferences file. The download manager's fake work list and the
// selection/dialog/draft state of settings screens are also not settings.
@Serializable
data class PersistedSettings(
    val appLanguage: String = "system",
    val appFontFamily: String = AppFontDefault,
    val appCustomFontFile: String? = null,
    val appCustomFontName: String? = null,
    val downloadKeepMangaCache: Boolean = true,
    val downloadPagesAfterView: Boolean = false,
    val videoVariantByBook: Map<String, String> = emptyMap(),
    val videoAutoNext: Boolean = true,
    val videoSeekStepMs: Int = 10_000,
    val videoControllerAutoHideMs: Int = 3_500,
    val videoGestureDragThreshold: Float = 0.06f,
    val videoGestureSwappedSides: Boolean = false,
    val videoGestureDoubleTap: Boolean = true,
    val videoGestureVerticalSwipe: Boolean = true,
    val videoGestureLongPressSpeed: Boolean = true,
    val gridColumns: Int = 3,
    val listLayout: String = "grid",
    val libraryShowContinue: Boolean = false,
    val cardStyle: CardStyle = CardStyle.Mat,
    val sourceStrip: String = "below",
    val textScale: Int = 100,
    val uiScale: Int = 100,
    val newestFirst: Boolean = true,
    val pinnedSources: List<String> = defaultPinnedSources,
    val filterPresets: Map<String, List<FilterPreset>> = emptyMap(),
    val searchHistory: Map<String, List<String>> = emptyMap(),
    val catalogCoverBackfill: Boolean = true,
    val appUpdateCheck: Boolean = true,
    val libraryAutoUpdate: Boolean = true,
    val libraryLastRunAt: Long = 0L,
    val libraryIntervalHours: Int = 24,
    val updateWifiOnly: Boolean = false,
    val updateWhileCharging: Boolean = true,
    val translationGlobalMode: Boolean = false,
    val globalSource: String = "en",
    val globalTarget: String = "",
    val provider: String = "GOOGLE_PA",
    val mangaTranslationMode: String = "chapter",
    val mangaTranslationAhead: Int = 5,
    val googlePaKeys: String = "",
    val geminiKeys: String = "",
    val geminiModel: String = "gemini-3.5-flash-lite",
    val geminiReasoningEffort: String = "",
    val openAiKeys: String = "",
    val openAiModel: String = "gpt-4o-mini",
    val openAiBaseUrl: String = "https://api.openai.com",
    val openAiReasoningEffort: String = "",
    val openAiCompatibleKeys: String = "",
    val openAiCompatibleModel: String = "",
    val openAiCompatibleBaseUrl: String = "",
    val openAiCompatibleReasoningEffort: String = "",
    val openAiCompatibleResponseFormat: String = "",
    val openAiCompatibleExtraBody: String = "",
    val openAiCompatibleHeaders: String = "",
    val openAiCompatibleResponsePath: String = "",
    val anthropicKeys: String = "",
    val anthropicModel: String = "claude-sonnet-5-5",
    val anthropicReasoningEffort: String = "",
    val deeplKeys: String = "",
    val yandexCloudKeys: String = "",
    val yandexCloudFolderId: String = "",
    val activePrompt: String = "",
    val mangaPrompt: String = "",
    val promptPresets: List<Pair<String, String>> = defaultPromptPresets,
    val promptEnglishLocale: Boolean = true,
    val promptRawMode: Boolean = false,
    val maxOutputTokens: Int = 0,
    val timeoutSeconds: Int = 180,
    val maxAttempts: Int = 6,
    val maxCharsPerRequest: Int = 0,
    val chunkConcurrency: Int = 8,
    val useJsonSchema: Boolean = false,
    val parallelEnabled: Boolean = false,
    val parallelOrder: String = "TRANSLATION_FIRST",
    val glossaryEnabled: Boolean = true,
    val llmGlossaryLearning: Boolean = true,
    val novelPrompts: List<NovelPrompt> = emptyList(),
    val pluginTranslation: Map<String, PluginTranslation> = emptyMap(),
    val novelTranslation: Map<String, NovelTranslation> = emptyMap(),
    val translationFavorites: List<String> = emptyList(),
    val translationRecentPairs: List<TranslationPair> = emptyList(),
    val globalRegexRules: List<RegexRule> = emptyList(),
    val novelRegexRules: Map<String, List<RegexRule>> = emptyMap(),
    // Null means "written by a build without list-level apply-to": derive from
    // the stored per-rule scopes instead of resetting every rule to Both.
    val globalRegexApplyTo: RegexRuleScope? = null,
    val novelRegexApplyTo: Map<String, RegexRuleScope> = emptyMap(),
    val nextRuleId: Long = 100L,
    val userAgent: String = "",
    val cloudflareBypass: Boolean = true,
    val massAddDelayMs: Int = 2000,
    val downloadDelayMs: Int = 2000,
    val downloadPageDelayMs: Int = 250,
    val downloadDelayBySource: Map<String, Int> = emptyMap(),
    val chapterOpenDelayBySource: Map<String, Int> = emptyMap(),
    val delayJitterPercent: Int = DefaultDelayJitterPercent,
    val downloadJitterBySource: Map<String, Int> = emptyMap(),
    val autoBackup: Boolean = false,
    val backupDirectory: String = "",
    val backupMaxCount: Int = 5,
    val backupIntervalMinutes: Int = 1440,
    val backupIncludeImages: Boolean = true,
    val backupIncludeSettings: Boolean = true,
    val backupIncludePlugins: Boolean = true,
    val backupIncludeHistoryOnly: Boolean = false,
    val backupLastTimestamp: Long = 0L,
    val autoBackupLastTimestamp: Long = 0L,
    val exportDirectory: String = "",
    // Schema version of `book_search` content written by this build. 0 = the
    // index predates genres in `books.genresJson`, so startup backfills it.
    val searchIndexVersion: Int = 0,
    val translationLogEnabledProviders: List<String> = defaultTranslationLogProviders,
    val translationLogMaxEntries: Int = DefaultTranslationLogMaxEntries,
) {
    // API keys must never reach a log line. The generated data-class toString
    // would print every field, so keep only non-secret values here.
    override fun toString(): String =
        "PersistedSettings(provider=$provider, translationGlobalMode=$translationGlobalMode, " +
            "globalSource=$globalSource, globalTarget=$globalTarget, " +
            "presets=${promptPresets.size}, maxOutputTokens=$maxOutputTokens, " +
            "timeoutSeconds=$timeoutSeconds, maxAttempts=$maxAttempts, " +
            "geminiEffort=${sanitizeReasoningEffortForLog(geminiReasoningEffort)}, " +
            "openAiEffort=${sanitizeReasoningEffortForLog(openAiReasoningEffort)}, " +
            "compatibleEffort=${sanitizeReasoningEffortForLog(openAiCompatibleReasoningEffort)}, " +
            "compatibleFormat=${sanitizeResponseFormatForLog(openAiCompatibleResponseFormat)}, " +
            "compatibleExtraBody=${openAiCompatibleExtraBody.isNotBlank()}, " +
            "compatibleHeaders=${openAiCompatibleHeaders.isNotBlank()}, " +
            "compatibleResponsePath=${openAiCompatibleResponsePath.isNotBlank()}, " +
            "anthropicEffort=${sanitizeReasoningEffortForLog(anthropicReasoningEffort)}, " +
            "promptRawMode=$promptRawMode, " +
            "chunkConcurrency=$chunkConcurrency, appLanguage=$appLanguage, " +
            "gridColumns=$gridColumns, listLayout=$listLayout, cardStyle=$cardStyle, " +
            "pinnedSources=${pinnedSources.size}, filterPresets=${filterPresets.size}, " +
            "novelPrompts=${novelPrompts.size}, pluginTranslation=${pluginTranslation.size}, " +
            "novelTranslation=${novelTranslation.size}, favorites=${translationFavorites.size}, " +
            "recentPairs=${translationRecentPairs.size}, " +
            "globalRegexRules=${globalRegexRules.size}, novelRegexRules=${novelRegexRules.size}, " +
            "autoBackup=$autoBackup, backupMaxCount=$backupMaxCount, " +
            "backupIntervalMinutes=$backupIntervalMinutes, " +
            "backupIncludeImages=$backupIncludeImages, " +
            "backupIncludeSettings=$backupIncludeSettings, " +
            "backupIncludePlugins=$backupIncludePlugins, " +
            "backupIncludeHistoryOnly=$backupIncludeHistoryOnly, " +
            "backupLastTimestamp=$backupLastTimestamp, " +
            "autoBackupLastTimestamp=$autoBackupLastTimestamp, " +
            "translationLogProviders=${translationLogEnabledProviders.size}, " +
            "translationLogMaxEntries=$translationLogMaxEntries)"
}

// JVM-testable seam over SharedPreferences. Values are String/Int/Long/Boolean.
interface KeyValueStore {
    fun contains(key: String): Boolean
    fun getString(key: String): String?
    fun getInt(key: String): Int?
    fun getLong(key: String): Long?
    fun getBoolean(key: String): Boolean?
    // False when the platform store refused the write (commit() failure).
    fun put(values: Map<String, Any>): Boolean
}

// Old persisted card names stay readable. The UI and renderer only use the
// approved presets; backup/restore never loses the user's choice.
internal fun migrateCardStyle(raw: String?): CardStyle = when (raw) {
    null -> CardStyle.Mat
    "CoverTitle" -> CardStyle.OnCover
    "BelowCover" -> CardStyle.Mat
    "Stats" -> CardStyle.ProgressAbove
    "Horizontal" -> CardStyle.Horizontal
    else -> CardStyle.entries.firstOrNull { it.name == raw } ?: CardStyle.Mat
}

// The 2.0/1.5 chips shipped in the first release are shut down (404 on the API),
// so a stored id is mapped to the current lite tier instead of failing at runtime.
internal fun migrateGeminiModel(id: String): String = when (id) {
    "gemini-2.0-flash-exp", "gemini-1.5-flash", "gemini-1.5-pro" -> "gemini-3.5-flash-lite"
    else -> id
}

class SharedPreferencesKeyValueStore(
    private val prefs: SharedPreferences,
) : KeyValueStore {

    override fun contains(key: String): Boolean = prefs.contains(key)

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun getInt(key: String): Int? =
        if (prefs.contains(key)) prefs.getInt(key, 0) else null

    override fun getLong(key: String): Long? =
        if (prefs.contains(key)) prefs.getLong(key, 0L) else null

    override fun getBoolean(key: String): Boolean? =
        if (prefs.contains(key)) prefs.getBoolean(key, false) else null

    override fun put(values: Map<String, Any>): Boolean {
        val editor = prefs.edit()
        values.forEach { (key, value) ->
            when (value) {
                is String -> editor.putString(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Boolean -> editor.putBoolean(key, value)
                else -> error("Unsupported settings value type: ${value::class.java.name}")
            }
        }
        // Callers run this on Dispatchers.IO; commit() keeps a process death
        // from dropping the last write (apply() is fire-and-forget).
        return editor.commit()
    }
}

private val KNOWN_REASONING_EFFORTS = setOf(
    "off",
    "none",
    "minimal",
    "low",
    "medium",
    "high",
    "xhigh",
    "max",
)

internal fun sanitizeReasoningEffortForLog(raw: String): String {
    val norm = raw.trim().lowercase()
    return when {
        norm.isEmpty() -> "default"
        norm in KNOWN_REASONING_EFFORTS -> norm
        norm.toIntOrNull() != null -> "numeric"
        else -> "custom"
    }
}

private val KNOWN_RESPONSE_FORMATS = setOf("json_object", "json_schema", "off")

internal fun sanitizeResponseFormatForLog(raw: String): String {
    val norm = raw.trim().lowercase()
    return when {
        norm.isEmpty() -> "default"
        norm in KNOWN_RESPONSE_FORMATS -> norm
        else -> "custom"
    }
}

class SettingsStore(private val values: KeyValueStore) {
    // The immediate pin write and the app's debounced snapshot writer both go
    // through this store; skip the identical second write.
    private var lastPersisted: PersistedSettings? = null

    fun load(): PersistedSettings {
        val defaults = PersistedSettings()
        val loaded = PersistedSettings(
            appLanguage = values.getString(KEY_APP_LANGUAGE) ?: defaults.appLanguage,
            appFontFamily = values.getString(KEY_APP_FONT_FAMILY)
                ?.takeIf { it.isNotBlank() }
                ?: defaults.appFontFamily,
            appCustomFontFile = values.getString(KEY_APP_FONT_CUSTOM_FILE)
                ?.takeIf { it.isNotBlank() },
            appCustomFontName = values.getString(KEY_APP_FONT_CUSTOM_NAME)
                ?.takeIf { it.isNotBlank() },
            downloadKeepMangaCache = values.getBoolean(KEY_DOWNLOAD_KEEP_MANGA_CACHE)
                ?: defaults.downloadKeepMangaCache,
            downloadPagesAfterView = values.getBoolean(KEY_DOWNLOAD_PAGES_AFTER_VIEW)
                ?: defaults.downloadPagesAfterView,
            videoVariantByBook = values.getString(KEY_VIDEO_VARIANT_BY_BOOK)
                ?.let(::decodeVideoVariants)
                ?: defaults.videoVariantByBook,
            videoAutoNext = values.getBoolean(KEY_VIDEO_AUTO_NEXT) ?: defaults.videoAutoNext,
            videoSeekStepMs = values.getInt(KEY_VIDEO_SEEK_STEP_MS) ?: defaults.videoSeekStepMs,
            videoControllerAutoHideMs = values.getInt(KEY_VIDEO_CONTROLLER_AUTO_HIDE_MS)
                ?: defaults.videoControllerAutoHideMs,
            // Stored as whole percent: 0.06 -> 6. The slider only emits
            // hundredths, so the round trip is lossless.
            videoGestureDragThreshold = values.getInt(KEY_VIDEO_GESTURE_DRAG_THRESHOLD)
                ?.let { it / 100f }
                ?: defaults.videoGestureDragThreshold,
            videoGestureSwappedSides = values.getBoolean(KEY_VIDEO_GESTURE_SWAPPED_SIDES)
                ?: defaults.videoGestureSwappedSides,
            videoGestureDoubleTap = values.getBoolean(KEY_VIDEO_GESTURE_DOUBLE_TAP)
                ?: defaults.videoGestureDoubleTap,
            videoGestureVerticalSwipe = values.getBoolean(KEY_VIDEO_GESTURE_VERTICAL_SWIPE)
                ?: defaults.videoGestureVerticalSwipe,
            videoGestureLongPressSpeed = values.getBoolean(KEY_VIDEO_GESTURE_LONG_PRESS_SPEED)
                ?: defaults.videoGestureLongPressSpeed,
            gridColumns = values.getInt(KEY_GRID_COLUMNS) ?: defaults.gridColumns,
            listLayout = values.getString(KEY_LIST_LAYOUT) ?: defaults.listLayout,
            libraryShowContinue = values.getBoolean(KEY_LIBRARY_SHOW_CONTINUE)
                ?: defaults.libraryShowContinue,
            cardStyle = migrateCardStyle(values.getString(KEY_CARD_STYLE)),
            sourceStrip = values.getString(KEY_SOURCE_STRIP) ?: defaults.sourceStrip,
            // Legacy stores used UI_SCALE for the text scale. On the first
            // load after this change it becomes textScale; uiScale starts at
            // 100 and both keys are written on the next save.
            textScale = (
                if (values.contains(KEY_TEXT_SCALE)) {
                    values.getInt(KEY_TEXT_SCALE) ?: defaults.textScale
                } else {
                    values.getInt(KEY_UI_SCALE) ?: defaults.textScale
                }
                ).coerceIn(50, 150),
            uiScale = (
                if (values.contains(KEY_TEXT_SCALE)) {
                    values.getInt(KEY_UI_SCALE) ?: defaults.uiScale
                } else {
                    defaults.uiScale
                }
                ).coerceIn(50, 150),
            newestFirst = values.getBoolean(KEY_NEWEST_FIRST) ?: defaults.newestFirst,
            pinnedSources = values.getString(KEY_PINNED_SOURCES)
                ?.let(::decodeStringList)
                ?: defaults.pinnedSources,
            filterPresets = values.getString(KEY_FILTER_PRESETS)
                ?.let(::decodeFilterPresets)
                ?: defaults.filterPresets,
            searchHistory = values.getString(KEY_SEARCH_HISTORY)
                ?.let(::decodeSearchHistory)
                ?: defaults.searchHistory,
            appUpdateCheck = values.getBoolean(KEY_APP_UPDATE_CHECK) ?: defaults.appUpdateCheck,
            libraryAutoUpdate = values.getBoolean(KEY_LIBRARY_AUTO_UPDATE)
                ?: defaults.libraryAutoUpdate,
            libraryLastRunAt = values.getLong(KEY_LIBRARY_LAST_RUN)
                ?: defaults.libraryLastRunAt,
            libraryIntervalHours = values.getInt(KEY_LIBRARY_INTERVAL_HOURS)
                ?: defaults.libraryIntervalHours,
            updateWifiOnly = values.getBoolean(KEY_UPDATE_WIFI_ONLY) ?: defaults.updateWifiOnly,
            updateWhileCharging = values.getBoolean(KEY_UPDATE_WHILE_CHARGING)
                ?: defaults.updateWhileCharging,
            translationGlobalMode = values.getBoolean(KEY_TRANSLATION_GLOBAL_MODE)
                ?: defaults.translationGlobalMode,
            globalSource = values.getString(KEY_GLOBAL_SOURCE) ?: defaults.globalSource,
            globalTarget = values.getString(KEY_GLOBAL_TARGET) ?: defaults.globalTarget,
            provider = values.getString(KEY_PROVIDER) ?: defaults.provider,
            mangaTranslationMode = values.getString(KEY_MANGA_MODE)
                ?: defaults.mangaTranslationMode,
            mangaTranslationAhead = values.getInt(KEY_MANGA_AHEAD)
                ?: defaults.mangaTranslationAhead,
            googlePaKeys = values.getString(KEY_GOOGLE_PA_KEYS) ?: defaults.googlePaKeys,
            geminiKeys = values.getString(KEY_GEMINI_KEYS) ?: defaults.geminiKeys,
            geminiModel = migrateGeminiModel(
                values.getString(KEY_GEMINI_MODEL) ?: defaults.geminiModel,
            ),
            geminiReasoningEffort = values.getString(KEY_GEMINI_REASONING_EFFORT)
                ?: defaults.geminiReasoningEffort,
            openAiKeys = values.getString(KEY_OPENAI_KEYS) ?: defaults.openAiKeys,
            openAiModel = values.getString(KEY_OPENAI_MODEL) ?: defaults.openAiModel,
            openAiBaseUrl = values.getString(KEY_OPENAI_BASE_URL) ?: defaults.openAiBaseUrl,
            openAiReasoningEffort = values.getString(KEY_OPENAI_REASONING_EFFORT)
                ?: defaults.openAiReasoningEffort,
            openAiCompatibleKeys = values.getString(KEY_OPENAI_COMPATIBLE_KEYS)
                ?: defaults.openAiCompatibleKeys,
            openAiCompatibleModel = values.getString(KEY_OPENAI_COMPATIBLE_MODEL)
                ?: defaults.openAiCompatibleModel,
            openAiCompatibleBaseUrl = values.getString(KEY_OPENAI_COMPATIBLE_BASE_URL)
                ?: defaults.openAiCompatibleBaseUrl,
            openAiCompatibleReasoningEffort = values.getString(KEY_OPENAI_COMPATIBLE_REASONING_EFFORT)
                ?: defaults.openAiCompatibleReasoningEffort,
            openAiCompatibleResponseFormat = values.getString(KEY_OPENAI_COMPATIBLE_RESPONSE_FORMAT)
                ?: defaults.openAiCompatibleResponseFormat,
            openAiCompatibleExtraBody = values.getString(KEY_OPENAI_COMPATIBLE_EXTRA_BODY)
                ?: defaults.openAiCompatibleExtraBody,
            openAiCompatibleHeaders = values.getString(KEY_OPENAI_COMPATIBLE_HEADERS)
                ?: defaults.openAiCompatibleHeaders,
            openAiCompatibleResponsePath = values.getString(KEY_OPENAI_COMPATIBLE_RESPONSE_PATH)
                ?: defaults.openAiCompatibleResponsePath,
            anthropicKeys = values.getString(KEY_ANTHROPIC_KEYS) ?: defaults.anthropicKeys,
            anthropicModel = values.getString(KEY_ANTHROPIC_MODEL) ?: defaults.anthropicModel,
            anthropicReasoningEffort = values.getString(KEY_ANTHROPIC_REASONING_EFFORT)
                ?: defaults.anthropicReasoningEffort,
            deeplKeys = values.getString(KEY_DEEPL_KEYS) ?: defaults.deeplKeys,
            yandexCloudKeys = values.getString(KEY_YANDEX_CLOUD_KEYS)
                ?: defaults.yandexCloudKeys,
            yandexCloudFolderId = values.getString(KEY_YANDEX_CLOUD_FOLDER_ID)
                ?: defaults.yandexCloudFolderId,
            activePrompt = values.getString(KEY_ACTIVE_PROMPT) ?: defaults.activePrompt,
            mangaPrompt = values.getString(KEY_MANGA_PROMPT) ?: defaults.mangaPrompt,
            promptPresets = values.getString(KEY_PROMPT_PRESETS)
                ?.let(::decodePresets)
                ?: defaults.promptPresets,
            promptEnglishLocale = values.getBoolean(KEY_PROMPT_ENGLISH_LOCALE)
                ?: defaults.promptEnglishLocale,
            promptRawMode = values.getBoolean(KEY_PROMPT_RAW_MODE)
                ?: defaults.promptRawMode,
            maxOutputTokens = values.getInt(KEY_MAX_OUTPUT_TOKENS)
                ?: defaults.maxOutputTokens,
            timeoutSeconds = values.getInt(KEY_TIMEOUT_SECONDS) ?: defaults.timeoutSeconds,
            maxAttempts = values.getInt(KEY_MAX_ATTEMPTS) ?: defaults.maxAttempts,
            maxCharsPerRequest = values.getInt(KEY_MAX_CHARS_PER_REQUEST)
                ?: defaults.maxCharsPerRequest,
            chunkConcurrency = values.getInt(KEY_CHUNK_CONCURRENCY)
                ?: defaults.chunkConcurrency,
            useJsonSchema = values.getBoolean(KEY_USE_JSON_SCHEMA) ?: defaults.useJsonSchema,
            parallelEnabled = values.getBoolean(KEY_PARALLEL_ENABLED)
                ?: defaults.parallelEnabled,
            parallelOrder = values.getString(KEY_PARALLEL_ORDER) ?: defaults.parallelOrder,
            glossaryEnabled = values.getBoolean(KEY_GLOSSARY_ENABLED)
                ?: defaults.glossaryEnabled,
            llmGlossaryLearning = values.getBoolean(KEY_LLM_GLOSSARY_LEARNING)
                ?: defaults.llmGlossaryLearning,
            novelPrompts = values.getString(KEY_NOVEL_PROMPTS)
                ?.let(::decodeNovelPrompts)
                ?: defaults.novelPrompts,
            pluginTranslation = values.getString(KEY_PLUGIN_TRANSLATION)
                ?.let(::decodeTranslationMap)
                ?: defaults.pluginTranslation,
            novelTranslation = values.getString(KEY_NOVEL_TRANSLATION)
                ?.let(::decodeTranslationMap)
                ?: defaults.novelTranslation,
            translationFavorites = values.getString(KEY_TRANSLATION_FAVORITES)
                ?.let(::decodeStringList)
                ?: defaults.translationFavorites,
            translationRecentPairs = values.getString(KEY_TRANSLATION_RECENT_PAIRS)
                ?.let(::decodePairs)
                ?: defaults.translationRecentPairs,
            globalRegexRules = values.getString(KEY_GLOBAL_REGEX_RULES)
                ?.let(::decodeRules)
                ?: defaults.globalRegexRules,
            novelRegexRules = values.getString(KEY_NOVEL_REGEX_RULES)
                ?.let(::decodeNovelRules)
                ?: defaults.novelRegexRules,
            globalRegexApplyTo = values.getString(KEY_GLOBAL_REGEX_APPLY_TO)
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { RegexRuleScope.valueOf(it) }.getOrNull() },
            novelRegexApplyTo = values.getString(KEY_NOVEL_REGEX_APPLY_TO)
                ?.let(::decodeRegexApplyTo)
                ?: defaults.novelRegexApplyTo,
            nextRuleId = values.getLong(KEY_NEXT_RULE_ID) ?: defaults.nextRuleId,
            userAgent = values.getString(KEY_USER_AGENT) ?: defaults.userAgent,
            cloudflareBypass = values.getBoolean(KEY_CLOUDFLARE_BYPASS)
                ?: defaults.cloudflareBypass,
            catalogCoverBackfill = values.getBoolean(KEY_CATALOG_COVER_BACKFILL)
                ?: defaults.catalogCoverBackfill,
            massAddDelayMs = values.getInt(KEY_MASS_ADD_DELAY_MS) ?: defaults.massAddDelayMs,
            downloadDelayMs = values.getInt(KEY_DOWNLOAD_DELAY_MS) ?: defaults.downloadDelayMs,
            downloadPageDelayMs = values.getInt(KEY_DOWNLOAD_PAGE_DELAY_MS)
                ?: defaults.downloadPageDelayMs,
            downloadDelayBySource = values.getString(KEY_DOWNLOAD_DELAY_BY_SOURCE)
                ?.let { decodeSourceIntMap(it, MaxPluginDelayMs) }
                ?: defaults.downloadDelayBySource,
            chapterOpenDelayBySource = values.getString(KEY_CHAPTER_OPEN_DELAY_BY_SOURCE)
                ?.let { decodeSourceIntMap(it, MaxPluginDelayMs) }
                ?: defaults.chapterOpenDelayBySource,
            delayJitterPercent = (
                values.getInt(KEY_DELAY_JITTER_PERCENT) ?: defaults.delayJitterPercent
                ).coerceIn(0, MaxDelayJitterPercent),
            downloadJitterBySource = values.getString(KEY_DOWNLOAD_JITTER_BY_SOURCE)
                ?.let { decodeSourceIntMap(it, MaxDelayJitterPercent) }
                ?: defaults.downloadJitterBySource,
            autoBackup = values.getBoolean(KEY_AUTO_BACKUP) ?: defaults.autoBackup,
            backupDirectory = values.getString(KEY_BACKUP_DIRECTORY) ?: defaults.backupDirectory,
            backupMaxCount = values.getInt(KEY_BACKUP_MAX_COUNT) ?: defaults.backupMaxCount,
            backupIntervalMinutes = values.getInt(KEY_BACKUP_INTERVAL_MINUTES)
                ?: defaults.backupIntervalMinutes,
            backupIncludeImages = values.getBoolean(KEY_BACKUP_INCLUDE_IMAGES)
                ?: defaults.backupIncludeImages,
            backupIncludeSettings = values.getBoolean(KEY_BACKUP_INCLUDE_SETTINGS)
                ?: defaults.backupIncludeSettings,
            backupIncludePlugins = values.getBoolean(KEY_BACKUP_INCLUDE_PLUGINS)
                ?: defaults.backupIncludePlugins,
            backupIncludeHistoryOnly = values.getBoolean(KEY_BACKUP_INCLUDE_HISTORY_ONLY)
                ?: defaults.backupIncludeHistoryOnly,
            backupLastTimestamp = values.getLong(KEY_BACKUP_LAST_TIMESTAMP)
                ?: defaults.backupLastTimestamp,
            autoBackupLastTimestamp = values.getLong(KEY_AUTO_BACKUP_LAST_TIMESTAMP)
                ?: defaults.autoBackupLastTimestamp,
            exportDirectory = values.getString(KEY_EXPORT_DIRECTORY) ?: defaults.exportDirectory,
            searchIndexVersion = values.getInt(KEY_SEARCH_INDEX_VERSION)
                ?: defaults.searchIndexVersion,
            translationLogEnabledProviders = values.getString(KEY_TRANSLATION_LOG_ENABLED_PROVIDERS)
                ?.let(::decodeStringListStrict)
                ?.let(::canonicalTranslationLogProviders)
                ?: defaults.translationLogEnabledProviders,
            translationLogMaxEntries = values.getInt(KEY_TRANSLATION_LOG_MAX_ENTRIES)
                ?.coerceIn(MinTranslationLogMaxEntries, MaxTranslationLogMaxEntries)
                ?: defaults.translationLogMaxEntries,
        )
        lastPersisted = loaded
        return loaded
    }

    fun save(settings: PersistedSettings): Boolean {
        if (settings == lastPersisted) return true
        val written = values.put(
            mapOf(
                KEY_APP_LANGUAGE to settings.appLanguage,
                KEY_APP_FONT_FAMILY to settings.appFontFamily,
                KEY_APP_FONT_CUSTOM_FILE to settings.appCustomFontFile.orEmpty(),
                KEY_APP_FONT_CUSTOM_NAME to settings.appCustomFontName.orEmpty(),
                KEY_DOWNLOAD_KEEP_MANGA_CACHE to settings.downloadKeepMangaCache,
                KEY_DOWNLOAD_PAGES_AFTER_VIEW to settings.downloadPagesAfterView,
                KEY_VIDEO_VARIANT_BY_BOOK to encodeVideoVariants(settings.videoVariantByBook),
                KEY_VIDEO_AUTO_NEXT to settings.videoAutoNext,
                KEY_VIDEO_SEEK_STEP_MS to settings.videoSeekStepMs,
                KEY_VIDEO_CONTROLLER_AUTO_HIDE_MS to settings.videoControllerAutoHideMs,
                KEY_VIDEO_GESTURE_DRAG_THRESHOLD to
                    (settings.videoGestureDragThreshold * 100).roundToInt(),
                KEY_VIDEO_GESTURE_SWAPPED_SIDES to settings.videoGestureSwappedSides,
                KEY_VIDEO_GESTURE_DOUBLE_TAP to settings.videoGestureDoubleTap,
                KEY_VIDEO_GESTURE_VERTICAL_SWIPE to settings.videoGestureVerticalSwipe,
                KEY_VIDEO_GESTURE_LONG_PRESS_SPEED to settings.videoGestureLongPressSpeed,
                KEY_GRID_COLUMNS to settings.gridColumns,
                KEY_LIST_LAYOUT to settings.listLayout,
                KEY_LIBRARY_SHOW_CONTINUE to settings.libraryShowContinue,
                KEY_CARD_STYLE to settings.cardStyle.name,
                KEY_SOURCE_STRIP to settings.sourceStrip,
                KEY_TEXT_SCALE to settings.textScale,
                KEY_UI_SCALE to settings.uiScale,
                KEY_NEWEST_FIRST to settings.newestFirst,
                KEY_PINNED_SOURCES to encodeStringList(settings.pinnedSources),
                KEY_FILTER_PRESETS to encodeFilterPresets(settings.filterPresets),
                KEY_SEARCH_HISTORY to encodeSearchHistory(settings.searchHistory),
                KEY_APP_UPDATE_CHECK to settings.appUpdateCheck,
                KEY_LIBRARY_AUTO_UPDATE to settings.libraryAutoUpdate,
                KEY_LIBRARY_LAST_RUN to settings.libraryLastRunAt,
                KEY_LIBRARY_INTERVAL_HOURS to settings.libraryIntervalHours,
                KEY_UPDATE_WIFI_ONLY to settings.updateWifiOnly,
                KEY_UPDATE_WHILE_CHARGING to settings.updateWhileCharging,
                KEY_TRANSLATION_GLOBAL_MODE to settings.translationGlobalMode,
                KEY_GLOBAL_SOURCE to settings.globalSource,
                KEY_GLOBAL_TARGET to settings.globalTarget,
                KEY_PROVIDER to settings.provider,
                KEY_MANGA_MODE to settings.mangaTranslationMode,
                KEY_MANGA_AHEAD to settings.mangaTranslationAhead,
                KEY_GOOGLE_PA_KEYS to settings.googlePaKeys,
                KEY_GEMINI_KEYS to settings.geminiKeys,
                KEY_GEMINI_MODEL to settings.geminiModel,
                KEY_GEMINI_REASONING_EFFORT to settings.geminiReasoningEffort,
                KEY_OPENAI_KEYS to settings.openAiKeys,
                KEY_OPENAI_MODEL to settings.openAiModel,
                KEY_OPENAI_BASE_URL to settings.openAiBaseUrl,
                KEY_OPENAI_REASONING_EFFORT to settings.openAiReasoningEffort,
                KEY_OPENAI_COMPATIBLE_KEYS to settings.openAiCompatibleKeys,
                KEY_OPENAI_COMPATIBLE_MODEL to settings.openAiCompatibleModel,
                KEY_OPENAI_COMPATIBLE_BASE_URL to settings.openAiCompatibleBaseUrl,
                KEY_OPENAI_COMPATIBLE_REASONING_EFFORT to settings.openAiCompatibleReasoningEffort,
                KEY_OPENAI_COMPATIBLE_RESPONSE_FORMAT to settings.openAiCompatibleResponseFormat,
                KEY_OPENAI_COMPATIBLE_EXTRA_BODY to settings.openAiCompatibleExtraBody,
                KEY_OPENAI_COMPATIBLE_HEADERS to settings.openAiCompatibleHeaders,
                KEY_OPENAI_COMPATIBLE_RESPONSE_PATH to settings.openAiCompatibleResponsePath,
                KEY_ANTHROPIC_KEYS to settings.anthropicKeys,
                KEY_ANTHROPIC_MODEL to settings.anthropicModel,
                KEY_ANTHROPIC_REASONING_EFFORT to settings.anthropicReasoningEffort,
                KEY_DEEPL_KEYS to settings.deeplKeys,
                KEY_YANDEX_CLOUD_KEYS to settings.yandexCloudKeys,
                KEY_YANDEX_CLOUD_FOLDER_ID to settings.yandexCloudFolderId,
                KEY_ACTIVE_PROMPT to settings.activePrompt,
                KEY_MANGA_PROMPT to settings.mangaPrompt,
                KEY_PROMPT_PRESETS to encodePresets(settings.promptPresets),
                KEY_PROMPT_ENGLISH_LOCALE to settings.promptEnglishLocale,
                KEY_PROMPT_RAW_MODE to settings.promptRawMode,
                KEY_MAX_OUTPUT_TOKENS to settings.maxOutputTokens,
                KEY_TIMEOUT_SECONDS to settings.timeoutSeconds,
                KEY_MAX_ATTEMPTS to settings.maxAttempts,
                KEY_MAX_CHARS_PER_REQUEST to settings.maxCharsPerRequest,
                KEY_CHUNK_CONCURRENCY to settings.chunkConcurrency,
                KEY_USE_JSON_SCHEMA to settings.useJsonSchema,
                KEY_PARALLEL_ENABLED to settings.parallelEnabled,
                KEY_PARALLEL_ORDER to settings.parallelOrder,
                KEY_GLOSSARY_ENABLED to settings.glossaryEnabled,
                KEY_LLM_GLOSSARY_LEARNING to settings.llmGlossaryLearning,
                KEY_NOVEL_PROMPTS to encodeNovelPrompts(settings.novelPrompts),
                KEY_PLUGIN_TRANSLATION to encodeTranslationMap(settings.pluginTranslation),
                KEY_NOVEL_TRANSLATION to encodeTranslationMap(settings.novelTranslation),
                KEY_TRANSLATION_FAVORITES to encodeStringList(settings.translationFavorites),
                KEY_TRANSLATION_RECENT_PAIRS to encodePairs(settings.translationRecentPairs),
                KEY_GLOBAL_REGEX_RULES to encodeRules(settings.globalRegexRules),
                KEY_NOVEL_REGEX_RULES to encodeNovelRules(settings.novelRegexRules),
                KEY_GLOBAL_REGEX_APPLY_TO to (settings.globalRegexApplyTo?.name ?: ""),
                KEY_NOVEL_REGEX_APPLY_TO to encodeRegexApplyTo(settings.novelRegexApplyTo),
                KEY_NEXT_RULE_ID to settings.nextRuleId,
                KEY_USER_AGENT to settings.userAgent,
                KEY_CLOUDFLARE_BYPASS to settings.cloudflareBypass,
                KEY_CATALOG_COVER_BACKFILL to settings.catalogCoverBackfill,
                KEY_MASS_ADD_DELAY_MS to settings.massAddDelayMs,
                KEY_DOWNLOAD_DELAY_MS to settings.downloadDelayMs,
                KEY_DOWNLOAD_PAGE_DELAY_MS to settings.downloadPageDelayMs,
                KEY_DOWNLOAD_DELAY_BY_SOURCE to encodeSourceIntMap(settings.downloadDelayBySource),
                KEY_CHAPTER_OPEN_DELAY_BY_SOURCE to
                    encodeSourceIntMap(settings.chapterOpenDelayBySource),
                KEY_DELAY_JITTER_PERCENT to settings.delayJitterPercent,
                KEY_DOWNLOAD_JITTER_BY_SOURCE to
                    encodeSourceIntMap(settings.downloadJitterBySource),
                KEY_AUTO_BACKUP to settings.autoBackup,
                KEY_BACKUP_DIRECTORY to settings.backupDirectory,
                KEY_BACKUP_MAX_COUNT to settings.backupMaxCount,
                KEY_BACKUP_INTERVAL_MINUTES to settings.backupIntervalMinutes,
                KEY_BACKUP_INCLUDE_IMAGES to settings.backupIncludeImages,
                KEY_BACKUP_INCLUDE_SETTINGS to settings.backupIncludeSettings,
                KEY_BACKUP_INCLUDE_PLUGINS to settings.backupIncludePlugins,
                KEY_BACKUP_INCLUDE_HISTORY_ONLY to settings.backupIncludeHistoryOnly,
                KEY_BACKUP_LAST_TIMESTAMP to settings.backupLastTimestamp,
                KEY_AUTO_BACKUP_LAST_TIMESTAMP to settings.autoBackupLastTimestamp,
                KEY_EXPORT_DIRECTORY to settings.exportDirectory,
                KEY_SEARCH_INDEX_VERSION to settings.searchIndexVersion,
                KEY_TRANSLATION_LOG_ENABLED_PROVIDERS to
                    encodeStringList(settings.translationLogEnabledProviders),
                KEY_TRANSLATION_LOG_MAX_ENTRIES to settings.translationLogMaxEntries,
            ),
        )
        if (written) lastPersisted = settings
        return written
    }

    companion object {
        const val PREFS_NAME = "mirutime_settings"

        private const val KEY_APP_LANGUAGE = "APP_LANGUAGE_CODE"
        private const val KEY_APP_FONT_FAMILY = "APP_FONT_FAMILY"
        private const val KEY_APP_FONT_CUSTOM_FILE = "APP_FONT_CUSTOM_FILE"
        private const val KEY_APP_FONT_CUSTOM_NAME = "APP_FONT_CUSTOM_NAME"
        private const val KEY_DOWNLOAD_KEEP_MANGA_CACHE = "DOWNLOAD_KEEP_MANGA_CACHE"
        private const val KEY_DOWNLOAD_PAGES_AFTER_VIEW = "DOWNLOAD_PAGES_AFTER_VIEW"
        private const val KEY_VIDEO_VARIANT_BY_BOOK = "VIDEO_VARIANT_BOOK_QUALITY_MAP"
        private const val KEY_VIDEO_AUTO_NEXT = "VIDEO_AUTO_NEXT_ENABLED"
        private const val KEY_VIDEO_SEEK_STEP_MS = "VIDEO_SEEK_STEP_MS"
        private const val KEY_VIDEO_CONTROLLER_AUTO_HIDE_MS = "VIDEO_CONTROLLER_AUTO_HIDE_MS"
        private const val KEY_VIDEO_GESTURE_DRAG_THRESHOLD = "VIDEO_GESTURE_DRAG_THRESHOLD"
        private const val KEY_VIDEO_GESTURE_SWAPPED_SIDES = "VIDEO_GESTURE_SWAPPED_SIDES"
        private const val KEY_VIDEO_GESTURE_DOUBLE_TAP = "VIDEO_GESTURE_DOUBLE_TAP"
        private const val KEY_VIDEO_GESTURE_VERTICAL_SWIPE = "VIDEO_GESTURE_VERTICAL_SWIPE"
        private const val KEY_VIDEO_GESTURE_LONG_PRESS_SPEED = "VIDEO_GESTURE_LONG_PRESS_SPEED"
        private const val KEY_GRID_COLUMNS = "BOOKS_GRID_COLUMNS"
        private const val KEY_LIST_LAYOUT = "BOOKS_LIST_LAYOUT_MODE"
        private const val KEY_LIBRARY_SHOW_CONTINUE = "LIBRARY_SHOW_CONTINUE"
        private const val KEY_CARD_STYLE = "LIBRARY_SOURCE_STRIP_POSITION"
        private const val KEY_SOURCE_STRIP = "LIBRARY_SOURCE_STRIP"
        private const val KEY_UI_SCALE = "UI_SCALE"
        private const val KEY_TEXT_SCALE = "TEXT_SCALE"
        private const val KEY_NEWEST_FIRST = "CHAPTERS_SORT_ASCENDING"
        private const val KEY_PINNED_SOURCES = "FINDER_PINNED_SOURCES"
        private const val KEY_FILTER_PRESETS = "FINDER_FILTER_PRESETS"
        private const val KEY_SEARCH_HISTORY = "FINDER_SEARCH_HISTORY"
        private const val KEY_APP_UPDATE_CHECK = "GLOBAL_APP_UPDATER_CHECKER_ENABLED"
        private const val KEY_LIBRARY_AUTO_UPDATE = "GLOBAL_APP_AUTOMATIC_LIBRARY_UPDATES_ENABLED"
        private const val KEY_LIBRARY_LAST_RUN = "GLOBAL_APP_LIBRARY_LAST_RUN_AT"
        private const val KEY_LIBRARY_INTERVAL_HOURS = "GLOBAL_APP_AUTOMATIC_LIBRARY_UPDATES_INTERVAL_HOURS"
        private const val KEY_UPDATE_WIFI_ONLY = "GLOBAL_APP_UPDATES_WIFI_ONLY"
        private const val KEY_UPDATE_WHILE_CHARGING = "GLOBAL_APP_UPDATES_WHILE_CHARGING"
        private const val KEY_TRANSLATION_GLOBAL_MODE = "TRANSLATION_GLOBAL_MODE"
        private const val KEY_GLOBAL_SOURCE = "GLOBAL_TRANSLATION_PREFERRED_SOURCE"
        private const val KEY_GLOBAL_TARGET = "GLOBAL_TRANSLATION_PREFERRED_TARGET"
        private const val KEY_PROVIDER = "TRANSLATION_PROVIDER"
        private const val KEY_MANGA_MODE = "MANGA_TRANSLATION_MODE"
        private const val KEY_MANGA_AHEAD = "MANGA_TRANSLATION_AHEAD"
        private const val KEY_GOOGLE_PA_KEYS = "TRANSLATION_GOOGLE_PA_KEYS"
        private const val KEY_GEMINI_KEYS = "TRANSLATION_GEMINI_KEYS"
        private const val KEY_GEMINI_MODEL = "TRANSLATION_GEMINI_MODEL"
        private const val KEY_GEMINI_REASONING_EFFORT = "TRANSLATION_GEMINI_REASONING_EFFORT"
        private const val KEY_OPENAI_KEYS = "TRANSLATION_OPENAI_KEYS"
        private const val KEY_OPENAI_MODEL = "TRANSLATION_OPENAI_MODEL"
        private const val KEY_OPENAI_BASE_URL = "TRANSLATION_OPENAI_BASE_URL"
        private const val KEY_OPENAI_REASONING_EFFORT = "TRANSLATION_OPENAI_REASONING_EFFORT"
        private const val KEY_OPENAI_COMPATIBLE_KEYS = "TRANSLATION_OPENAI_COMPATIBLE_KEYS"
        private const val KEY_OPENAI_COMPATIBLE_MODEL = "TRANSLATION_OPENAI_COMPATIBLE_MODEL"
        private const val KEY_OPENAI_COMPATIBLE_BASE_URL = "TRANSLATION_OPENAI_COMPATIBLE_BASE_URL"
        private const val KEY_OPENAI_COMPATIBLE_REASONING_EFFORT =
            "TRANSLATION_OPENAI_COMPATIBLE_REASONING_EFFORT"
        private const val KEY_OPENAI_COMPATIBLE_RESPONSE_FORMAT =
            "TRANSLATION_OPENAI_COMPATIBLE_RESPONSE_FORMAT"
        private const val KEY_OPENAI_COMPATIBLE_EXTRA_BODY =
            "TRANSLATION_OPENAI_COMPATIBLE_EXTRA_BODY"
        private const val KEY_OPENAI_COMPATIBLE_HEADERS =
            "TRANSLATION_OPENAI_COMPATIBLE_HEADERS"
        private const val KEY_OPENAI_COMPATIBLE_RESPONSE_PATH =
            "TRANSLATION_OPENAI_COMPATIBLE_RESPONSE_PATH"
        private const val KEY_ANTHROPIC_KEYS = "TRANSLATION_ANTHROPIC_KEYS"
        private const val KEY_ANTHROPIC_MODEL = "TRANSLATION_ANTHROPIC_MODEL"
        private const val KEY_ANTHROPIC_REASONING_EFFORT = "TRANSLATION_ANTHROPIC_REASONING_EFFORT"
        private const val KEY_DEEPL_KEYS = "TRANSLATION_DEEPL_KEYS"
        private const val KEY_YANDEX_CLOUD_KEYS = "TRANSLATION_YANDEX_CLOUD_KEYS"
        private const val KEY_YANDEX_CLOUD_FOLDER_ID = "TRANSLATION_YANDEX_CLOUD_FOLDER_ID"
        private const val KEY_ACTIVE_PROMPT = "TRANSLATION_ACTIVE_SYSTEM_PROMPT"
        private const val KEY_MANGA_PROMPT = "TRANSLATION_MANGA_SYSTEM_PROMPT"
        private const val KEY_PROMPT_PRESETS = "TRANSLATION_PROMPT_PRESETS"
        private const val KEY_PROMPT_ENGLISH_LOCALE = "TRANSLATION_PROMPT_USE_ENGLISH_LOCALE"
        private const val KEY_PROMPT_RAW_MODE = "TRANSLATION_PROMPT_RAW_MODE"
        private const val KEY_MAX_OUTPUT_TOKENS = "TRANSLATION_MAX_OUTPUT_TOKENS"
        private const val KEY_TIMEOUT_SECONDS = "TRANSLATION_TIMEOUT_SECONDS"
        private const val KEY_MAX_ATTEMPTS = "TRANSLATION_MAX_ATTEMPTS"
        private const val KEY_MAX_CHARS_PER_REQUEST = "TRANSLATION_MAX_CHARS_PER_REQUEST"
        private const val KEY_CHUNK_CONCURRENCY = "TRANSLATION_CHUNK_CONCURRENCY"
        private const val KEY_USE_JSON_SCHEMA = "TRANSLATION_USE_JSON_SCHEMA"
        private const val KEY_PARALLEL_ENABLED = "TRANSLATION_PARALLEL_ENABLED"
        private const val KEY_PARALLEL_ORDER = "TRANSLATION_PARALLEL_ORDER"
        private const val KEY_GLOSSARY_ENABLED = "GLOSSARY_ENABLED"
        private const val KEY_LLM_GLOSSARY_LEARNING = "GLOSSARY_LLM_LEARNING"
        private const val KEY_NOVEL_PROMPTS = "TRANSLATION_NOVEL_PROMPTS"
        private const val KEY_PLUGIN_TRANSLATION = "TRANSLATION_PLUGIN_MAP"
        private const val KEY_NOVEL_TRANSLATION = "TRANSLATION_BOOK_ENABLED_MAP"
        private const val KEY_TRANSLATION_FAVORITES = "TRANSLATION_FAVORITE_LANGUAGES"
        private const val KEY_TRANSLATION_RECENT_PAIRS = "TRANSLATION_RECENT_PAIRS"
        private const val KEY_GLOBAL_REGEX_RULES = "USER_REGEX_CLEANUP_RULES"
        private const val KEY_NOVEL_REGEX_RULES = "USER_REGEX_CLEANUP_RULES_PER_NOVEL"
        private const val KEY_GLOBAL_REGEX_APPLY_TO = "USER_REGEX_CLEANUP_APPLY_TO"
        private const val KEY_NOVEL_REGEX_APPLY_TO = "USER_REGEX_CLEANUP_APPLY_TO_PER_NOVEL"
        private const val KEY_NEXT_RULE_ID = "USER_REGEX_CLEANUP_NEXT_ID"
        private const val KEY_USER_AGENT = "SCRAPER_USER_AGENT"
        private const val KEY_CLOUDFLARE_BYPASS = "CLOUDFLARE_BYPASS_ENABLED"
        private const val KEY_CATALOG_COVER_BACKFILL = "CATALOG_COVER_BACKFILL"
        private const val KEY_MASS_ADD_DELAY_MS = "MASS_ADD_DELAY_MS"
        private const val KEY_DOWNLOAD_DELAY_MS = "DOWNLOAD_DELAY_MS"
        private const val KEY_DOWNLOAD_PAGE_DELAY_MS = "DOWNLOAD_PAGE_DELAY_MS"
        private const val KEY_DOWNLOAD_DELAY_BY_SOURCE = "DOWNLOAD_DELAY_BY_SOURCE"
        private const val KEY_CHAPTER_OPEN_DELAY_BY_SOURCE = "CHAPTER_OPEN_DELAY_BY_SOURCE"
        private const val KEY_DELAY_JITTER_PERCENT = "DELAY_JITTER_PERCENT"
        private const val KEY_DOWNLOAD_JITTER_BY_SOURCE = "DOWNLOAD_JITTER_BY_SOURCE"
        private const val KEY_AUTO_BACKUP = "BACKUP_AUTO_ENABLED"
        private const val KEY_BACKUP_DIRECTORY = "BACKUP_DIRECTORY_URI"
        private const val KEY_BACKUP_MAX_COUNT = "BACKUP_MAX_COUNT"
        private const val KEY_BACKUP_INTERVAL_MINUTES = "BACKUP_INTERVAL_MINUTES"
        private const val KEY_BACKUP_INCLUDE_IMAGES = "BACKUP_INCLUDE_IMAGES"
        private const val KEY_BACKUP_INCLUDE_SETTINGS = "BACKUP_INCLUDE_SETTINGS"
        private const val KEY_BACKUP_INCLUDE_PLUGINS = "BACKUP_INCLUDE_PLUGINS"
        private const val KEY_BACKUP_INCLUDE_HISTORY_ONLY = "BACKUP_INCLUDE_HISTORY_ONLY"
        private const val KEY_BACKUP_LAST_TIMESTAMP = "BACKUP_LAST_TIMESTAMP"
        private const val KEY_AUTO_BACKUP_LAST_TIMESTAMP = "BACKUP_AUTO_LAST_TIMESTAMP"
        private const val KEY_EXPORT_DIRECTORY = "EXPORT_DIRECTORY_URI"
        private const val KEY_SEARCH_INDEX_VERSION = "SEARCH_INDEX_VERSION"
        private const val KEY_TRANSLATION_LOG_ENABLED_PROVIDERS = "TRANSLATION_LOG_ENABLED_PROVIDERS"
        private const val KEY_TRANSLATION_LOG_MAX_ENTRIES = "TRANSLATION_LOG_MAX_ENTRIES"

        // Length-prefixed encoding keeps arbitrary prompt text (colons,
        // newlines, separators) intact without adding a JSON dependency.
        // Kept on the original per-field format so presets written before the
        // rest of the settings snapshot became durable still load.
        internal fun encodePresets(presets: List<Pair<String, String>>): String =
            buildString {
                presets.forEach { (name, prompt) ->
                    append(name.length).append(':').append(name)
                    append(prompt.length).append(':').append(prompt)
                }
            }

        internal fun decodePresets(raw: String): List<Pair<String, String>> {
            val result = ArrayList<Pair<String, String>>()
            var index = 0
            while (index < raw.length) {
                val nameColon = raw.indexOf(':', index)
                if (nameColon < 0) break
                val nameLength = raw.substring(index, nameColon).toIntOrNull() ?: break
                val nameStart = nameColon + 1
                val nameEnd = nameStart + nameLength
                if (nameEnd > raw.length) break
                val promptColon = raw.indexOf(':', nameEnd)
                if (promptColon < 0) break
                val promptLength = raw.substring(nameEnd, promptColon).toIntOrNull() ?: break
                val promptStart = promptColon + 1
                val promptEnd = promptStart + promptLength
                if (promptEnd > raw.length) break
                result += raw.substring(nameStart, nameEnd) to raw.substring(promptStart, promptEnd)
                index = promptEnd
            }
            return result
        }

        internal fun encodeStringList(values: List<String>): String =
            encodeRecords(values.map(::listOf))

        internal fun decodeStringList(raw: String): List<String> =
            decodeRecords(raw).mapNotNull { it.firstOrNull() }

        // Null for truncated/malformed records so a corrupt pref falls back to
        // defaults instead of silently disabling every provider. Explicit "0;"
        // decodes to an empty list and stays empty.
        internal fun decodeStringListStrict(raw: String): List<String>? {
            val records = decodeRecords(raw)
            if (encodeRecords(records) != raw) return null
            return records.mapNotNull { it.firstOrNull() }
        }

        internal fun encodeVideoVariants(map: Map<String, String>): String =
            encodeRecords(map.map { (bookUrl, quality) -> listOf(bookUrl, quality) })

        internal fun decodeVideoVariants(raw: String): Map<String, String> {
            val result = linkedMapOf<String, String>()
            decodeRecords(raw).forEach { fields ->
                if (fields.size < 2 || fields[0].isBlank()) return@forEach
                result[fields[0]] = fields[1]
            }
            return result
        }

        internal fun encodeSourceIntMap(map: Map<String, Int>): String =
            encodeRecords(map.map { (sourceId, value) -> listOf(sourceId, value.toString()) })

        internal fun decodeSourceIntMap(raw: String, maxValue: Int): Map<String, Int> {
            val result = linkedMapOf<String, Int>()
            decodeRecords(raw).forEach { fields ->
                if (fields.size < 2 || fields[0].isBlank()) return@forEach
                val value = fields[1].toIntOrNull() ?: return@forEach
                result[fields[0]] = value.coerceIn(0, maxValue)
            }
            return result
        }

        internal fun encodePairs(pairs: List<TranslationPair>): String =
            encodeRecords(pairs.map { listOf(it.source, it.target) })

        internal fun decodePairs(raw: String): List<TranslationPair> =
            decodeRecords(raw).mapNotNull { fields ->
                if (fields.size < 2) null else TranslationPair(fields[0], fields[1])
            }

        internal fun encodeRules(rules: List<RegexRule>): String =
            encodeRecords(rules.map(::ruleFields))

        internal fun decodeRules(raw: String): List<RegexRule> =
            decodeRecords(raw).mapNotNull(::ruleFromFields)

        internal fun encodeNovelPrompts(prompts: List<NovelPrompt>): String =
            encodeRecords(
                prompts.map { listOf(it.bookUrl, it.title, it.prompt, it.append.toString()) },
            )

        internal fun decodeNovelPrompts(raw: String): List<NovelPrompt> =
            decodeRecords(raw).mapNotNull { fields ->
                if (fields.size < 4) return@mapNotNull null
                NovelPrompt(
                    bookUrl = fields[0],
                    title = fields[1],
                    prompt = fields[2],
                    append = fields[3].toBooleanStrictOrNull() ?: false,
                )
            }

        internal fun encodeTranslationMap(map: Map<String, TranslationConfig>): String =
            encodeRecords(map.map { (key, config) -> listOf(key) + translationFields(config) })

        internal fun decodeTranslationMap(raw: String): Map<String, TranslationConfig> {
            // Two spellings of one book (raw plugin URL and library key) used to
            // live side by side and shadow each other. Collapse them onto the
            // raw URL, and let a library-keyed entry win: it is what the
            // per-book screens write, the raw one is legacy.
            val byKey = linkedMapOf<String, TranslationConfig>()
            decodeRecords(raw).forEach { fields ->
                if (fields.size < 11) return@forEach
                byKey[fields[0]] = translationFromFields(fields.drop(1))
            }
            val result = linkedMapOf<String, TranslationConfig>()
            for ((key, config) in byKey) {
                if (dev.mirutime.data.library.decodeLibraryBookKey(key) != null) continue
                result[key] = config
            }
            for ((key, config) in byKey) {
                if (dev.mirutime.data.library.decodeLibraryBookKey(key) == null) continue
                result[dev.mirutime.data.library.bookKeyUrl(key)] = config
            }
            return result
        }

        internal fun encodeNovelRules(map: Map<String, List<RegexRule>>): String =
            encodeRecords(
                map.flatMap { (key, rules) -> rules.map { listOf(key) + ruleFields(it) } },
            )

        internal fun encodeRegexApplyTo(map: Map<String, RegexRuleScope>): String =
            encodeRecords(map.map { (key, target) -> listOf(key, target.name) })

        internal fun decodeRegexApplyTo(raw: String): Map<String, RegexRuleScope> {
            val result = linkedMapOf<String, RegexRuleScope>()
            decodeRecords(raw).forEach { fields ->
                if (fields.size < 2) return@forEach
                val target = runCatching { RegexRuleScope.valueOf(fields[1]) }.getOrNull()
                    ?: return@forEach
                result[fields[0]] = target
            }
            return result
        }

        internal fun encodeFilterPresets(map: Map<String, List<FilterPreset>>): String =
            encodeRecords(
                map.flatMap { (sourceId, presets) ->
                    presets.map { listOf(sourceId) + presetFields(it) }
                },
            )

        internal fun encodeSearchHistory(map: Map<String, List<String>>): String =
            encodeRecords(
                map.flatMap { (key, history) -> history.map { listOf(key, it) } },
            )

        internal fun decodeSearchHistory(raw: String): Map<String, List<String>> {
            val result = linkedMapOf<String, MutableList<String>>()
            decodeRecords(raw).forEach { fields ->
                if (fields.size < 2) return@forEach
                result.getOrPut(fields[0]) { mutableListOf() }.add(fields[1])
            }
            return result
        }

        internal fun decodeFilterPresets(raw: String): Map<String, List<FilterPreset>> {
            val result = linkedMapOf<String, MutableList<FilterPreset>>()
            decodeRecords(raw).forEach { fields ->
                if (fields.size < 6) return@forEach
                val preset = presetFromFields(fields.drop(1)) ?: return@forEach
                result.getOrPut(fields[0]) { mutableListOf() }.add(preset)
            }
            return result
        }

        internal fun decodeNovelRules(raw: String): Map<String, List<RegexRule>> {
            val result = linkedMapOf<String, MutableList<RegexRule>>()
            decodeRecords(raw).forEach { fields ->
                if (fields.size < 7) return@forEach
                val rule = ruleFromFields(fields.drop(1)) ?: return@forEach
                result.getOrPut(fields[0]) { mutableListOf() }.add(rule)
            }
            return result
        }

        // Old records end after the genre list. New records append this marker
        // and the plugin values so old presets keep decoding unchanged.
        private const val PluginValuesMarker = "\u0000plugin-values"

        private fun presetFields(preset: FilterPreset): List<String> {
            val pluginValues = preset.filters.pluginValues.filterValues { it.isNotEmpty() }
            val pluginEntries = pluginValues.toSortedMap().entries.flatMap { (key, values) ->
                listOf(key, values.size.toString()) + values
            }
            return listOf(
                preset.name,
                preset.filters.sort.name,
                preset.filters.descending.toString(),
                preset.filters.ongoingOnly.toString(),
                preset.filters.query,
            ) + preset.filters.genres.toList() +
                listOf(PluginValuesMarker, pluginValues.size.toString()) +
                pluginEntries
        }

        private fun presetFromFields(fields: List<String>): FilterPreset? {
            if (fields.size < 5) return null
            val marker = (5 until fields.size).firstOrNull { fields[it] == PluginValuesMarker }
            val genresEnd = marker ?: fields.size
            val pluginValues = if (marker == null) {
                emptyMap()
            } else {
                decodePluginValues(fields, marker + 1)
            }
            return FilterPreset(
                name = fields[0],
                filters = CatalogFilters(
                    query = fields[4],
                    sort = CatalogSort.entries.firstOrNull { it.name == fields[1] }
                        ?: CatalogSort.Popular,
                    descending = fields[2].toBooleanStrictOrNull() ?: true,
                    ongoingOnly = fields[3].toBooleanStrictOrNull() ?: false,
                    genres = fields.subList(5, genresEnd).filter { it.isNotBlank() }.toSet(),
                    pluginValues = pluginValues,
                ),
            )
        }

        private fun decodePluginValues(
            fields: List<String>,
            start: Int,
        ): Map<String, List<String>> {
            val count = fields.getOrNull(start)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val result = linkedMapOf<String, List<String>>()
            var index = start + 1
            repeat(count) {
                val key = fields.getOrNull(index++) ?: return@repeat
                val size = fields.getOrNull(index++)?.toIntOrNull()?.coerceAtLeast(0) ?: return@repeat
                val end = minOf(index + size, fields.size)
                val values = fields.subList(index, end)
                index = end
                if (key.isNotBlank() && values.isNotEmpty()) result[key] = values.toList()
            }
            return result
        }

        private fun ruleFields(rule: RegexRule): List<String> = listOf(
            rule.id.toString(),
            rule.pattern,
            rule.replacement,
            rule.description,
            rule.enabled.toString(),
            rule.wholeWords.toString(),
            rule.scope.name,
        )

        private fun ruleFromFields(fields: List<String>): RegexRule? {
            if (fields.size < 6) return null
            return RegexRule(
                id = fields[0].toLongOrNull() ?: return null,
                pattern = fields[1],
                replacement = fields[2],
                description = fields[3],
                enabled = fields[4].toBooleanStrictOrNull() ?: true,
                wholeWords = fields[5].toBooleanStrictOrNull() ?: false,
                // Records written before rule scopes existed mean NoveLA's
                // "apply to both" behaviour.
                scope = fields.getOrNull(6)
                    ?.let { runCatching { RegexRuleScope.valueOf(it) }.getOrNull() }
                    ?: RegexRuleScope.Both,
            )
        }

        private fun translationFields(config: TranslationConfig): List<String> = listOf(
            config.enabled.toString(),
            config.source,
            config.target,
            config.provider,
            config.full.toString(),
            config.prompt,
            config.hideLibrary.toString(),
            config.hideHistory.toString(),
            config.hideCatalog.toString(),
            config.hideSearch.toString(),
            config.chapterTitles.toString(),
        )

        private fun translationFromFields(fields: List<String>): TranslationConfig =
            TranslationConfig(
                enabled = fields[0].toBooleanStrictOrNull() ?: false,
                source = fields[1],
                target = fields[2],
                provider = fields[3],
                full = fields[4].toBooleanStrictOrNull() ?: false,
                prompt = fields[5],
                hideLibrary = fields[6].toBooleanStrictOrNull() ?: false,
                hideHistory = fields[7].toBooleanStrictOrNull() ?: false,
                hideCatalog = fields[8].toBooleanStrictOrNull() ?: false,
                hideSearch = fields[9].toBooleanStrictOrNull() ?: false,
                // Older records have no chapter-titles field: translate as before.
                chapterTitles = fields.getOrNull(10)?.toBooleanStrictOrNull() ?: true,
            )

        // Format: <records>;<fields>;<len>:<value>... Values may contain any
        // character, including ':' and ';', because only the length matters.
        internal fun encodeRecords(records: List<List<String>>): String = buildString {
            append(records.size).append(';')
            records.forEach { fields ->
                append(fields.size).append(';')
                fields.forEach { field -> append(field.length).append(':').append(field) }
            }
        }

        internal fun decodeRecords(raw: String): List<List<String>> {
            val result = ArrayList<List<String>>()
            var index = 0

            fun readInt(): Int? {
                val separator = raw.indexOf(';', index)
                if (separator < 0) return null
                val value = raw.substring(index, separator).toIntOrNull() ?: return null
                index = separator + 1
                return value
            }

            val recordCount = readInt() ?: return emptyList()
            if (recordCount < 0) return emptyList()
            repeat(recordCount) {
                val fieldCount = readInt() ?: return result
                if (fieldCount < 0) return result
                val fields = ArrayList<String>(fieldCount)
                repeat(fieldCount) {
                    val colon = raw.indexOf(':', index)
                    if (colon < 0) return result
                    val length = raw.substring(index, colon).toIntOrNull() ?: return result
                    if (length < 0) return result
                    val start = colon + 1
                    val end = start + length
                    if (end > raw.length) return result
                    fields += raw.substring(start, end)
                    index = end
                }
                result += fields
            }
            return result
        }
    }
}
