package com.sangege.moqpublisher

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MoqAudioPublisherTest {
    @Test
    fun slowLocalEncoderIsAFailureRatherThanACancellation() {
        // Cancellation bypasses media recovery and used to end the whole broadcast.
        val error = runCatching { runBlocking { awaitLocalAudio(10L) { CompletableDeferred<Unit>().await() } } }.exceptionOrNull()
        assertTrue("expected a timeout", error != null)
        assertFalse("a timeout must stay recoverable: $error", error is CancellationException)
    }

    @Test
    fun returnsTheEncodedValueInTime() = runBlocking {
        assertEquals("opus", awaitLocalAudio(1_000L) { "opus" })
    }

    @Test
    fun stoppingTheBroadcastStillCancels() = runBlocking {
        var seen: Throwable? = null
        val job = async {
            try { awaitLocalAudio(60_000L) { CompletableDeferred<Unit>().await() } } catch (error: Throwable) { seen = error; throw error }
        }
        yield()
        job.cancelAndJoin()
        assertTrue(seen is CancellationException)
    }
}
