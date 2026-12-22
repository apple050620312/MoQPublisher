package com.sangege.moqpublisher

import android.util.Size
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size as DrawSize
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Keeps white status text and icons readable over a bright camera picture in either app theme. */
internal val HudScrim = Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.6f), Color.Transparent))
internal val HudRailScrim = Brush.horizontalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.6f)))

/** Always-visible status. Only measured values are shown while live; idle shows what Start would use. */
@Composable
internal fun StreamHudStatus(state: StreamState, codec: String, resolution: Size, fps: Int, modifier: Modifier = Modifier) {
    val live = state as? StreamState.Live
    val duration = live?.let { remember(it.elapsedSeconds) { android.text.format.DateUtils.formatElapsedTime(it.elapsedSeconds) } }
    val summary = if (live != null) listOfNotNull(
        live.sendRateKbps?.let { stringResource(R.string.value_mbps, it / 1000.0) },
        live.publishedFps?.let { stringResource(R.string.value_fps_decimal, it) },
        live.rttMs?.let { stringResource(R.string.value_ms, it) }
    ).joinToString(" · ") else stringResource(R.string.video_summary, codecDisplayName(codec), resolution.width, resolution.height, fps)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        StreamStateBadge(state, duration)
        if (summary.isNotEmpty()) Text(
            summary, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelMedium.copy(shadow = Shadow(Color.Black, Offset(0f, 1f), 4f))
        )
    }
}

/** One stack for every problem, so warnings never cover the controls or each other. */
@Composable
internal fun StageNotices(viewModel: MainViewModel, state: StreamState, configurationError: UiMessage?) {
    val health by viewModel.streamHealth.collectAsState()
    val error = configurationError ?: (state as? StreamState.Error)?.message ?: (state as? StreamState.Live)?.relayFailure
    var dismissed by remember { mutableStateOf<UiMessage?>(null) }
    // Starting again clears the error, so the same failure is shown again if it returns.
    LaunchedEffect(error) { if (error == null) dismissed = null }
    Column(
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (error != null && error != dismissed) StatusNotice(error.text(), error = true, onDismiss = { dismissed = error })
        val message = healthMessage(health)
        when {
            message != null -> StatusNotice(
                stringResource(message),
                error = health.level == StreamHealthLevel.CRITICAL,
                loading = health.level == StreamHealthLevel.RECOVERING || StreamHealthReason.RECONNECTING in health.reasons
            )
            state is StreamState.Live && !state.recordingOnly && !state.canVerifyRemoteMedia() ->
                StatusNotice(stringResource(state.phase.statusResource()), loading = true)
            state is StreamState.Live && !state.recordingOnly && state.phase == RelayConnectionPhase.CONNECTED ->
                StatusNotice(stringResource(R.string.connected_waiting_media), loading = true)
        }
    }
}

/** The most actionable single reason, or null when there is nothing to tell the broadcaster. */
internal fun healthMessage(snapshot: StreamHealthSnapshot): Int? = when {
    snapshot.level == StreamHealthLevel.IDLE || snapshot.level == StreamHealthLevel.HEALTHY -> null
    StreamHealthReason.RECONNECTING in snapshot.reasons -> R.string.health_reconnecting
    StreamHealthReason.GPU_STALLED in snapshot.reasons -> R.string.health_gpu_stalled
    StreamHealthReason.ENCODER_STALLED in snapshot.reasons -> R.string.health_encoder_stalled
    StreamHealthReason.PUBLISH_STALLED in snapshot.reasons -> R.string.health_publish_stalled
    StreamHealthReason.CAMERA_STALLED in snapshot.reasons -> R.string.health_camera_stalled
    StreamHealthReason.AUDIO_STALLED in snapshot.reasons -> R.string.health_audio_stalled
    StreamHealthReason.AUDIO_PUBLISH_STALLED in snapshot.reasons -> R.string.health_audio_publish_stalled
    StreamHealthReason.LOW_FPS in snapshot.reasons -> R.string.health_low_fps
    StreamHealthReason.QUEUE_PRESSURE in snapshot.reasons -> R.string.health_queue_pressure
    StreamHealthReason.THERMAL in snapshot.reasons -> R.string.health_thermal
    StreamHealthReason.LOW_BATTERY in snapshot.reasons -> R.string.health_low_battery
    StreamHealthReason.MEMORY_PRESSURE in snapshot.reasons -> R.string.health_memory_pressure
    StreamHealthReason.CPU_PRESSURE in snapshot.reasons -> R.string.health_cpu_pressure
    snapshot.level == StreamHealthLevel.RECOVERING -> R.string.health_recovering
    snapshot.level == StreamHealthLevel.CRITICAL -> R.string.health_critical
    else -> R.string.health_warning
}

/** One-tap mute whose fill follows the microphone. The level is read while drawing, so it does not recompose. */
@Composable
internal fun MuteButton(viewModel: MainViewModel, modifier: Modifier = Modifier) {
    val muted by viewModel.audioMuted.collectAsState()
    val level = viewModel.audioLevel.collectAsState()
    val colors = MaterialTheme.colorScheme
    FilledTonalIconButton(
        onClick = { viewModel.setAudioMuted(!muted) },
        modifier = modifier.size(48.dp),
        colors = if (muted) IconButtonDefaults.filledTonalIconButtonColors(colors.errorContainer, colors.onErrorContainer)
            else IconButtonDefaults.filledTonalIconButtonColors()
    ) {
        Box(
            Modifier.fillMaxSize().drawWithContent {
                if (!muted) {
                    val height = size.height * (level.value.peakPercent.toFloat() / 100f).coerceIn(0f, 1f)
                    drawRect(
                        (if (level.value.clipping) colors.error else colors.tertiary).copy(alpha = 0.45f),
                        Offset(0f, size.height - height), DrawSize(size.width, height)
                    )
                }
                drawContent()
            },
            contentAlignment = androidx.compose.ui.Alignment.Center
        ) {
            Icon(if (muted) Icons.Default.MicOff else Icons.Default.Mic,
                contentDescription = stringResource(if (muted) R.string.unmute_audio else R.string.mute_audio))
        }
    }
}
