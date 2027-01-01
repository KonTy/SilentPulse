package com.silentpulse.messenger.feature.watchsync.source

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Instances
import androidx.core.content.ContextCompat
import java.util.Calendar
import java.util.TimeZone
import javax.inject.Inject

/** Reads the events of every calendar that is switched on in the phone's calendar app. */
class CalendarSource @Inject constructor(private val context: Context) {

    private companion object {
        const val MAX = 1_000
        const val MAX_TITLE = 200
        const val MAX_LOCATION = 200
        const val MAX_DESCRIPTION = 1_000
        val COLUMNS = arrayOf(
            Instances.EVENT_ID, Instances.BEGIN, Instances.END, Instances.TITLE, Instances.ALL_DAY,
            Instances.EVENT_LOCATION, Instances.DESCRIPTION
        )
        // Both columns are empty for events without guests
        const val WANTED = "${Calendars.VISIBLE} = 1" +
            " AND (${Instances.STATUS} IS NULL OR ${Instances.STATUS} != ${Instances.STATUS_CANCELED})" +
            " AND (${Instances.SELF_ATTENDEE_STATUS} IS NULL" +
            " OR ${Instances.SELF_ATTENDEE_STATUS} != ${Attendees.ATTENDEE_STATUS_DECLINED})"
    }

    val allowed: Boolean
        get() = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    fun read(fromMs: Long, toMs: Long): List<CalendarEvent>? {
        if (!allowed) return null
        val range = Instances.CONTENT_URI.buildUpon()
            .also { ContentUris.appendId(it, fromMs) }
            .also { ContentUris.appendId(it, toMs) }
            .build()
        return readAll(context, range, COLUMNS, WANTED, "${Instances.BEGIN}, ${Instances.EVENT_ID}") { cursor ->
            val events = ArrayList<CalendarEvent>()
            while (cursor.moveToNext() && events.size < MAX) events += cursor.event()
            events
        }
    }

    private fun Cursor.event(): CalendarEvent {
        val start = getLong(1)
        return CalendarEvent(
            id = "${getLong(0)}/$start",
            title = getString(3).orEmpty().trim().limit(MAX_TITLE),
            startMs = start,
            endMs = getLong(2),
            allDay = getInt(4) != 0,
            location = getString(5).orEmpty().trim().limit(MAX_LOCATION),
            description = getString(6).orEmpty().trim().limit(MAX_DESCRIPTION)
        )
    }
}

internal object CalendarDays {
    /** Midnight in [zone], [days] after the day of [timeMs]. */
    fun midnight(timeMs: Long, days: Int, zone: TimeZone): Long = Calendar.getInstance(zone).run {
        timeInMillis = timeMs
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_MONTH, days)
        timeInMillis
    }

    /** Midnight UTC of the day it is in [zone], which is how all-day events are stored. */
    fun utcToday(timeMs: Long, zone: TimeZone): Long {
        val local = timeMs + zone.getOffset(timeMs)
        return local - local.mod(86_400_000L)
    }
}
