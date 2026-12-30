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
package com.silentpulse.messenger.interactor

import com.silentpulse.messenger.manager.ShortcutManager
import com.silentpulse.messenger.manager.WidgetManager
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.Mockito.*
import org.mockito.junit.MockitoJUnitRunner

@RunWith(MockitoJUnitRunner::class)
class UpdateBadgeTest {

    @Mock private lateinit var shortcutManager: ShortcutManager
    @Mock private lateinit var widgetManager: WidgetManager

    private lateinit var updateBadge: UpdateBadge

    @Before
    fun setUp() {
        updateBadge = UpdateBadge(shortcutManager, widgetManager)
    }

    @Test
    fun `buildObservable should update launcher badge and widget unread count`() {
        // When
        val testSubscriber = updateBadge.buildObservable(Unit).test()

        // Then
        testSubscriber.assertComplete()
        testSubscriber.assertNoErrors()
        testSubscriber.assertValueCount(1)

        verify(shortcutManager).updateBadge()
        verify(widgetManager).updateUnreadCount()
        verifyNoMoreInteractions(shortcutManager, widgetManager)
    }

    @Test
    fun `buildObservable should do nothing until subscribed`() {
        // When
        updateBadge.buildObservable(Unit)

        // Then
        verifyNoInteractions(shortcutManager, widgetManager)
    }

    @Test
    fun `buildObservable should update again on each subscription`() {
        // Given
        val observable = updateBadge.buildObservable(Unit)

        // When
        observable.test()
        observable.test()

        // Then
        verify(shortcutManager, times(2)).updateBadge()
        verify(widgetManager, times(2)).updateUnreadCount()
    }

    @Test
    fun `buildObservable should propagate shortcut manager errors`() {
        // Given
        val exception = RuntimeException("Badge error")
        doThrow(exception).`when`(shortcutManager).updateBadge()

        // When
        val testSubscriber = updateBadge.buildObservable(Unit).test()

        // Then
        testSubscriber.assertError(exception)
        testSubscriber.assertNotComplete()

        verify(widgetManager, never()).updateUnreadCount()
    }

    @Test
    fun `buildObservable should propagate widget manager errors`() {
        // Given
        val exception = RuntimeException("Widget error")
        doThrow(exception).`when`(widgetManager).updateUnreadCount()

        // When
        val testSubscriber = updateBadge.buildObservable(Unit).test()

        // Then
        testSubscriber.assertError(exception)
        testSubscriber.assertNotComplete()

        verify(shortcutManager).updateBadge()
    }

    @Test
    fun `buildObservable should update launcher badge before widget`() {
        // Given
        val inOrder = inOrder(shortcutManager, widgetManager)

        // When
        updateBadge.buildObservable(Unit).test()

        // Then
        inOrder.verify(shortcutManager).updateBadge()
        inOrder.verify(widgetManager).updateUnreadCount()
    }
}
