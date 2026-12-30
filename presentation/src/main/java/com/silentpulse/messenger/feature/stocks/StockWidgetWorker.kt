package com.silentpulse.messenger.feature.stocks

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.silentpulse.messenger.feature.stocks.data.YahooStockClient
import java.util.concurrent.TimeUnit

class StockWidgetWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result = synchronized(refreshLock) {
        if (isStopped) return@synchronized Result.failure()
        val context = applicationContext
        val settings = activeSettings(context)
        val cache = StockQuoteCache(context)
        val reconnect = inputData.getBoolean(RECONNECT, false)
        // Attempts made while offline must not delay the first fetch after the connection returns.
        val intervals = intervalsFor(settings.values).let { base ->
            if (reconnect) base.mapValues { (symbol, interval) -> if (cache.load(symbol).failed) 0L else interval } else base
        }
        val forced = settings[inputData.getInt(FORCE_ID, -1)]?.symbols.orEmpty().toSet()
        val online = StockNetwork.isOnline(context)
        cache.retain(intervals.keys)
        var updatedAt = SystemClock.elapsedRealtime()
        StockQuoteRefresher(cache, YahooStockClient()::fetch).refresh(
            intervals, forced, online,
            isStopped = { isStopped },
            isCurrent = { symbol -> activeSettings(context).values.any { symbol in it.symbols } },
            onChanged = {
                // Every update redraws all rows and charts, so a long watchlist must not do it for each quote
                val now = SystemClock.elapsedRealtime()
                if (now - updatedAt >= UPDATE_INTERVAL_MILLIS) {
                    updatedAt = now
                    StockWidgetProvider.updateAll(context)
                }
            }
        )
        val active = activeSettings(context).values.flatMap { it.symbols }.toSet()
        cache.retain(active)
        StockWidgetProvider.updateAll(context)
        // Do not wait for the next periodic run once the connection returns. A reconnect run never
        // re-arms itself, so a network the app may not use (restricted mode) cannot cause a loop.
        if (!reconnect && !isStopped && shouldAwaitNetwork(online, active.map(cache::load))) {
            requestReconnectRefresh(context)
        }
        Result.success()
    }

    companion object {
        private const val PERIODIC_WORK = "stock-widget-periodic"
        private const val REFRESH_WORK = "stock-widget-refresh"
        private const val RECONNECT_WORK = "stock-widget-reconnect"
        private const val FORCE_ID = "force_widget_id"
        private const val RECONNECT = "reconnect"
        private const val UPDATE_INTERVAL_MILLIS = 2_000L
        private val refreshLock = Any()

        internal fun intervalsFor(settings: Collection<StockWidgetSettings>): Map<String, Long> =
            settings.flatMap { setting ->
                setting.symbols.map { it to TimeUnit.MINUTES.toMillis(setting.refreshMinutes.toLong()) }
            }.groupBy({ it.first }, { it.second }).mapValues { it.value.minOrNull()!! }

        internal fun shouldAwaitNetwork(online: Boolean, entries: List<CachedStockQuote>): Boolean =
            !online && entries.any { it.failed || it.quote == null }

        private fun requestReconnectRefresh(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                RECONNECT_WORK, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<StockWidgetWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInputData(workDataOf(RECONNECT to true)).build()
            )
        }

        fun activeSettings(context: Context): Map<Int, StockWidgetSettings> {
            val manager = AppWidgetManager.getInstance(context)
            val prefs = StockWidgetPreferences(context)
            return manager.getAppWidgetIds(ComponentName(context, StockWidgetProvider::class.java))
                .asSequence().mapNotNull { id -> prefs.load(id)?.let { id to it } }.toMap()
        }

        fun requestRefresh(context: Context, widgetId: Int = -1) {
            val work = WorkManager.getInstance(context)
            work.enqueueUniquePeriodicWork(
                PERIODIC_WORK, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<StockWidgetWorker>(15, TimeUnit.MINUTES)
                    .setInitialDelay(15, TimeUnit.MINUTES).build()
            )
            work.enqueueUniqueWork(
                REFRESH_WORK, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<StockWidgetWorker>()
                    .setInputData(workDataOf(FORCE_ID to widgetId)).build()
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).apply {
                cancelUniqueWork(PERIODIC_WORK)
                cancelUniqueWork(REFRESH_WORK)
                cancelUniqueWork(RECONNECT_WORK)
            }
            StockQuoteCache(context).retain(emptySet())
        }
    }
}
