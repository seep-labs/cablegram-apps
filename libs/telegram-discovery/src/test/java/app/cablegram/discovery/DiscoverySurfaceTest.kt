package app.cablegram.discovery

import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// Phone only (spec 008, 004 FR-022 amendment). The TV has app.cablegram.NoDiscoveryTest instead, which proves none of this exists there.

/**
 * Pins what video discovery can do. Adding a call, a field or a way to make a permit needs review against the
 * privacy page and the promise "It never reads your chats without your permission".
 */
class DiscoverySurfaceTest {
    private fun methods(type: Class<*>) = type.declaredMethods.filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic }
        .map { it.name.substringBefore('-') }.toSet()

    @Test
    fun `discovery exposes only the five calls and their helpers`() {
        assertEquals(
            // isReadable asks only whether the owner is still a member of a chat they chose.
            // autoAddCatchUp: chosen chats with Auto-add on, back to the last message seen, into the library only (FR-013, 2026-12-06).
            setOf("discoveryChats", "chatVideoCount", "videoPager", "forwardToLibrary", "thumbnail", "purgeChat", "isReadable", "autoAddCatchUp"),
            methods(TelegramDiscovery::class.java),
        )
    }

    @Test
    fun `the transport is the only list of TDLib calls discovery makes`() {
        assertEquals(
            // recent: the newest 100 videos and files of a chat the owner agreed to scan (spec 008, amended 2026-10-28); it replaced the message counts.
            setOf("myUserId", "chatIds", "chat", "isBot", "recent", "search", "forward", "downloadThumbnail", "deleteFile", "optimizeStorage"),
            methods(DiscoveryTransport::class.java),
        )
    }

    @Test
    fun `the models carry no message text beyond a caption or file name`() {
        fun fields(c: Class<*>) = c.declaredFields.filter { !Modifier.isStatic(it.modifiers) }.map { it.name }.toSet()
        // lastMessageId is only a message id from the chat list, used to skip quiet chats on a rescan; no text.
        assertEquals(setOf("id", "kind", "title", "protectedContent", "lastMessageId"), fields(DiscoveryChat::class.java))
        assertEquals(
            setOf("chatId", "messageId", "uniqueId", "title", "durationSeconds", "sizeBytes", "date", "thumbnailFileId", "protectedContent"),
            fields(DiscoveryVideo::class.java),
        )
        // isMember: whether the owner has left or lost access to the chat; no message or member list.
        assertEquals(setOf("id", "type", "userId", "title", "protectedContent", "isMember", "lastMessageId"), fields(TransportChat::class.java))
    }

    @Test
    fun `a scan permit cannot be made from outside the package`() {
        assertTrue("no constructor is reachable except from ScanPermit.Issuer", ScanPermit::class.java.declaredConstructors.filter { !it.isSynthetic }.all { Modifier.isPrivate(it.modifiers) })
        assertTrue("not serializable", !java.io.Serializable::class.java.isAssignableFrom(ScanPermit::class.java))
    }
}
