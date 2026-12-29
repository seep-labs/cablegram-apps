package app.cablegram.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import app.cablegram.data.ServerProbe
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
class OwnServerFormTest {
    @get:Rule val compose = createComposeRule()
    private val checked = mutableListOf<String>()

    private fun showForm() = compose.setContent {
        OwnServerForm(check = { checked += it; ServerProbe.Unreachable }, onUse = {}, onCancel = {})
    }

    @Test
    fun `the first press of Connect checks the address that was typed`() {
        showForm()
        compose.onNode(hasSetTextAction()).performTextReplacement("http://192.168.1.20:3000")
        compose.onNodeWithText("Connect").requestFocus().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitForIdle()
        assertEquals(listOf("http://192.168.1.20:3000"), checked)
    }

    @Test
    fun `Go on the keyboard checks the address that was typed`() {
        showForm()
        compose.onNode(hasSetTextAction()).performTextReplacement("http://192.168.1.20:3000")
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.waitForIdle()
        assertEquals(listOf("http://192.168.1.20:3000"), checked)
    }
}
