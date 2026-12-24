package app.cablegram.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class LegalTextTest {
    @Test
    fun `the notice splits into paragraphs and list items without losing text`() {
        val notice = "Cablegram\nCopyright\n\nThird-party software:\n\n- One: MIT.\n  More on one.\n- Two: BSD.\n\nThe end.\n"
        assertEquals(
            listOf("Cablegram\nCopyright", "Third-party software:", "- One: MIT.\n  More on one.", "- Two: BSD.", "The end."),
            LegalText.paragraphs(notice),
        )
    }
}
