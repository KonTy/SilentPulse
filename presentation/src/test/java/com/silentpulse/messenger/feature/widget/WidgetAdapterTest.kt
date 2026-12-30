package com.silentpulse.messenger.feature.widget

import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.silentpulse.messenger.R
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.verify

class WidgetAdapterTest {
    @Test
    fun `a row that disappeared during a refresh shows a placeholder instead of crashing`() {
        mockConstruction(RemoteViews::class.java).use { views ->
            val adapter = WidgetAdapter(mock(Intent::class.java)).apply { context = mock(Context::class.java) }
            assertNotNull(adapter.getViewAt(3))
            verify(views.constructed().single()).setTextViewText(R.id.loadingText, null)
        }
    }
}
