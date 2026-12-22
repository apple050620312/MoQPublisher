package com.sangege.moqpublisher

import android.Manifest
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Size
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.moq.VideoCodec
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs camera, GPU, codec, packetizer and muxer together without a relay, then decodes the file. */
@RunWith(AndroidJUnit4::class)
class LocalRecordingDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as MoqApplication

    @Test
    fun recordOnlyProducesDecodableH264WithAudio() = recordAndDecode(VideoCodec.H264, overlay = false)

    @Test
    fun recordOnlyWithOverlayProducesDecodableH264() = recordAndDecode(VideoCodec.H264, overlay = true)

    private fun recordAndDecode(codec: VideoCodec, overlay: Boolean) = runBlocking {
        for (permission in listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, permission)
        }
        val session = withContext(Dispatchers.Main) { app.session }
        val previousOverlay = session.overlay.settings.value
        ActivityScenario.launch(MainActivity::class.java).use {
            try {
                withContext(Dispatchers.Main) {
                    session.overlay.save(OverlaySettings(visible = overlay, text = "MoQ", clock = true))
                    session.configureCamera(false, VideoMode(Size(1280, 720), 30, CameraVideoSettings(direction = VideoDirection.LANDSCAPE)))
                    session.requestStart(BroadcastConfiguration(
                        relayUrl = "", streamPath = "", tlsVerify = true, enableAudio = true,
                        audioChannel = AudioChannel.MONO, audioQuality = AudioQuality.STANDARD,
                        audioGainPercent = AudioSettings.DEFAULT_GAIN, codec = codec, framerate = 30,
                        videoBitrate = VideoBitrateConfiguration(1_500_000L, 3_000_000L, 4_000_000L, false),
                        recording = RecordingPreferences(RecordingMode.RECORD_ONLY, 5)
                    ))
                }
                withTimeout(30_000L) {
                    session.streamer.recordingState.first { it.active || it.error != null }
                }
                assertNull(session.streamer.recordingState.value.error)
                val seconds = InstrumentationRegistry.getArguments().getString("moqRecordSeconds")?.toLong() ?: 5L
                delay(seconds * 1_000L)
                assertNull(session.streamer.recordingState.value.error)
            } finally {
                withContext(Dispatchers.Main) { session.stop(); session.overlay.save(previousOverlay) }
                withTimeout(15_000L) { session.streamer.streamState.first { !it.isActive() } }
            }
        }
        val recording = withTimeout(5_000L) { session.streamer.recordingState.first { !it.active } }
        assertNull(recording.error)
        val file = File(checkNotNull(recording.lastFile))
        try {
            val frames = decodeVideo(file)
            assertTrue("Only $frames frames decoded", frames >= 30)
        } finally {
            file.delete()
        }
    }

    private fun decodeVideo(file: File): Int {
        val extractor = MediaExtractor()
        extractor.setDataSource(file.absolutePath)
        val formats = (0 until extractor.trackCount).map(extractor::getTrackFormat)
        val video = formats.indexOfFirst { it.getString(MediaFormat.KEY_MIME)!!.startsWith("video/") }
        assertNotNull("No audio track", formats.firstOrNull { it.getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") })
        assertEquals(1280 to 720, formats[video].getInteger(MediaFormat.KEY_WIDTH) to formats[video].getInteger(MediaFormat.KEY_HEIGHT))
        extractor.selectTrack(video)
        val decoder = MediaCodec.createDecoderByType(formats[video].getString(MediaFormat.KEY_MIME)!!)
        val info = MediaCodec.BufferInfo()
        var decoded = 0
        var inputDone = false
        var brightest = 0
        try {
            decoder.configure(formats[video], null, null, 0)
            decoder.start()
            val deadline = System.nanoTime() + 30_000_000_000L
            while (System.nanoTime() < deadline) {
                if (!inputDone) {
                    val input = decoder.dequeueInputBuffer(10_000)
                    if (input >= 0) {
                        val size = extractor.readSampleData(checkNotNull(decoder.getInputBuffer(input)), 0)
                        inputDone = size < 0
                        decoder.queueInputBuffer(input, 0, size.coerceAtLeast(0), extractor.sampleTime.coerceAtLeast(0),
                            if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        extractor.advance()
                    }
                }
                val output = decoder.dequeueOutputBuffer(info, 10_000)
                if (output < 0) continue
                if (info.size > 0) {
                    decoded++
                    val luma = checkNotNull(decoder.getOutputBuffer(output))
                    for (at in info.offset until info.offset + 1280 * 720 step 997) brightest = maxOf(brightest, luma.get(at).toInt() and 255)
                }
                decoder.releaseOutputBuffer(output, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        } finally {
            decoder.release()
            extractor.release()
        }
        assertTrue("Decoded picture is black", brightest > 40)
        return decoded
    }
}
