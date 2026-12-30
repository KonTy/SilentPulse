package com.silentpulse.messenger.feature.main

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.silentpulse.messenger.R

enum class MenuEntry(val nav: NavItem, @StringRes val title: Int, @DrawableRes val icon: Int) {
    INBOX(NavItem.INBOX, R.string.drawer_inbox, R.drawable.ic_message_black_24dp),
    CONTACTS(NavItem.CONTACTS, R.string.address_book_title, R.drawable.ic_person_black_24dp),
    ASSISTANT(NavItem.ASSISTANT, R.string.drawer_assistant, R.drawable.ic_mic_black_24dp),
    NOTIFICATION_READER(NavItem.NOTIFICATION_READER, R.string.drawer_notification_reader,
        R.drawable.ic_notifications_black_24dp),
    STOCKS(NavItem.STOCKS, R.string.drawer_stocks, R.drawable.ic_stocks_black_24dp),
    ARCHIVED(NavItem.ARCHIVED, R.string.drawer_archived, R.drawable.ic_archive_white_24dp),
    SCHEDULED(NavItem.SCHEDULED, R.string.drawer_scheduled, R.drawable.ic_event_black_24dp),
    BLOCKING(NavItem.BLOCKING, R.string.drawer_blocking, R.drawable.ic_block_white_24dp),
    LOCATION_SHARING(NavItem.LOCATION_SHARING, R.string.drawer_location_sharing,
        R.drawable.ic_my_location_black_24dp),
    BACKUP(NavItem.BACKUP, R.string.backup_title, R.drawable.ic_import_export_black_24dp),
    SETTINGS(NavItem.SETTINGS, R.string.drawer_settings, R.drawable.ic_settings_black_24dp),
    INVITE(NavItem.INVITE, R.string.drawer_invite, R.drawable.ic_people_black_24dp)
}

/** Which entries are icons in the bottom bar, and which are listed in its "more" menu. */
data class MenuLayout(val bar: List<MenuEntry>, val more: List<MenuEntry>) {

    fun encode(): String = listOf(bar, more).joinToString("|") { entries -> entries.joinToString(",") { it.name } }

    /** On a very narrow screen, icons that would be too small to tap move to the top of the menu. */
    fun fitting(widthDp: Int): MenuLayout {
        val icons = (widthDp / MIN_ICON_DP - 1).coerceAtLeast(0)
        return if (bar.size <= icons) this else MenuLayout(bar.take(icons), bar.drop(icons) + more)
    }

    companion object {
        const val MAX_BAR = 5
        private const val MIN_ICON_DP = 48
        val DEFAULT = MenuLayout(MenuEntry.entries.take(MAX_BAR), MenuEntry.entries.drop(MAX_BAR))

        /** Every entry always stays reachable: any that [saved] does not mention are added to the menu. */
        fun decode(saved: String): MenuLayout {
            if (!saved.contains('|')) return DEFAULT
            val (bar, more) = saved.split('|', limit = 2).map { part ->
                part.split(',').mapNotNull { name -> MenuEntry.entries.firstOrNull { it.name == name } }
            }
            return of(bar, more)
        }

        /** Stricter than [decode], for data from outside. Unknown names are allowed: a newer app may have more entries. */
        fun isValid(saved: String): Boolean {
            if (saved.isEmpty()) return true
            val parts = saved.split('|').map { part -> part.split(',').filterNot { part.isEmpty() } }
            val names = parts.flatten()
            return parts.size == 2 && parts[0].size <= MAX_BAR && names.size <= 50 &&
                names.distinct().size == names.size && names.all { it.matches(Regex("[A-Z_]{1,40}")) }
        }

        fun of(bar: List<MenuEntry>, more: List<MenuEntry>): MenuLayout {
            val shown = bar.distinct().take(MAX_BAR)
            return MenuLayout(shown, (bar + more + MenuEntry.entries).distinct() - shown.toSet())
        }
    }
}
