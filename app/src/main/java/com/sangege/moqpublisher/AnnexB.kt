package com.sangege.moqpublisher

/** Normalizes MediaCodec output and repeats codec headers at every independently decodable group. */
internal class AnnexB(private val hevc: Boolean) {
    private val headerTypes = if (hevc) HEVC_HEADERS else AVC_HEADERS
    private val headers = arrayOfNulls<ByteArray>(headerTypes.size)
    private var configuration: ByteArray? = null
    private val nals = NalIndex()

    data class AccessUnit(val data: ByteArray, val keyframe: Boolean)

    fun configure(data: ByteArray) {
        nals.parse(data)
        rememberHeaders(data)
    }

    /** Takes ownership of [data]: an already normalized delta frame is returned without copying it. */
    fun accessUnit(data: ByteArray): AccessUnit? {
        nals.parse(data)
        rememberHeaders(data)
        var picture = false
        var keyframe = false
        for (index in 0 until nals.count) {
            val type = nalType(data[nals.start(index)], hevc)
            if (if (hevc) type in 0..31 else type in 1..5) picture = true
            if (if (hevc) type in 16..23 else type == 5) keyframe = true
        }
        if (!picture) return null
        if (!keyframe) return AccessUnit(if (nals.normalized) data else nals.join(data), false)

        check(headers.all { it != null }) { "Encoder keyframe is missing codec parameter sets" }
        // Some codecs repeat only part of the configuration. Always send
        // VPS/SPS/PPS in decoding order, after a leading access unit delimiter.
        val delimiter = if (hevc) 35 else 9
        var leading = 0
        while (leading < nals.count && nalType(data[nals.start(leading)], hevc) == delimiter) leading++
        val parameterSets = configuration()
        var size = parameterSets.size
        for (index in 0 until nals.count) if (index < leading || !isHeader(data, index)) size += START_CODE.size + nals.size(index)
        val out = ByteArray(size)
        var offset = 0
        for (index in 0 until leading) offset = nals.copy(data, index, out, offset)
        parameterSets.copyInto(out, offset)
        offset += parameterSets.size
        for (index in leading until nals.count) if (!isHeader(data, index)) offset = nals.copy(data, index, out, offset)
        return AccessUnit(out, true)
    }

    /** Shared until a parameter set changes. Callers must not modify the returned array. */
    fun configuration(): ByteArray = configuration ?: join(headers.filterNotNull()).also { configuration = it }

    private fun isHeader(data: ByteArray, index: Int) = nalType(data[nals.start(index)], hevc) in headerTypes

    private fun rememberHeaders(data: ByteArray) {
        for (index in 0 until nals.count) {
            val slot = headerTypes.indexOf(nalType(data[nals.start(index)], hevc))
            if (slot < 0) continue
            val nal = data.copyOfRange(nals.start(index), nals.start(index) + nals.size(index))
            if (nal.contentEquals(headers[slot])) continue
            headers[slot] = nal
            configuration = null
        }
    }

    /** Reusable NAL boundaries, so parsing a frame does not copy its payload. */
    private class NalIndex {
        private var bounds = IntArray(32)
        var count = 0
            private set
        /** True when the input already uses a four-byte start code before every NAL and nothing else. */
        var normalized = false
            private set

        fun start(index: Int) = bounds[index * 2]
        fun size(index: Int) = bounds[index * 2 + 1] - bounds[index * 2]

        // Android emits Annex B for AVC/HEVC. Also accept 4-byte NAL lengths from
        // vendor codecs, converting them before MoQ's avc3/hev1 importer sees them.
        fun parse(data: ByteArray) {
            count = 0
            normalized = false
            if (data.isEmpty()) return
            val first = findStartCode(data, 0)
            if (first == 0 || first == 1 && data[0] == ZERO) parseStartCodes(data, first) else parseLengths(data)
        }

        private fun parseStartCodes(data: ByteArray, first: Int) {
            normalized = first == 1
            var start = first + 3
            while (true) {
                val code = findStartCode(data, start)
                if (code < 0) break
                // A zero directly before 00 00 01 belongs to a four-byte start code.
                val long = code > start && data[code - 1] == ZERO
                val end = if (long) code - 1 else code
                if (!long || end == start) normalized = false
                if (end > start) add(start, end)
                start = code + 3
            }
            if (start < data.size) add(start, data.size) else normalized = false
        }

        private fun parseLengths(data: ByteArray) {
            var offset = 0
            while (offset < data.size) {
                require(data.size - offset >= 4) { "Invalid encoder NAL length" }
                var size = 0L
                repeat(4) { size = (size shl 8) or (data[offset++].toLong() and 0xff) }
                require(size in 1..(data.size - offset).toLong()) { "Invalid encoder NAL size" }
                add(offset, offset + size.toInt())
                offset += size.toInt()
            }
        }

        private fun add(start: Int, end: Int) {
            if (count * 2 == bounds.size) bounds = bounds.copyOf(bounds.size * 2)
            bounds[count * 2] = start
            bounds[count * 2 + 1] = end
            count++
        }

        fun copy(data: ByteArray, index: Int, out: ByteArray, offset: Int): Int {
            START_CODE.copyInto(out, offset)
            data.copyInto(out, offset + START_CODE.size, start(index), start(index) + size(index))
            return offset + START_CODE.size + size(index)
        }

        fun join(data: ByteArray): ByteArray {
            var size = 0
            for (index in 0 until count) size += START_CODE.size + size(index)
            val out = ByteArray(size)
            var offset = 0
            for (index in 0 until count) offset = copy(data, index, out, offset)
            return out
        }
    }

    companion object {
        private const val ZERO: Byte = 0
        private val START_CODE = byteArrayOf(0, 0, 0, 1)
        private val AVC_HEADERS = intArrayOf(7, 8)
        private val HEVC_HEADERS = intArrayOf(32, 33, 34)

        /** MediaMuxer expects start-coded SPS/PPS separately for AVC and one VPS/SPS/PPS block for HEVC. */
        fun mp4CodecSpecificData(headers: ByteArray, hevc: Boolean): List<ByteArray> {
            val nals = NalIndex().apply { parse(headers) }
            val parameterSets = (if (hevc) HEVC_HEADERS else AVC_HEADERS).map { required ->
                val index = (0 until nals.count).firstOrNull { nalType(headers[nals.start(it)], hevc) == required }
                    ?: error("Missing codec parameter set $required")
                headers.copyOfRange(nals.start(index), nals.start(index) + nals.size(index))
            }
            return if (hevc) listOf(join(parameterSets)) else parameterSets.map { join(listOf(it)) }
        }

        private fun nalType(header: Byte, hevc: Boolean): Int =
            if (hevc) (header.toInt() ushr 1) and 0x3f else header.toInt() and 0x1f

        /** Index of the next 00 00 01, or -1. Most payload bytes are above 1, so three can be skipped at once. */
        private fun findStartCode(data: ByteArray, from: Int): Int {
            var at = from
            while (at + 2 < data.size) {
                val third = data[at + 2].toInt()
                when {
                    third and 0xfe != 0 -> at += 3
                    third == 1 && data[at] == ZERO && data[at + 1] == ZERO -> return at
                    else -> at++
                }
            }
            return -1
        }

        private fun join(nals: List<ByteArray>): ByteArray {
            val out = ByteArray(nals.sumOf { it.size + START_CODE.size })
            var offset = 0
            for (nal in nals) {
                START_CODE.copyInto(out, offset)
                nal.copyInto(out, offset + START_CODE.size)
                offset += START_CODE.size + nal.size
            }
            return out
        }
    }
}
