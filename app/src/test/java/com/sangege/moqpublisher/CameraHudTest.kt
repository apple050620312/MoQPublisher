package com.sangege.moqpublisher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraHudTest {
    @Test
    fun healthyAndIdleStreamsShowNoNotice() {
        assertNull(healthMessage(StreamHealthSnapshot(StreamHealthLevel.IDLE)))
        assertNull(healthMessage(StreamHealthSnapshot(StreamHealthLevel.HEALTHY)))
    }

    @Test
    fun theCauseOfAnInterruptionIsShownBeforeItsSideEffects() {
        assertEquals(R.string.health_reconnecting, healthMessage(StreamHealthSnapshot(StreamHealthLevel.RECOVERING,
            setOf(StreamHealthReason.LOW_FPS, StreamHealthReason.RECONNECTING, StreamHealthReason.PUBLISH_STALLED))))
        assertEquals(R.string.health_encoder_stalled, healthMessage(StreamHealthSnapshot(StreamHealthLevel.CRITICAL,
            setOf(StreamHealthReason.PUBLISH_STALLED, StreamHealthReason.ENCODER_STALLED))))
        assertEquals(R.string.health_critical, healthMessage(StreamHealthSnapshot(StreamHealthLevel.CRITICAL)))
    }

    @Test
    fun onlySectionsWithACurrentValueOmitTheirStaticSummary() {
        val showingCurrentValue = setOf(SettingsSection.CONNECTION, SettingsSection.VIDEO, SettingsSection.CAMERA,
            SettingsSection.AUDIO, SettingsSection.RECORDING, SettingsSection.ABOUT)
        assertEquals(showingCurrentValue, SettingsSection.entries.filter { it.summary == null }.toSet())
    }
}
