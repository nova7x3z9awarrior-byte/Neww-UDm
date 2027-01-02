package com.example

import android.app.Application
import com.example.browser.AdBlockEngine
import com.example.browser.MediaExtractorEngine
import com.example.browser.RedirectProtectionEngine
import com.example.browser.SearchSuggestionService
import com.example.data.local.AppDatabase
import com.example.data.preferences.SettingsRepository
import com.example.download.DownloadEngine
import com.example.network.CloudflareDohDns
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient

class UdmApplication : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var cloudflareDnsEnabled: Boolean = true
        private set

    lateinit var database: AppDatabase
        private set
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var adBlockEngine: AdBlockEngine
        private set
    lateinit var redirectProtectionEngine: RedirectProtectionEngine
        private set
    lateinit var cloudflareDohDns: CloudflareDohDns
        private set
    lateinit var okHttpClient: OkHttpClient
        private set
    lateinit var mediaExtractorEngine: MediaExtractorEngine
        private set
    lateinit var searchSuggestionService: SearchSuggestionService
        private set
    lateinit var downloadEngine: DownloadEngine
        private set

    override fun onCreate() {
        super.onCreate()
        database = AppDatabase.getInstance(this)
        settingsRepository = SettingsRepository(this)
        adBlockEngine = AdBlockEngine(this)
        redirectProtectionEngine = RedirectProtectionEngine(adBlockEngine)
        cloudflareDohDns = CloudflareDohDns { cloudflareDnsEnabled }

        val baseDispatcher = Dispatcher().apply {
            maxRequests = 24
            maxRequestsPerHost = 6
        }
        okHttpClient = OkHttpClient.Builder()
            .dispatcher(baseDispatcher)
            .dns(cloudflareDohDns)
            .cookieJar(com.example.network.HttpCompatibility.WebViewCookieJar())
            .addInterceptor { chain ->
                val original = chain.request()
                val reqBuilder = original.newBuilder()
                if (original.header("User-Agent").isNullOrBlank()) {
                    reqBuilder.header("User-Agent", com.example.ui.browser.BrowserMediaHelpers.getCachedOrFallbackMobileUa())
                }
                chain.proceed(reqBuilder.build())
            }
            .addInterceptor(com.example.network.HttpCompatibility.RequestContextEnrichInterceptor())
            .addNetworkInterceptor(com.example.network.HttpCompatibility.CrossDomainRedirectGuardInterceptor())
            .retryOnConnectionFailure(true)
            .connectionPool(ConnectionPool(12, 2, TimeUnit.MINUTES))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        mediaExtractorEngine = MediaExtractorEngine { okHttpClient }
        searchSuggestionService = SearchSuggestionService { okHttpClient }
        downloadEngine = DownloadEngine(
            context = this,
            downloadDao = database.downloadDao(),
            settingsRepository = settingsRepository,
            clientProvider = { okHttpClient }
        )

        appScope.launch {
            runCatching { com.example.ui.browser.BrowserMediaHelpers.getMobileUserAgent(this@UdmApplication) }
        }
        appScope.launch {
            settingsRepository.settingsFlow.collectLatest { settings ->
                cloudflareDnsEnabled = settings.cloudflareDns
            }
        }
        appScope.launch {
            if (android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
                return@launch
            }
            com.example.download.UdmFeedScheduler.apply(this@UdmApplication)
            val s = settingsRepository.getCurrent()
            if (!s.updateFrequency.equals("Manual only", ignoreCase = true)) {
                val intervalMs = if (s.updateFrequency.equals("Checks weekly", ignoreCase = true)) {
                    7L * 24L * 60L * 60L * 1000L
                } else {
                    24L * 60L * 60L * 1000L
                }
                adBlockEngine.syncFilterLists(
                    clientProvider = { okHttpClient },
                    force = false,
                    minIntervalMs = intervalMs
                )
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        val runningLow = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            level >= TRIM_MEMORY_RUNNING_LOW
        @Suppress("DEPRECATION")
        val runningCritical = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            level >= TRIM_MEMORY_RUNNING_CRITICAL
        if (level >= TRIM_MEMORY_UI_HIDDEN || runningLow) {
            runCatching { adBlockEngine.trimCaches() }
            runCatching { redirectProtectionEngine.clearCaches() }
            runCatching { cloudflareDohDns.trimCache() }
        }
        if (level >= TRIM_MEMORY_BACKGROUND || runningCritical) {
            runCatching { okHttpClient.connectionPool.evictAll() }
            runCatching { downloadEngine.clearProxyClientCache() }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        runCatching { adBlockEngine.trimCaches() }
        runCatching { redirectProtectionEngine.clearCaches() }
        runCatching { cloudflareDohDns.trimCache() }
        runCatching { okHttpClient.connectionPool.evictAll() }
        runCatching { downloadEngine.clearProxyClientCache() }
    }
}
