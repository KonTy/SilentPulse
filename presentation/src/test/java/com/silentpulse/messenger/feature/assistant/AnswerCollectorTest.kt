package com.silentpulse.messenger.feature.assistant

import com.silentpulse.messenger.feature.assistant.AnswerCollector.End
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AnswerCollectorTest {
    private var collector = AnswerCollector(marksEnd = true, startedAt = 0)
    private var now = 0L

    private fun show(vararg blocks: String, complete: Boolean = false, stale: Boolean = false, after: Long = 400) =
        collector.add(AnswerSnapshot(stale, complete, blocks.toList()), run { now += after; now })

    @Test
    fun `a paragraph that is still being written is never cut off`() {
        assertEquals(emptyList<String>(), show("A car engine burns fuel inside small").texts)
        assertEquals(emptyList<String>(), show("A car engine burns fuel inside small cylinders.").texts)
        assertEquals(listOf("A car engine burns fuel inside small cylinders."),
            show("A car engine burns fuel inside small cylinders. The gas pushes").texts)
        assertEquals(listOf("The gas pushes pistons."),
            show("A car engine burns fuel inside small cylinders. The gas pushes pistons.", "First, the").texts)
        val last = show("A car engine burns fuel inside small cylinders. The gas pushes pistons.", "First, the intake", complete = true)
        assertEquals(listOf("First, the intake"), last.texts)
        assertEquals(End.COMPLETE, last.end)
    }

    @Test
    fun `a long pause does not end the answer, but a page that never finishes does`() {
        show("One.", "Two")
        assertNull(show("One.", "Two", after = 20_000).end)
        assertNull(show("One.", "Two three", after = 5_000).end)
        val end = show("One.", "Two three", after = 31_000)
        assertEquals(End.PARTIAL, end.end)
        assertEquals(listOf("Two three"), end.texts)
    }

    @Test
    fun `a page without an end mark is finished once it stops changing`() {
        collector = AnswerCollector(marksEnd = false, startedAt = 0)
        assertNull(show("Everything at once").end)
        assertNull(show("Everything at once", after = 1_000).end)
        assertEquals(End.COMPLETE, show("Everything at once", after = 2_000).end)
    }

    @Test
    fun `the previous page and a page without an answer are not read`() {
        assertEquals(emptyList<String>(), show("Old answer.", complete = true, stale = true).texts)
        assertNull(show().end)
        assertEquals(End.NONE, show(after = 91_000).end)
        assertNull(AnswerCollector(true, 0).add(null, 1_000).end)
    }

    @Test
    fun `unfinished formatting waits, and an answer written twice is read once`() {
        assertEquals(emptyList<String>(), show("**The mix. It burns** and").texts)
        val sentence = "Tomorrow in Seattle is overcast with light rain and a high of 10 degrees, winds stay light at"
        assertEquals(1, show("$sentence 5 km.", complete = true).texts.size)
        collector = AnswerCollector(marksEnd = true, startedAt = 0)
        assertEquals(listOf("$sentence 5 km.", "It stays wet."),
            show("$sentence 5 km.", "$sentence 6 km. It stays wet.", complete = true).texts)
    }
}
