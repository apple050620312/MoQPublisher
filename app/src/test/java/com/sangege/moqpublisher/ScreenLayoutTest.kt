package com.sangege.moqpublisher

import android.Manifest
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.os.Process
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBuild
import org.robolectric.util.ReflectionHelpers
import java.io.File

class OfflineMoqApplication : MoqApplication() {
    override fun onCreate() {
        // Robolectric reports no 32-bit or 64-bit ABI that the MoQ core ships for.
        ShadowBuild.setSupportedAbis(arrayOf(if (Process.is64Bit()) "arm64-v8a" else "armeabi-v7a"))
        // Both managers skip a check while one is running, so no test reaches the network.
        for (manager in listOf(core, appUpdates)) ReflectionHelpers.setField(manager, "job", Job())
        ReflectionHelpers.getField<MutableStateFlow<CoreState>>(core, "mutableState").update {
            it.copy(phase = CorePhase.READY, activeVersion = "0.0.0")
        }
        shadowOf(this).grantPermissions(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        super.onCreate()
    }
}

/** Renders the real screens on the JVM and checks what a screen reader or a large font would run into. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = OfflineMoqApplication::class)
class ScreenLayoutTest {
    @get:Rule val compose = createEmptyComposeRule()

    /** The JVM has no EGL driver, so the preview stays blank and only the UI is drawn. */
    @Before fun prepareProcess() {
        // AndroidX keeps the first test's Application in a static factory.
        ReflectionHelpers.setStaticField(ViewModelProvider.AndroidViewModelFactory::class.java, "_instance", null)
        EGL14.EGL_NO_DISPLAY = Shadow.newInstanceOf(EGLDisplay::class.java)
        EGL14.EGL_NO_CONTEXT = Shadow.newInstanceOf(EGLContext::class.java)
        EGL14.EGL_NO_SURFACE = Shadow.newInstanceOf(EGLSurface::class.java)
    }

    @Test @Config(qualifiers = "w360dp-h800dp-xhdpi")
    fun darkChinese() = audit("dark-zh", AppTheme.DARK, AppLanguage.TRADITIONAL_CHINESE, 1f)

    @Test @Config(qualifiers = "w360dp-h800dp-xhdpi")
    fun lightEnglish() = audit("light-en", AppTheme.LIGHT, AppLanguage.ENGLISH, 1f)

    @Test @Config(qualifiers = "w360dp-h800dp-xhdpi")
    fun lightEnglishLargeText() = audit("light-en-large", AppTheme.LIGHT, AppLanguage.ENGLISH, 1.8f)

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun landscapeDarkChinese() = audit("land-zh", AppTheme.DARK, AppLanguage.TRADITIONAL_CHINESE, 1f)

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun smallLandscapeEnglish() = audit("land-en-small", AppTheme.LIGHT, AppLanguage.ENGLISH, 1f)

    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun landscapeChineseLargeText() = audit("land-zh-large", AppTheme.LIGHT, AppLanguage.TRADITIONAL_CHINESE, 1.8f)

    /** Fixed positions let a broadcaster press Stop without looking, and chat must leave every control reachable. */
    @Test @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun landscapeControlsStayInPlace() = checkLandscapeControls("land-controls")

    @Test @Config(qualifiers = "w640dp-h320dp-land-xhdpi")
    fun smallLandscapeControlsStayInPlace() = checkLandscapeControls("land-controls-small")

    private fun checkLandscapeControls(name: String) {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("moq_stream_prefs", Context.MODE_PRIVATE).edit()
            .putString("app_language", AppLanguage.ENGLISH.name).putBoolean("chat_twitch_enabled", true).commit()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun bounds(label: Int) =
                compose.onAllNodesWithContentDescription(app.getString(label)).onFirst().fetchSemanticsNode().boundsInRoot
            fun checkOverlap(screen: String) {
                val controls = mutableListOf<SemanticsNode>()
                // A slider thumb may reach a few dp past its track.
                val touchMargin = 4 * app.resources.displayMetrics.density
                fun visit(node: SemanticsNode) {
                    if (node.config.getOrNull(SemanticsActions.OnClick) != null || node.config.getOrNull(SemanticsActions.SetProgress) != null) {
                        controls += node
                    }
                    node.children.forEach(::visit)
                }
                visit(compose.onAllNodes(isRoot()).onFirst().fetchSemanticsNode())
                for ((index, first) in controls.withIndex()) for (second in controls.drop(index + 1)) {
                    assertFalse("$name/$screen: ${first.config} overlaps ${second.config}", first.boundsInRoot.deflate(touchMargin).overlaps(second.boundsInRoot.deflate(touchMargin)))
                }
            }
            compose.waitForIdle()
            setCamera(scenario, CameraControlState(attached = true, hasFlashUnit = true, zoomRatio = 1.5f, maxZoomRatio = 8f))
            compose.waitForIdle()
            val start = bounds(R.string.start_broadcast)
            val settings = bounds(R.string.settings)
            snapshot(scenario, "$name-idle")
            checkOverlap("idle")
            showBroadcast(live, StreamHealthSnapshot(StreamHealthLevel.HEALTHY), AudioCaptureStatus(AudioChannel.MONO, AudioChannel.MONO, 100))
            compose.waitForIdle()
            assertEquals(start, bounds(R.string.stop_broadcast))
            snapshot(scenario, "$name-live")
            checkOverlap("live")
            compose.onAllNodesWithContentDescription(app.getString(R.string.show_details)).onFirst().performClick()
            compose.waitForIdle()
            assertEquals(start, bounds(R.string.stop_broadcast))
            assertEquals(settings, bounds(R.string.settings))
            snapshot(scenario, "$name-details")
        }
    }

    private fun setCamera(scenario: ActivityScenario<MainActivity>, state: CameraControlState) = scenario.onActivity {
        val controls = ViewModelProvider(it)[MainViewModel::class.java].cameraControls
        ReflectionHelpers.getField<MutableStateFlow<CameraControlState>>(controls, "_state").value = state
    }

    private fun snapshot(scenario: ActivityScenario<MainActivity>, name: String) = scenario.onActivity { activity ->
        val view = activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        val file = File("build/ui-snapshots/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun audit(name: String, theme: AppTheme, language: AppLanguage, fontScale: Float) {
        val app = RuntimeEnvironment.getApplication()
        RuntimeEnvironment.setFontScale(fontScale)
        app.getSharedPreferences("moq_stream_prefs", Context.MODE_PRIVATE).edit()
            .putString("app_theme", theme.name).putString("app_language", language.name).commit()
        val strings = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
            setLocale(java.util.Locale.forLanguageTag(checkNotNull(language.tag)))
        })
        val problems = mutableListOf<String>()
        val landscape = app.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun check(screen: String) {
                compose.waitForIdle()
                problems += inspect("$name/$screen")
                snapshot(scenario, "$name-$screen")
            }
            check("main")
            val details = strings.getString(R.string.show_details)
            compose.onAllNodesWithContentDescription(details).onFirst().performClick()
            for ((screen, state, health) in broadcastStates) {
                showBroadcast(state, health)
                check(screen)
            }
            showBroadcast(StreamState.Idle, StreamHealthSnapshot())
            compose.onAllNodesWithContentDescription(strings.getString(R.string.hide_details)).onFirst().performClick()
            compose.onAllNodesWithContentDescription(strings.getString(R.string.settings)).onFirst().performClick()
            check("settings")
            for (section in SettingsSection.entries) {
                val title = hasText(strings.getString(section.title))
                compose.onAllNodes(hasScrollAction() and hasAnyDescendant(title)).onFirst().performScrollToNode(title)
                compose.onAllNodes(title).onFirst().performClick()
                check(section.name.lowercase())
                // Landscape keeps the list on screen beside the page.
                if (!landscape) scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                compose.waitForIdle()
            }
        }
        assertEquals("", problems.distinct().joinToString("\n"))
    }

    private fun showBroadcast(state: StreamState, health: StreamHealthSnapshot, audio: AudioCaptureStatus? = null) {
        val streamer = (RuntimeEnvironment.getApplication() as MoqApplication).session.streamer
        ReflectionHelpers.getField<MutableStateFlow<StreamState>>(streamer, "_streamState").value = state
        ReflectionHelpers.getField<MutableStateFlow<StreamHealthSnapshot>>(streamer, "_healthState").value = health
        ReflectionHelpers.getField<MutableStateFlow<AudioCaptureStatus?>>(streamer, "_audioCaptureStatus").value = audio
    }

    /** Long realistic values, because a short sample hides layout problems. */
    private val live = StreamState.Live(
        rttMs = 1_284, sendRateKbps = 12_345, bytesSentMb = 10_240.5, publishedFps = 59.9, videoBitrateBps = 8_000_000,
        encoderName = "c2.qti.avc.encoder.low_latency", videoQueueDepth = 16, videoQueueAgeMs = 1_250, packetsLost = 98_765u,
        phase = RelayConnectionPhase.PUBLISHING, reconnectCount = 12, endpointDraft = 18, encodedWidth = 1920,
        encodedHeight = 1080, targetFps = 60, elapsedSeconds = 14_523
    )
    private val broadcastStates = listOf(
        Triple("live", live, StreamHealthSnapshot(StreamHealthLevel.HEALTHY)),
        Triple("live-warning", live, StreamHealthSnapshot(StreamHealthLevel.WARNING, setOf(StreamHealthReason.THERMAL))),
        Triple("live-reconnecting", live.copy(phase = RelayConnectionPhase.RECONNECTING, rttMs = null, sendRateKbps = null, publishedFps = null),
            StreamHealthSnapshot(StreamHealthLevel.RECOVERING, setOf(StreamHealthReason.RECONNECTING))),
        Triple("recording-relay-failed", StreamState.Live(recordingOnly = true, elapsedSeconds = 14_523,
            relayFailure = UiMessage(R.string.error_relay_timeout)), StreamHealthSnapshot()),
        Triple("failed", StreamState.Error(UiMessage(R.string.error_relay_auth)), StreamHealthSnapshot())
    )

    private fun inspect(screen: String): List<String> {
        val density = RuntimeEnvironment.getApplication().resources.displayMetrics.density
        val found = mutableListOf<String>()
        fun visit(node: SemanticsNode) {
            val config = node.config
            val label = config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
                ?: config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
                ?: config.getOrNull(SemanticsProperties.EditableText)?.text
            if (config.getOrNull(SemanticsActions.OnClick) != null) {
                if (label.isNullOrBlank()) found += "$screen: control without a label at ${node.boundsInRoot}"
                val touch = node.touchBoundsInRoot
                val scrolledAway = node.boundsInRoot.height < node.size.height
                if (!scrolledAway && node.size.height / density < 47 && touch.height / density < 47) {
                    found += "$screen: '$label' is only ${(touch.height / density).toInt()} dp high"
                }
            }
            node.children.forEach(::visit)
        }
        fun text(node: SemanticsNode) {
            val results = mutableListOf<TextLayoutResult>()
            node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
            results.filter { result ->
                // hasVisualOverflow also reports rounding, so look for text the user really cannot read.
                (0 until result.lineCount).any(result::isLineEllipsized) || result.didOverflowHeight ||
                    result.multiParagraph.height > node.size.height + 2 * density
            }.forEach { found += "$screen: '${it.layoutInput.text}' is cut off" }
            // A number or unit split across lines, such as "4:02:0" and "3", reads as a different value.
            results.filter { result ->
                val value = result.layoutInput.text.text
                value.length <= 12 && value.any(Char::isDigit) && (1 until result.lineCount).any { line ->
                    val start = result.getLineStart(line)
                    value[start].code < 128 && !value[start].isWhitespace() && !value[start - 1].isWhitespace()
                }
            }.forEach { found += "$screen: '${it.layoutInput.text}' is split across lines" }
            node.children.forEach(::text)
        }
        compose.onAllNodes(isRoot()).fetchSemanticsNodes().forEach(::visit)
        compose.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().forEach(::text)
        return found
    }
}
