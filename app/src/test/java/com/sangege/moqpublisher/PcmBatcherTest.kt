package com.sangege.moqpublisher

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PcmBatcherTest {
    private val batches = mutableListOf<Pair<ByteArray, Long>>()
    private fun batcher(channels: Int = 1) = PcmBatcher(channels) { pcm, size, at -> batches += pcm.copyOf(size) to at }
    private fun frame(index: Int, channels: Int = 1) = ByteArray(1_920 * channels) { (index * 31 + it).toByte() }

    @Test
    fun oneSecondNeedsTenRoundTripsAndKeepsEveryByteInOrder() {
        for (channels in 1..2) {
            batches.clear()
            val frames = (0 until 50).map { frame(it, channels) }
            batcher(channels).run { frames.forEachIndexed { index, pcm -> add(pcm, index * 20_000L) } }
            assertEquals((0 until 10).map { it * 100_000L }, batches.map { it.second })
            assertArrayEquals(frames.reduce(ByteArray::plus), batches.map { it.first }.reduce(ByteArray::plus))
        }
    }

    @Test
    fun aCaptureGapStartsANewBatchAtItsRealTime() {
        batcher().run {
            add(frame(0), 0L)
            add(frame(1), 20_300L)
            add(frame(2), 500_000L)
            flush()
        }
        assertEquals(listOf(0L to 3_840, 500_000L to 1_920), batches.map { it.second to it.first.size })
    }

    @Test
    fun flushKeepsTheTailOnceAndUnalignedInputKeepsTime() {
        batcher().run {
            add(ByteArray(9_600 + 960), 1_000L)
            flush()
            flush()
        }
        assertEquals(listOf(1_000L to 9_600, 101_000L to 960), batches.map { it.second to it.first.size })
    }
}
