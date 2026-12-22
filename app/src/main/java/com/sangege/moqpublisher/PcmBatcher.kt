package com.sangege.moqpublisher

/**
 * Joins consecutive 16-bit PCM frames before they reach the AAC encoder. One codec round trip per
 * 20 ms frame falls behind steadily as soon as a round trip takes longer than the frame it carries.
 */
internal class PcmBatcher(
    channels: Int, batchMs: Int = 100, private val onBatch: (pcm: ByteArray, size: Int, timestampUs: Long) -> Unit
) {
    private val bytesPerSecond = AudioSettings.SAMPLE_RATE * channels * 2L
    private val buffer = ByteArray((bytesPerSecond * batchMs / 1_000L).toInt())
    private var size = 0
    private var startUs = 0L

    fun add(pcm: ByteArray, timestampUs: Long) {
        // Timestamps inside a batch are implied, so a capture gap must start a new one.
        if (size > 0 && kotlin.math.abs(timestampUs - (startUs + durationUs(size))) > MAX_DRIFT_US) flush()
        var offset = 0
        while (offset < pcm.size) {
            if (size == 0) startUs = timestampUs + durationUs(offset)
            val count = minOf(pcm.size - offset, buffer.size - size)
            pcm.copyInto(buffer, size, offset, offset + count)
            size += count
            offset += count
            if (size == buffer.size) flush()
        }
    }

    /** The callback must consume the shared buffer before it returns. */
    fun flush() {
        if (size == 0) return
        val count = size
        size = 0
        onBatch(buffer, count, startUs)
    }

    fun durationUs(bytes: Int): Long = bytes * 1_000_000L / bytesPerSecond

    private companion object {
        const val MAX_DRIFT_US = 5_000L
    }
}
