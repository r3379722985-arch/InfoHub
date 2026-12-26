package com.infohub.app

import android.app.Application
import android.os.SystemClock
import com.infohub.app.core.BreakerClock
import com.infohub.app.core.CircuitBreaker
import com.infohub.app.data.AppSettings
import com.infohub.app.data.InfoHubDbHelper
import com.infohub.app.data.InfoHubRepository
import com.infohub.app.data.SecureKeyStore
import com.infohub.app.net.AiClient
import com.infohub.app.net.FederatedSearchEngine
import com.infohub.app.net.SafeHttpClient
import com.infohub.app.net.WebhookPusher
import com.infohub.app.service.RadarPatrolScheduler
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class InfoHubApp : Application() {

    lateinit var dbHelper: InfoHubDbHelper
        private set
    lateinit var settings: AppSettings
        private set
    lateinit var keyStore: SecureKeyStore
        private set
    lateinit var executor: ExecutorService
        private set
    lateinit var repository: InfoHubRepository
        private set

    override fun onCreate() {
        super.onCreate()
        dbHelper = InfoHubDbHelper(this)
        settings = AppSettings(this)
        keyStore = SecureKeyStore(this)
        executor = Executors.newFixedThreadPool(4)

        val httpClient = SafeHttpClient()
        val circuitBreaker = CircuitBreaker(
            store = dbHelper,
            clock = object : BreakerClock {
                override fun wallTimeMs(): Long = System.currentTimeMillis()
                override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
            }
        )
        val searchEngine = FederatedSearchEngine(httpClient, executor)
        val webhookPusher = WebhookPusher(httpClient)
        val aiClient = AiClient(httpClient)

        repository = InfoHubRepository(
            db = dbHelper,
            settings = settings,
            keyStore = keyStore,
            httpClient = httpClient,
            circuitBreaker = circuitBreaker,
            searchEngine = searchEngine,
            webhookPusher = webhookPusher,
            aiClient = aiClient,
            executor = executor
        )

        // Ensure scheduled JobScheduler patrol matches persisted preference (no-op if unchanged)
        RadarPatrolScheduler.syncSchedule(this, settings.patrolIntervalHours)
    }

    override fun onTerminate() {
        super.onTerminate()
        executor.shutdownNow()
        dbHelper.close()
    }
}
