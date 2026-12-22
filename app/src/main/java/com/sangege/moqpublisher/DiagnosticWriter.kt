package com.sangege.moqpublisher

import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Keeps redaction and file writes off the camera, GPU, codec, audio and main threads.
 * One worker preserves event order. The queue is bounded: a stalled disk drops new
 * events and records how many were lost instead of growing without limit.
 */
internal class DiagnosticWriter(
    private val write: (name: String, message: String, atMs: Long) -> Unit,
    capacity: Int = 512,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val onFailure: (Throwable) -> Unit
) {
    private val dropped = AtomicInteger()
    private val worker = ThreadPoolExecutor(
        1, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue(capacity),
        { task -> Thread(task, "MoqDiagnostics").apply { isDaemon = true } },
        { _, _ -> dropped.incrementAndGet() }
    ).apply { allowCoreThreadTimeOut(true) }

    fun record(name: String, message: String) {
        val atMs = nowMs()
        worker.execute {
            // Storage errors must never interrupt camera, audio or teardown.
            try {
                val lost = dropped.getAndSet(0)
                if (lost > 0) write("diagnostic_events_dropped", "count=$lost", atMs)
                write(name, message, atMs)
            } catch (error: Exception) {
                onFailure(error)
            }
        }
    }

    /** Waits for events recorded before this call. Returns false if storage did not catch up in time. */
    fun flush(timeoutMs: Long = 2_000L): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val reached = CountDownLatch(1)
        // A full queue rejects ordinary events; the marker waits for a slot instead.
        while (!worker.queue.offer(Runnable { reached.countDown() })) {
            if (System.nanoTime() >= deadline) return false
            Thread.sleep(5)
        }
        worker.prestartCoreThread()
        return reached.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
    }
}
