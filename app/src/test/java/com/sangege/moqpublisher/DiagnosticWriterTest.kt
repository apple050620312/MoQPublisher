package com.sangege.moqpublisher

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class DiagnosticWriterTest {
    private val lines = Collections.synchronizedList(mutableListOf<String>())

    @Test
    fun flushMakesEveryEarlierEventVisibleInOrderWithItsOriginalTime() {
        var now = 0L
        val writer = DiagnosticWriter({ name, message, at -> lines += "$at $name $message" }, nowMs = { ++now }) { throw it }
        repeat(200) { writer.record("event", "$it") }
        assertTrue(writer.flush())
        assertEquals((0 until 200).map { "${it + 1} event $it" }, lines.toList())
    }

    @Test
    fun callersNeverWaitForSlowStorageAndLostEventsAreReported() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = DiagnosticWriter({ name, message, _ ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            lines += "$name $message"
        }, capacity = 2) { throw it }
        writer.record("first", "")
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        repeat(5) { writer.record("later", "$it") }
        assertFalse(writer.flush(20))
        release.countDown()
        assertTrue(writer.flush())
        assertEquals(listOf("first ", "diagnostic_events_dropped count=3", "later 0", "later 1"), lines.toList())
    }

    @Test
    fun storageFailuresDoNotStopLaterEvents() {
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        val writer = DiagnosticWriter({ name, _, _ -> if (name == "bad") error("disk full") else lines += name }) { failures += it }
        writer.record("bad", "")
        writer.record("good", "")
        assertTrue(writer.flush())
        assertEquals(1, failures.size)
        assertEquals(listOf("good"), lines.toList())
    }
}
