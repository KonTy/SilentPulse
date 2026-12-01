package com.silentpulse.messenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** The stock widget must be placed even when the user leaves the configure screen without a saved watchlist. */
class StockWidgetPlacementRegressionTest {

    private val projectRoot = generateSequence(File(System.getProperty("user.dir") ?: ".")) {
        it.parentFile
    }.first { File(it, "settings.gradle").exists() }

    private val stocks = File(projectRoot, "presentation/src/main/java/com/silentpulse/messenger/feature/stocks")

    @Test
    fun `configure screen returns OK as soon as it opens for its own widget`() {
        val source = File(stocks, "StockWidgetConfigureActivity.kt").readText()
        val onCreate = source.substringAfter("override fun onCreate(").substringBefore("setContentView(")
        assertTrue("Widget is placed before the form is shown", onCreate.contains("placeWidget()"))
        assertTrue("Placed widget is rendered in its empty state", onCreate.contains("StockWidgetProvider.updateWidget(this, widgetId)"))
        assertEquals("Only an unrelated widget id may cancel", 1, Regex("RESULT_CANCELED").findAll(source).count())
        assertTrue(source.substringAfter("private fun placeWidget()").substringBefore("}").contains("RESULT_OK"))
    }

    @Test
    fun `empty widget says no stocks saved and tapping it reopens the configure screen`() {
        val provider = File(stocks, "StockWidgetProvider.kt").readText()
        listOf("R.id.stock_empty", "R.id.stock_status", "R.id.stock_settings").forEach {
            assertTrue("$it opens configure", provider.contains("views.setOnClickPendingIntent($it, configureIntent)"))
        }
        assertTrue(provider.contains("Intent(context, StockWidgetConfigureActivity::class.java)"))
        assertTrue(provider.contains("StockWidgetStatus.NO_STOCKS -> context.getString(R.string.stock_no_stocks)"))

        val strings = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(projectRoot, "presentation/src/main/res/values/stock_strings.xml")).getElementsByTagName("string")
        val values = (0 until strings.length).map { strings.item(it) }
            .associate { it.attributes.getNamedItem("name").nodeValue to it.textContent }
        assertEquals("No stocks saved", values["stock_no_stocks"])
        assertTrue(values.getValue("stock_empty").startsWith("No stocks saved"))
    }
}
