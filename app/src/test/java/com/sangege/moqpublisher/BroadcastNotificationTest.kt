package com.sangege.moqpublisher

import org.junit.Assert.assertEquals
import org.junit.Test

class BroadcastNotificationTest {
    private val live = StreamState.Live(phase = RelayConnectionPhase.PUBLISHING)

    private fun warning(vararg reasons: StreamHealthReason) = StreamHealthSnapshot(StreamHealthLevel.WARNING, reasons.toSet())

    @Test
    fun statisticsUpdatesKeepTheSameTextSoTheNotificationIsNotReposted() {
        val health = warning(StreamHealthReason.LOW_FPS)
        val texts = (1L..5L).map { broadcastNotificationText(live.copy(elapsedSeconds = it, rttMs = it), health, false) }
        assertEquals(setOf(R.string.health_warning), texts.toSet())
    }

    @Test
    fun namedDeviceIssuesReplaceTheGenericWarningButNotACriticalFailure() {
        assertEquals(R.string.health_thermal, broadcastNotificationText(live, warning(StreamHealthReason.THERMAL), false))
        assertEquals(R.string.health_low_battery, broadcastNotificationText(live, warning(StreamHealthReason.LOW_BATTERY), true))
        val critical = StreamHealthSnapshot(StreamHealthLevel.CRITICAL,
            setOf(StreamHealthReason.ENCODER_STALLED, StreamHealthReason.THERMAL))
        assertEquals(R.string.health_critical, broadcastNotificationText(live, critical, false))
    }

    @Test
    fun reconnectingStatusTakesPriorityAndHealthyStreamsShowMuteOrPhase() {
        val healthy = StreamHealthSnapshot(StreamHealthLevel.HEALTHY)
        val reconnecting = live.copy(phase = RelayConnectionPhase.RECONNECTING)
        assertEquals(R.string.status_reconnecting, broadcastNotificationText(reconnecting, warning(StreamHealthReason.THERMAL), true))
        assertEquals(R.string.broadcast_notification_muted, broadcastNotificationText(live, healthy, true))
        assertEquals(R.string.status_publishing, broadcastNotificationText(live, healthy, false))
        assertEquals(R.string.connecting_relay, broadcastNotificationText(StreamState.Connecting, healthy, false))
    }
}
