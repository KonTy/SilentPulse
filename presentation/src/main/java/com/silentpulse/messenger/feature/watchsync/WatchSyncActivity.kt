package com.silentpulse.messenger.feature.watchsync

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.companion.CompanionDeviceManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateUtils
import android.view.View
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.silentpulse.messenger.R
import com.silentpulse.messenger.common.base.QkThemedActivity
import com.silentpulse.messenger.common.widget.PreferenceView
import com.silentpulse.messenger.common.widget.QkButton
import com.silentpulse.messenger.common.widget.QkTextView
import com.silentpulse.messenger.common.widget.TextInputDialog
import com.silentpulse.messenger.feature.watchsync.bolide.BolideSync
import com.silentpulse.messenger.feature.watchsync.bolide.WatchCheck
import com.silentpulse.messenger.feature.watchsync.garmin.GarminServer
import com.silentpulse.messenger.feature.watchsync.source.CalendarSource
import com.silentpulse.messenger.feature.watchsync.source.ContactSource
import com.silentpulse.messenger.feature.watchsync.source.DataKind
import com.silentpulse.messenger.feature.watchsync.source.NotificationSource
import dagger.android.AndroidInjection
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Settings of the watch sync. Each permission is asked for only when the switch that needs it is turned on. */
class WatchSyncActivity : QkThemedActivity() {

    private companion object {
        const val SETUP = "setup"
        const val LINK_SAVED_MS = 1_000L
        const val MICROCORE = "com.microcore.microcore"
    }

    @Inject lateinit var settings: WatchSyncPreferences
    @Inject lateinit var manager: WatchSyncManager
    @Inject lateinit var bluetooth: BluetoothAccess
    @Inject lateinit var presence: WatchPresence
    @Inject lateinit var bolideSync: BolideSync
    @Inject lateinit var watchCheck: WatchCheck
    @Inject lateinit var garminServer: GarminServer
    @Inject lateinit var notificationSource: NotificationSource
    @Inject lateinit var calendarSource: CalendarSource
    @Inject lateinit var contactSource: ContactSource
    @Inject lateinit var notificationApps: NotificationApps

    private val guide: View by lazy { findViewById(R.id.guide) }
    private val guide1: QkTextView by lazy { findViewById(R.id.guide1) }
    private val guide2: QkTextView by lazy { findViewById(R.id.guide2) }
    private val guide3: View by lazy { findViewById(R.id.guide3) }
    private val guideShared: View by lazy { findViewById(R.id.guideShared) }
    private val setupStatus: QkTextView by lazy { findViewById(R.id.setupStatus) }
    private val setUp: QkButton by lazy { findViewById(R.id.setUp) }
    private val bolide: PreferenceView by lazy { findViewById(R.id.bolide) }
    private val watch: PreferenceView by lazy { findViewById(R.id.watch) }
    private val syncNow: QkButton by lazy { findViewById(R.id.syncNow) }
    private val garmin: PreferenceView by lazy { findViewById(R.id.garmin) }
    private val garminKey: PreferenceView by lazy { findViewById(R.id.garminKey) }
    private val apps: PreferenceView by lazy { findViewById(R.id.apps) }
    private val hideText: PreferenceView by lazy { findViewById(R.id.hideText) }

    private lateinit var setup: WatchSetup
    private var retry: Job? = null
    /** Chosen, but not known to be a watch. */
    private var candidate: WatchSyncPreferences.Watch? = null
    private var check: Job? = null

    private val bolidePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        setup.promptAnswered()
        if (!bluetooth.canConnect) showDenied()
    }
    private val garminPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (bluetooth.canAdvertise) setGarmin(true) else showDenied()
    }
    private val calendarPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        permissionAnswered(DataKind.CALENDAR)
    }
    private val contactsPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        permissionAnswered(DataKind.CONTACTS)
    }
    private val bluetoothSwitch = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        setup.promptAnswered()
    }
    /** Under a name of its own for each search, so that a late result cannot pass for a newer one. */
    @RequiresApi(Build.VERSION_CODES.O)
    private fun watchDialog(search: Int) = activityResultRegistry.register(
        "watch_list_$search", ActivityResultContracts.StartIntentSenderForResult()
    ) {
        if (setup.state.isLinking) return@register setup.onLinked(search, it.resultCode == RESULT_OK)
        val device = it.data?.takeIf { _ -> it.resultCode == RESULT_OK }?.let(presence::chosen)
        if (device != null) useWatch(search, device)
        else setup.onNothingChosen(search, byUser = it.resultCode != CompanionDeviceManager.RESULT_DISCOVERY_TIMEOUT)
    }

    private val setupScreen = object : WatchSetup.Screen {
        override val isAllowed get() = bluetooth.canConnect
        override val isOn get() = bluetooth.isOn

        override fun askPermission() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                bolidePermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }

        override fun askBluetooth() = bluetoothSwitch.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))

        override fun search(search: Int) {
            val paired = if (setup.state.isNotListed) emptyList() else pairedWatches().devices
            if (paired.isNotEmpty()) choosePairedWatch(search, paired) else searchWatch(search)
        }

        override fun sync() = bolideSync.start(BolideSync.Trigger.USER)

        override fun check(search: Int) {
            val address = candidate?.address ?: return
            check = lifecycleScope.launch {
                setup.onChecked(search, watchCheck.run(address) { setup.onPairing(search) })
            }
        }

        override fun drop() {
            check?.cancel()
            candidate?.address?.takeIf { !it.equals(settings.watch?.address, ignoreCase = true) }?.let(presence::forget)
            candidate = null
        }

        override fun use() {
            val watch = candidate ?: return
            candidate = null
            bolideSync.stop() // It may be connected to this very watch.
            settings.bolideEnabled = true
            manager.setWatch(watch)
            bolideSync.start(BolideSync.Trigger.USER)
        }

        override fun link(search: Int) {
            val address = settings.watch?.address
            if (address == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return setup.onLinked(search, false)
            presence.link(this@WatchSyncActivity, address, watchFound(search) { setup.onLinked(search, false) })
        }

        override fun connected(wasPaired: Boolean, isLinked: Boolean) {
            lifecycleScope.launch {
                // Android 12 answers before it has saved the link
                if (isLinked && settings.watch?.let { presence.canLink(it.address) } == true) delay(LINK_SAVED_MS)
                manager.apply()
            }
            showConnected(wasPaired, isLinked)
        }

        override fun retryAfter(ms: Long?) {
            retry?.cancel()
            retry = ms?.let {
                lifecycleScope.launch {
                    delay(it)
                    // Not behind the user's back; onStart goes on
                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) setup.retry()
                }
            }
        }

        override fun show() = render()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AndroidInjection.inject(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.watch_sync_activity)
        title = getString(R.string.watch_sync_title)
        showBackButton(true)
        @Suppress("DEPRECATION") // The replacement needs Android 13.
        val saved = savedInstanceState?.getSerializable(SETUP) as? WatchSetup.State
        setup = WatchSetup(setupScreen, SystemClock::elapsedRealtime, saved)

        setUp.setOnClickListener { begin(WatchSetup.Action.FIND_WATCH) }
        bolide.setOnClickListener { setBolide(!settings.bolideEnabled) }
        watch.setOnClickListener { showWatchMenu() }
        syncNow.setOnClickListener { begin(WatchSetup.Action.SYNC) }
        garmin.setOnClickListener { if (settings.garminEnabled) setGarmin(false) else enableGarmin() }
        garminKey.setOnClickListener { showKeyDialog() }
        DataKind.values().forEach { kind -> row(kind).setOnClickListener { toggle(kind) } }
        apps.setOnClickListener { chooseApps() }
        hideText.setOnClickListener { settings.hideText = !settings.hideText }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && setup.state.isListOpen) {
            watchDialog(setup.state.search) // Its result is still to come, or came while there was no screen.
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                merge(bolideSync.state, garminServer.state, settings.changes).collect { render() }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putSerializable(SETUP, setup.state)
    }

    override fun onStart() {
        super.onStart()
        setup.retry()
    }

    override fun onStop() {
        setup.onLeft()
        super.onStop()
    }

    private fun begin(action: WatchSetup.Action) {
        if (bluetooth.supported) setup.begin(action) else showLong(R.string.watch_sync_unsupported)
    }

    private fun setBolide(on: Boolean) {
        settings.bolideEnabled = on
        manager.apply()
    }

    private fun enableGarmin() = when {
        !bluetooth.supported -> showLong(R.string.watch_sync_unsupported)
        bluetooth.canAdvertise -> setGarmin(true)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> garminPermissions.launch(
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        )
        else -> Unit
    }

    private fun setGarmin(on: Boolean) {
        settings.garminEnabled = on
        manager.apply()
        if (on && settings.garminKey == null) showKeyDialog()
    }

    private fun searchWatch(search: Int) {
        if (!presence.canChoose || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            setup.onNotPairedInAndroid()
            return open(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }
        presence.choose(this, watchFound(search) { reason ->
            val byUser = reason.contains("reject", ignoreCase = true) || reason.contains("cancel", ignoreCase = true)
            setup.onSearchFailed(search, byUser)
        })
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun watchFound(search: Int, onFailed: (reason: String) -> Unit) =
        object : CompanionDeviceManager.Callback() {
            @Deprecated("Android 13 and later still call it")
            override fun onDeviceFound(chooser: IntentSender) {
                if (!isDestroyed && setup.onList(search)) {
                    watchDialog(search).launch(IntentSenderRequest.Builder(chooser).build())
                }
            }

            override fun onFailure(error: CharSequence?) {
                if (!isDestroyed) onFailed(error.toString())
            }
        }

    /** Without the watch in use, which needs no setup. */
    @SuppressLint("MissingPermission")
    private fun pairedWatches(): PairedWatches<BluetoothDevice> {
        val paired = if (bluetooth.canConnect) bluetooth.adapter?.bondedDevices.orEmpty() else emptySet()
        val inUse = settings.watch?.address
        val others = paired.filterNot { it.address.equals(inUse, ignoreCase = true) }
        return PairedWatches.among(others) { PairedWatches.traits(it) }
    }

    @SuppressLint("MissingPermission") // Without it there are no devices.
    private fun choosePairedWatch(search: Int, devices: List<BluetoothDevice>) {
        val names = devices.map { it.name ?: it.address }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.watch_sync_choose)
            .setItems(names) { _, index -> useWatch(search, devices[index]) }
            .setNeutralButton(R.string.watch_sync_not_listed) { _, _ -> setup.onNotListed(search) }
            .setNegativeButton(R.string.button_cancel) { _, _ -> setup.onSearchFailed(search, byUser = true) }
            .setOnCancelListener { setup.onSearchFailed(search, byUser = true) }
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun useWatch(search: Int, device: BluetoothDevice) {
        val wasPaired = device.bondState == BluetoothDevice.BOND_BONDED
        val watch = WatchSyncPreferences.Watch(device.address, device.name ?: getString(R.string.watch_sync_bolide))
        setup.onChosen(search, wasPaired) { candidate = watch }
    }

    private fun showWatchMenu() {
        val options = arrayOf(getString(R.string.watch_sync_pair_other), getString(R.string.watch_sync_remove))
        AlertDialog.Builder(this)
            .setTitle(settings.watch?.name)
            .setItems(options) { _, index ->
                if (index == 0) {
                    begin(WatchSetup.Action.FIND_WATCH)
                } else {
                    settings.bolideEnabled = false
                    manager.removeWatch()
                    showLong(R.string.watch_sync_removed)
                }
            }
            .setNegativeButton(R.string.button_cancel, null)
            .show()
    }

    private fun showKeyDialog() {
        TextInputDialog(
            this, getString(R.string.watch_sync_garmin_key), ::saveKey, R.layout.watch_sync_key_dialog
        ).show()
    }

    private fun saveKey(text: String) {
        when {
            text.isBlank() -> settings.removeGarminKey()
            !settings.setGarminKey(text) -> showLong(R.string.watch_sync_garmin_key_wrong)
        }
        manager.apply()
    }

    private fun row(kind: DataKind): PreferenceView = findViewById(when (kind) {
        DataKind.NOTIFICATIONS -> R.id.notifications
        DataKind.CALENDAR -> R.id.calendar
        DataKind.CONTACTS -> R.id.contacts
    })

    private fun allowed(kind: DataKind) = when (kind) {
        DataKind.NOTIFICATIONS -> notificationSource.allowed
        DataKind.CALENDAR -> calendarSource.allowed
        DataKind.CONTACTS -> contactSource.allowed
    }

    private fun toggle(kind: DataKind) {
        val on = !settings.sends(kind)
        if (!on || allowed(kind)) return settings.setSends(kind, on)
        when (kind) {
            DataKind.NOTIFICATIONS -> {
                settings.setSends(kind, true)
                askNotificationAccess()
            }
            DataKind.CALENDAR -> calendarPermission.launch(Manifest.permission.READ_CALENDAR)
            DataKind.CONTACTS -> contactsPermission.launch(Manifest.permission.READ_CONTACTS)
        }
    }

    private fun permissionAnswered(kind: DataKind) {
        if (allowed(kind)) settings.setSends(kind, true) else showDenied()
    }

    private fun askNotificationAccess() {
        AlertDialog.Builder(this)
            .setTitle(R.string.watch_sync_access_title)
            .setMessage(R.string.watch_sync_access_message)
            .setPositiveButton(R.string.watch_sync_access_open) { _, _ ->
                open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
            .setNegativeButton(R.string.button_cancel) { _, _ -> settings.setSends(DataKind.NOTIFICATIONS, false) }
            .setOnCancelListener { settings.setSends(DataKind.NOTIFICATIONS, false) }
            .show()
    }

    private fun showDenied() {
        AlertDialog.Builder(this)
            .setTitle(R.string.watch_sync_permission_title)
            .setMessage(R.string.watch_sync_permission_message)
            .setPositiveButton(R.string.watch_sync_permission_open) { _, _ ->
                open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
            .setNegativeButton(R.string.button_cancel, null)
            .show()
    }

    private fun chooseApps() {
        lifecycleScope.launch {
            val choices = notificationApps.list(settings.excludedApps)
            val excluded = settings.excludedApps.toMutableSet()
            AlertDialog.Builder(this@WatchSyncActivity)
                .setTitle(R.string.watch_sync_apps)
                .setMultiChoiceItems(
                    choices.map { it.label }.toTypedArray(),
                    BooleanArray(choices.size) { choices[it].packageName !in excluded }
                ) { _, index, on ->
                    if (on) excluded -= choices[index].packageName else excluded += choices[index].packageName
                }
                .setPositiveButton(R.string.button_save) { _, _ -> settings.excludedApps = excluded }
                .setNegativeButton(R.string.button_cancel, null)
                .show()
        }
    }

    private fun open(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun showLong(text: Int) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun render() {
        val state = bolideSync.state.value
        val chosen = settings.watch
        val isSetUp = chosen != null
        val progress = setupProgress()
        val isFree = progress == null && (state == BolideSync.State.IDLE || state == BolideSync.State.WAITING)

        guide.isVisible = !isSetUp
        if (!isSetUp) showGuide()
        setupStatus.text = (progress ?: setupProblem())?.let(::getString).orEmpty()
        setupStatus.isVisible = setupStatus.text.isNotEmpty()
        setUp.isEnabled = isFree

        bolide.isVisible = isSetUp || settings.bolideEnabled
        bolide.checkbox.isChecked = settings.bolideEnabled
        watch.isVisible = isSetUp
        watch.title = chosen?.name
        watch.summary = (progress ?: setupProblem())?.let(::getString) ?: bolideStatus(state)
        syncNow.isVisible = isSetUp && settings.bolideEnabled
        syncNow.isEnabled = isFree
        if (setup.state.isFinishing && settings.bolideLastSync != 0L) {
            setup.onSynced(canLink = chosen?.let { presence.canLink(it.address) } == true)
        }

        garmin.checkbox.isChecked = settings.garminEnabled
        garmin.summary = garminStatus()
        garminKey.isVisible = settings.garminEnabled
        garminKey.summary = getString(
            if (settings.garminKey == null) R.string.watch_sync_garmin_key_hint
            else R.string.watch_sync_garmin_key_saved
        )

        for (kind in DataKind.values()) {
            val wanted = settings.sends(kind)
            row(kind).checkbox.isChecked = wanted
            row(kind).summary = if (wanted && !allowed(kind)) getString(R.string.watch_sync_not_allowed) else null
        }
        val sendsNotifications = settings.sends(DataKind.NOTIFICATIONS)
        apps.isVisible = sendsNotifications
        apps.summary = settings.excludedApps.size.let { count ->
            if (count == 0) getString(R.string.watch_sync_apps_all)
            else resources.getQuantityString(R.plurals.watch_sync_apps_excluded, count, count)
        }
        hideText.isVisible = sendsNotifications
        hideText.checkbox.isChecked = settings.hideText
    }

    private fun showGuide() {
        val paired = pairedWatches()
        val isPaired = paired.isSure || hasMicrocore && paired.devices.isNotEmpty()
        guide1.setText(if (isPaired) R.string.watch_sync_guide_paired_1 else R.string.watch_sync_guide_1)
        guide2.setText(if (isPaired) R.string.watch_sync_guide_paired_2 else R.string.watch_sync_guide_2)
        guide3.isVisible = !isPaired
        guideShared.isVisible = hasMicrocore && !isPaired
    }

    private val hasMicrocore get() = try {
        packageManager.getPackageInfo(MICROCORE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun setupProgress(): Int? = when {
        setup.state.isSearching -> R.string.watch_sync_searching
        setup.state.phase == WatchSetup.Phase.CHECKING -> R.string.watch_sync_connecting
        setup.state.phase == WatchSetup.Phase.PAIRING -> R.string.watch_sync_confirm_code
        setup.state.isLinking -> R.string.watch_sync_linking
        else -> null
    }

    private fun setupProblem(): Int? = when (val problem = setup.state.checkProblem) {
        null -> setup.state.problem?.text
        SyncProblem.NO_SYNC_SERVICE -> R.string.watch_sync_no_service
        else -> problem.text
    }

    private fun showConnected(wasPaired: Boolean, isLinked: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(R.string.watch_sync_connected_title)
            .setMessage(listOfNotNull(
                if (wasPaired) getString(R.string.watch_sync_connected_no_code) else null,
                if (!isLinked) getString(R.string.watch_sync_connected_not_linked) else null,
                if (DataKind.values().none(settings::sends)) getString(R.string.watch_sync_connected_choose) else null,
                if (hasMicrocore) getString(R.string.watch_sync_connected_microcore) else null,
                getString(R.string.watch_sync_connected_interval)
            ).joinToString("\n\n"))
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun bolideStatus(state: BolideSync.State): String {
        when (state) {
            BolideSync.State.CONNECTING -> return getString(R.string.watch_sync_connecting)
            BolideSync.State.PAIRING -> return getString(R.string.watch_sync_confirm_code)
            BolideSync.State.SYNCING -> return getString(R.string.watch_sync_syncing)
            BolideSync.State.IDLE, BolideSync.State.WAITING, BolideSync.State.LIVE -> Unit
        }
        val last = settings.bolideLastSync
        val problem = settings.bolideProblem
        return listOfNotNull(
            when {
                state == BolideSync.State.LIVE -> getString(R.string.watch_sync_live)
                settings.bolideLive -> getString(R.string.watch_sync_live_away)
                last != 0L -> getString(R.string.watch_sync_scheduled)
                else -> null
            },
            if (last == 0L) getString(R.string.watch_sync_never) else lastSync(last),
            notSent(settings.bolideNotSent),
            when {
                problem != null -> getString(R.string.watch_sync_last_failed, getString(problem.text))
                else -> null
            }
        ).joinToString("\n")
    }

    private fun garminStatus(): String {
        if (!settings.garminEnabled || settings.garminKey == null) return getString(R.string.watch_sync_garmin_hint)
        return listOfNotNull(
            when {
                !bluetooth.isOn -> getString(R.string.watch_sync_problem_bluetooth_off)
                garminServer.state.value == GarminServer.State.UNAVAILABLE ->
                    getString(R.string.watch_sync_garmin_unavailable)
                garminServer.state.value == GarminServer.State.WAITING -> getString(R.string.watch_sync_garmin_waiting)
                else -> null
            },
            settings.garminLastSync.let { if (it == 0L) getString(R.string.watch_sync_never) else lastSync(it) },
            notSent(settings.garminNotSent)
        ).joinToString("\n")
    }

    private fun notSent(kinds: Set<DataKind>) = kinds.takeIf { it.isNotEmpty() }?.let {
        getString(R.string.watch_sync_not_sent, kinds.joinToString { row(it).title.orEmpty() })
    }

    private fun lastSync(time: Long) = getString(
        R.string.watch_sync_last,
        DateUtils.formatDateTime(this, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)
    )

    private val WatchSetup.Problem.text
        get() = when (this) {
            WatchSetup.Problem.NOT_ALLOWED -> R.string.watch_sync_problem_permission
            WatchSetup.Problem.BLUETOOTH_OFF -> R.string.watch_sync_problem_bluetooth_off
            WatchSetup.Problem.NOT_CHOSEN -> R.string.watch_sync_pair_failed
            WatchSetup.Problem.NOT_PAIRED_IN_ANDROID -> R.string.watch_sync_pair_in_android
            WatchSetup.Problem.LEFT -> R.string.watch_sync_left
        }

    private val SyncProblem.text
        get() = when (this) {
            SyncProblem.BLUETOOTH_OFF -> R.string.watch_sync_problem_bluetooth_off
            SyncProblem.NO_PERMISSION -> R.string.watch_sync_problem_permission
            SyncProblem.NOT_PAIRED -> R.string.watch_sync_problem_not_paired
            SyncProblem.NOT_FOUND -> R.string.watch_sync_problem_not_found
            SyncProblem.NO_SYNC_SERVICE -> R.string.watch_sync_problem_no_service
            SyncProblem.INTERRUPTED -> R.string.watch_sync_problem_interrupted
            SyncProblem.WATCH_ERROR -> R.string.watch_sync_problem_watch
            SyncProblem.OTHER_VERSION -> R.string.watch_sync_problem_version
        }
}
