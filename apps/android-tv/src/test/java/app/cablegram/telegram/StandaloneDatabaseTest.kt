package app.cablegram.telegram

import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** A Telegram sign-in on the pairing screen never opens or replaces the TV's own Telegram session. */
@RunWith(RobolectricTestRunner::class)
class StandaloneDatabaseTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val keys = TelegramDatabaseKey(context)

    @After fun cleanUp() {
        keys.wipeStandalone()
        File(context.filesDir, "telegram").deleteRecursively()
        File(context.cacheDir, "telegram").deleteRecursively()
    }

    private fun write(dir: File, text: String) {
        dir.mkdirs()
        File(dir, "td.binlog").writeText(text)
    }

    @Test fun `sign-in database is separate from the TV session`() {
        assertFalse(keys.standaloneDatabaseDirectory.path.startsWith(keys.databaseDirectory.path))
        assertFalse(keys.databaseDirectory.path.startsWith(keys.standaloneDatabaseDirectory.parentFile!!.path))
    }

    @Test fun `finished sign-in becomes the session of a TV that holds none`() {
        write(keys.standaloneDatabaseDirectory, "new")
        assertTrue(keys.adoptStandalone())
        assertEquals("new", File(keys.databaseDirectory, "td.binlog").readText())
        assertFalse(keys.standaloneDatabaseDirectory.exists())
    }

    @Test fun `another account's session is never replaced`() {
        write(keys.databaseDirectory, "owner")
        write(keys.standaloneDatabaseDirectory, "new")
        assertFalse(keys.adoptStandalone())
        assertEquals("owner", File(keys.databaseDirectory, "td.binlog").readText())
    }

    @Test fun `wiping one leaves the other`() {
        write(keys.databaseDirectory, "owner")
        write(keys.standaloneDatabaseDirectory, "new")
        keys.wipeStandalone()
        assertTrue(keys.hasLocalData())
        write(keys.standaloneDatabaseDirectory, "new")
        keys.wipe()
        assertTrue(File(keys.standaloneDatabaseDirectory, "td.binlog").exists())
    }
}
