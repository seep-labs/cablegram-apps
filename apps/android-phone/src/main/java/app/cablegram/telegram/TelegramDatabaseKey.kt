package app.cablegram.telegram

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// Shared by apps/android-phone and apps/android-tv (spec 004). Keep both copies identical.

/**
 * The key TDLib encrypts its database (and so the Telegram auth key) with (FR-004): 32 random bytes,
 * stored wrapped by an Android Keystore AES-GCM key that cannot leave the device.
 *
 * Extra depth only (spec 004 US8): an app that can run as Cablegram can use the session anyway.
 * If the Keystore key is lost, the wrapped key cannot be read; [databaseKey] then wipes the Telegram
 * directories and starts fresh, and the user links Telegram again.
 *
 * A TV keeps one session per Cablegram account on it ([account], issue #219): each in its own folder under
 * `telegram/accounts/`, with its own key. Without an account (the phone, and a TV's session from before #219) the
 * session is `telegram/db`, and [wipe] there deletes every account's too.
 *
 * A TV account's downloaded pieces are outside the cache folder: Android empties that when a TV is short of space, also
 * while the film in it plays, which froze the picture. So Cablegram cleans up itself: after playback, by [trimFiles],
 * and by [clearLeftovers] for a film left by a crash.
 */
class TelegramDatabaseKey private constructor(
    private val context: Context,
    private val slot: String?,
    @Suppress("UNUSED_PARAMETER") hashed: Boolean,
) {
    constructor(context: Context, account: String? = null) : this(context, account?.let(::slotName), true)

    private val prefs = context.getSharedPreferences("cablegram_telegram", Context.MODE_PRIVATE)
    private val root: String = if (slot == null) "telegram" else "telegram/$ACCOUNTS/$slot"
    private val prefKey: String = if (slot == null) PREF_KEY else "$PREF_KEY.$slot"

    val databaseDirectory: File get() = File(context.filesDir, "$root/db")
    val filesDirectory: File get() = File(filesBase, "$root/files")
    private val filesBase: File get() = if (slot == null) context.cacheDir else context.noBackupFilesDir

    fun databaseKey(): ByteArray {
        prefs.getString(prefKey, null)?.let { wrapped ->
            unwrap(wrapped)?.let { return it }
            // Undecryptable (Keystore reset): the old database is unreadable, so drop it.
            wipe()
        }
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        prefs.edit().putString(prefKey, wrap(key)).apply()
        return key
    }

    /**
     * A sign-in on the pairing screen ("Sign in with Telegram") starts in its own empty database, never in a session
     * above, which may belong to another account on this TV. [adoptStandalone] moves it into place.
     */
    val standaloneDatabaseDirectory: File get() = File(context.filesDir, "telegram-standalone/db")
    val standaloneFilesDirectory: File get() = File(context.cacheDir, "telegram-standalone/files")

    /** Deletes an unfinished or discarded pairing-screen sign-in. Leaves the TV's own sessions alone. */
    fun wipeStandalone() {
        File(context.filesDir, "telegram-standalone").deleteRecursively()
        File(context.cacheDir, "telegram-standalone").deleteRecursively()
    }

    /**
     * Makes a finished pairing-screen sign-in this session. False when it already holds one. The sign-in's database
     * was made with the key of the session without an account, so that key moves along.
     */
    fun adoptStandalone(): Boolean {
        if (hasLocalData()) return false
        val target = databaseDirectory
        target.deleteRecursively()
        target.parentFile?.mkdirs()
        val moved = standaloneDatabaseDirectory.renameTo(target)
        if (moved && slot != null) prefs.getString(PREF_KEY, null)?.let { prefs.edit().putString(prefKey, it).apply() }
        wipeStandalone()
        return moved
    }

    /**
     * Moves this session, its downloaded files and its key to [target] (a TV: the session from before #219 to its owner's
     * folder, or an account paired again under a new sign-in). False, and nothing moved, when [target] already holds one.
     */
    fun moveTo(target: TelegramDatabaseKey): Boolean {
        if (target.hasLocalData() || !hasLocalData()) return false
        target.wipe()
        target.databaseDirectory.parentFile?.mkdirs()
        if (!databaseDirectory.renameTo(target.databaseDirectory)) return false
        target.filesDirectory.parentFile?.mkdirs()
        if (filesDirectory.exists() && !filesDirectory.renameTo(target.filesDirectory)) filesDirectory.deleteRecursively()
        prefs.getString(prefKey, null)?.let { prefs.edit().putString(target.prefKey, it).remove(prefKey).apply() }
        return true
    }

    /** Whether a Telegram database (and so possibly a signed-in session) is stored here. */
    fun hasLocalData(): Boolean = databaseDirectory.list()?.isNotEmpty() == true

    /** Deletes the Telegram database, downloaded pieces and the wrapped key (sign-out, unpair, expiry). */
    fun wipe() {
        File(context.filesDir, root).deleteRecursively()
        File(context.cacheDir, root).deleteRecursively()
        File(context.noBackupFilesDir, root).deleteRecursively()
        val edit = prefs.edit().remove(prefKey)
        if (slot == null) prefs.all.keys.filter { it.startsWith("$PREF_KEY.") }.forEach(edit::remove)
        edit.apply()
    }

    /** Deletes only the downloaded pieces, which TDLib fetches again when needed; the session stays signed in. */
    fun clearFiles() {
        filesDirectory.deleteRecursively()
    }

    /** The bytes of downloaded pieces kept here. */
    fun filesSize(): Long = filesDirectory.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    private fun wrap(plain: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(cipher.doFinal(plain), Base64.NO_WRAP)
    }

    private fun unwrap(encoded: String): ByteArray? = runCatching {
        val (iv, data) = encoded.split(":", limit = 2).also { require(it.size == 2) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        cipher.doFinal(Base64.decode(data, Base64.NO_WRAP))
    }.getOrNull()

    private fun keystoreKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }

    companion object {
        /**
         * The folder name of [account]: a hash, so an account id never becomes a path, and the same on every start.
         */
        fun slotName(account: String): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(account.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)

        /** Every account session stored on this device (a TV), whoever's it is. */
        fun stored(context: Context): List<TelegramDatabaseKey> =
            File(context.filesDir, "telegram/$ACCOUNTS").list()?.map { TelegramDatabaseKey(context, it, true) }.orEmpty()

        /**
         * Deletes the films (not the small pictures) an earlier run left in any account's folder on this TV, and the folder
         * older versions used in the cache. Only while no session is open. Returns the bytes deleted.
         */
        fun clearLeftovers(context: Context): Long {
            val films = File(context.noBackupFilesDir, "telegram/$ACCOUNTS").listFiles().orEmpty()
                .flatMap { account -> FILM_FOLDERS.map { File(account, "files/$it") } }
            return (films + File(context.cacheDir, "telegram/$ACCOUNTS")).filter { it.exists() }.sumOf { dir ->
                val bytes = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
                if (dir.deleteRecursively()) bytes else 0L
            }
        }

        /**
         * Keeps the downloaded pieces of every account's session on this TV under [capBytes] together (8 GB devices):
         * the other accounts' pieces go first, least recently used first; [active]'s only when they alone are too many.
         * TDLib downloads a deleted piece again when it needs it. Returns the bytes deleted.
         */
        fun trimFiles(context: Context, active: String?, capBytes: Long): Long {
            val activeSlot = active?.let(::slotName)
            val folders = File(context.noBackupFilesDir, "telegram/$ACCOUNTS").listFiles()?.map { File(it, "files") }.orEmpty()
                .filter { it.isDirectory }
            fun size(dir: File) = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
            var total = folders.sumOf(::size)
            var deleted = 0L
            val order = folders.sortedWith(compareBy<File>({ it.parentFile?.name == activeSlot }, { it.lastModified() }))
            for (dir in order) {
                if (total <= capBytes) break
                val bytes = size(dir)
                if (dir.deleteRecursively()) { total -= bytes; deleted += bytes }
            }
            return deleted
        }

        private const val ACCOUNTS = "accounts"
        /** Where TDLib puts a film: unfinished in temp, finished by its type. */
        private val FILM_FOLDERS = listOf("temp", "videos", "documents", "animations")
        private const val KEY_ALIAS = "cablegram.telegram.database"
        private const val PREF_KEY = "database_key_wrapped"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
