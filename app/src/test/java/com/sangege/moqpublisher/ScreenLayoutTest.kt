package com.sangege.moqpublisher

import android.Manifest
import android.content.Context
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
    fun landscapeChineseLargeText() = audit("land-zh-large", AppTheme.LIGHT, AppLanguage.TRADITIONAL_CHINESE, 1.8f)

    private fun audit(name: String, theme: AppTheme, language: AppLanguage, fontScale: Float) {
        val app = RuntimeEnvironment.getApplication()
        RuntimeEnvironment.setFontScale(fontScale)
        app.getSharedPreferences("moq_stream_prefs", Context.MODE_PRIVATE).edit()
            .putString("app_theme", theme.name).putString("app_language", language.name).commit()
        val strings = app.createConfigurationContext(android.content.res.Configuration(app.resources.configuration).apply {
            setLocale(java.util.Locale.forLanguageTag(checkNotNull(language.tag)))
        })
        val problems = mutableListOf<String>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun check(screen: String) {
                compose.waitForIdle()
                problems += inspect("$name/$screen")
                scenario.onActivity { activity ->
                    val view = activity.window.decorView
                    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    view.draw(Canvas(bitmap))
                    val file = File("build/ui-snapshots/$name-$screen.png").apply { parentFile!!.mkdirs() }
                    file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            }
            check("main")
            compose.onAllNodesWithContentDescription(strings.getString(R.string.settings)).onFirst().performClick()
            check("settings")
            for (section in SettingsSection.entries) {
                val title = hasText(strings.getString(section.title))
                compose.onAllNodes(hasScrollAction() and hasAnyDescendant(title)).onFirst().performScrollToNode(title)
                compose.onAllNodes(title).onFirst().performClick()
                check(section.name.lowercase())
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                compose.waitForIdle()
            }
        }
        assertEquals("", problems.distinct().joinToString("\n"))
    }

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
            node.children.forEach(::text)
        }
        compose.onAllNodes(isRoot()).fetchSemanticsNodes().forEach(::visit)
        compose.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().forEach(::text)
        return found
    }
}
