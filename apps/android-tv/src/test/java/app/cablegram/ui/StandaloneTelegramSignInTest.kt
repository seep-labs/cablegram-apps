package app.cablegram.ui

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import app.cablegram.telegram.TgException
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class StandaloneTelegramSignInTest {
    private val res: Resources = ApplicationProvider.getApplicationContext<Context>().resources

    @Test
    fun `maps FLOOD_WAIT to minutes`() {
        val (msg, fatal) = mapStandaloneTgError(TgException(420, "FLOOD_WAIT_120"), 3, res)
        assertEquals("Try again in 2 minutes.", msg)
        assertFalse(fatal)
        assertEquals("Try again in 1 minute.", mapStandaloneTgError(TgException(420, "FLOOD_WAIT_30"), 3, res).first)
    }

    @Test
    fun `maps invalid phone and code`() {
        assertEquals("That phone number isn’t valid." to false, mapStandaloneTgError(TgException(400, "PHONE_NUMBER_INVALID"), 3, res))
        assertEquals("Wrong or expired code." to false, mapStandaloneTgError(TgException(400, "PHONE_CODE_EXPIRED"), 3, res))
    }

    @Test
    fun `unknown Telegram errors do not show TDLib wording`() {
        val (msg, fatal) = mapStandaloneTgError(TgException(400, "Call to setAuthenticationPhoneNumber unexpected"), 3, res)
        assertEquals("Telegram sign-in failed. Please try again.", msg)
        assertEquals(false, fatal)
    }

    @Test
    fun `password error counts down 3 tries and becomes fatal on 3rd failure`() {
        val (m1, f1) = mapStandaloneTgError(TgException(400, "PASSWORD_HASH_INVALID"), 3, res)
        assertEquals("Wrong password (2 tries left).", m1)
        assertFalse(f1)

        val (m2, f2) = mapStandaloneTgError(TgException(400, "PASSWORD_HASH_INVALID"), 2, res)
        assertEquals("Wrong password (1 try left).", m2)
        assertFalse(f2)

        val (m3, f3) = mapStandaloneTgError(TgException(400, "PASSWORD_HASH_INVALID"), 1, res)
        assertTrue(m3.contains("Too many wrong passwords"))
        assertTrue(f3)
    }

    @Test
    fun `messages follow the TV's language`() {
        val config = Configuration(res.configuration).apply { setLocale(Locale.GERMAN) }
        val german = ApplicationProvider.getApplicationContext<Context>().createConfigurationContext(config).resources
        assertEquals("Falsches Passwort (noch 2 Versuche).", mapStandaloneTgError(TgException(400, "PASSWORD_HASH_INVALID"), 3, german).first)
        assertEquals("Diese Telefonnummer ist ungültig.", mapStandaloneTgError(TgException(400, "PHONE_NUMBER_INVALID"), 3, german).first)
    }
}
