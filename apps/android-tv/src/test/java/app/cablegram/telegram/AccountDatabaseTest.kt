package app.cablegram.telegram

import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** Issue #219: a TV keeps one Telegram session per Cablegram account, each in its own folder. */
@RunWith(RobolectricTestRunner::class)
class AccountDatabaseTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val single = TelegramDatabaseKey(context)
    private val a = TelegramDatabaseKey(context, "account-a")
    private val b = TelegramDatabaseKey(context, "account-b")

    @After fun cleanUp() {
        single.wipeStandalone()
        File(context.filesDir, "telegram").deleteRecursively()
        File(context.cacheDir, "telegram").deleteRecursively()
        File(context.noBackupFilesDir, "telegram").deleteRecursively()
    }

    private fun write(dir: File, text: String, bytes: Int = 0) {
        dir.mkdirs()
        File(dir, "td.binlog").writeText(text + "x".repeat(bytes))
    }

    @Test fun `each account has its own folders, none inside another`() {
        val dirs = listOf(single.databaseDirectory, a.databaseDirectory, b.databaseDirectory)
        assertEquals(3, dirs.map { it.path }.toSet().size)
        assertFalse(a.databaseDirectory.path.startsWith(single.databaseDirectory.path))
        assertFalse(b.databaseDirectory.path.startsWith(a.databaseDirectory.parentFile!!.path + "/"))
        assertNotEquals(a.filesDirectory, b.filesDirectory)
    }

    @Test fun `an account id never becomes part of a path`() {
        val odd = TelegramDatabaseKey(context, "../../etc")
        assertFalse(odd.databaseDirectory.path.contains(".."))
        assertEquals(TelegramDatabaseKey.slotName("x"), TelegramDatabaseKey.slotName("x"))
    }

    @Test fun `wiping one account leaves the other signed in`() {
        write(a.databaseDirectory, "a")
        write(b.databaseDirectory, "b")
        a.wipe()
        assertFalse(a.hasLocalData())
        assertTrue(b.hasLocalData())
    }

    @Test fun `wiping without an account removes every account's session`() {
        write(a.databaseDirectory, "a")
        write(b.databaseDirectory, "b")
        single.wipe()
        assertFalse(a.hasLocalData())
        assertFalse(b.hasLocalData())
    }

    @Test fun `the single session moves to its owner, and never over another`() {
        write(single.databaseDirectory, "old")
        write(single.filesDirectory, "piece")
        assertTrue(single.moveTo(a))
        assertEquals("old", File(a.databaseDirectory, "td.binlog").readText())
        assertTrue(File(a.filesDirectory, "td.binlog").exists())
        assertFalse(single.hasLocalData())

        write(b.databaseDirectory, "b")
        assertFalse(a.moveTo(b))
        assertEquals("b", File(b.databaseDirectory, "td.binlog").readText())
        assertTrue(a.hasLocalData())
    }

    @Test fun `a pairing-screen sign-in becomes one account's session only`() {
        write(a.databaseDirectory, "a")
        write(single.standaloneDatabaseDirectory, "new")
        assertTrue(b.adoptStandalone())
        assertEquals("new", File(b.databaseDirectory, "td.binlog").readText())
        assertEquals("a", File(a.databaseDirectory, "td.binlog").readText())
    }

    @Test fun `stored lists every account session`() {
        write(a.databaseDirectory, "a")
        write(b.databaseDirectory, "b")
        assertEquals(2, TelegramDatabaseKey.stored(context).count { it.hasLocalData() })
    }

    @Test fun `an account's film is outside the cache folder, which Android empties, and goes with the session`() {
        assertFalse(a.filesDirectory.path.startsWith(context.cacheDir.path))
        write(a.databaseDirectory, "a")
        write(a.filesDirectory, "", 600)
        a.wipe()
        assertFalse(a.filesDirectory.exists())
        write(a.filesDirectory, "", 600)
        single.wipe()
        assertFalse(a.filesDirectory.exists())
    }

    @Test fun `a film left by a crash is deleted, pictures and sessions stay`() {
        write(a.databaseDirectory, "a")
        write(File(a.filesDirectory, "temp"), "", 600)
        write(File(b.filesDirectory, "videos"), "", 300)
        write(File(a.filesDirectory, "photos"), "", 50)
        write(File(context.cacheDir, "telegram/accounts/old/files/temp"), "", 100) // from before the move
        assertEquals(1_000L, TelegramDatabaseKey.clearLeftovers(context))
        assertEquals(50L, a.filesSize())
        assertEquals(0L, b.filesSize())
        assertTrue(a.hasLocalData())
        assertEquals(0L, TelegramDatabaseKey.clearLeftovers(context))
    }

    @Test fun `trimming deletes other accounts' files first and keeps the sessions`() {
        write(a.databaseDirectory, "a")
        write(b.databaseDirectory, "b")
        write(a.filesDirectory, "", 600)
        write(b.filesDirectory, "", 600)
        val deleted = TelegramDatabaseKey.trimFiles(context, "account-a", 1_000)
        assertEquals(600L, deleted)
        assertEquals(600L, a.filesSize())
        assertEquals(0L, b.filesSize())
        assertTrue(b.hasLocalData())
        assertEquals(0L, TelegramDatabaseKey.trimFiles(context, "account-a", 1_000))
    }
}
