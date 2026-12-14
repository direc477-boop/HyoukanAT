package mihon.app.di

import android.app.Application
import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.sync.service.GoogleDriveSyncService
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.system.isDebugBuildType
import exh.pref.DelegateSourcePreferences
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import mihon.core.archive.CbzCrypto
import mihon.core.concurrency.AppDispatchers
import mihon.core.concurrency.AppDispatchersImpl
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import nl.adaptivity.xmlutil.XmlDeclMode
import nl.adaptivity.xmlutil.core.XmlVersion
import nl.adaptivity.xmlutil.serialization.XML
import okhttp3.OkHttpClient
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.storage.AndroidStorageFolderProvider
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.data.BlacklistColumnAdapter
import tachiyomi.data.Chapter
import tachiyomi.data.Custom_manga_info
import tachiyomi.data.Database
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.History
import tachiyomi.data.Manga
import tachiyomi.data.Manga_recommendations
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import xyz.nulldev.ts.api.http.serializer.FilterSerializer

// SY -->
private const val LEGACY_DATABASE_NAME = "tachiyomi.db"
// SY <--

@BindingContainer
object AppBindings {

    @Provides
    @SingleIn(AppScope::class)
    fun providesSqlDriver(context: android.content.Context, securityPreferences: SecurityPreferences): SqlDriver {
        // SY -->
        if (securityPreferences.encryptDatabase().get()) {
            System.loadLibrary("sqlcipher")
        }
        // SY <--

        return AndroidSqliteDriver(
            schema = Database.Schema,
            context = context,
            // SY -->
            name = if (securityPreferences.encryptDatabase().get()) {
                CbzCrypto.DATABASE_NAME
            } else {
                LEGACY_DATABASE_NAME
            },
            factory = if (securityPreferences.encryptDatabase().get()) {
                SupportOpenHelperFactory(CbzCrypto.getDecryptedPasswordSql(), null, false, 25)
            } else if (isDebugBuildType && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                // Support database inspector in Android Studio
                FrameworkSQLiteOpenHelperFactory()
            } else {
                RequerySQLiteOpenHelperFactory()
            },
            // SY <--
            callback = object : AndroidSqliteDriver.Callback(Database.Schema) {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    super.onOpen(db)
                    setPragma(db, "foreign_keys = ON")
                    setPragma(db, "journal_mode = WAL")
                    setPragma(db, "synchronous = NORMAL")
                    // KMK --> Large-library tuning. The heavy KMK views (libraryView,
                    // updatesView) materialize group-by and UNION temp b-trees - libraryView
                    // alone builds four count(DISTINCT) b-trees plus the UNION dedup sort over
                    // every chapters row in the database on each run. RAM-backed temp storage,
                    // a page cache above the 2MB default so 1M-chapter scans stop thrashing it,
                    // and memory-mapped reads keep those passes off disk. Each pragma is best
                    // effort: runCatching so a driver that refuses one (e.g. no mmap under
                    // SQLCipher) cannot stop the database from opening at all.
                    setPragmaSafely(db, "temp_store = MEMORY")
                    setPragmaSafely(db, "cache_size = -16000")
                    setPragmaSafely(db, "mmap_size = 268435456")
                    // KMK <--
                }
                private fun setPragma(db: SupportSQLiteDatabase, pragma: String) {
                    val cursor = db.query("PRAGMA $pragma")
                    cursor.moveToFirst()
                    cursor.close()
                }
                // KMK -->
                private fun setPragmaSafely(db: SupportSQLiteDatabase, pragma: String) {
                    runCatching { setPragma(db, pragma) }
                }
                // KMK <--
            },
        )
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesDatabase(driver: SqlDriver): Database {
        return Database(
            driver = driver,
            historyAdapter = History.Adapter(
                read_atAdapter = DateColumnAdapter,
            ),
            mangaAdapter = Manga.Adapter(
                remote_genreAdapter = StringListColumnAdapter,
                remote_update_strategyAdapter = UpdateStrategyColumnAdapter,
                remote_memoAdapter = MemoColumnAdapter,
                // KMK -->
                scanlator_priorityAdapter = StringListColumnAdapter,
                // KMK --> Not StringListColumnAdapter: its ", " separator cannot round-trip a
                // key that contains one (scanlator names, embedded urls), and a list that no
                // longer holds the key that was written silently un-blacklists the chapter
                // (issue #68). BlacklistColumnAdapter is lossless with a legacy fallback.
                blacklisted_chaptersAdapter = BlacklistColumnAdapter,
                scanlator_range_rulesAdapter = StringListColumnAdapter,
                // KMK <--
            ),
            chapterAdapter = Chapter.Adapter(
                remote_memoAdapter = MemoColumnAdapter,
            ),
            // KMK -->
            manga_recommendationsAdapter = Manga_recommendations.Adapter(
                resultsAdapter = MemoColumnAdapter,
            ),
            // KMK <--
            // SY -->
            custom_manga_infoAdapter = Custom_manga_info.Adapter(
                genreAdapter = StringListColumnAdapter,
            ),
            // SY <--
        )
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesJson(): Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesXML(): XML = XML.v1 {
        policy {
            ignoreUnknownChildren()
            autoPolymorphic = true
        }
        xmlDeclMode = XmlDeclMode.Charset
        xmlVersion = XmlVersion.XML10
        setIndent(2)
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesProtoBuf(): ProtoBuf = ProtoBuf

    @Provides
    @SingleIn(AppScope::class)
    fun providesPreferenceStore(context: Context): PreferenceStore {
        return AndroidPreferenceStore(context)
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesFolderProvider(context: Context): FolderProvider {
        return AndroidStorageFolderProvider(context)
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesDelegateSourcePreferences(preferenceStore: PreferenceStore): DelegateSourcePreferences {
        return DelegateSourcePreferences(preferenceStore)
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesGoogleDriveSyncService(
        context: Context,
        json: Json,
        syncPreferences: eu.kanade.domain.sync.SyncPreferences,
    ): GoogleDriveSyncService {
        return GoogleDriveSyncService(context, json, syncPreferences)
    }

    // KMK -->
    @Provides
    @SingleIn(AppScope::class)
    fun providesApplication(context: Context): Application {
        return context as Application
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesFilterSerializer(): FilterSerializer {
        return FilterSerializer()
    }

    // KMK -->
    @Provides
    @SingleIn(AppScope::class)
    fun providesOkHttpClient(networkHelper: NetworkHelper): OkHttpClient {
        return networkHelper.client
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesAppDispatchers(): AppDispatchers = AppDispatchersImpl()
    // KMK <--

    // TachiyomiAT -->
    @Provides
    @SingleIn(AppScope::class)
    fun providesTranslationPreferences(
        preferenceStore: PreferenceStore,
    ): tachiyomi.domain.translation.TranslationPreferences {
        return tachiyomi.domain.translation.TranslationPreferences(preferenceStore)
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesTranslationFileProvider(
        context: Context,
        storageManager: tachiyomi.domain.storage.service.StorageManager,
    ): eu.kanade.translation.persistence.TranslationFileProvider {
        return eu.kanade.translation.persistence.TranslationFileProvider(context, storageManager)
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesTranslationStreamRegistry(): eu.kanade.translation.processing.execution.TranslationStreamRegistry {
        return eu.kanade.translation.processing.execution.TranslationStreamRegistry()
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesTranslationManager(
        context: Context,
        provider: eu.kanade.translation.persistence.TranslationFileProvider,
        sourceManager: tachiyomi.domain.source.service.SourceManager,
        translationPreferences: tachiyomi.domain.translation.TranslationPreferences,
        downloadProvider: eu.kanade.tachiyomi.data.download.DownloadProvider,
    ): eu.kanade.translation.TranslationManager {
        return eu.kanade.translation.TranslationManager(
            context = context,
            provider = provider,
            sourceManager = sourceManager,
            translationPreferences = translationPreferences,
            downloadProvider = downloadProvider,
        ).also { activeTranslationManager = it }
    }

    @Volatile
    internal var activeTranslationManager: eu.kanade.translation.TranslationManager? = null
    // TachiyomiAT <--
}
