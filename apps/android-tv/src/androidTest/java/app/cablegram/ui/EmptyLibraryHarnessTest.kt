package app.cablegram.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.cablegram.MainActivity
import app.cablegram.R
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The empty library's "Check again" button keeps its full height in every language, in each section that shows it.
 * Saves a screenshot of each case to the app's files folder.
 */
@RunWith(AndroidJUnit4::class)
class EmptyLibraryHarnessTest {
    @get:Rule val activityRule = ActivityScenarioRule(MainActivity::class.java)
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun checkAgainKeepsItsHeight() {
        var language by mutableStateOf("en")
        var section by mutableStateOf("all")
        activityRule.scenario.onActivity { activity ->
            activity.setContent {
                val config = Configuration(activity.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
                val rtl = language in setOf("ar", "fa")
                CompositionLocalProvider(
                    LocalContext provides activity.createConfigurationContext(config),
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    CablegramTheme {
                        LibraryScreen(
                            videos = emptyList(), isRefreshing = false, onRefresh = {}, onPlay = {},
                            selectedType = section, onTypeSelected = {},
                            profileName = "Test", profileAvatarUrl = null, onSwitchProfile = {},
                        )
                    }
                }
            }
        }
        val minHeight = (40 * instrumentation.targetContext.resources.displayMetrics.density).toInt() - 1
        val squashed = mutableListOf<String>()
        for (tag in listOf("en", "de", "es", "it", "ru", "ar", "fa")) for (type in listOf("all", "watchlist", "mylist")) {
            activityRule.scenario.onActivity { language = tag; section = type }
            val config = Configuration(instrumentation.targetContext.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
            val label = instrumentation.targetContext.createConfigurationContext(config).getString(R.string.ui_check_again_fb7099)
            SystemClock.sleep(500)
            val height = buttonHeight(label)
            screenshot("empty-library-$tag-$type.png")
            if (height < minHeight) squashed += "$tag/$type: $height px"
        }
        assertEquals("Check again is lower than $minHeight px", emptyList<String>(), squashed)
    }

    /** Height on screen of the pressable element labelled [label]; -1 when its label is not visible. */
    private fun buttonHeight(label: String): Int {
        val until = SystemClock.uptimeMillis() + 2_000
        while (SystemClock.uptimeMillis() < until) {
            var node = instrumentation.uiAutomation.rootInActiveWindow?.let { find(it, label) }
            while (node != null && !node.isClickable) node = node.parent
            if (node != null) return Rect().also(node::getBoundsInScreen).height()
            SystemClock.sleep(100)
        }
        return -1
    }

    private fun find(node: AccessibilityNodeInfo, label: String): AccessibilityNodeInfo? {
        if (node.text?.toString() == label) return node
        for (i in 0 until node.childCount) node.getChild(i)?.let { child -> find(child, label)?.let { return it } }
        return null
    }

    private fun screenshot(name: String) {
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        File(instrumentation.targetContext.filesDir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
