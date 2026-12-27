package dev.mirutime.app

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Looper
import android.os.StrictMode
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import coil3.ImageLoader
import coil3.SingletonImageLoader
import dev.mirutime.app.core.AndroidCoverDecoder
import dev.mirutime.app.core.RecoverySweeper
import dev.mirutime.app.design.ViewStateStore
import dev.mirutime.core.log.CrashReporter
import dev.mirutime.core.log.MiruFileLogger
import dev.mirutime.core.log.MiruLog
import dev.mirutime.feature.tts.TtsAppVisibility
import dev.mirutime.app.di.MigrationGraph
import dev.mirutime.app.di.PluginGraph
import dev.mirutime.app.di.ReaderGraph
import dev.mirutime.app.di.TranslationGraph
import dev.mirutime.app.di.host.AndroidFileSystem
import dev.mirutime.app.pdf.PdfPageRenderer
import dev.mirutime.app.features.book.data.BookEpubExporter
import dev.mirutime.app.features.book.data.resolveEpubChapterTranslations
import dev.mirutime.app.features.book.data.BookCbzExporter
import dev.mirutime.app.features.book.data.CbzBookInfo
import dev.mirutime.app.features.book.data.PluginBookDataProvider
import dev.mirutime.app.features.book.data.PluginBookIndex
import dev.mirutime.app.features.book.data.pageBytesFor
import dev.mirutime.app.features.book.data.pageFailureFor
import dev.mirutime.app.features.book.data.cachedTranslationRequest
import dev.mirutime.app.features.library.data.CoverBytes
import dev.mirutime.feature.reader.api.MIRU_BYPASS_LOCAL_IMAGE_HEADER
import dev.mirutime.imageloader.LocalImageFile
import dev.mirutime.app.features.downloads.data.DownloadEngine
import dev.mirutime.app.features.downloads.data.DownloadGate
import dev.mirutime.app.features.downloads.data.DownloadNotifier
import dev.mirutime.app.features.downloads.data.DownloadNotifications
import dev.mirutime.app.features.downloads.data.LocalDownloadFileStore
import dev.mirutime.app.features.downloads.data.RoomDownloadStore
import dev.mirutime.app.features.downloads.data.WorkManagerDownloadScheduler
import dev.mirutime.app.features.downloads.data.effectiveDelayMs
import dev.mirutime.app.features.downloads.data.jitteredDelayMs
import dev.mirutime.app.features.finder.data.AndroidSafResolver
import dev.mirutime.app.features.finder.data.CatalogSessionRegistry
import dev.mirutime.app.features.finder.data.isLocalFileBook
import dev.mirutime.app.features.finder.data.LocalCatalogMetadataCache
import dev.mirutime.app.features.finder.data.PluginFinderDataProvider
import dev.mirutime.app.features.finder.data.LocalSafBookSource
import dev.mirutime.app.features.finder.data.LocalSafCache
import dev.mirutime.app.features.finder.data.LocalSafRegistry
import dev.mirutime.app.features.finder.data.LocalSourceFolders
import dev.mirutime.app.features.finder.data.opdsPageToCatalogBooks
import dev.mirutime.app.features.library.data.BookCoverStore
import dev.mirutime.app.features.library.data.LibraryBookRefreshPort
import dev.mirutime.app.features.library.data.LibraryUpdateScheduler
import dev.mirutime.app.features.library.data.LocalBookImporter
import dev.mirutime.app.features.library.data.LocalBookProvider
import dev.mirutime.app.features.migration.data.AppSettingsMigrationSettings
import dev.mirutime.app.features.migration.data.BookMigrationTargets
import dev.mirutime.app.features.migration.data.DownloadFileStoreMigrationFiles
import dev.mirutime.app.features.migration.data.MigrationSearch
import dev.mirutime.app.features.migration.data.MigrationSourceGate
import dev.mirutime.app.features.opds.data.AndroidOpdsTransport
import dev.mirutime.app.features.opds.data.OpdsControllerImpl
import dev.mirutime.app.features.opds.data.OpdsCredentialStore
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.app.features.settings.data.BackupRestoreService
import dev.mirutime.app.features.settings.data.BackupService
import dev.mirutime.app.features.settings.data.InstalledPluginRef
import dev.mirutime.app.features.settings.data.LocalSourcesBackup
import dev.mirutime.app.features.settings.data.LocalSourcesBackupStore
import dev.mirutime.app.features.settings.data.NovelaBackupStager
import dev.mirutime.app.features.settings.data.PrefsReaderBackupStore
import dev.mirutime.app.features.settings.data.SettingsStore
import dev.mirutime.app.features.settings.data.SharedPreferencesKeyValueStore
import dev.mirutime.app.features.settings.data.StorageUsageService
import dev.mirutime.app.features.settings.backup.AutoBackupScheduler
import dev.mirutime.app.features.translation.data.ChapterTranslationStatus
import dev.mirutime.app.features.translation.data.DefaultChapterTimeout
import dev.mirutime.app.features.translation.data.DownloadTranslationQueue
import kotlin.time.Duration.Companion.seconds
import dev.mirutime.app.features.translation.data.DownloadTranslationRunner
import dev.mirutime.app.features.translation.data.GlossaryTranslationCoordinator
import dev.mirutime.app.features.translation.data.RoomTranslationCache
import dev.mirutime.app.features.translation.data.RoomTranslationQueueStore
import dev.mirutime.app.features.translation.data.WorkManagerTranslationScheduler
import dev.mirutime.app.features.translation.data.TranslationLogStore
import dev.mirutime.translator.ProviderId
import dev.mirutime.app.features.translation.data.applyNovelPromptMode
import dev.mirutime.app.features.translation.data.composePrompt
import dev.mirutime.app.features.translation.data.pluginIdOf
import dev.mirutime.app.features.translation.data.translationMode
import dev.mirutime.app.features.translation.domain.ManagerTranslationEngine
import dev.mirutime.app.features.updates.data.AppUpdateScheduler
import dev.mirutime.app.features.video.data.VideoDownloadManager
import dev.mirutime.data.library.LibraryDatabase
import dev.mirutime.data.library.BookWriteLocks
import dev.mirutime.data.library.GlossaryRepository
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.data.library.bookKeyUrl
import dev.mirutime.data.library.buildLibraryDatabase
import dev.mirutime.data.library.libraryDatabaseBuilder
import dev.mirutime.data.library.migration.BookMigrationCoordinator
import dev.mirutime.glossary.GlossaryAutomatonCache
import dev.mirutime.imageloader.ImageCacheConfig
import dev.mirutime.imageloader.ImageMemoryTrimPolicy
import dev.mirutime.imageloader.MemoryTrim
import dev.mirutime.imageloader.buildImageLoader
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray

class MiruApp : Application(), SingletonImageLoader.Factory {
    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val settingsStore by lazy {
        SettingsStore(
            SharedPreferencesKeyValueStore(
                getSharedPreferences(SettingsStore.PREFS_NAME, MODE_PRIVATE),
            ),
        )
    }
    val libraryDatabase: LibraryDatabase by lazy {
        // Only debug builds may drop an unmigratable pre-release database.
        // Release builds fail loudly instead of wiping the user's library.
        buildLibraryDatabase(
            libraryDatabaseBuilder(this),
            allowDestructiveFallback = BuildConfig.DEBUG,
        )
    }
    val libraryRepository: LibraryRepository by lazy {
        LibraryRepository(
            libraryDatabase.libraryDao(),
            bookLocks = bookWriteLocks,
        ) { bookIds ->
            // Deleting a book must cancel its unique work before the row
            // disappears; otherwise a worker can race the cascade.
            bookIds.forEach { bookId ->
                downloadScheduler.cancel(bookId)
                translationScheduler.cancel(bookId)
            }
        }
    }
    val glossaryRepository: GlossaryRepository by lazy {
        GlossaryRepository(
            db = libraryDatabase,
            libraryDao = libraryDatabase.libraryDao(),
            glossaryDao = libraryDatabase.glossaryDao(),
            bookLocks = bookWriteLocks,
        )
    }
    val glossaryAutomatonCache: GlossaryAutomatonCache by lazy { GlossaryAutomatonCache() }
    private val recoverySweeper by lazy {
        RecoverySweeper(
            filesDir = filesDir,
            cacheDir = cacheDir,
            loadImportJobs = libraryRepository::importJobs,
            saveImportJob = libraryRepository::saveImportJob,
            loadMigrations = libraryRepository::bookMigrations,
            saveMigration = libraryRepository::saveBookMigration,
        )
    }
    // Read-only L2 view for exports; the reader keeps its own instance, both
    // are stateless wrappers over the same Room tables.
    private val translationCache by lazy {
        RoomTranslationCache(libraryRepository)
    }
    // "Download + translate": intent and worker both persist in the existing
    // chapter_translations table, so no Room schema change is needed.
    private val translationQueueStore by lazy {
        RoomTranslationQueueStore(libraryRepository)
    }
    val downloadTranslationQueue: DownloadTranslationQueue by lazy {
        DownloadTranslationQueue(translationQueueStore)
    }
    internal val translationScheduler by lazy { WorkManagerTranslationScheduler(this) }
    internal val downloadScheduler by lazy { WorkManagerDownloadScheduler(this) }
    val downloadTranslationRunner: DownloadTranslationRunner by lazy {
        DownloadTranslationRunner(
            store = translationQueueStore,
            engine = GlossaryTranslationCoordinator(
                delegate = ManagerTranslationEngine { translationGraph.manager },
                library = libraryRepository,
                glossaryRepository = glossaryRepository,
                automatonCache = glossaryAutomatonCache,
            ),
            cache = translationCache,
            files = downloadFiles,
            chapterTimeoutProvider = {
                maxOf(DefaultChapterTimeout, AppSettings.timeoutSeconds.seconds)
            },
            chapterDelayMs = downloadDelayMs,
            logTitlesFor = { bookUrl, chapterIndex ->
                readerGraph.logTitleResolver.resolve(bookUrl, chapterIndex)
            },
        )
    }
    val pluginGraph: PluginGraph by lazy {
        PluginGraph(this, CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }
    // Library covers: one local file per bookId, fetched through the plugin
    // graph so the per-host UA/Referer registry applies to hotlink-protected
    // images.
    val coverStore: BookCoverStore by lazy {
        BookCoverStore(
            root = File(filesDir, "covers"),
            load = libraryRepository::bookCover,
            save = libraryRepository::saveBookCover,
            fetch = pluginGraph::fetchImage,
            headersFor = pluginGraph::imageHeadersFor,
            isDecodable = AndroidCoverDecoder::isDecodable,
        )
    }
    // Real download queue: Room is the state source, one unique WorkManager
    // chain per book, bytes under filesDir/downloads. Not a singleton queue.
    private val downloadFiles by lazy { LocalDownloadFileStore(File(filesDir, "downloads")) }

    internal fun deleteDownloadBookFiles(bookId: Long) {
        downloadFiles.deleteBookFiles(bookId)
    }
    // One real book provider shared by the book screen and the reader.
    private val bookWriteLocks = BookWriteLocks()

    @OptIn(coil3.annotation.ExperimentalCoilApi::class)
    internal fun evictImageCache(url: String) {
        val loader = trimImageLoader ?: return
        val key = url.substringBefore('#')
        runCatching {
            loader.memoryCache?.let { mem ->
                mem.keys.filter { it.key == url || it.key == key }.toList().forEach(mem::remove)
            }
            loader.diskCache?.remove(url)
            loader.diskCache?.remove(key)
        }
    }

    val pluginBookProvider: PluginBookDataProvider by lazy {
        PluginBookDataProvider(
            pluginGraph,
            libraryRepository,
            coverStore,
            local = localBookProvider,
            localSaf = localSafSource,
            chapterFiles = downloadFiles,
            onBookRemoved = { bookUrl -> removeVideoDownloads(setOf(bookUrl)) },
            bookLocks = bookWriteLocks,
            // Catalogue add for an entry that is not a library row yet.
            opds = opdsController,
            evictImageCache = ::evictImageCache,
            prefetchImage = { url ->
                val loader = SingletonImageLoader.get(this@MiruApp)
                loader.enqueue(coil3.request.ImageRequest.Builder(this@MiruApp).data(url).build())
            },
            // Chapter open delay is exact: no jitter is applied to it.
            chapterOpenDelayMs = { sourceId ->
                AppSettings.chapterOpenDelayMs(sourceId).toLong()
            },
        )
    }
    // One Finder provider shared by the Finder tab and migration search; it
    // owns plugin lookup, error mapping and membership.
    val finderProvider: PluginFinderDataProvider by lazy {
        PluginFinderDataProvider(
            graph = pluginGraph,
            library = libraryRepository,
            importer = localBookImporter,
            localLibrary = localBookProvider,
            coverStore = coverStore,
            localFolders = localSourceFolders,
            metadataCache = localCatalogMetadata,
            registry = localSafRegistry,
            settingsStore = settingsStore,
            bookProvider = pluginBookProvider,
            opds = opdsController,
            onPluginChanged = { id -> pluginBookProvider.clearCoverCooldowns(id) },
            evictImageCache = ::evictImageCache,
        )
    }
    // One catalogue visit outlives its composable: an in-flight page keeps
    // loading while a book is open and lands when the user comes back.
    internal val catalogSessions: CatalogSessionRegistry by lazy {
        CatalogSessionRegistry(
            page = finderProvider::page,
            localSnapshot = finderProvider::localCatalogSnapshot,
            localPage = finderProvider::localCatalogPage,
            opdsFeed = finderProvider::opdsFeed,
            opdsSearch = finderProvider::opdsSearchUrl,
            opdsBooks = ::opdsPageToCatalogBooks,
        )
    }
    // Migration writes DB rows and app-private files; per-novel settings live
    // in AppSettings and are flushed through the same SettingsStore.
    val migrationGraph: MigrationGraph by lazy {
        val files = DownloadFileStoreMigrationFiles(downloadFiles)
        val settings = AppSettingsMigrationSettings(
            save = { settingsStore.save(AppSettings.persistedSnapshot()) },
        )
        // One cap for every plugin call the migration flow makes.
        val sourceGate = MigrationSourceGate()
        MigrationGraph(
            coordinator = BookMigrationCoordinator(
                dao = libraryDatabase.libraryDao(),
                repository = libraryRepository,
                files = files,
                settings = settings,
                now = System::currentTimeMillis,
                bookLocks = bookWriteLocks,
                glossaryDao = libraryDatabase.glossaryDao(),
            ),
            search = MigrationSearch(finderProvider, sourceGate),
            targets = BookMigrationTargets(pluginBookProvider, libraryRepository, sourceGate),
        )
    }
    // Library update checks only need a chapter count; the shell adapts the
    // book provider so the feature does not import book models.
    val libraryBookRefreshPort: LibraryBookRefreshPort by lazy {
        dev.mirutime.app.shell.BookRefreshPortAdapter(pluginBookProvider)
    }
    private val localFileSystem by lazy { AndroidFileSystem(filesDir) }
    val localBookProvider: LocalBookProvider by lazy {
        LocalBookProvider(libraryRepository, localFileSystem, filesDir, cacheDir)
    }
    // Persisted SAF folders; one store shared by the local catalogue scan and
    // the folder management screen.
    val localSafRegistry: LocalSafRegistry by lazy {
        LocalSafRegistry(this)
    }
    val localSourceFolders: LocalSourceFolders by lazy {
        LocalSourceFolders(this, localSafRegistry)
    }
    private val localSourcesBackupStore: LocalSourcesBackupStore by lazy {
        object : LocalSourcesBackupStore {
            override fun snapshot(): LocalSourcesBackup {
                val (books, manga) = localSourceFolders.snapshotFolders()
                return LocalSourcesBackup(books, manga, localSafRegistry.snapshot())
            }

            override fun restore(backup: LocalSourcesBackup) {
                localSourceFolders.restoreFolders(backup.books, backup.manga)
                localSafRegistry.restore(backup.registry)
            }
        }
    }
    // Embedded metadata/covers for unimported catalogue cards. Cache-only:
    // clearing cacheDir just re-reads the SAF documents.
    val localCatalogMetadata: LocalCatalogMetadataCache by lazy {
        LocalCatalogMetadataCache(this, cacheDir)
    }
    // Direct SAF reading: archives/pages live in cacheDir and are evictable;
    // the user's document is never copied into filesDir/local_books.
    val localSafSource: LocalSafBookSource by lazy {
        val resolver = AndroidSafResolver(this)
        LocalSafBookSource(
            resolver = resolver,
            cache = LocalSafCache(File(cacheDir, "local_saf"), resolver::openInput),
            registry = localSafRegistry,
            metadataCache = localCatalogMetadata,
        )
    }
    // One isolated-PDF client for the app: the importer and the reader share
    // it, so only one renderer process is ever bound.
    val pdfPageRenderer: PdfPageRenderer by lazy { PdfPageRenderer(this) }
    // SAF import entry point for ImportSheet and the local catalogue.
    val localBookImporter: LocalBookImporter by lazy {
        LocalBookImporter(
            context = this,
            library = libraryRepository,
            fileSystem = localFileSystem,
            baseDir = filesDir,
            coverStore = coverStore,
            pdfRenderer = pdfPageRenderer,
        )
    }
    // OPDS catalogs: rows in the library DB, credentials in noBackupFilesDir,
    // downloads through the plugin graph and the same local importer as SAF.
    private val opdsTransport by lazy { AndroidOpdsTransport(pluginGraph) }
    val opdsController by lazy {
        OpdsControllerImpl(
            library = libraryRepository,
            credentials = OpdsCredentialStore.android(this),
            transport = opdsTransport,
            importer = localBookImporter,
            cacheDir = cacheDir,
            registerHost = pluginGraph::registerOpdsCatalogHost,
            clearHost = pluginGraph::clearOpdsCatalogHost,
        )
    }
    val translationLogStore: TranslationLogStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val safeFilesDir = File(applicationInfo.dataDir, "files")
        TranslationLogStore(
            file = File(safeFilesDir, TranslationLogStore.FILE_NAME),
            enabledProviders = AppSettings.translationLogEnabledProviders
                .mapNotNull { ProviderId.from(it) }
                .toSet(),
            maxEntries = AppSettings.translationLogMaxEntries,
        )
    }
    val readerGraph: ReaderGraph by lazy {
        ReaderGraph(
            this,
            pluginBookProvider,
            libraryRepository,
            pluginGraph::imageHeadersFor,
            { url, headers ->
                // Manga pages are larger than covers; the grid timeout would
                // cut long strips off on slow CDNs.
                pluginGraph.fetchImage("", url, headers, timeoutMs = MangaPageFetchTimeoutMs)
                    .takeIf { it.status in 200..299 && CoverBytes.isValidImage(it.bytes) }
                    ?.bytes
            },
            pluginGraph.cfGate,
            pluginGraph.plainEngine,
            pdfPageRenderer,
            glossaryRepository,
            glossaryAutomatonCache,
            translationLogStore.listener,
            logEnricher = translationLogStore::enrichMetadata,
        )
    }
    // Global delay for the download-translation runner, read per request so a
    // settings change applies to an already-running queue. The download engine
    // uses the per-plugin downloadChapterDelayMs below instead.
    private val downloadDelayMs: () -> Long =
        {
            effectiveDelayMs(
                overrideMs = null,
                globalMs = AppSettings.downloadDelayMs,
                jitterPercent = AppSettings.delayJitterPercent,
            )
        }
    // Download engine only: a per-plugin override replaces the global base,
    // while translation downloads keep the global delay above.
    private val downloadChapterDelayMs: (String) -> Long = { sourceId ->
        effectiveDelayMs(
            overrideMs = AppSettings.downloadDelayOverrideMs(sourceId),
            globalMs = AppSettings.downloadDelayMs,
            jitterPercent = AppSettings.downloadJitterPercentFor(sourceId),
        )
    }
    private val downloadPageDelayMs: () -> Long =
        {
            jitteredDelayMs(
                AppSettings.downloadPageDelayMs.toLong(),
                jitterPercent = AppSettings.delayJitterPercent,
            )
        }

    /** One book downloads at a time; other workers wait without FGS/wake lock. */
    internal val downloadGate = DownloadGate()

    val downloadEngine: DownloadEngine by lazy {
        DownloadEngine(
            store = RoomDownloadStore(libraryRepository),
            provider = pluginBookProvider,
            files = downloadFiles,
            scheduler = downloadScheduler,
            notifier = object : DownloadNotifier {
                override fun paused(bookId: Long, title: String, progress: Float) {
                    DownloadNotifications.paused(this@MiruApp, bookId, title, progress)
                }

                override fun needsSourceAction(
                    bookId: Long,
                    title: String,
                    progress: Float,
                    sourceUrl: String?,
                ) {
                    DownloadNotifications.needsSourceAction(
                        this@MiruApp,
                        bookId,
                        title,
                        progress,
                        sourceUrl,
                    )
                }

                override fun waitingNetwork(bookId: Long, title: String, progress: Float) {
                    DownloadNotifications.waitingNetwork(this@MiruApp, bookId, title, progress)
                }

                override fun clearStatus(bookId: Long) {
                    DownloadNotifications.clearStatus(this@MiruApp, bookId)
                }
            },
            chapterDelayMs = downloadChapterDelayMs,
            pageDelayMs = downloadPageDelayMs,
            mangaTranslate = { bookUrl, chapterIndex, chapterUrl ->
                dev.mirutime.app.features.manga.MangaFeature.translateChapter(
                    this@MiruApp,
                    bookUrl,
                    chapterIndex,
                    chapterUrl,
                )
            },
            fetchPage = { bookUrl, url ->
                // An image needs no plugin handle; the reader fetches covers and
                // pages the same way. The status is the only reliable failure
                // signal, so map it before it becomes a generic null.
                val sourceId = PluginBookIndex.sourceForBook(bookUrl).orEmpty()
                val host = runCatching { java.net.URI(url).host }.getOrNull().orEmpty()
                val image = pluginGraph.fetchImage(
                    sourceId,
                    url,
                    pluginGraph.imageHeadersFor(url),
                    timeoutMs = MangaPageFetchTimeoutMs,
                )
                MiruLog.event(
                    "downloads",
                    "page",
                    "host" to host,
                    "status" to image.status,
                )
                pageBytesFor(image.status, image.bytes)
            },
            translationQueue = downloadTranslationQueue,
            scheduleTranslation = { bookId -> translationScheduler.enqueue(bookId) },
            onTextChapterDownloaded = { bookId ->
                appScope.launch {
                    val hasPending = runCatching {
                        libraryRepository.chapterTranslationQueueRows(bookId).any {
                            it.status.equals("PENDING", ignoreCase = true)
                        }
                    }.getOrDefault(false)
                    if (hasPending) translationScheduler.wake(bookId)
                }
            },
            bookLocks = bookWriteLocks,
        )
    }

    /** A real network return owns the WAITING_NETWORK resume. */
    private fun registerNetworkRetry() {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            manager.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        MiruLog.event("downloads", "network-available")
                        appScope.launch { downloadEngine.retryWaitingNetwork() }
                    }
                },
            )
        }.onFailure {
            MiruLog.w("downloads", "network-callback failed ${it.javaClass.simpleName}")
        }
    }

    /** Schedules the translation queue only when a PENDING intent exists. */
    suspend fun schedulePendingTranslations(bookId: Long) {        val pending = libraryRepository.chapterTranslationQueueRows(bookId)
            .any { it.status.equals(DownloadTranslationQueue.STATUS_PENDING, ignoreCase = true) }
        if (pending) translationScheduler.enqueue(bookId)
    }
    // Manual backup: consistent DB snapshot + settings + in-library local
    // book files. Restore is a separate lane.
    val readerBackupStore: PrefsReaderBackupStore by lazy {
        PrefsReaderBackupStore(
            context = this,
            readerConfig = readerGraph.configStore,
            onRestored = { readerGraph.tts.reloadSettings() },
        )
    }
    val backupService: BackupService by lazy {
        BackupService(
            context = this,
            databasePath = getDatabasePath("mirutime.db"),
            library = libraryRepository,
            readerSnapshot = readerBackupStore::snapshot,
            pluginKvSnapshot = pluginGraph.keyValueStore::snapshot,
            localSourcesSnapshot = localSourcesBackupStore::snapshot,
        )
    }
    // Live restore: imports into the open Room database in one transaction.
    // recoverInterruptedRestore only finishes a restore interrupted by process
    // death; a normal restore needs no restart.
    // URL-keyed per-novel settings follow a key -> real URL rewrite.
    private val copyNovelSettingsForRepair: suspend (String, String) -> Unit = { oldUrl, newUrl ->
        AppSettingsMigrationSettings(
            save = { settingsStore.save(AppSettings.persistedSnapshot()) },
        ).copyNovelSettings(oldUrl, newUrl)
    }
    val restoreService: BackupRestoreService by lazy {
        BackupRestoreService(
            context = this,
            databasePath = getDatabasePath("mirutime.db"),
            settingsStore = settingsStore,
            database = libraryDatabase,
            reloadPlugins = { pluginGraph.reload() },
            readerStore = readerBackupStore,
            pluginKvStore = pluginGraph.keyValueStore,
            localSourcesStore = localSourcesBackupStore,
            clearImageCaches = {
                clearImageCaches()
                downloadFiles.clearChapterImageIndex()
            },
            repair = {
                libraryRepository.repairKeyUrls(
                    onBookKeyRewritten = copyNovelSettingsForRepair,
                )
            },
            onBookKeyRewritten = copyNovelSettingsForRepair,
            novelaStager = NovelaBackupStager(
                context = this,
                filesDir = filesDir,
                appVersion = runCatching {
                    packageManager.getPackageInfo(packageName, 0).versionName
                }.getOrNull() ?: "0.1",
                installedPlugins = {
                    pluginGraph.installed.value.map {
                        InstalledPluginRef(it.id, it.version, it.baseUrl)
                    }
                },
                existingInstallIdForUrl = { url -> libraryRepository.book(url)?.installId },
            ),
        )
    }
    // Settings -> Data reads the same files the app actually writes. Video
    // downloads are media3's SimpleCache under video_downloads.
    val storageUsageService: StorageUsageService by lazy {
        // Paths built from dataDir, not getDatabasePath/filesDir: composition
        // reads this on Main and both getters stat/ensure the directory.
        val db = File(File(applicationInfo.dataDir, "databases"), "mirutime.db")
        val filesDir = File(applicationInfo.dataDir, "files")
        StorageUsageService(
            repository = libraryRepository,
            databaseFiles = listOf(db, File("${db.path}-wal"), File("${db.path}-shm")),
            imageCacheDir = ImageCacheConfig.cacheDir(filesDir),
            mangaTxDir = if (dev.mirutime.app.features.manga.MangaFeature.compiledIn()) {
                File(filesDir, "manga_tx")
            } else {
                null
            },
            onClearMangaTranslations = {
                dev.mirutime.app.features.manga.MangaFeature.onArtifactsCleared(this@MiruApp)
            },
            onClearNovelTranslations = {
                translationScheduler.cancelAll()
                readerGraph.translations.clearAll()
                pluginBookProvider.clearAllChapterStatuses()
            },
            onClearNovelCache = {
                downloadFiles.clearChapterImageIndex()
            },
            clearImageLoader = ::clearImageCaches,
            videoDirs = listOf(File(filesDir, VideoDownloadManager.DIR_NAME)),
            clearVideo = {
                withContext(Dispatchers.Main.immediate) {
                    videoDownloadManager.removeAll()
                }
            },
            purgeOutOfLibraryAction = {
                val result = libraryRepository.purgeOutOfLibrary { files ->
                    localBookProvider.removeFiles(files)
                    files.forEach { downloadFiles.deleteBookFiles(it.bookId) }
                }
                if (result.deleted.isNotEmpty()) {
                    removeVideoDownloads(result.deleted)
                }
                // Media3 keeps its own index; drop rows whose book is gone.
                videoDownloadManager.removeOrphaned(
                    libraryRepository.libraryBookUrls().toSet(),
                )
            },
            filesDir = filesDir,
        )
    }
    // One media3 stack for offline video; the service and every screen share
    // this manager. Created on the main thread (its thread contract).
    val videoDownloadManager: VideoDownloadManager by lazy {
        VideoDownloadManager(this)
    }

    /** Library rows are already committed when this runs; cleanup is best-effort. */
    suspend fun removeVideoDownloads(bookUrls: Set<String>) {
        withContext(Dispatchers.Main.immediate) {
            videoDownloadManager.removeForBooks(bookUrls)
        }
    }
    // CBZ export: only downloaded remote chapters. Local manga is already files
    // on the device, so the exporter refuses it instead of copying it around.
    internal val bookCbzExporter: BookCbzExporter by lazy {
        BookCbzExporter(
            isLocalBook = { url ->
                isLocalFileBook(url) || LocalBookProvider.isLocalBook(url)
            },
            bookInfo = { url ->
                pluginBookProvider.book(url)?.let { book ->
                    CbzBookInfo(
                        title = book.title,
                        description = book.description.orEmpty(),
                        author = book.author,
                        genres = book.genres,
                    )
                }
            },
            chapters = { url ->
                pluginBookProvider.cachedChapters(url) ?: pluginBookProvider.chapters(url)
            },
            pagePaths = { url, index ->
                val book = libraryRepository.book(url)
                val chapter = book?.let { libraryRepository.chapterByIndex(it.bookId, index) }
                val pages = chapter?.let { libraryRepository.chapterPage(it.chapterId) }
                runCatching {
                    val array = JSONArray(pages?.pagePathsJson.orEmpty())
                    List(array.length()) { array.optString(it) }
                }.getOrDefault(emptyList()).filter { it.isNotBlank() }
            },
            tempDir = cacheDir,
            // Local cached cover only: an export must work offline.
            cover = { url ->
                libraryRepository.book(url)?.bookId?.let { coverStore.localCoverBytes(it) }
            },
            // The lettered artifact keyed by the same URL the pipeline translated.
            letteredPage = { url ->
                dev.mirutime.app.features.manga.MangaFeature.letteredPage(this@MiruApp, url)
            },
        )
    }
    // EPUB export: provider + local-cover-only + cached translations. Remote
    // artwork goes through the plugin graph (same UA/Referer registry). The
    // translation resolver reads the reader's live Ready state first and then
    // the persisted Room L2 rows with the same request key; it never submits
    // a translation job.
    val bookEpubExporter: BookEpubExporter by lazy {
        BookEpubExporter(
            provider = pluginBookProvider,
            chapterBodyLoader = { bookUrl, chapterIndex ->
                val row = libraryRepository.book(bookUrl)
                val chapter = row?.let {
                    libraryRepository.chapterByIndex(it.bookId, chapterIndex)
                }
                val body = chapter?.let { libraryRepository.chapterBody(it.chapterId) }
                val file = body?.let { stored ->
                    val direct = File(stored.path)
                    if (direct.isAbsolute) direct else File(filesDir, stored.path)
                }
                val html = file?.takeIf { it.isFile }?.readText()
                if (html != null && row != null && chapter != null) {
                    val imageUrls = dev.mirutime.app.features.book.data.extractHtmlImageUrls(
                        html,
                        chapter.url.orEmpty(),
                    )
                    if (imageUrls.isNotEmpty()) {
                        downloadFiles.registerChapterImages(
                            row.bookId,
                            chapter.chapterId,
                            imageUrls,
                            file.absolutePath,
                        )
                    }
                }
                html
            },
            coverLoader = { bookUrl ->
                libraryRepository.book(bookUrl)?.bookId?.let { coverStore.localCoverBytes(it) }
            },
            localImageLoader = { bookUrl, url ->
                libraryRepository.book(bookUrl)?.bookId?.let { bookId ->
                    downloadFiles.readChapterImageForBook(bookId, url)
                }
            },
            fetchImage = { sourceId, url ->
                pluginGraph.fetchImage(
                    sourceId,
                    url,
                    pluginGraph.imageHeadersFor(url),
                    timeoutMs = INLINE_IMAGE_FETCH_TIMEOUT_MS,
                )
                    .takeIf { it.status in 200..299 }
                    ?.bytes
            },
            translationsFor = { bookUrl, chapterUrl, html ->
                val actualUrl = bookKeyUrl(bookUrl)
                val mode = translationMode(
                    novel = AppSettings.novelTranslationFor(bookUrl),
                    plugin = AppSettings.pluginTranslation[
                        dev.mirutime.app.features.translation.data.translationSourceId(bookUrl)
                    ],
                    globalEnabled = AppSettings.translationGlobalMode,
                    globalSource = AppSettings.globalSource,
                    globalTarget = AppSettings.globalTarget,
                    globalProvider = AppSettings.provider,
                )
                val novelPrompt = AppSettings.novelPrompts.firstOrNull {
                    it.bookUrl == bookUrl || it.bookUrl == actualUrl
                }
                val prompt = applyNovelPromptMode(
                    prompt = composePrompt(
                        base = AppSettings.activePrompt,
                        override = novelPrompt?.prompt.orEmpty(),
                        append = novelPrompt?.append == true,
                    ),
                    rawMode = AppSettings.promptRawMode,
                )
                resolveEpubChapterTranslations(
                    bookUrl = bookUrl,
                    chapterUrl = chapterUrl,
                    html = html,
                    mode = mode,
                    prompt = prompt,
                    liveEntry = readerGraph.translations.state.value[chapterUrl],
                    loadCachedWithSpans = { req -> translationCache.loadWithSpans(req) },
                    libraryRepository = libraryRepository,
                    glossaryRepository = glossaryRepository,
                    isGlossaryEnabled = AppSettings.glossaryEnabled,
                )
            },
            sourceIdFor = { PluginBookIndex.sourceForBook(it).orEmpty() },
            // Same cleanup the reader applies on load: the exported chapter
            // must match what the user sees.
            rulesFor = { AppSettings.effectiveRules(it) },
        )
    }
    // App-level translator for the in-app browser. The reader keeps its own
    // private graph; this one is built only when a web page is opened.
    val translationGraph: TranslationGraph by lazy {
        TranslationGraph(
            this,
            pluginGraph.cfGate,
            pluginGraph.plainEngine,
            eventListener = translationLogStore.listener,
        )
    }

    // The isolated PDF renderer process instantiates this Application too, so
    // its initialisation must be skipped there (SharedPreferences is closed to
    // an isolated process). Process.isIsolated() is API 28; on 26-27 the AOSP
    // isolated uid range is the fallback.
    private fun isIsolatedProcess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            android.os.Process.isIsolated()
        } else {
            // shortcut: fixed AOSP range until the API-28 flag is available.
            android.os.Process.myUid() in 99_000..99_999
        }

    /** True in the `:manga_engine` service process, which must not run the full app init. */
    private fun isMangaEngineProcess(): Boolean {
        val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            android.app.Application.getProcessName()
        } else {
            runCatching { java.io.File("/proc/self/cmdline").readText().trim('\u0000') }.getOrNull()
        }
        return name?.endsWith(":manga_engine") == true
    }

    override fun onCreate() {
        super.onCreate()
        // The isolated PDF renderer process instantiates this Application too,
        // where SharedPreferences/Room are unavailable by design. It only hosts
        // the renderer, so no app initialisation may run there.
        if (isIsolatedProcess()) return
        // The manga engine runs in its own process: give it logging + the native trace, but do
        // not initialise settings, Room, plugins or UI graphs there.
        if (isMangaEngineProcess()) {
            MiruLog.debugEnabled = BuildConfig.DEBUG
            runBlocking(Dispatchers.IO) {
                MiruFileLogger.install(this@MiruApp)
            }
            CrashReporter.install()
            dev.mirutime.app.features.manga.MangaFeature.installTrace(this@MiruApp)
            return
        }
        installStrictMode()
        // Verbose network/diagnostic lines exist in debug builds only; release
        // keeps warn/error/event. Core/KMP cannot read BuildConfig.
        MiruLog.debugEnabled = BuildConfig.DEBUG
        // Install logging before everything else: a startup failure must still
        // leave a FATAL record the user can export.
        runBlocking(Dispatchers.IO) {
            MiruFileLogger.install(this@MiruApp)
            // Native stage trace: the only record that survives a SIGSEGV/SIGKILL.
            dev.mirutime.app.features.manga.MangaFeature.installTrace(this@MiruApp)
            PluginBookIndex.attach(this@MiruApp)
            ViewStateStore.init(this@MiruApp)
            dev.mirutime.app.design.presetBgDir(this@MiruApp)
        }
        CrashReporter.install()
        MiruLog.i("app", startupMarker())
        // Only crash recovery runs here: live restores are applied immediately
        // from Settings. If a process death interrupted one, finish it before
        // the first provider read.
        val recovered = try {
            runBlocking(Dispatchers.IO) {
                restoreService.recoverInterruptedRestore()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // An incompatible/corrupt DB must reach the blocking R1 screen, not
            // kill the process from a background init.
            MiruLog.e("app", "event=restore_recovery_failed", e)
            null
        }
        if (recovered != null) {
            MiruLog.event(
                "backup",
                "recovery",
                "applied" to recovered.applied,
                "error" to (recovered.error != null),
            )
            if (recovered.applied) {
                // Early-return recovery does not rescan a half-written plugin
                // dir; refresh the cheap repo URL now, bootstrap handles the rest.
                pluginGraph.refreshRepoUrl()
            }
        }
        val restoredSettings = recovered?.settings
        // Synchronous read: every screen must see saved keys/provider/backup
        // settings on its first composition. Writes stay on appScope (IO).
        val initialSettings = restoredSettings ?: settingsStore.load()
        AppSettings.applyPersisted(initialSettings)
        startSettingsPersistence()
        appScope.launch {
            snapshotFlow {
                AppSettings.translationLogEnabledProviders to AppSettings.translationLogMaxEntries
            }.collect { (providers, maxEntries) ->
                translationLogStore.updateLoggingSettings(
                    enabledProviders = providers
                        .mapNotNull { ProviderId.from(it) }
                        .toSet(),
                    maxEntries = maxEntries,
                )
            }
        }
        registerNetworkRetry()
        appScope.launch {
            // Manga availability and disk-backed UI snapshots must never touch the UI thread.
            dev.mirutime.app.features.manga.MangaFeature.warmUp(this@MiruApp)
            readerGraph.warmMangaArtifacts()
            logHistoricalExitReasons()
            // Each step is independent: one recoverable failure must not skip
            // download reconciliation or translation re-arm for the session.
            suspend fun step(event: String, block: suspend () -> Unit) {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    MiruLog.e("app", "event=$event", e)
                }
            }
            step("startup_recovery_sweep_failed") { recoverySweeper.sweep() }
            step("startup_book_key_repair_failed") {
                val report = libraryRepository.repairKeyUrls(
                    onBookKeyRewritten = copyNovelSettingsForRepair,
                )
                if (report.changed > 0) libraryRepository.rebuildSearchIndex()
                if (report.changed + report.ambiguous + report.ambiguousSoftRemoved +
                    report.unrepairable + report.failed > 0
                ) {
                    MiruLog.event(
                        "recovery",
                        "book-key-repair",
                        "rewritten" to report.rewrittenInPlace,
                        "deleted" to report.deletedEmpty,
                        "ambiguous" to report.ambiguous,
                        "ambiguousSoft" to report.ambiguousSoftRemoved,
                        "unrepairable" to report.unrepairable,
                        "failed" to report.failed,
                    )
                }
            }
            step("startup_shelves_failed") { libraryRepository.ensureDefaultShelves() }
            step("startup_search_index_backfill_failed") {
                // Genres from books.genresJson joined the FTS tags column in v1;
                // an index built by an older build misses them until rewritten.
                if (AppSettings.searchIndexVersion < SearchIndexVersion) {
                    val report = libraryRepository.backfillSearchIndex()
                    MiruLog.event(
                        "search",
                        "index-backfill",
                        "books" to report.books,
                        "missing" to report.missingRows,
                    )
                    if (report.missingRows == 0) {
                        AppSettings.searchIndexVersion = SearchIndexVersion
                    }
                }
            }
            // Catalogue names label their books in the library/dashboard, and
            // the first read can happen before Finder loads.
            step("startup_opds_catalogs_failed") { opdsController.refresh() }
            step("startup_auto_backup_failed") {
                AutoBackupScheduler.sync(this@MiruApp, initialSettings)
            }
            step("startup_library_update_failed") {
                LibraryUpdateScheduler.sync(this@MiruApp, initialSettings)
            }
            step("startup_app_update_failed") {
                AppUpdateScheduler.sync(this@MiruApp, initialSettings)
            }
            step("startup_cover_backfill_failed") { backfillCovers() }
            step("startup_download_reconcile_failed") { downloadEngine.reconcile() }
            step("startup_translation_rearm_failed") {
                libraryRepository.bookIdsWithPendingTranslations().forEach { bookId ->
                    translationScheduler.enqueue(bookId)
                }
            }
            // Plugins resolve their shared libs dynamically, so a missing lib
            // cannot be attributed at install time; heal from the disk catalog
            // on every launch. Last on purpose: it never delays other steps.
            step("startup_plugin_libs_failed") { pluginGraph.ensureLibraries() }
        }
        // Warm the installed-plugin list once; screens read graph.installed.
        pluginGraph.bootstrap()
        // The TTS overlay must know when the whole app leaves the foreground:
        // one Activity stopping (reader -> library) is not "left the app".
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    TtsAppVisibility.setForeground(true)
                }

                override fun onStop(owner: LifecycleOwner) {
                    TtsAppVisibility.setForeground(false)
                }
            },
        )
    }

    /**
     * Opens the lazy library DB once for the R1 probe. Kept here so MainActivity
     * goes through the repository instead of touching the DAO directly.
     */
    suspend fun probeLibraryDatabase() {
        libraryRepository.bookCount()
    }

    private fun logHistoricalExitReasons() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val prefs = ViewStateStore.get(this)
            try {
                // Only exits logged once: repeating the same rows on every cold
                // start floods the support log and explains nothing.
                val lastLogged = prefs.getLong(EXIT_REASONS_LOGGED_AT, 0L)
                val am = getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                val reasons = am?.getHistoricalProcessExitReasons(packageName, 0, 5).orEmpty()
                    .filter { it.timestamp > lastLogged }
                var newest = lastLogged
                for (reason in reasons) {
                    if (reason.timestamp > newest) newest = reason.timestamp
                    val sanitized = reason.description.orEmpty()
                        .replace(Regex("https?://[^\\s]+"), "[url]")
                        .replace(Regex("content://[^\\s]+"), "[content_uri]")
                        // Two segments minimum and a word boundary so dates and
                        // fractions ("12/05/2026", "5/10") survive intact.
                        .replace(
                            Regex("(?<![\\w.])(?:[A-Za-z]:)?/(?:[\\w.~-]+/)+[\\w.~-]+"),
                            "[path]",
                        )
                        .replace(Regex("[A-Za-z]:\\\\[^\\s]+"), "[path]")
                    val desc = sanitized.ifBlank { "none" }
                    MiruLog.event(
                        "app",
                        "exit_info",
                        "reason" to reason.reason,
                        "status" to reason.status,
                        "importance" to reason.importance,
                        "time" to reason.timestamp,
                        "desc" to desc,
                    )
                }
                if (newest > lastLogged) prefs.edit().putLong(EXIT_REASONS_LOGGED_AT, newest).apply()
            } catch (e: Exception) {
                // Must not fail startup.
                MiruLog.w("app", "event=exit_info_failed", e)
            }
        }
    }

    // Stable grep marker for support: app version and device in one line.
    private fun startupMarker(): String {
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "unknown"
        return "STARTUP package=$packageName version=$version " +
            "sdk=${Build.VERSION.SDK_INT} device=${Build.MANUFACTURER} ${Build.MODEL}"
    }

    // Debug only: surface main-thread disk/network work as it happens. Known
    // activity-level callbacks are allowlisted; everything else is a finding.
    private fun installStrictMode() {
        if (!BuildConfig.DEBUG) return
        val builder = StrictMode.ThreadPolicy.Builder()
            .detectDiskReads()
            .detectDiskWrites()
            .detectNetwork()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.penaltyListener(java.util.concurrent.Executor { it.run() }) { violation ->
                // The policy is process-wide; only the main thread is the bug.
                if (Looper.myLooper() != Looper.getMainLooper()) return@penaltyListener
                val stack = violation.stackTrace.joinToString("\n")
                if (STRICT_MODE_ALLOWLIST.any { stack.contains(it) }) {
                    MiruLog.d("strict-mode", "allowed policy violation")
                } else {
                    MiruLog.w("strict-mode", "policy violation\n$stack")
                }
            }
        } else {
            builder.penaltyLog()
        }
        StrictMode.setThreadPolicy(builder.build())
    }

    // One snapshotFlow over the persisted fields: settings screens keep
    // writing AppSettings directly, changes are coalesced by debounce and
    // committed on the IO dispatcher instead of per recomposition.
    @OptIn(FlowPreview::class)
    private fun startSettingsPersistence() {
        appScope.launch {
            snapshotFlow { AppSettings.persistedSnapshot() }
                .drop(1)
                .debounce(SETTINGS_DEBOUNCE_MS)
                .collect { settings ->
                    settingsStore.save(settings)
                    AutoBackupScheduler.sync(this@MiruApp, settings)
                    LibraryUpdateScheduler.sync(this@MiruApp, settings)
                    AppUpdateScheduler.sync(this@MiruApp, settings)
                }
        }
    }

    // Sequential, bounded pass over library books with no local cover. The
    // per-book mutex plus the local fast path mean a screen-triggered ensure
    // and this pass cannot double-fetch the same book.
    /**
     * Called after a live restore. Missing cover files were cleared from the
     * DB by the restore service; this pass downloads them again without a
     * process restart.
     */
    internal fun refreshCoversAfterRestore() {
        MiruLog.event("covers", "backfill-after-restore")
        appScope.launch { backfillCovers() }
    }

    private suspend fun backfillCovers() {
        val books = runCatching { libraryRepository.libraryBooks() }.getOrNull() ?: return
        val coversByBook = runCatching {
            libraryRepository.bookCovers()
        }.getOrDefault(emptyMap())
        MiruLog.event("covers", "backfill-start", "books" to books.size)
        val seen = HashSet<String>()
        var attempted = 0
        for (book in books) {
            if (attempted >= MAX_COVER_BACKFILL) break
            val row = coversByBook[book.bookId]
            val remote = coverStore.remoteCoverUrl(row)
                ?: book.coverUrl?.takeIf { it.isNotBlank() }
                ?: continue
            if (!seen.add(remote)) continue
            val fastLocal = row?.localPath?.takeIf { it.isNotBlank() && row.bytes > 0L }
            if (fastLocal != null && File(fastLocal).isFile) continue
            if (coverStore.localCoverUrl(book.bookId) != null) continue
            attempted++
            runCatching {
                // A persisted dead URL means the source moved the cover
                // (Hitomi token rotation): repair instead of retrying it.
                if (coverStore.needsRepair(row)) {
                    pluginBookProvider.refreshCover(book.url)
                } else {
                    coverStore.ensureCover(book.bookId, book.installId, remote)
                }
            }
        }
        MiruLog.event("covers", "backfill-end", "attempted" to attempted)
    }

    // Trim target for memory-pressure callbacks. Captured here instead of
    // asking SingletonImageLoader: get() would build the loader (disk cache,
    // plugin graph) inside the callback. Null until Coil's first request.
    @Volatile
    private var trimImageLoader: ImageLoader? = null

    // One Coil instance for the whole app, with the cache bounds in one place.
    // Every image goes through the plugin graph (fetchImage), so the WebView
    // cookies and per-host headers apply; the graph is resolved on the first
    // request, never during the first frame.
    override fun newImageLoader(context: Context): ImageLoader =
        buildImageLoader(
            context = context,
            localImage = { url, headers ->
                val bypassLocal = headers.keys.any {
                    it.equals(MIRU_BYPASS_LOCAL_IMAGE_HEADER, ignoreCase = true)
                }
                if (bypassLocal) {
                    downloadFiles.invalidateChapterImageByUrl(url)
                    MiruLog.d("reader", "event=inline-image-local-invalidate reason=bypass")
                    return@buildImageLoader null
                }
                val localFile = downloadFiles.findChapterImageByUrl(url)
                    ?: return@buildImageLoader null
                val mime = runCatching {
                    val head = ByteArray(14)
                    val read = localFile.inputStream().use { it.read(head) }
                    if (read > 0) CoverBytes.mimeType(head.copyOf(read)) else null
                }.getOrNull()
                if (mime != null) {
                    LocalImageFile(localFile, mime)
                } else {
                    downloadFiles.invalidateChapterImageByUrl(url)
                    MiruLog.d("reader", "event=inline-image-local-invalidate reason=corrupt")
                    null
                }
            },
            fetch = { url, headers ->
                val cleanHeaders = headers.filterKeys {
                    !it.equals(MIRU_BYPASS_LOCAL_IMAGE_HEADER, ignoreCase = true)
                }
                // Merge per-host Referer/Origin/Authorization/User-Agent headers so
                // inline novel illustrations and covers work on hotlink-protected CDNs.
                val hostHeaders = pluginGraph.imageHeadersFor(url)
                val merged = if (hostHeaders.isEmpty()) {
                    cleanHeaders
                } else {
                    LinkedHashMap<String, String>(hostHeaders.size + cleanHeaders.size).apply {
                        putAll(hostHeaders)
                        cleanHeaders.forEach { (key, value) ->
                            keys.removeAll { it.equals(key, ignoreCase = true) }
                            put(key, value)
                        }
                    }
                }
                val fetched = pluginGraph.fetchImage(
                    "",
                    url,
                    merged,
                    timeoutMs = INLINE_IMAGE_FETCH_TIMEOUT_MS,
                )
                if (fetched.status in 200..299) {
                    val bytes = fetched.bytes
                    if (bytes == null || !CoverBytes.isValidImage(bytes)) {
                        return@buildImageLoader dev.mirutime.imageloader.FetchedImage(status = 502)
                    }
                    val savedPath = downloadFiles.chapterTargetForUrl(url)?.let { (bookId, chapterId) ->
                        try {
                            downloadFiles.writeChapterImageIfRegistered(bookId, chapterId, url, bytes)
                        } catch (e: Exception) {
                            MiruLog.d("reader", "event=inline-image-writeback-failed error=${e::class.simpleName}")
                            null
                        }
                    }
                    if (savedPath != null) {
                        val updatedHeaders = LinkedHashMap<String, String>(fetched.headers.size + 1).apply {
                            putAll(fetched.headers)
                            keys.removeAll { it.equals("Cache-Control", ignoreCase = true) }
                            put("Cache-Control", "no-store")
                        }
                        return@buildImageLoader fetched.copy(headers = updatedHeaders)
                    }
                }
                fetched
            },
        )
            .also { trimImageLoader = it }

    // System memory pressure: shrink the image cache, never touch plugin
    // sessions (they own the reader/download pipeline).
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val cache = trimImageLoader?.memoryCache ?: return
        val before = cache.size
        when (val action = ImageMemoryTrimPolicy.forLevel(before, level)) {
            MemoryTrim.None -> return
            MemoryTrim.Clear -> cache.clear()
            is MemoryTrim.Trim -> cache.trimToSize(action.bytes)
        }
        MiruLog.event("app", "trim-memory", "level" to level, "before" to before)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        val cache = trimImageLoader?.memoryCache ?: return
        val before = cache.size
        if (before <= 0L) return
        cache.clear()
        MiruLog.event("app", "low-memory", "before" to before)
    }

    // One owner for the shared loader's caches: a live Coil disk cache must be
    // cleared through its own API, never by deleting files under it.
    private fun clearImageCaches() {
        val loader = SingletonImageLoader.get(this)
        loader.memoryCache?.clear()
        loader.diskCache?.clear()
    }
}

// Covers per launch: enough to fill a normal first screen without turning a
// cold start into a mass download (a 50-cover pass on a slow CDN read as a
// request storm on device; the rest is repaired/backfilled later).
private const val MAX_COVER_BACKFILL = 30

// Short enough that a user cannot normally kill the process before the write;
// long enough to collapse a slider drag or a multi-field pair edit into one
// SharedPreferences commit.
private const val SETTINGS_DEBOUNCE_MS = 400L

// Timestamp of the newest process exit already written to the support log.
private const val EXIT_REASONS_LOGGED_AT = "app.exit_reasons_logged_at"

// StrictMode allowlist: activity-level preference writes predate the reader
// scopes and are tracked separately; new stacks must not be added here.
private val STRICT_MODE_ALLOWLIST = listOf(
    "dev.mirutime.app.MainActivity",
    "ImageLoaderFactoryKt.buildImageLoader",
)

private const val MangaPageFetchTimeoutMs = 30_000L
private const val INLINE_IMAGE_FETCH_TIMEOUT_MS = 20_000L

// Content version of the book_search index written by this build. Bumped when
// the indexed text gains a new source; MiruApp backfills older indexes.
private const val SearchIndexVersion = 1
