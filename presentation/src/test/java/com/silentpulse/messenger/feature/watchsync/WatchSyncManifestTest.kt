package com.silentpulse.messenger.feature.watchsync

import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class WatchSyncManifestTest {
    private val root = generateSequence(File(System.getProperty("user.dir")!!)) { it.parentFile }
        .first { File(it, "settings.gradle").isFile }
    private val manifest = File(root, "presentation/src/main/AndroidManifest.xml")
        .let { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it).documentElement }

    private fun find(tag: String, name: String) = manifest.getElementsByTagName(tag)
        .let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }
        .single { it.getAttribute("android:name") == name }

    @Test
    fun `nothing starts at boot until the service is needed`() {
        assertEquals("false", find("receiver", ".feature.watchsync.WatchRestartReceiver").getAttribute("android:enabled"))
    }

    @Test
    fun `only Android can bind the presence service`() {
        assertEquals("android.permission.BIND_COMPANION_DEVICE_SERVICE",
            find("service", ".feature.watchsync.WatchPresenceService").getAttribute("android:permission"))
        assertEquals("false", find("service", ".feature.watchsync.WatchSyncService").getAttribute("android:exported"))
    }

    @Test
    fun `the key field hides and keeps nothing and never cuts`() {
        val field = File(root, "presentation/src/main/res/layout/watch_sync_key_dialog.xml")
            .let { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it).documentElement }
        assertEquals("textPassword|textNoSuggestions", field.getAttribute("android:inputType"))
        assertEquals("no", field.getAttribute("android:importantForAutofill"))
        assertEquals("false", field.getAttribute("android:saveEnabled"))
        assertEquals("", field.getAttribute("android:maxLength"))
    }

    @Test
    fun `phones without Bluetooth can still install the app`() {
        for (feature in listOf("android.hardware.bluetooth", "android.hardware.bluetooth_le",
            "android.software.companion_device_setup")) {
            assertEquals("false", find("uses-feature", feature).getAttribute("android:required"))
        }
    }
}
