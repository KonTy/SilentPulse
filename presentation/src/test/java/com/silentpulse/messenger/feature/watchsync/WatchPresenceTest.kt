package com.silentpulse.messenger.feature.watchsync

import android.app.Activity
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.IntentSender
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Answers
import org.mockito.Mockito.any
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.withSettings
import org.mockito.Mockito.`when`

class WatchPresenceTest {
    @Test
    fun `a link that Android refuses by throwing counts as failed`() {
        for (error in listOf(IllegalStateException(), SecurityException())) {
            val manager = mock(CompanionDeviceManager::class.java)
            doThrow(error).`when`(manager).associate(
                any<AssociationRequest>(), any<CompanionDeviceManager.Callback>(), any()
            )
            val screen = mock(Activity::class.java)
            `when`(screen.getSystemService(CompanionDeviceManager::class.java)).thenReturn(manager)
            val failures = ArrayList<String>()
            val callback = object : CompanionDeviceManager.Callback() {
                @Deprecated("As in the app")
                override fun onDeviceFound(chooser: IntentSender) = fail()
                override fun onFailure(error: CharSequence?) { failures += error.toString() }
            }
            val self = withSettings().defaultAnswer(Answers.RETURNS_SELF)
            val request = mock(AssociationRequest::class.java)
            mockConstruction(BluetoothDeviceFilter.Builder::class.java, self) { builder, _ ->
                `when`(builder.build()).thenReturn(mock(BluetoothDeviceFilter::class.java))
            }.use {
                mockConstruction(AssociationRequest.Builder::class.java, self) { builder, _ ->
                    `when`(builder.build()).thenReturn(request)
                }.use {
                    WatchPresence(mock(Context::class.java)).link(screen, "aa:bb:cc:dd:ee:ff", callback)
                }
            }
            assertEquals(listOf(error.javaClass.simpleName), failures)
        }
    }
}
