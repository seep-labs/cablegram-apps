package app.cablegram.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.Response
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CablegramApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: CablegramApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = CablegramApi(server.url("/").toString())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `a TV links the household with its own token and the account it signed in with`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"linked":true,"telegram_user_id":777000111,"display_name":"Masoud","library_chat_id":-1004296878113,"linked_at":"2026-10-01T10:00:00Z"}"""))
        val link = api.putTelegramLink("tv-token", 777000111L, "Masoud", -1004296878113L)
        assertTrue(link.linked)
        assertEquals(-1004296878113L, link.chatId)
        val request = server.takeRequest(3, TimeUnit.SECONDS)!!
        assertEquals("PUT", request.method)
        assertEquals("/api/telegram/link", request.path)
        assertEquals("Bearer tv-token", request.getHeader("Authorization"))
        // Exactly the fields the control plane accepts; it rejects any other, so no phone_device_id from a TV.
        assertEquals("""{"telegram_user_id":777000111,"display_name":"Masoud","library_chat_id":-1004296878113}""", request.body.readUtf8())
    }

    @Test
    fun `a household that is already linked refuses the TV's link`() {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"forbidden"}"""))
        val error = runCatching { runBlocking { api.putTelegramLink("tv-token", 1L, "x", -100L) } }.exceptionOrNull() as ApiException
        assertEquals(403, error.statusCode)
    }

    @Test
    fun `real websocket carries authenticated command and receipt frames`() {
        val events = LinkedBlockingQueue<String>()
        val results = LinkedBlockingQueue<String>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("""{"type":"ready"}""")
                webSocket.send("""{"type":"command","command":{"id":"abc","command":"pause","payload":{},"expires_at_ms":9999999999999}}""")
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                results.offer(text)
                webSocket.send("""{"type":"receipt","id":"abc","status":"completed"}""")
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
        }))
        val socket = api.openCommandSocket("tv-token",
            onCommand = { events.offer("command:${it.id}:${it.expiresAtMs}") },
            onClosed = {},
            onReady = { events.offer("ready") },
            onReceipt = { events.offer("receipt:$it") },
        )
        try {
            assertEquals("ready", events.poll(3, TimeUnit.SECONDS))
            assertEquals("command:abc:9999999999999", events.poll(3, TimeUnit.SECONDS))
            assertTrue(socket.send("""{"type":"complete","id":"abc"}"""))
            assertEquals("""{"type":"complete","id":"abc"}""", results.poll(3, TimeUnit.SECONDS))
            assertEquals("receipt:abc", events.poll(3, TimeUnit.SECONDS))
            val request = server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("/api/control/commands/socket", request.path)
            assertEquals("Bearer tv-token", request.getHeader("Authorization"))
        } finally { socket.cancel() }
    }

    @Test
    fun `changed hints reach the callback and unknown frames neither close the socket nor stop later ones`() {
        val events = LinkedBlockingQueue<String>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("""{"type":"ready"}""")
                webSocket.send("""{"type":"changed","scope":"catalog","version":"1"}""")
                webSocket.send("""{"type":"somethingNewer","scope":"x"}""")
                webSocket.send("""{"type":"changed","scope":"somethingNewer"}""")
                webSocket.send("""{"type":"changed","scope":"catalog","profileId":"p1","version":"2"}""")
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
        }))
        val socket = api.openCommandSocket("tv-token",
            onCommand = {},
            onClosed = { events.offer("closed") },
            onReady = { events.offer("ready") },
            onChanged = { scope, profileId -> events.offer("changed:$scope:${profileId ?: "-"}") },
        )
        try {
            assertEquals("ready", events.poll(3, TimeUnit.SECONDS))
            assertEquals("changed:catalog:-", events.poll(3, TimeUnit.SECONDS))
            // A scope this app does not know is still just delivered; the caller ignores what it does not handle.
            assertEquals("changed:somethingNewer:-", events.poll(3, TimeUnit.SECONDS))
            assertEquals("changed:catalog:p1", events.poll(3, TimeUnit.SECONDS))
            assertTrue(events.isEmpty())
        } finally { socket.cancel() }
    }

    @Test
    fun `completing a command over HTTP sends a JSON body, not an empty one`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        api.completeCommand("cmd-1", "tv-token")
        val request = server.takeRequest(3, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/api/control/commands/cmd-1/complete", request.path)
        assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
        // The control plane's JSON parser rejects an empty body sent as application/json with a 400.
        assertEquals("{}", request.body.readUtf8())
    }

    @Test
    fun `HTTP result failure is surfaced for durable retry and reliable polling is requested`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(runCatching { api.completeCommand("id", "token") }.exceptionOrNull() is ApiException)
        server.takeRequest()
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(runCatching { api.rejectCommand("id", "unsupported_command", "token") }.exceptionOrNull() is ApiException)
        server.takeRequest()
        server.enqueue(MockResponse().setBody("""{"commands":[]}"""))
        api.getCommands("token")
        assertEquals("/api/control/commands?delivery=ack", server.takeRequest().path)
    }

    @Test
    fun `creates device session using backend contract`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"session_id":"session-1","pairing_token":"secret","pin":"123456","expires_at":"2026-09-01T12:00:00Z"}""",
            ),
        )

        val session = api.createDeviceSession("Living Room")

        assertEquals("123456", session.pin)
        assertEquals("/api/auth/device", server.takeRequest().path)
    }

    @Test
    fun `decodes snake case video metadata`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"items":[{"id":"item-1","title":"Inception","duration_seconds":42,"poster_url":"https://image.test/poster.jpg","genres":["Science Fiction"],"director":"Christopher Nolan","sources":[{"kind":"phone_local","origin_identity":"video-1"}]}]}""",
            ),
        )

        val library = api.getVideos("jwt")

        assertEquals(42, library.videos.single().durationSeconds)
        assertEquals(listOf("Science Fiction"), library.videos.single().genres)
        assertEquals("Christopher Nolan", library.videos.single().director)
        assertEquals("item-1", library.videos.single().id)
        assertEquals("Bearer jwt", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `fractional seconds from the web TV load as whole seconds`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"items":[{"id":"item-1","title":"Film","sources":[{"kind":"phone_local","origin_identity":"video-1"}],"progress":{"position_seconds":3119.6,"duration_seconds":3662.465,"state":"stopped"}}]}""",
            ),
        )

        val video = api.getVideos("jwt").videos.single()

        assertEquals(3662, video.durationSeconds)
        assertEquals(3120, video.resumePositionSeconds)
    }

    @Test
    fun `shared manual metadata and cleared fields appear on the next catalog refresh`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"My film","year":2013,"overview":"My summary","media_type":"movie","metadata_revision":1,"user_metadata_fields":["title","year","overview"],"sources":[]}]}"""))
        val first = api.getVideos("jwt").videos.single()
        assertEquals("My film", first.title)
        assertEquals(2013, first.releaseYear)
        assertEquals("My summary", first.overview)
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Corrected film","year":null,"overview":null,"media_type":"movie","metadata_revision":2,"user_metadata_fields":["title","year","overview"],"sources":[]}]}"""))
        val next = api.getVideos("jwt").videos.single()
        assertEquals("Corrected film", next.title)
        assertEquals(null, next.releaseYear)
        assertEquals(null, next.overview)
    }

    @Test
    fun `decodes signed playback and subtitle tracks`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Inception","sources":[{"origin_identity":"video-1"}]}]}"""))
        server.enqueue(MockResponse().setBody("""{"devices":[{"kind":"phone","last_lan_host":"192.168.1.20","last_lan_port":8765,"lan_cert_sha256":"${TestLanCert.sha256}"}]}"""))

        val playback = api.getPlayback("item-1", "jwt")

        assertEquals("ready", playback.status)
        assertEquals("https://192.168.1.20:8765/media/video-1", playback.url)
        assertEquals("/api/catalog/items", server.takeRequest().path)
        assertEquals("/api/me", server.takeRequest().path)
    }

    @Test
    fun `a phone that published no certificate is never played over plain HTTP`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Clip","sources":[{"origin_identity":"video-1"}]}]}"""))
        server.enqueue(MockResponse().setBody("""{"devices":[{"kind":"phone","last_lan_host":"192.168.1.20","last_lan_port":8765}]}"""))

        val playback = api.getPlayback("item-1", "jwt", "capability")

        assertEquals("preparing", playback.status)
        assertEquals(null, playback.url)
    }

    @Test
    fun `a LAN server whose certificate is not the published one is not played`() = runBlocking {
        val phone = TestLanCert.phone()
        try {
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Clip","sources":[{"origin_identity":"phone-video"}]}]}"""))
            server.enqueue(MockResponse().setBody("""{"devices":[{"kind":"phone","last_lan_host":"127.0.0.1","last_lan_port":${phone.port},"lan_cert_sha256":"${"0".repeat(64)}"}]}"""))
            phone.enqueue(MockResponse().setBody("""{"link":"one-title-link","expires_in_seconds":900}"""))

            val playback = api.getPlayback("item-1", "jwt", "capability")

            assertEquals(null, playback.url)
            // The handshake failed before any request: the capability never reached the impostor.
            assertEquals(0, phone.requestCount)
        } finally {
            phone.shutdown()
        }
    }

    @Test
    fun `LAN playback plays a short-lived link and sends the capability only in a header`() = runBlocking {
        val phone = TestLanCert.phone()
        try {
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Clip","sources":[{"origin_identity":"phone-video"}]}]}"""))
            server.enqueue(MockResponse().setBody("""{"devices":[{"kind":"phone","last_lan_host":"127.0.0.1","last_lan_port":${phone.port},"lan_cert_sha256":"${TestLanCert.sha256}"}]}"""))
            phone.enqueue(MockResponse().setBody("""{"link":"one-title-link","expires_in_seconds":900}"""))

            val playback = api.getPlayback("item-1", "jwt", "capability+/=")

            assertEquals("https://127.0.0.1:${phone.port}/media/phone-video?link=one-title-link", playback.url)
            assertFalse(playback.url!!.contains("capability"))
            val asked = phone.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("/links/media/phone-video", asked.path)
            assertEquals("Bearer capability+/=", asked.getHeader("Authorization"))
        } finally {
            phone.shutdown()
        }
    }

    @Test
    fun `a phone that refuses the link is not played over the LAN`() = runBlocking {
        val phone = TestLanCert.phone()
        try {
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Clip","sources":[{"origin_identity":"phone-video"}]}]}"""))
            server.enqueue(MockResponse().setBody("""{"devices":[{"kind":"phone","last_lan_host":"127.0.0.1","last_lan_port":${phone.port},"lan_cert_sha256":"${TestLanCert.sha256}"}]}"""))
            phone.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"invalid_lan_token"}"""))

            val playback = api.getPlayback("item-1", "jwt", "capability+/=")

            // No relay ticket for a phone without an id either: the TV waits for the phone, with no URL at all.
            assertEquals("preparing", playback.status)
            assertEquals(null, playback.url)
        } finally {
            phone.shutdown()
        }
    }

    @Test
    fun `a private title shows none of its own artwork`() = runBlocking {
        server.enqueue(MockResponse().setBody(
            """{"items":[{"id":"item-1","title":"Clip","poster_url":"https://api.test/private-poster","backdrop_url":"https://api.test/private-backdrop","sources":[{"kind":"phone_local","origin_identity":"phone-video","private":true}]}]}""",
        ))
        server.enqueue(MockResponse().setBody("""{"devices":[{"kind":"phone","last_lan_host":"192.168.1.20","last_lan_port":8765,"lan_cert_sha256":"${TestLanCert.sha256}"}]}"""))

        val video = api.getVideos("jwt", "capability+/=").videos.single()

        assertTrue(video.isPrivate)
        assertEquals(null, video.posterUrl)
        assertEquals(null, video.backdropUrl)
    }

    @Test
    fun `a series episode named by hand takes its numbers from the file name`() = runBlocking {
        server.enqueue(MockResponse().setBody(
            """{"items":[
              {"id":"e9","title":"Silo","media_type":"tv","sources":[{"kind":"telegram","origin_filename":"Silo.S01E09.1080p.SoftSub.WEB-DL.6CH-Pahe.mkv"}]},
              {"id":"e5","title":"Silo","media_type":"tv","season_number":2,"episode_number":7,"sources":[{"kind":"telegram","origin_filename":"Silo.S01E05.720p.mkv"}]},
              {"id":"m1","title":"Clip","media_type":"movie","sources":[{"kind":"telegram","origin_filename":"Clip.S01E01.mkv"}]}
            ]}""",
        ))

        val videos = api.getVideos("jwt", null).videos.associateBy { it.id }

        assertEquals(1, videos.getValue("e9").seasonNumber)
        assertEquals(9, videos.getValue("e9").episodeNumber)
        // The household's own numbers win over the file name.
        assertEquals(2, videos.getValue("e5").seasonNumber)
        assertEquals(7, videos.getValue("e5").episodeNumber)
        assertEquals(null, videos.getValue("m1").episodeNumber)
    }

    @Test
    fun `episode numbers are read from common file names only`() {
        assertEquals(1 to 9, episodeFromFileName("Silo.S01E09.1080p.SoftSub.WEB-DL.mkv"))
        assertEquals(2 to 5, episodeFromFileName("folder/Show 2x05 Title.mp4"))
        assertEquals(3 to 12, episodeFromFileName("show_s3 e12.mkv"))
        assertEquals(null, episodeFromFileName("Movie.2019.1920x1080.x264.mkv"))
        assertEquals(null, episodeFromFileName("Silo.mkv"))
        assertEquals(null, episodeFromFileName(null))
    }

    @Test
    fun `a private web import drops the page thumbnail`() = runBlocking {
        server.enqueue(MockResponse().setBody(
            """{"items":[{"id":"item-1","title":"Clip","poster_url":"https://cdn.example/og-image.jpg","sources":[{"kind":"web","private":true}]}]}""",
        ))

        val video = api.getVideos("jwt", null).videos.single()

        assertTrue(video.isPrivate)
        assertEquals(null, video.posterUrl)
    }

    @Test
    fun `does not report progress without a selected profile`() = runBlocking {
        api.updateProgress("video-1", 21, "jwt")
        assertTrue(server.requestCount == 0)
    }

    @Test
    fun `does not delete household catalog items`() = runBlocking {
        api.deleteFailedVideo("video-1", "jwt")
        assertTrue(server.requestCount == 0)
    }

    @Test
    fun `surfaces unavailable playback message`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"error":"video_unavailable","message":"Video is unavailable."}""",
            ),
        )

        val error = runCatching { api.getPlayback("video-1", "jwt") }.exceptionOrNull()

        assertTrue(error is ApiException)
        assertEquals(409, (error as ApiException).statusCode)
        assertEquals("Video is unavailable.", error.message)
    }

    private val r2Item = """{"id":"item-1","title":"Film","sources":[{"kind":"phone_local","origin_identity":"phone-video","serving_device_id":"p1"},{"kind":"own_cloud","origin_identity":"r2:abc","availability":"available"}]}"""
    private val r2Resolve = """{"status":"ready","url":"https://acct.r2.cloudflarestorage.com/h/u/film.mkv?X-Amz-Signature=sig"}"""

    @Test
    fun `a title that only lives in the household R2 bucket plays from it without asking a phone`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Film","sources":[{"kind":"own_cloud","origin_identity":"r2:abc","availability":"available"}]}]}"""))
        server.enqueue(MockResponse().setBody(r2Resolve))
        server.enqueue(MockResponse().setBody(noSubtitles)) // the saved-subtitle lookup once playback is ready

        val playback = api.getPlayback("item-1", "jwt")

        assertEquals("ready", playback.status)
        assertEquals("https://acct.r2.cloudflarestorage.com/h/u/film.mkv?X-Amz-Signature=sig", playback.url)
        server.takeRequest()
        assertEquals("/api/playback/resolve", server.takeRequest().path)
        assertEquals("no phone is asked", 3, server.requestCount)
    }

    @Test
    fun `R2 is used before the relay when the phone is not on this Wi-Fi`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[$r2Item]}"""))
        server.enqueue(MockResponse().setBody("""{"devices":[{"id":"p1","kind":"phone"}]}"""))
        server.enqueue(MockResponse().setBody(r2Resolve))

        val playback = api.getPlayback("item-1", "jwt")

        assertTrue(playback.url!!.startsWith("https://acct.r2.cloudflarestorage.com/"))
    }

    @Test
    fun `LAN stays first and R2 is looked up only if the LAN stalls`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[$r2Item]}"""))
        server.enqueue(MockResponse().setBody("""{"devices":[{"id":"p1","kind":"phone","last_lan_host":"192.168.1.20","last_lan_port":8765,"lan_cert_sha256":"${TestLanCert.sha256}"}]}"""))
        server.enqueue(MockResponse().setResponseCode(404)) // the relay ticket: not available in this test
        server.enqueue(MockResponse().setBody(noSubtitles)) // the saved-subtitle lookup once playback is ready
        server.enqueue(MockResponse().setBody(r2Resolve))

        val playback = api.getPlayback("item-1", "jwt")

        assertTrue(playback.url!!.startsWith("https://192.168.1.20:8765/media/phone-video"))
        val before = server.requestCount
        val fallback = playback.fallbackResolver!!.invoke()
        assertTrue(fallback!!.startsWith("https://acct.r2.cloudflarestorage.com/"))
        assertEquals(before + 1, server.requestCount)
        playback.fallbackResolver!!.invoke()
        assertEquals("the R2 lookup is made once", before + 1, server.requestCount)
    }

    private val noSubtitles = """{"subtitles":[]}"""

    private val driveResolve = """{"status":"ready","url":"https://www.googleapis.com/drive/v3/files/f1?alt=media","headers":{"Authorization":"Bearer ya29.test"},"mime_type":"video/x-matroska","expiresAt":"2026-10-02T12:50:00.000Z","title":"Film"}"""

    @Test
    fun `a Google Drive copy plays with its bearer header and its short expiry`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Film","sources":[{"kind":"own_cloud","origin_identity":"gdrive:abc","availability":"available"}]}]}"""))
        server.enqueue(MockResponse().setBody(driveResolve))

        val playback = api.getPlayback("item-1", "jwt")

        assertEquals("ready", playback.status)
        assertEquals("https://www.googleapis.com/drive/v3/files/f1?alt=media", playback.url)
        assertEquals(mapOf("Authorization" to "Bearer ya29.test"), playback.headers)
        assertEquals("video/x-matroska", playback.mimeType)
        assertEquals("2026-10-02T12:50:00.000Z", playback.expiresAt)
        assertEquals("Film", playback.title)
    }

    @Test
    fun `a fallback never carries the cloud token, and the cloud copy is not a bare-URL fallback`() = runBlocking {
        // Phone off this Wi-Fi: Drive first, the relay behind it; the relay is looked up without any header.
        server.enqueue(MockResponse().setBody("""{"items":[$r2Item]}"""))
        server.enqueue(MockResponse().setBody("""{"devices":[{"id":"p1","kind":"phone"}]}"""))
        server.enqueue(MockResponse().setBody(driveResolve))
        server.enqueue(MockResponse().setBody(noSubtitles)) // the saved-subtitle lookup once playback is ready
        val cloudFirst = api.getPlayback("item-1", "jwt")
        assertEquals(mapOf("Authorization" to "Bearer ya29.test"), cloudFirst.headers)
        assertTrue("the fallback has its own, empty, headers", cloudFirst.fallbackHeaders.isEmpty())

        // LAN first: when it stalls, a copy that needs a header is not offered as a bare URL.
        server.enqueue(MockResponse().setBody("""{"items":[$r2Item]}"""))
        server.enqueue(MockResponse().setBody("""{"devices":[{"id":"p1","kind":"phone","last_lan_host":"192.168.1.20","last_lan_port":8765,"lan_cert_sha256":"${TestLanCert.sha256}"}]}"""))
        server.enqueue(MockResponse().setResponseCode(404)) // the relay ticket
        server.enqueue(MockResponse().setBody(noSubtitles)) // the saved-subtitle lookup once playback is ready
        server.enqueue(MockResponse().setBody(driveResolve))
        val lan = api.getPlayback("item-1", "jwt")
        val fallback = lan.fallbackResolver!!.invoke()
        assertTrue("no Drive URL as a fallback: $fallback", fallback == null || !fallback.contains("googleapis"))
    }

    @Test
    fun `when the TV can add the header itself the player gets a plain local URL with no token`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Film","sources":[{"kind":"own_cloud","origin_identity":"gdrive:abc","availability":"available"}]}]}"""))
        server.enqueue(MockResponse().setBody(driveResolve))
        var proxied: Pair<String, Map<String, String>>? = null

        val playback = api.getPlayback("item-1", "jwt", cloudStream = { url, headers ->
            proxied = url to headers
            "http://127.0.0.1:5555/cloud/abc"
        })

        assertEquals("http://127.0.0.1:5555/cloud/abc", playback.url)
        assertTrue("the header travels to the local stream, not to the player", playback.headers.isEmpty())
        assertEquals("https://www.googleapis.com/drive/v3/files/f1?alt=media", proxied!!.first)
        assertEquals(mapOf("Authorization" to "Bearer ya29.test"), proxied!!.second)
        assertEquals("2026-10-02T12:50:00.000Z", playback.expiresAt)
    }

    @Test
    fun `a presigned R2 URL is played directly, with no local stream`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Film","sources":[{"kind":"own_cloud","origin_identity":"r2:abc","availability":"available"}]}]}"""))
        server.enqueue(MockResponse().setBody(r2Resolve))
        var asked = false

        val playback = api.getPlayback("item-1", "jwt", cloudStream = { _, _ -> asked = true; "http://127.0.0.1:1/x" })

        assertTrue(playback.url!!.startsWith("https://acct.r2.cloudflarestorage.com/"))
        assertFalse(asked)
    }

    @Test
    fun `a private Drive title, once approved, also plays through the local stream`() = runBlocking {
        val privateDrive = """{"items":[{"id":"item-1","title":"Film","sources":[{"kind":"own_cloud","origin_identity":"gdrive:abc","availability":"available","private":true}]}]}"""
        server.enqueue(MockResponse().setBody(privateDrive))                    // catalog
        server.enqueue(MockResponse().setBody("""{"attempt_id":"att-1","expires_at":"2026-10-02T13:00:00Z"}"""))
        server.enqueue(MockResponse().setBody("""{"status":"approved"}"""))     // the owner tapped Allow
        server.enqueue(MockResponse().setBody(privateDrive))                    // catalog again after approval
        server.enqueue(MockResponse().setBody(driveResolve))

        val playback = api.getPlayback("item-1", "jwt", cloudStream = { _, _ -> "http://127.0.0.1:5555/cloud/abc" })

        assertEquals("ready", playback.status)
        assertEquals("http://127.0.0.1:5555/cloud/abc", playback.url)
        assertTrue("no bearer reaches the player", playback.headers.isEmpty())
    }

    private val privateOnPhoneAndDrive = """{"items":[{"id":"item-1","title":"Film","sources":[{"kind":"phone_local","origin_identity":"phone-video","private":true},{"kind":"own_cloud","origin_identity":"gdrive:abc","availability":"available","private":true}]}]}"""

    @Test
    fun `an approved private title also in Drive plays from the phone when it answers on this Wi-Fi`() = runBlocking {
        val phone = TestLanCert.phone().apply { enqueue(MockResponse().setResponseCode(401)) }
        try {
            server.enqueue(MockResponse().setBody(privateOnPhoneAndDrive))          // catalog
            server.enqueue(MockResponse().setBody("""{"attempt_id":"att-1","expires_at":"2026-10-02T13:00:00Z"}"""))
            server.enqueue(MockResponse().setBody("""{"status":"approved"}"""))
            server.enqueue(MockResponse().setBody(privateOnPhoneAndDrive))          // catalog again after approval
            server.enqueue(MockResponse().setBody("""{"devices":[{"kind":"phone","last_lan_host":"127.0.0.1","last_lan_port":${phone.port},"lan_cert_sha256":"${TestLanCert.sha256}"}]}"""))
            server.enqueue(MockResponse().setBody("""{"lan_pass":"pass-1"}"""))      // the approval is spent on the phone path
            var cloud = false

            val playback = api.getPlayback("item-1", "jwt", cloudStream = { _, _ -> cloud = true; "http://127.0.0.1:5555/cloud/abc" })

            assertEquals("ready", playback.status)
            assertTrue(playback.url!!.startsWith("https://127.0.0.1:${phone.port}/media/phone-video"))
            assertTrue(playback.url!!.contains("pass=pass-1"))
            assertFalse("Drive is not asked while the phone answers", cloud)
        } finally {
            phone.shutdown()
        }
    }

    @Test
    fun `an approved private title also in Drive plays from Drive when the phone does not answer`() = runBlocking {
        val gone = MockWebServer().apply { start() }
        val port = gone.port
        gone.shutdown()
        server.enqueue(MockResponse().setBody(privateOnPhoneAndDrive))
        server.enqueue(MockResponse().setBody("""{"attempt_id":"att-1","expires_at":"2026-10-02T13:00:00Z"}"""))
        server.enqueue(MockResponse().setBody("""{"status":"approved"}"""))
        server.enqueue(MockResponse().setBody(privateOnPhoneAndDrive))
        server.enqueue(MockResponse().setBody("""{"devices":[{"kind":"phone","last_lan_host":"127.0.0.1","last_lan_port":$port}]}"""))
        server.enqueue(MockResponse().setBody(driveResolve))

        val playback = api.getPlayback("item-1", "jwt", cloudStream = { _, _ -> "http://127.0.0.1:5555/cloud/abc" })

        assertEquals("ready", playback.status)
        assertEquals("http://127.0.0.1:5555/cloud/abc", playback.url)
        assertTrue(playback.headers.isEmpty())
    }

    @Test
    fun `a web title's own headers are left for the player, not sent through the local stream`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Clip","sources":[{"kind":"web","availability":"available"}]}]}"""))
        server.enqueue(MockResponse().setBody("""{"status":"ready","url":"https://cdn.example/clip.mp4","headers":{"Referer":"https://site.example/"}}"""))
        var asked = false

        val playback = api.getPlayback("item-1", "jwt", cloudStream = { _, _ -> asked = true; "http://127.0.0.1:1/x" })

        assertEquals("https://cdn.example/clip.mp4", playback.url)
        assertEquals(mapOf("Referer" to "https://site.example/"), playback.headers)
        assertFalse(asked)
    }

    @Test
    fun `Drive limiting downloads is explained, not shown as a phone that is away`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Film","sources":[{"kind":"own_cloud","origin_identity":"gdrive:abc","availability":"available"}]}]}"""))
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":"provider_rate_limited"}"""))

        val playback = api.getPlayback("item-1", "jwt")

        assertEquals("denied", playback.status)
        assertTrue(playback.prepareLabel!!.contains("limiting downloads"))
    }

    @Test
    fun `a title whose cloud source went away does not wait for a phone that has nothing`() = runBlocking {
        // The control plane answers 404 source_unavailable once it finds the file gone.
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Film","sources":[{"kind":"own_cloud","origin_identity":"gdrive:abc","availability":"available"}]}]}"""))
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"source_unavailable"}"""))

        val playback = api.getPlayback("item-1", "jwt")

        assertTrue(playback.status != "ready")
        assertTrue(playback.url == null)
    }

    @Test
    fun `a cloud copy is never mistaken for a phone to stream from`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[$r2Item]}"""))
        server.enqueue(MockResponse().setBody("""{"devices":[]}"""))
        server.enqueue(MockResponse().setBody(r2Resolve))

        val playback = api.getPlayback("item-1", "jwt")

        assertTrue(playback.url!!.startsWith("https://acct.r2.cloudflarestorage.com/"))
        assertTrue(!playback.url!!.contains("r2:abc"))
    }

    @Test
    fun `an unavailable R2 copy is not tried`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Film","sources":[{"kind":"own_cloud","origin_identity":"r2:abc","availability":"unavailable"}]}]}"""))

        val playback = api.getPlayback("item-1", "jwt")

        assertEquals("denied", playback.status)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `returns preparing playback when phone is not available`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Inception","sources":[{"origin_identity":"video-1"}]}]}"""))
        server.enqueue(MockResponse().setBody("""{"devices":[]}"""))

        val playback = api.getPlayback("item-1", "jwt")

        assertEquals("preparing", playback.status)
        assertEquals("Waiting for your phone on this Wi‑Fi", playback.prepareLabel)
    }

    @Test
    fun `returns telegram_not_connected when title is Telegram-only and neither TV nor phone has Telegram`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Inception","sources":[{"kind":"telegram","origin_identity":"tg:1:2","stable_source_key":"tgfile:xyz"}]}]}"""))
        server.enqueue(MockResponse().setBody("""{"devices":[]}"""))

        val playback = api.getPlayback("item-1", "jwt", telegramUrl = { null })

        assertEquals("denied", playback.status)
        assertEquals("telegram_not_connected", playback.failureReason)
        assertEquals("Telegram isn't connected on this TV or your phone.", playback.prepareLabel)
    }

    @Test
    fun `returns phone_replaced when source serving device is revoked`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Inception","sources":[{"origin_identity":"video-1","serving_device_id":"old-phone-id"}]}]}"""))
        server.enqueue(MockResponse().setBody("""{"devices":[{"id":"old-phone-id","kind":"phone","revoked_at":"2026-10-01T00:00:00Z"},{"id":"new-phone-id","kind":"phone","last_lan_host":"192.168.1.50"}]}"""))

        val playback = api.getPlayback("item-1", "jwt")

        assertEquals("denied", playback.status)
        assertEquals("phone_replaced", playback.failureReason)
        assertEquals("This video was on your previous phone install. Add the video again on your phone.", playback.prepareLabel)
    }

    @Test
    fun `returns telegram_not_connected when phone returns 503 telegram_not_signed_in over LAN`() = runBlocking {
        val phone = TestLanCert.phone()
        try {
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"TgClip","sources":[{"kind":"telegram","origin_identity":"tg:1:2","stable_source_key":"tgfile:xyz"}]}]}"""))
            server.enqueue(MockResponse().setBody("""{"devices":[{"id":"phone-1","kind":"phone","last_lan_host":"127.0.0.1","last_lan_port":${phone.port},"lan_cert_sha256":"${TestLanCert.sha256}"}]}"""))
            phone.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"telegram_not_signed_in"}"""))

            val playback = api.getPlayback("item-1", "jwt", lanPin = "cap-tv1", telegramUrl = { null })

            assertEquals("denied", playback.status)
            assertEquals("telegram_not_connected", playback.failureReason)
            assertEquals("Telegram isn't connected on this TV or your phone.", playback.prepareLabel)
        } finally {
            phone.shutdown()
        }
    }

    @Test
    fun `returns telegram_not_connected when the phone answers 503 telegram_not_signed_in through the relay`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"TgClip","sources":[{"kind":"telegram","origin_identity":"tg:1:2","stable_source_key":"tgfile:xyz"}]}]}"""))
        server.enqueue(MockResponse().setBody("""{"devices":[{"id":"phone-1","kind":"phone"}]}"""))
        server.enqueue(MockResponse().setBody("""{"linked":true,"phone_device_id":"phone-1"}"""))
        server.enqueue(MockResponse().setBody("""{"ticket":"rt-1","expires_at":"2099-01-01T00:00:00Z"}"""))
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"telegram_not_signed_in"}"""))

        val playback = api.getPlayback("item-1", "jwt", lanPin = "cap-tv1", telegramUrl = { null })

        assertEquals("telegram_not_connected", playback.failureReason)
        val probe = (1..5).map { server.takeRequest() }.last()
        assertTrue(probe.path!!.startsWith("/relay/v1/p/phone-1/telegram/xyz"))
        assertEquals("bytes=0-0", probe.getHeader("Range"))
    }

    @Test
    fun `any other relay answer still plays through the relay`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"TgClip","sources":[{"kind":"telegram","origin_identity":"tg:1:2","stable_source_key":"tgfile:xyz"}]}]}"""))
        server.enqueue(MockResponse().setBody("""{"devices":[{"id":"phone-1","kind":"phone"}]}"""))
        server.enqueue(MockResponse().setBody("""{"linked":true,"phone_device_id":"phone-1"}"""))
        server.enqueue(MockResponse().setBody("""{"ticket":"rt-1","expires_at":"2099-01-01T00:00:00Z"}"""))
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"phone_busy"}"""))

        val playback = api.getPlayback("item-1", "jwt", lanPin = "cap-tv1", telegramUrl = { null })

        assertEquals("ready", playback.status)
        assertTrue(playback.url!!.contains("/relay/v1/p/phone-1/telegram/xyz"))
    }

    @Test
    fun `maps cloud error codes to specific failure reasons`() = runBlocking {
        // credentials_rejected
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"c1","title":"Cloud1","sources":[{"kind":"own_cloud","origin_identity":"r2:c1"}]}]}"""))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"credentials_rejected"}"""))
        val p1 = api.getPlayback("c1", "jwt")
        assertEquals("denied", p1.status)
        assertEquals("cloud_credentials_rejected", p1.failureReason)

        // source_unavailable
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"c2","title":"Cloud2","sources":[{"kind":"own_cloud","origin_identity":"r2:c2"}]}]}"""))
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"source_unavailable"}"""))
        val p2 = api.getPlayback("c2", "jwt")
        assertEquals("denied", p2.status)
        assertEquals("cloud_disconnected", p2.failureReason)

        // 429
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"c3","title":"Cloud3","sources":[{"kind":"own_cloud","origin_identity":"r2:c3"}]}]}"""))
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":"provider_rate_limited"}"""))
        val p3 = api.getPlayback("c3", "jwt")
        assertEquals("denied", p3.status)
        assertEquals("cloud_limited", p3.failureReason)

        // 500 -> unknown
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"c4","title":"Cloud4","sources":[{"kind":"own_cloud","origin_identity":"r2:c4"}]}]}"""))
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"internal_error"}"""))
        val p4 = api.getPlayback("c4", "jwt")
        assertEquals("denied", p4.status)
        assertEquals("unknown", p4.failureReason)
    }

    @Test
    fun `returns phone_lost_file when phone answers 404 not_in_library`() = runBlocking {
        val phone = TestLanCert.phone()
        try {
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"item-1","title":"Clip","sources":[{"origin_identity":"video-1","serving_device_id":"phone-1"}]}]}"""))
            server.enqueue(MockResponse().setBody("""{"devices":[{"id":"phone-1","kind":"phone","last_lan_host":"127.0.0.1","last_lan_port":${phone.port},"lan_cert_sha256":"${TestLanCert.sha256}"}]}"""))
            phone.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"not_in_library"}"""))

            val playback = api.getPlayback("item-1", "jwt", "capability")

            assertEquals("denied", playback.status)
            assertEquals("phone_lost_file", playback.failureReason)
            assertEquals("This video isn't on your phone. Add the video again on your phone.", playback.prepareLabel)
        } finally {
            phone.shutdown()
        }
    }

    @Test
    fun `marks ingest complete once playback is ready`() {
        val ready = Video(
            id = "video-1",
            addedAtTimestamp = "2026-09-01T12:00:00Z",
            tier = "hot+r2",
            ingestProgress = 100,
            ingestStage = "ready",
        )
        assertTrue(ready.hasCompletedIngest())
        val preparing = ready.copy(tier = "ingesting", ingestProgress = 54, ingestStage = "copying")
        assertTrue(!preparing.hasCompletedIngest())
        val evicted = ready.copy(tier = "evicted", ingestProgress = 100, ingestStage = "ready")
        assertTrue(evicted.hasCompletedIngest())
    }

    @Test
    fun `fetches loading videos list`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"videos":["https://pub-e1061ea99e4c4c17bf26411787d5a160.r2.dev/Italy.mp4","https://pub-e1061ea99e4c4c17bf26411787d5a160.r2.dev/Japan.mp4"]}""",
            ),
        )

        val videos = api.getLoadingVideos("jwt")

        assertEquals(2, videos.size)
        assertEquals("https://pub-e1061ea99e4c4c17bf26411787d5a160.r2.dev/Italy.mp4", videos[0])
        assertEquals("/api/videos/loading-videos", server.takeRequest().path)
    }

    @Test
    fun `extracts household id from a TV token, which has no user`() {
        val token = "eyJhbGciOiJIUzI1NiJ9.eyJzY29wZSI6ICJ0diIsICJkZXZpY2VfaWQiOiAiZGV2LTEiLCAiaG91c2Vob2xkX2lkIjogImhvdXNlLTQyIn0.dummy"
        assertEquals("house-42", extractHouseholdIdFromToken(token))
        assertEquals(null, extractUserIdFromToken(token))
        assertEquals(null, extractHouseholdIdFromToken("not-a-jwt"))
    }

    @Test
    fun `extracts user id from JWT token`() {
        val token = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJ1c2VyLXV1aWQtMTIzNCIsInNjb3BlIjoidHYiLCJzZXNzaW9uSWQiOiJzZXNzaW9uLXV1aWQtNTY3OCJ9.dummy"
        val userId = extractUserIdFromToken(token)
        assertEquals("user-uuid-1234", userId)

        val credential = AccountCredential(sessionId = "session-uuid-5678", token = token)
        assertEquals("user-uuid-1234", credential.effectiveUserId)
    }

    private val libraryBody = """{"items":[{"id":"v1","title":"First","sources":[]}]}"""

    @Test
    fun `a library answered 200 gives the list and its ETag`() = runBlocking {
        server.enqueue(MockResponse().setHeader("ETag", "\"abc\"").setBody(libraryBody))
        val fetch = api.getVideosIfChanged("tv-token", null, "p1", null)
        val changed = fetch as CablegramApi.LibraryFetch.Changed
        assertEquals("\"abc\"", changed.etag)
        assertEquals(listOf("v1"), changed.library.videos.map { it.id })
        val request = server.takeRequest(3, TimeUnit.SECONDS)!!
        assertEquals(null, request.getHeader("If-None-Match"))
        assertEquals("/api/catalog/items?profile_id=p1", request.path)
    }

    @Test
    fun `a 304 keeps the list the TV already has`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(304).setHeader("ETag", "\"abc\""))
        val fetch = api.getVideosIfChanged("tv-token", null, "p1", "\"abc\"")
        assertEquals(CablegramApi.LibraryFetch.NotModified, fetch)
        assertEquals("\"abc\"", server.takeRequest(3, TimeUnit.SECONDS)!!.getHeader("If-None-Match"))
        // A 304 must not cost the device lookup either.
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `an error answer is still an error`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}"""))
        val error = runCatching { runBlocking { api.getVideosIfChanged("tv-token", null, null, "\"abc\"") } }.exceptionOrNull() as ApiException
        assertEquals(401, error.statusCode)
    }

    @Test
    fun `session check returns profile languages without a second request`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"household":{},"profile_languages":[{"id":"p1","ui_language":"de-DE"},{"id":"p2","ui_language":"fa"}]}"""))
        server.enqueue(MockResponse().setBody("""{"household":{}}"""))

        assertEquals(mapOf("p1" to "de-DE", "p2" to "fa"), api.checkSession("tv-token"))
        assertEquals(null, api.checkSession("tv-token"))
        assertEquals("/api/me", server.takeRequest().path)
        assertEquals(2, server.requestCount)
    }
}
