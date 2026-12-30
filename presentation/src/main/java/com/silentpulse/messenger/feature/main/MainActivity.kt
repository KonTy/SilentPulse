/*
 * Copyright (C) 2017 Moez Bhatti <moez.bhatti@gmail.com>
 *
 * This file is part of QKSMS.
 *
 * QKSMS is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QKSMS is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QKSMS.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.silentpulse.messenger.feature.main

import android.Manifest
import android.animation.ObjectAnimator
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.core.graphics.ColorUtils
import android.view.accessibility.AccessibilityEvent
import android.view.ViewGroup
import android.view.ViewStub
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.ItemTouchHelper
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.snackbar.Snackbar
import com.jakewharton.rxbinding2.view.clicks
import com.jakewharton.rxbinding2.widget.textChanges
import com.silentpulse.messenger.R
import com.silentpulse.messenger.common.Navigator
import com.silentpulse.messenger.common.base.QkThemedActivity
import com.silentpulse.messenger.common.util.extensions.autoScrollToStart
import com.silentpulse.messenger.common.util.extensions.dismissKeyboard
import com.silentpulse.messenger.common.util.extensions.resolveThemeColor
import com.silentpulse.messenger.common.util.extensions.scrapViews
import com.silentpulse.messenger.common.util.extensions.setBackgroundTint
import com.silentpulse.messenger.common.util.extensions.setTint
import com.silentpulse.messenger.common.util.extensions.setVisible
import com.silentpulse.messenger.feature.assistant.VoiceAssistantService
import com.silentpulse.messenger.feature.blocking.BlockingDialog
import com.silentpulse.messenger.feature.changelog.ChangelogDialog
import com.silentpulse.messenger.feature.conversations.ConversationItemTouchCallback
import com.silentpulse.messenger.feature.conversations.ConversationsAdapter
import com.silentpulse.messenger.manager.ChangelogManager
import com.silentpulse.messenger.repository.SyncRepository
import com.uber.autodispose.android.lifecycle.scope
import com.uber.autodispose.autoDispose
import dagger.android.AndroidInjection
import io.reactivex.Observable
import io.reactivex.disposables.CompositeDisposable
import io.reactivex.subjects.PublishSubject
import io.reactivex.subjects.Subject
import javax.inject.Inject
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.appcompat.widget.Toolbar
import androidx.appcompat.widget.TooltipCompat
import androidx.recyclerview.widget.RecyclerView
import com.silentpulse.messenger.common.widget.QkEditText
import com.silentpulse.messenger.common.widget.QkTextView

class MainActivity : QkThemedActivity(), MainView {

    // View references (migrated from synthetics)
    private val compose: ImageView get() = findViewById(R.id.compose)
    private val drawer: View get() = findViewById(R.id.drawer)
    private val mainContent: ViewGroup get() = findViewById(R.id.mainContent)
    private val mainLayout: View get() = findViewById(R.id.mainLayout)
    private val menuItems: LinearLayout get() = findViewById(R.id.menuItems)
    private val navigationBar: LinearLayout get() = findViewById(R.id.navigationBar)
    private val scrim: View get() = findViewById(R.id.scrim)
    private val empty: QkTextView get() = findViewById(R.id.empty)
    private val recyclerView: RecyclerView get() = findViewById(R.id.recyclerView)
    private val snackbarButton: QkTextView? get() = findViewById(R.id.snackbarButton)
    private val snackbarMessage: QkTextView? get() = findViewById(R.id.snackbarMessage)
    private val snackbarTitle: QkTextView? get() = findViewById(R.id.snackbarTitle)
    private val syncingProgress: ProgressBar? get() = findViewById(R.id.syncingProgress)
    private val toolbarSearch: QkEditText get() = findViewById(R.id.toolbarSearch)


    @Inject lateinit var blockingDialog: BlockingDialog
    @Inject lateinit var disposables: CompositeDisposable
    @Inject lateinit var navigator: Navigator
    @Inject lateinit var conversationsAdapter: ConversationsAdapter
    @Inject lateinit var drawerBadgesExperiment: DrawerBadgesExperiment
    @Inject lateinit var searchAdapter: SearchAdapter
    @Inject lateinit var itemTouchCallback: ConversationItemTouchCallback
    @Inject lateinit var viewModelFactory: ViewModelProvider.Factory

    override val onNewIntentIntent: Subject<Intent> = PublishSubject.create()
    override val activityResumedIntent: Subject<Boolean> = PublishSubject.create()
    override val queryChangedIntent by lazy { toolbarSearch.textChanges() }
    override val composeIntent by lazy { compose.clicks() }
    override val drawerOpenIntent: Observable<Boolean> by lazy {
        menuOpen
                .doOnNext { dismissKeyboard() }
    }
    override val homeIntent: Subject<Unit> = PublishSubject.create()
    override val navigationIntent: Observable<NavItem> by lazy {
        Observable.merge(backPressedSubject, menuSubject)
    }
    override val optionsItemIntent: Subject<Int> = PublishSubject.create()
    override val conversationsSelectedIntent by lazy { conversationsAdapter.selectionChanges }
    override val confirmDeleteIntent: Subject<List<Long>> = PublishSubject.create()
    override val swipeConversationIntent by lazy { itemTouchCallback.swipes }
    override val changelogMoreIntent by lazy { changelogDialog.moreClicks }
    override val undoArchiveIntent: Subject<Unit> = PublishSubject.create()
    override val snackbarButtonIntent: Subject<Unit> = PublishSubject.create()

    private val viewModel by lazy { ViewModelProvider(this, viewModelFactory)[MainViewModel::class.java] }
    private val menuSheet by lazy { BottomSheetBehavior.from(drawer) }
    private val menuOpen: Subject<Boolean> = PublishSubject.create()
    private val itemTouchHelper by lazy { ItemTouchHelper(itemTouchCallback) }
    private val progressAnimator by lazy { ObjectAnimator.ofInt(syncingProgress!!, "progress", 0, 0) }
    private val changelogDialog by lazy { ChangelogDialog(this) }
    private val snackbar by lazy { findViewById<View>(R.id.snackbar) }
    private val syncing by lazy { findViewById<View>(R.id.syncing) }
    private val backPressedSubject: Subject<NavItem> = PublishSubject.create()
    private val menuSubject: Subject<NavItem> = PublishSubject.create()
    private var activeItem: NavItem? = null
    private var driveModeAccessDialogShown = false
    private var defaultSmsDialogShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        AndroidInjection.inject(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main_activity)
        viewModel.bindView(this)
        onNewIntentIntent.onNext(intent)

        (snackbar as? ViewStub)?.setOnInflateListener { _, _ ->
            snackbarButton!!.clicks()
                    .autoDispose(scope(Lifecycle.Event.ON_DESTROY))
                    .subscribe(snackbarButtonIntent)
        }

        (syncing as? ViewStub)?.setOnInflateListener { _, _ ->
            syncingProgress?.progressTintList = ColorStateList.valueOf(theme.blockingFirst().theme)
            syncingProgress?.indeterminateTintList = ColorStateList.valueOf(theme.blockingFirst().theme)
        }

        menuSheet.state = BottomSheetBehavior.STATE_HIDDEN
        menuSheet.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {
                when (newState) {
                    BottomSheetBehavior.STATE_EXPANDED -> menuItems.getChildAt(0)?.let(::focus)
                    BottomSheetBehavior.STATE_COLLAPSED -> menuOpen.onNext(false)
                    BottomSheetBehavior.STATE_HIDDEN -> {
                        showMenuScrim(false)
                        menuOpen.onNext(false)
                    }
                }
            }

            override fun onSlide(bottomSheet: View, slideOffset: Float) = Unit
        })
        scrim.setOnClickListener { menuOpen.onNext(false) }

        // The view model outlives this activity, but an open menu and the highlighted rows do not
        menuOpen.onNext(false)
        conversationsAdapter.clearSelection()

        toolbar?.setNavigationOnClickListener {
            dismissKeyboard()
            homeIntent.onNext(Unit)
        }

        itemTouchCallback.adapter = conversationsAdapter
        conversationsAdapter.autoScrollToStart(recyclerView)

        // Don't allow clicks to pass through the menu
        drawer.clicks().autoDispose(scope()).subscribe()

        // Set the theme color tint to the recyclerView, progressbar, and FAB
        theme
                .autoDispose(scope())
                .subscribe { theme ->
                    tintNavigation()

                    // Miscellaneous views
                    syncingProgress?.progressTintList = ColorStateList.valueOf(theme.theme)
                    syncingProgress?.indeterminateTintList = ColorStateList.valueOf(theme.theme)
                    compose.setBackgroundTint(theme.theme)

                    // Set the FAB compose icon color
                    compose.setTint(theme.textPrimary)
                }

        prefs.menuLayout.asObservable()
                .autoDispose(scope(Lifecycle.Event.ON_DESTROY))
                .subscribe { saved -> showMenu(MenuLayout.decode(saved).fitting(resources.configuration.screenWidthDp)) }

        // These theme attributes don't apply themselves on API 21
        if (Build.VERSION.SDK_INT <= 22) {
            toolbarSearch.setBackgroundTint(resolveThemeColor(R.attr.bubbleColor))
        }
    }

    private fun showMenu(layout: MenuLayout) {
        navigationBar.removeAllViews()
        layout.bar.forEach { entry ->
            addNavigationIcon(entry.icon, entry.title, entry.nav) { menuSubject.onNext(entry.nav) }
        }
        addNavigationIcon(R.drawable.ic_more_horiz_black_24dp, R.string.drawer_more, null) { homeIntent.onNext(Unit) }

        menuItems.removeAllViews()
        layout.more.forEach { entry ->
            val row = layoutInflater.inflate(R.layout.drawer_item, menuItems, false)
            row.findViewById<ImageView>(R.id.menuIcon).setImageResource(entry.icon)
            row.findViewById<QkTextView>(R.id.menuTitle).setText(entry.title)
            row.tag = entry.nav
            row.setOnClickListener { menuSubject.onNext(entry.nav) }
            menuItems.addView(row)
        }
        tintNavigation()
    }

    private fun addNavigationIcon(icon: Int, title: Int, item: NavItem?, onClick: () -> Unit) {
        val view = layoutInflater.inflate(R.layout.main_navigation_item, navigationBar, false) as ImageView
        view.setImageResource(icon)
        view.contentDescription = getString(title)
        view.tag = item
        TooltipCompat.setTooltipText(view, getString(title))
        view.setOnClickListener { onClick() }
        navigationBar.addView(view)
    }

    private fun tintNavigation() {
        val inactive = resolveThemeColor(android.R.attr.textColorSecondary)
        val background = ColorUtils.setAlphaComponent(resolveThemeColor(android.R.attr.windowBackground), 255)
        val active = colors.theme().theme
                .takeIf { ColorUtils.calculateContrast(ColorUtils.setAlphaComponent(it, 255), background) >= 2 }
                ?: resolveThemeColor(android.R.attr.textColorPrimary)
        (navigationBar.children + menuItems.children).forEach { view ->
            val selected = view.tag != null && view.tag == activeItem
            view.isSelected = selected
            val icon = view as? ImageView ?: view.findViewById(R.id.menuIcon)
            icon.setTint(if (selected) active else inactive)
        }
    }

    /** While the menu is open, nothing behind it can be reached by touch, keyboard or screen reader. */
    private fun showMenuScrim(show: Boolean) {
        if (scrim.isVisible == show) return
        scrim.isVisible = show
        mainContent.importantForAccessibility = when (show) {
            true -> View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            false -> View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        mainContent.descendantFocusability = when (show) {
            true -> ViewGroup.FOCUS_BLOCK_DESCENDANTS
            false -> ViewGroup.FOCUS_BEFORE_DESCENDANTS
        }
        if (!show) navigationBar.children.lastOrNull()?.let(::focus)
    }

    private fun focus(view: View) {
        view.requestFocus()
        view.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.run(onNewIntentIntent::onNext)
    }

    override fun render(state: MainState) {
        if (state.hasError) {
            finish()
            return
        }

        val addContact = when (state.page) {
            is Inbox -> state.page.addContact
            is Archived -> state.page.addContact
            else -> false
        }

        val markPinned = when (state.page) {
            is Inbox -> state.page.markPinned
            is Archived -> state.page.markPinned
            else -> true
        }

        val markRead = when (state.page) {
            is Inbox -> state.page.markRead
            is Archived -> state.page.markRead
            else -> true
        }

        val selectedConversations = when (state.page) {
            is Inbox -> state.page.selected
            is Archived -> state.page.selected
            else -> 0
        }

        toolbarSearch.setVisible(state.page is Inbox && state.page.selected == 0 || state.page is Searching)
        toolbarTitle?.setVisible(toolbarSearch.visibility != View.VISIBLE)

        toolbar?.menu?.findItem(R.id.archive)?.isVisible = state.page is Inbox && selectedConversations != 0
        toolbar?.menu?.findItem(R.id.unarchive)?.isVisible = state.page is Archived && selectedConversations != 0
        toolbar?.menu?.findItem(R.id.delete)?.isVisible = selectedConversations != 0
        toolbar?.menu?.findItem(R.id.add)?.isVisible = addContact && selectedConversations != 0
        toolbar?.menu?.findItem(R.id.pin)?.isVisible = markPinned && selectedConversations != 0
        toolbar?.menu?.findItem(R.id.unpin)?.isVisible = !markPinned && selectedConversations != 0
        toolbar?.menu?.findItem(R.id.read)?.isVisible = markRead && selectedConversations != 0
        toolbar?.menu?.findItem(R.id.unread)?.isVisible = !markRead && selectedConversations != 0
        toolbar?.menu?.findItem(R.id.block)?.isVisible = selectedConversations != 0

        compose.setVisible(state.page is Inbox || state.page is Archived)
        conversationsAdapter.emptyView = empty.takeIf { state.page is Inbox || state.page is Archived }
        searchAdapter.emptyView = empty.takeIf { state.page is Searching }

        when (state.page) {
            is Inbox -> {
                showBackButton(state.page.selected > 0)
                title = getString(R.string.main_title_selected, state.page.selected)
                if (recyclerView.adapter !== conversationsAdapter) recyclerView.adapter = conversationsAdapter
                conversationsAdapter.updateData(state.page.data)
                itemTouchHelper.attachToRecyclerView(recyclerView)
                empty.setText(R.string.inbox_empty_text)
            }

            is Searching -> {
                showBackButton(true)
                if (recyclerView.adapter !== searchAdapter) recyclerView.adapter = searchAdapter
                searchAdapter.data = state.page.data ?: listOf()
                itemTouchHelper.attachToRecyclerView(null)
                empty.setText(R.string.inbox_search_empty_text)
            }

            is Archived -> {
                showBackButton(state.page.selected > 0)
                title = when (state.page.selected != 0) {
                    true -> getString(R.string.main_title_selected, state.page.selected)
                    false -> getString(R.string.title_archived)
                }
                if (recyclerView.adapter !== conversationsAdapter) recyclerView.adapter = conversationsAdapter
                conversationsAdapter.updateData(state.page.data)
                itemTouchHelper.attachToRecyclerView(null)
                empty.setText(R.string.archived_empty_text)
            }
        }

        activeItem = when (state.page) {
            is Inbox -> NavItem.INBOX
            is Archived -> NavItem.ARCHIVED
            else -> null
        }
        tintNavigation()

        // Searching and selecting use the whole screen for the task at hand
        navigationBar.isVisible = state.page !is Searching && selectedConversations == 0

        if (menuSheet.state != BottomSheetBehavior.STATE_HIDDEN && !state.drawerOpen) {
            menuSheet.state = BottomSheetBehavior.STATE_HIDDEN
        } else if (menuSheet.state == BottomSheetBehavior.STATE_HIDDEN && state.drawerOpen) {
            showMenuScrim(true)
            menuSheet.state = BottomSheetBehavior.STATE_EXPANDED
        }

        when (state.syncing) {
            is SyncRepository.SyncProgress.Idle -> {
                syncing.isVisible = false
                snackbar.isVisible = !state.defaultSms || !state.smsPermission || !state.contactPermission
            }

            is SyncRepository.SyncProgress.Running -> {
                syncing.isVisible = true
                syncingProgress?.let { progress ->
                    progress.max = state.syncing.max
                    progressAnimator.apply { setIntValues(progress.progress, state.syncing.progress) }.start()
                    progress.isIndeterminate = state.syncing.indeterminate
                }
                snackbar.isVisible = false
            }
        }

        when {
            !state.defaultSms -> {
                snackbarTitle?.setText(R.string.main_default_sms_title)
                snackbarMessage?.setText(R.string.main_default_sms_message)
                snackbarButton?.setText(R.string.main_default_sms_change)
            }

            !state.smsPermission -> {
                snackbarTitle?.setText(R.string.main_permission_required)
                snackbarMessage?.setText(R.string.main_permission_sms)
                snackbarButton?.setText(R.string.main_permission_allow)
            }

            !state.contactPermission -> {
                snackbarTitle?.setText(R.string.main_permission_required)
                snackbarMessage?.setText(R.string.main_permission_contacts)
                snackbarButton?.setText(R.string.main_permission_allow)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumedIntent.onNext(true)
        checkDriveModeNotificationAccess()
        ensureDriveModeMicService()
        autoStartVoiceAssistant()
        if (!defaultSmsDialogShown &&
            android.provider.Telephony.Sms.getDefaultSmsPackage(this) != packageName) {
            defaultSmsDialogShown = true
            navigator.showDefaultSmsDialog(this)
        }
    }

    override fun onPause() {
        super.onPause()
        activityResumedIntent.onNext(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        disposables.dispose()
    }

    override fun showBackButton(show: Boolean) {
        if (!show) {
            toolbar?.navigationIcon = null
            return
        }
        toolbar?.setNavigationIcon(R.drawable.ic_arrow_back_black_24dp)
        toolbar?.setNavigationContentDescription(androidx.appcompat.R.string.abc_action_bar_up_description)
        toolbar?.navigationIcon?.setTint(resolveThemeColor(android.R.attr.textColorSecondary))
    }

    override fun requestDefaultSms() {
        defaultSmsDialogShown = true
        navigator.showDefaultSmsDialog(this)
    }

    private fun checkDriveModeNotificationAccess() {
        val driveModeOn = getSharedPreferences("${packageName}_preferences", android.content.Context.MODE_PRIVATE)
            .getBoolean("drive_mode_enabled", false)
        if (!driveModeOn) return

        val enabledListeners = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
        if (enabledListeners.contains(packageName)) return
        if (driveModeAccessDialogShown) return

        driveModeAccessDialogShown = true

        AlertDialog.Builder(this)
            .setTitle("Drive Mode: Permission Required")
            .setMessage(
                "Drive Mode reads your incoming messages aloud so you can stay hands-free while driving.\n\n" +
                "To work, it needs \"Notification Access\" — a system permission that lets SilentPulse see notifications.\n\n" +
                "Tap \"Grant Access\" and enable SilentPulse in the list."
            )
            .setPositiveButton("Grant Access") { _, _ ->
                driveModeAccessDialogShown = false // reset so we re-check when they return
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
            .setNegativeButton("Not Now", null)
            .show()
    }

    /**
     * If Drive Mode is enabled, (re-)start [DriveModeMicService] so
     * the process holds a foreground‐with‐MICROPHONE token.
     * Must be called from an Activity context so Android 14+ allows
     * the foreground service transition.
     */
    private fun ensureDriveModeMicService() {
        val driveModeOn = getSharedPreferences("${packageName}_preferences", android.content.Context.MODE_PRIVATE)
            .getBoolean("drive_mode_enabled", false)
        if (driveModeOn) {
            com.silentpulse.messenger.feature.drivemode.DriveModeMicService.start(this)
        }
    }

    /**
     * If the wake-word preference is enabled, (re-)start VoiceAssistantService
     * automatically when the app opens — no need to navigate to Settings.
     */
    private fun autoStartVoiceAssistant() {
        val prefs = getSharedPreferences("${packageName}_preferences", MODE_PRIVATE)
        val wakeWordOn = prefs.getBoolean("drive_mode_wake_word", false)
        if (!wakeWordOn) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) return
        // Only start if not already running — avoids re-posting the notification
        // every time MainActivity resumes
        val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
        @Suppress("DEPRECATION")
        val alreadyRunning = am.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == VoiceAssistantService::class.java.name
        }
        if (alreadyRunning) return
        val intent = Intent(this, VoiceAssistantService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }



    override fun requestPermissions() {
        ActivityCompat.requestPermissions(this, arrayOf(
                Manifest.permission.READ_SMS,
                Manifest.permission.SEND_SMS,
                Manifest.permission.READ_CONTACTS), 0)
    }

    override fun clearSearch() {
        dismissKeyboard()
        toolbarSearch.text = null
    }

    override fun clearSelection() {
        conversationsAdapter.clearSelection()
    }

    override fun themeChanged() {
        recyclerView.scrapViews()
    }

    override fun showBlockingDialog(conversations: List<Long>, block: Boolean) {
        blockingDialog.show(this, conversations, block)
    }

    override fun showDeleteDialog(conversations: List<Long>) {
        val count = conversations.size
        AlertDialog.Builder(this)
                .setTitle(R.string.dialog_delete_title)
                .setMessage(resources.getQuantityString(R.plurals.dialog_delete_message, count, count))
                .setPositiveButton(R.string.button_delete) { _, _ -> confirmDeleteIntent.onNext(conversations) }
                .setNegativeButton(R.string.button_cancel, null)
                .show()
    }

    override fun showChangelog(changelog: ChangelogManager.CumulativeChangelog) {
        changelogDialog.show(changelog)
    }

    override fun showArchivedSnackbar() {
        Snackbar.make(mainLayout, R.string.toast_archived, Snackbar.LENGTH_LONG).apply {
            anchorView = navigationBar
            setAction(R.string.button_undo) { undoArchiveIntent.onNext(Unit) }
            setActionTextColor(colors.theme().theme)
            show()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.main, menu)
        return super.onCreateOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        optionsItemIntent.onNext(item.itemId)
        return true
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        backPressedSubject.onNext(NavItem.BACK)
    }

}
