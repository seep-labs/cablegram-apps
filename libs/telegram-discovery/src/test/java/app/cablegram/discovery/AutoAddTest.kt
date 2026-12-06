package app.cablegram.discovery

import app.cablegram.telegram.TgException
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 008 FR-013: Auto-add new videos. */
class AutoAddTest {
    private val LIBRARY = 99L
    private val CHAT = 10L
    private val MIN = 600
    private val chats = mutableListOf(
        TransportChat(CHAT, TransportChatType.Channel, 0, "Films", false),
        TransportChat(11, TransportChatType.Group, 0, "Group", false),
        TransportChat(12, TransportChatType.Channel, 0, "Protected", true),
    )

    private fun film(id: Long, minutes: Int = 40, chat: Long = CHAT, size: Long = 900L * 1024 * 1024, save: Boolean = true, unique: String = "u$id") =
        TransportVideo(chat, id, unique, "f$id.mp4", "", minutes * 60, size, id.toInt(), false, "video/mp4", null, save)

    private fun file(id: Long, size: Long, mime: String = "video/x-matroska", chat: Long = CHAT) =
        TransportVideo(chat, id, "u$id", "f$id.mkv", "", 0, size, id.toInt(), true, mime, null, true)

    private inner class World(scope: TestScope, val videos: MutableList<TransportVideo> = mutableListOf(), choice: Set<Long> = setOf(CHAT, 11, 12)) {
        val transport = FakeDiscoveryTransport(chats, videos = videos)
        val store = DiscoveryStore(MemoryDiscoveryStorage()).also { s -> s.setChoice(choice.map { StoredChoice(it, ChatKind.Channel, "c$it", 0) }) }
        val throttle = RequestThrottle(20) { scope.currentTime }
        val discovery = TelegramDiscovery(transport, DiscoveryGate({ store.choice() }, { LIBRARY }), throttle, { LIBRARY }, store) { 1_000 }
        val controller = DiscoveryController(store, discovery)
        var library = mutableSetOf<String>()

        suspend fun run() = discovery.autoAddCatchUp { library }
        fun forwarded() = transport.forwards.flatMap { it.third }
    }

    @Test
    fun `turning it on adds the newest ten matching videos once, oldest first`() = runTest {
        val w = World(this, (1L..15L).map { film(it) }.toMutableList())
        w.controller.enableAutoAdd(CHAT, MIN)
        val summary = w.run()
        assertEquals((6L..15L).toList(), w.forwarded())
        assertEquals(AutoAddSummary(1, 10, 0), summary)
        assertTrue(w.transport.forwards.all { it.first == LIBRARY && it.second == CHAT })
        assertEquals(15L, w.store.autoAddRule(CHAT)!!.lastSeenMessageId)
    }

    @Test
    fun `later runs add every new matching video and read only back to the last one seen`() = runTest {
        val w = World(this, mutableListOf(film(1), film(2)))
        w.controller.enableAutoAdd(CHAT, MIN)
        w.run()
        w.transport.forwards.clear()
        w.videos += (3L..20L).map { film(it) }
        w.run()
        assertEquals((3L..20L).toList(), w.forwarded())
        w.transport.forwards.clear()
        w.run()
        assertTrue("nothing new, nothing sent", w.forwarded().isEmpty())
    }

    @Test
    fun `an empty chat on the first run does not cut later posts to ten`() = runTest {
        val w = World(this)
        w.controller.enableAutoAdd(CHAT, MIN)
        w.run()
        w.videos += (1L..12L).map { film(it) }
        w.run()
        assertEquals(12, w.forwarded().size)
    }

    @Test
    fun `length and size rules apply, documents by size`() = runTest {
        val w = World(this, mutableListOf(
            film(1, minutes = 3),
            film(2, minutes = 40),
            film(3, minutes = 90, size = 3L * 1024 * 1024 * 1024),
            file(4, size = 50L * 1024 * 1024),
            file(5, size = 700L * 1024 * 1024),
            file(6, size = 700L * 1024 * 1024, mime = "application/pdf").copy(name = "notes.pdf"),
        ))
        w.controller.enableAutoAdd(CHAT, MIN, maxBytes = 2L * 1024 * 1024 * 1024)
        w.run()
        assertEquals(listOf(2L, 5L), w.forwarded())
    }

    @Test
    fun `videos already in the library, hidden or deleted, or posted twice are skipped`() = runTest {
        val w = World(this, mutableListOf(film(1), film(2), film(3, unique = "u2")))
        w.library += "u1" // in the library, or a hidden or deleted title
        w.controller.enableAutoAdd(CHAT, MIN)
        w.run()
        assertEquals(listOf(2L), w.forwarded())
    }

    @Test
    fun `nothing is forwarded when the library list can't be fetched, and the next run catches up`() = runTest {
        val w = World(this, mutableListOf(film(1)))
        w.controller.enableAutoAdd(CHAT, MIN)
        assertEquals(AutoAddSkip.LibraryListUnavailable, w.discovery.autoAddCatchUp { null }.skipped)
        assertTrue(w.transport.calls.none { it.startsWith("search") || it == "forward" })
        w.run()
        assertEquals(listOf(1L), w.forwarded())
    }

    @Test
    fun `protected chats, left chats and unsaveable messages are not forwarded`() = runTest {
        val w = World(this, mutableListOf(film(1, chat = 12), film(2, chat = 11), film(3, save = false)))
        w.controller.enableAutoAdd(12, MIN)
        w.controller.enableAutoAdd(11, MIN)
        w.controller.enableAutoAdd(CHAT, MIN)
        chats[1] = chats[1].copy(isMember = false)
        w.run()
        assertTrue(w.forwarded().isEmpty())
        assertEquals(AutoAddProblem.ProtectedChat, w.store.autoAddRule(12)!!.lastRun!!.problem)
        assertEquals(AutoAddProblem.NotMember, w.store.autoAddRule(11)!!.lastRun!!.problem)
        assertNull(w.store.autoAddRule(CHAT)!!.lastRun!!.problem)
    }

    @Test
    fun `a failed forward call keeps what was sent and the next run sends the rest`() = runTest {
        val w = World(this, mutableListOf(film(1)))
        w.controller.enableAutoAdd(CHAT, MIN)
        w.run()
        w.transport.forwards.clear()
        // 150 new: 100 videos and 50 files, so two forward batches (100 + 50).
        w.videos += (2L..101L).map { film(it) } + (102L..151L).map { file(it, size = 700L * 1024 * 1024) }
        w.transport.throwOnForwardCall = 2 to TgException(500, "connection lost") // call 0 was the first run
        w.run()
        assertEquals((2L..101L).toList(), w.forwarded())
        assertEquals(AutoAddProblem.TelegramError, w.store.autoAddRule(CHAT)!!.lastRun!!.problem)
        assertEquals(101L, w.store.autoAddRule(CHAT)!!.lastSeenMessageId)
        w.transport.forwards.clear()
        w.run()
        assertEquals((102L..151L).toList(), w.forwarded())
    }

    @Test
    fun `a run reads at most a hundred videos and a hundred files per chat`() = runTest {
        val w = World(this, mutableListOf(film(1)))
        w.controller.enableAutoAdd(CHAT, MIN)
        w.run()
        w.transport.forwards.clear()
        w.videos += (2L..301L).map { film(it) }
        w.run()
        assertEquals((202L..301L).toList(), w.forwarded())
    }

    @Test
    fun `only chosen chats can have auto-add, and unticking a chat removes it`() = runTest {
        val w = World(this, mutableListOf(film(1)), choice = setOf(CHAT))
        assertThrows(DiscoveryRefused::class.java) { w.controller.enableAutoAdd(11, MIN) }
        w.controller.enableAutoAdd(CHAT, MIN)
        w.controller.useChats(emptyList())
        assertNull(w.store.autoAddRule(CHAT))
        assertEquals(AutoAddSkip.NothingOn, w.run().skipped)
        assertTrue(w.transport.calls.isEmpty())
    }

    @Test
    fun `turning it off stops it and changing settings keeps the place`() = runTest {
        val w = World(this, mutableListOf(film(1)))
        w.controller.enableAutoAdd(CHAT, MIN)
        w.run()
        w.controller.enableAutoAdd(CHAT, 0)
        assertEquals(1L, w.store.autoAddRule(CHAT)!!.lastSeenMessageId)
        w.controller.disableAutoAdd(CHAT)
        w.videos += film(2)
        w.transport.forwards.clear()
        w.run()
        assertTrue(w.forwarded().isEmpty())
    }

    @Test
    fun `the rule survives a restart of the app`() = runTest {
        val storage = MemoryDiscoveryStorage()
        DiscoveryStore(storage).apply {
            setChoice(listOf(StoredChoice(CHAT, ChatKind.Channel, "Films", 0)))
            setAutoAdd(CHAT, MIN, 0)
            recordAutoAddRun(CHAT, 42, true, AutoAddRun(5, 1, 0))
        }
        assertEquals(AutoAddRule(CHAT, MIN, 0, 42, true, AutoAddRun(5, 1, 0)), DiscoveryStore(storage).autoAddRule(CHAT))
    }

    @Test
    fun `one run at a time`() = runTest {
        val w = World(this, mutableListOf(film(1)))
        w.controller.enableAutoAdd(CHAT, MIN)
        var inner: AutoAddSummary? = null
        w.discovery.autoAddCatchUp { inner = w.run(); w.library }
        assertEquals(AutoAddSkip.Busy, inner!!.skipped)
        assertEquals(listOf(1L), w.forwarded())
    }
}
