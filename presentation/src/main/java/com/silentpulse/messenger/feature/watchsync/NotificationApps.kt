package com.silentpulse.messenger.feature.watchsync

import android.content.Context
import android.content.Intent
import com.silentpulse.messenger.feature.watchsync.source.NotificationSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Collator
import javax.inject.Inject

/** The apps to choose from: those in the launcher, those with a notification now, and any already left out. */
class NotificationApps @Inject constructor(
    private val context: Context, private val notifications: NotificationSource
) {

    class App(val packageName: String, val label: String)

    suspend fun list(excluded: Set<String>): List<App> = withContext(Dispatchers.IO) {
        val packages = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val found = packages.queryIntentActivities(launcher, 0)
            .map { it.activityInfo }
            .distinctBy { it.packageName }
            .map { App(it.packageName, it.applicationInfo.loadLabel(packages).toString()) }
        val others = excluded + notifications.activeApps() - found.mapTo(HashSet()) { it.packageName }
        (found + others.map { App(it, notifications.label(it)) }).sortedWith(compareBy(Collator.getInstance(), App::label))
    }
}
