package app.cablegram.telegram

import org.junit.Assert.assertEquals
import org.junit.Test

// Shared by apps/android-phone and apps/android-tv tests (spec 004). Keep both copies identical.
// Video discovery (spec 008, phone only) is NOT in TelegramApi: it lives in app.cablegram.discovery, pinned by the phone's
// DiscoverySurfaceTest and proven absent on the TV by app.cablegram.NoDiscoveryTest.

/**
 * Pins the Telegram surface to library management, device sign-in, and joining the fixed Cablegram
 * channels after an explicit Save, and bot recommendations confirmed individually. No reading other chats, listing contacts, or messaging people.
 * Adding a call needs review against the README and privacy claims.
 */
class TelegramApiSurfaceTest {
    private val allowed = setOf(
        // Sign-in and sign-out.
        "start", "requestQrLogin", "setPhoneNumber", "resendCode", "checkCode", "checkPassword", "confirmQrLogin", "logOut", "close", "me",
        // The library channel only: find or create it, set its logo, list its videos, read a post's photo, delete its messages.
        "chat", "findChatByTitle", "createChannel", "setChannelPhoto", "videos", "message", "messagePhoto", "deleteMessages",
        // Save to Telegram (T011): the only call that sends anything. It sends one video the owner chose,
        // into the library channel, and nothing else; uploadLimitBytes only reads the account's size limit.
        "uploadVideo", "uploadLimitBytes",
        // Optional fixed Cablegram channels: only joined after the owner taps Save.
        "joinCommunityChannel",
        // Read only the fixed Bot Hubs recommendation feed; add only verified discovered bots after
        // a separate per-bot opt-in and explicit permission/disclaimer confirmation.
        "recommendedLibraryBots", "addRecommendedBotToLibrary",
        // Merge Cablegram-related chats into the named folder; no unrelated histories or contacts.
        "organizeCablegramFolder",
        // Files of those videos.
        "file", "download", "readPart", "cancelDownload", "deleteLocalFile",
        // Ending Cablegram's own TV sessions (spec 004 US8).
        "passwordState", "activeSessions", "terminateSession",
        // Cablegram bot sign-in & profile lock link.
        "sendBotStartMessage", "unblockBot",
        // The owner's own proxy for connecting where Telegram is blocked (issue #242): set it, and time it.
        "useProxy", "pingProxy",
        // Updates.
        "getAuthStates", "getFileUpdates", "getNewMessages", "getDeletedMessages", "getEditedMessages",
        // TDLib's connection state, read only for problem reports (#252): no chat, file or account data.
        "getConnection",
    )

    @Test
    fun `the Telegram layer exposes only what the library needs`() {
        val actual = TelegramApi::class.java.declaredMethods.map { it.name }.toSet()
        assertEquals(allowed, actual)
    }
}
