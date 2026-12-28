package app.cablegram.data

import app.cablegram.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.Response

/** Whether [url] is the control plane at [baseUrl] (same host and port), the only source of server time. */
internal fun isControlPlane(url: okhttp3.HttpUrl, baseUrl: String): Boolean {
    val base = baseUrl.toHttpUrlOrNull() ?: return false
    return url.host == base.host && url.port == base.port
}

class CablegramApi(
    baseUrl: String = BuildConfig.API_BASE_URL,
    /** The server chosen at runtime (see [AuthStore.serverUrl]); read on every call so a switch needs no restart. */
    private val serverUrl: (() -> String)? = null,
    // T-net/ANR: short, explicit timeouts so a stalled network fails fast
    // instead of leaving dozens of pending calls to pile up and thrash the
    // (often low-memory) TV process.
    private val client: OkHttpClient = app.cablegram.data.cablegramHttpClient()
        .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .pingInterval(20, java.util.concurrent.TimeUnit.SECONDS)
        // Learn how far this TV's clock is from the server's, so progress queued offline is stamped in server time.
        // Only the control plane's answers count: the same client also asks a phone on the LAN whether it answers,
        // and a phone's clock must not become the TV's idea of server time.
        .addInterceptor { chain ->
            chain.proceed(chain.request()).also { response ->
                if (isControlPlane(response.request.url, serverUrl?.invoke() ?: baseUrl)) ServerClock.shared.observe(response.headers.getDate("Date"))
            }
        }
        .build(),
    /**
     * CAB-48: a URL LibVLC can play for a phone's HTTPS stream. LibVLC cannot pin the phone's certificate, so the app
     * hands it a 127.0.0.1 URL served by a proxy that does; null when there is none.
     */
    private val lanStream: (String) -> String? = { it },
) {
    /** #245: a channel post's photo already on this TV, by title id and message id (see [ChannelPosterCache]). */
    @Volatile var channelPoster: (itemId: String, messageId: Long) -> String? = { _, _ -> null }

    private val initialBaseUrl = baseUrl
    private val baseUrl: String get() = serverUrl?.invoke() ?: initialBaseUrl
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json".toMediaType()

    @Volatile var cachedCapabilities: ServerCapabilities? = null
        private set

    /** `GET /api/server`; an older server without it is treated as hosted. Null when unreachable. */
    suspend fun getServerCapabilities(): ServerCapabilities? = try {
        val request = Request.Builder().url(url("api/server")).get().build()
        val caps = client.newCall(request).execute().use { response ->
            when {
                response.code == 404 -> ServerCapabilities()
                !response.isSuccessful -> null
                else -> json.decodeFromString<ServerCapabilities>(response.body?.string().orEmpty())
            }
        }
        if (caps != null) cachedCapabilities = caps
        caps
    } catch (_: Exception) {
        null
    }

    suspend fun telegramClientCredentials(token: String) =
        app.cablegram.telegram.fetchTelegramClientCredentials(client, baseUrl, token, allowInsecureLocal = true)

    suspend fun getLibraryAds(): LibraryAds = try {
        execute(Request.Builder().url(url("api/ads")).get().build())
    } catch (_: Exception) {
        LibraryAds()
    }

    suspend fun createDeviceSession(deviceName: String, hardwareId: String? = null, ownServer: Boolean = false): DeviceSession {
        val body = json.encodeToString(buildJsonObject {
            put("deviceName", deviceName)
            hardwareId?.let { put("hardwareId", it) }
        })
        val request = Request.Builder()
            .url(url("api/auth/device"))
            .post(body.toRequestBody(jsonMediaType))
            .build()
        val dto = execute<DeviceSessionDto>(request)
        val qr = pairLink(BuildConfig.WEB_APP_BASE, dto.pin, deviceName, ownServer)
        return DeviceSession(
            sessionId = dto.sessionId,
            pairingToken = dto.pairingToken,
            pin = dto.pin,
            qrUrl = qr,
            phoneQrUrl = qr,
            expiresAt = dto.expiresAt,
        )
    }

    /** The address a TV signs in as during a store review, or null when this server isn't offering that (the usual case). */
    suspend fun tvReviewerEmail(): String? = runCatching {
        execute<AuthMethodsDto>(Request.Builder().url(url("api/auth/methods")).get().build()).tvReviewerEmail
    }.getOrNull()

    suspend fun telegramBotMethod(): String? = runCatching {
        execute<AuthMethodsDto>(Request.Builder().url(url("api/auth/methods")).get().build()).telegramBot?.username
    }.getOrNull()

    suspend fun legalVersions(): Pair<String, String> {
        val dto = execute<LegalDocsDto>(Request.Builder().url(url("api/legal")).get().build())
        return dto.terms.version to dto.privacy.version
    }

    suspend fun telegramStart(
        session: DeviceSession,
        termsVersion: String,
        privacyVersion: String,
    ): TelegramStartResult {
        val body = json.encodeToString(buildJsonObject {
            put("session_id", session.sessionId)
            put("pairing_token", session.pairingToken)
            put("accepted", buildJsonObject {
                put("terms_version", termsVersion)
                put("privacy_version", privacyVersion)
            })
            put("age_confirmed", true)
        })
        val dto = execute<TelegramStartDto>(
            Request.Builder().url(url("api/auth/device/telegram-start")).post(body.toRequestBody(jsonMediaType)).build(),
        )
        return TelegramStartResult(dto.id, dto.apiId, dto.apiHash, dto.botUsername, dto.startParam, dto.expiresAt)
    }

    suspend fun telegramStartState(id: String, pairingToken: String): String {
        val dto = execute<TelegramStartStateDto>(
            Request.Builder()
                .url(url("api/auth/device/telegram-start/$id"))
                .header("Authorization", "Pairing $pairingToken")
                .get()
                .build(),
        )
        return dto.state
    }

    suspend fun meOverview(token: String): MeOverview {
        val dto = execute<MeFullDto>(authenticatedRequest("api/me", token).get().build())
        val tv = dto.devices.firstOrNull { it.kind == "tv" }
        return MeOverview(
            email = dto.user?.email,
            telegramUserId = dto.user?.telegramUserId,
            telegramBotLinked = dto.household?.telegramBotLinked == true,
            telegramBotBlocked = dto.household?.telegramBotBlocked == true,
            telegramSection = tv?.telegramSection == true,
            profileLockDisabled = tv?.profileLockDisabled == true,
        )
    }

    suspend fun telegramBotLinkStart(token: String): BotLinkStartResult {
        val dto = execute<BotLinkStartDto>(
            authenticatedRequest("api/telegram/bot/link-start", token).post("{}".toRequestBody(jsonMediaType)).build(),
        )
        return BotLinkStartResult(dto.id, dto.botUsername, dto.startParam, dto.expiresAt)
    }

    suspend fun setTelegramSection(token: String, on: Boolean) {
        val body = json.encodeToString(buildJsonObject { put("on", on) })
        executeNoContent(authenticatedRequest("api/devices/me/telegram-section", token).put(body.toRequestBody(jsonMediaType)).build())
    }

    suspend fun setDeviceProfileLock(token: String, on: Boolean, switchRequestId: String? = null) {
        val body = json.encodeToString(buildJsonObject {
            put("on", on)
            if (switchRequestId != null) put("switch_request_id", switchRequestId)
        })
        executeNoContent(authenticatedRequest("api/devices/me/profile-lock", token).put(body.toRequestBody(jsonMediaType)).build())
    }

    suspend fun deleteAccountTelegramStart(token: String): DeleteTelegramStartResult {
        val dto = execute<DeleteTelegramStartDto>(
            authenticatedRequest("api/account/delete/telegram-start", token).post("{}".toRequestBody(jsonMediaType)).build(),
        )
        return DeleteTelegramStartResult(dto.id, dto.botUsername, dto.startParam, dto.pollToken, dto.expiresAt)
    }

    suspend fun deleteAccountTelegramStatus(id: String, pollToken: String): String {
        val dto = execute<DeleteTelegramStatusDto>(
            Request.Builder()
                .url(url("api/account/delete/telegram-status/$id"))
                .header("Authorization", "Bearer $pollToken")
                .get()
                .build(),
        )
        return dto.status
    }

    /** Claims the session on screen with a store reviewer's code; the usual polling then finishes the pairing. */
    suspend fun reviewerSignIn(session: DeviceSession, email: String, code: String) {
        val body = json.encodeToString(buildJsonObject {
            put("session_id", session.sessionId)
            put("pairing_token", session.pairingToken)
            put("email", email)
            put("code", code)
        })
        executeNoContent(
            Request.Builder().url(url("api/auth/device/reviewer-sign-in")).post(body.toRequestBody(jsonMediaType)).build(),
        )
    }

    suspend fun getPairingStatus(sessionId: String, pairingToken: String): PairingStatus {
        val request = Request.Builder()
            .url(url("api/auth/device/$sessionId"))
            .header("Authorization", "Pairing $pairingToken")
            .get()
            .build()
        val dto = execute<PairingPollDto>(request)
        return PairingStatus(
            status = dto.status,
            token = dto.accessToken,
            sessionId = sessionId,
            // First poll after pairing carries the LAN capability (R-1);
            // the phone's LAN server accepts only this token, not the PIN.
            lanCapability = dto.lanCapability,
        )
    }

    suspend fun getVideos(token: String, lanCapability: String? = null, profileId: String? = null): VideoLibrary {
        // Progress (resume position, Continue Watching) is per profile; without
        // profile_id the catalog carries no progress at all.
        val request = authenticatedRequest(catalogPath(profileId), token).get().build()
        return buildLibrary(execute<CatalogResponse>(request), token, lanCapability)
    }

    /** What a conditional library fetch found. */
    sealed interface LibraryFetch {
        data class Changed(val library: VideoLibrary, val etag: String?) : LibraryFetch
        /** The control plane answered 304: the list the caller already has is current. */
        data object NotModified : LibraryFetch
    }

    /**
     * [getVideos] with If-None-Match, for the TV's periodic sync: an unchanged library costs one small
     * 304 instead of the full list and a device lookup.
     */
    suspend fun getVideosIfChanged(token: String, lanCapability: String?, profileId: String?, etag: String?): LibraryFetch {
        val builder = authenticatedRequest(catalogPath(profileId), token)
        if (!etag.isNullOrBlank()) builder.header("If-None-Match", etag)
        val request = builder.get().build()
        val fetched = withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { response ->
                if (response.code == 304) return@use null
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw decodeApiError(response.code, body, json)
                json.decodeFromString<CatalogResponse>(body) to response.header("ETag")
            }
        } ?: return LibraryFetch.NotModified
        return LibraryFetch.Changed(buildLibrary(fetched.first, token, lanCapability), fetched.second)
    }

    private suspend fun buildLibrary(catalog: CatalogResponse, token: String, lanCapability: String?): VideoLibrary {
        val devices = if (lanCapability.isNullOrBlank()) emptyList() else runCatching {
            execute<MeDto>(authenticatedRequest("api/me", token).get().build()).devices
        }.getOrDefault(emptyList())
        return VideoLibrary(
            videos = catalog.items.map { item ->
                val source = item.sources.firstOrNull { it.isPhoneSource() }
                    ?: item.sources.firstOrNull { it.kind != OWN_CLOUD && !it.originIdentity.isNullOrBlank() }
                    ?: item.sources.firstOrNull()
                val isPrivate = item.sources.any { it.isPrivate }
                // A title named by hand (or not matched) can lack the numbers its file name carries: "Silo.S01E09.mkv".
                val fromFile = if (item.mediaType == "tv" && (item.seasonNumber == null || item.episodeNumber == null)) {
                    item.sources.firstNotNullOfOrNull { episodeFromFileName(it.originFilename) }
                } else null
                val phone = servingPhone(devices, source)
                val localPosterUrl = if (phone != null && !source?.originIdentity.isNullOrBlank()) {
                    lanPosterUrl(phone, "poster/${source?.originIdentity}", lanCapability)
                } else null
                // #245: a library channel post's photo comes first: from this TV's own Telegram, else from the phone
                // that serves the title (it keeps the photo as the title's poster), else the catalog poster below.
                val ownChannelPoster = item.channelPoster?.let { channelPoster(item.id, it.messageId) }
                val phoneChannelPoster = if (item.channelPoster != null && ownChannelPoster == null) {
                    phone?.let { lanPosterUrl(it, "poster/${item.id}", lanCapability) }
                } else null
                val catalogPoster = item.posterUrl ?: localPosterUrl
                Video(
                    id = item.id,
                    title = item.title,
                    // The phone may not know a file's duration; the TV learns it
                    // while playing and reports it with progress.
                    durationSeconds = item.durationSeconds ?: item.progress?.durationSeconds,
                    // A private title's artwork (a frame from the phone, a web page's thumbnail) is
                    // never shown on the TV. Local posters also cover failed uploads.
                    posterUrl = if (isPrivate) null else ownChannelPoster ?: phoneChannelPoster ?: catalogPoster,
                    // The phone may be out of reach: the catalog poster then, rather than none.
                    posterFallbackUrl = if (isPrivate || phoneChannelPoster == null) null else catalogPoster,
                    backdropUrl = if (isPrivate) null else item.backdropUrl,
                    genres = item.genres,
                    director = item.director,
                    releaseYear = item.year ?: item.releaseYear,
                    tmdbId = item.tmdbId,
                    overview = item.overview,
                    matchStatus = item.matchStatus,
                    // A finished title starts from the beginning and leaves Continue Watching.
                    resumePositionSeconds = item.progress?.takeIf { it.state != "completed" }?.positionSeconds,
                    finished = item.progress?.state == "completed",
                    watchedAtMs = item.progress?.updatedAt?.let { at -> runCatching { java.time.OffsetDateTime.parse(at).toInstant().toEpochMilli() }.getOrNull() },
                    mediaType = item.mediaType,
                    seasonNumber = item.seasonNumber ?: fromFile?.first,
                    episodeNumber = item.episodeNumber ?: fromFile?.second,
                    episodeTitle = item.episodeTitle,
                    tier = "hot",
                    ingestStage = "ready",
                    ingestProgress = 100,
                    source = source?.kind,
                    originIdentity = source?.originIdentity,
                    addedAtTimestamp = item.createdAt.orEmpty(),
                    inMyList = item.inMyList,
                    collections = item.collections,
                    isPrivate = isPrivate,
                    sourceKinds = item.sources
                        .filter { it.archiveState != "archived" && it.availability != "unavailable" }
                        .mapNotNull { it.kind }.distinct(),
                    unavailable = item.sources.isNotEmpty() &&
                        item.sources.none { it.archiveState != "archived" && it.availability != "unavailable" },
                )
            },
        )
    }

    private fun catalogPath(profileId: String?) =
        if (profileId.isNullOrBlank()) "api/catalog/items"
        else "api/catalog/items?profile_id=${java.net.URLEncoder.encode(profileId, "UTF-8")}"

    suspend fun getProfiles(token: String): ProfileLibrary =
        execute(authenticatedRequest("api/profiles", token).get().build())

    /** The profile's subtitle look, shared with the phone and other TVs; the server tells them to read it again. */
    suspend fun saveSubtitleStyle(profileId: String, style: app.cablegram.player.SubtitleStyle, token: String) {
        val body = json.encodeToString(buildJsonObject { put("subtitle_style", style.toJson()) })
        executeNoContent(authenticatedRequest("api/profiles/$profileId/subtitle-style", token).patch(body.toRequestBody(jsonMediaType)).build())
    }

    suspend fun createProfile(name: String, token: String) {
        val body = json.encodeToString(buildJsonObject { put("name", name); put("profileType", "adult") })
        executeNoContent(authenticatedRequest("api/profiles", token).post(body.toRequestBody(jsonMediaType)).build())
    }

    suspend fun requestProfileSwitch(profileId: String, deviceName: String, token: String): ProfileSwitchRequest {
        val body = json.encodeToString(buildJsonObject { put("profileId", profileId); put("deviceName", deviceName) })
        return execute(authenticatedRequest("api/profiles/switch-requests", token).post(body.toRequestBody(jsonMediaType)).build())
    }

    suspend fun getProfileSwitchRequest(requestId: String, token: String): ProfileSwitchRequest =
        execute(authenticatedRequest("api/profiles/switch-requests/$requestId", token).get().build())

    /** The viewer stopped waiting for a phone to allow the profile. */
    suspend fun cancelProfileSwitch(requestId: String, token: String) =
        executeNoContent(authenticatedRequest("api/profiles/switch-requests/$requestId/cancel", token).post("{}".toRequestBody(jsonMediaType)).build())

    /** R-4 / FR-008: verify a profile PIN before the TV attaches to it. */
    /** Returns the HTTP status: 2xx unlocked, 403 wrong PIN, 429 locked out after too many tries. */
    suspend fun unlockProfile(profileId: String, pin: String, token: String): Int {
        val body = json.encodeToString(buildJsonObject { put("pin", pin) })
        val request = authenticatedRequest("api/profiles/$profileId/unlock", token)
            .post(body.toRequestBody(jsonMediaType))
            .build()
        return withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { it.code }
        }
    }

    // ---- Telegram as cloud storage (spec 004, contracts/telegram-link.md) ----

    suspend fun telegramLink(token: String): TelegramLinkDto =
        execute(authenticatedRequest("api/telegram/link", token).get().build())

    /**
     * An iPhone-only household has no Cablegram phone app to link Telegram, so a TV that signed in by its own
     * QR code links it. The server accepts this only while the household has no link (403 otherwise).
     */
    /** [replace]: the newest connection wins, so a Home TV's Telegram account replaces the household's other one. */
    suspend fun putTelegramLink(token: String, telegramUserId: Long, displayName: String, libraryChatId: Long, replace: Boolean = false): TelegramLinkDto {
        val body = json.encodeToString(buildJsonObject {
            put("telegram_user_id", telegramUserId)
            put("display_name", displayName)
            put("library_chat_id", libraryChatId)
            if (replace) put("replace", true)
        })
        return execute(authenticatedRequest("api/telegram/link", token).put(body.toRequestBody(jsonMediaType)).build())
    }

    /** Offers this TV's Telegram login link to the household phone; returns the request id. */
    suspend fun postTelegramTvLogin(token: String, loginLink: String): String {
        val body = json.encodeToString(buildJsonObject { put("login_link", loginLink) })
        val response: TelegramTvLoginDto = execute(authenticatedRequest("api/telegram/tv-logins", token).post(body.toRequestBody(jsonMediaType)).build())
        return response.requestId
    }

    suspend fun telegramTvLoginState(token: String, requestId: String): TelegramTvLoginStateDto =
        execute(authenticatedRequest("api/telegram/tv-logins/$requestId", token).get().build())

    /** Asks the household phone to type the Telegram password; it is sealed to [publicKey], so only this TV can read it. */
    suspend fun postTelegramPasswordRequest(token: String, publicKey: String, hint: String): String {
        val body = json.encodeToString(buildJsonObject {
            put("public_key", publicKey)
            if (hint.isNotBlank()) put("hint", hint.take(200))
        })
        val response: TelegramTvLoginDto = execute(authenticatedRequest("api/telegram/tv-password-requests", token).post(body.toRequestBody(jsonMediaType)).build())
        return response.requestId
    }

    /** Withdraws a password request this TV no longer needs, so the phone's notification goes away. */
    suspend fun cancelTelegramPasswordRequest(token: String, requestId: String) =
        executeNoContent(authenticatedRequest("api/telegram/tv-password-requests/$requestId", token).delete().build())

    /** The sealed password arrives here exactly once, in the answer where [TelegramPasswordRequestDto.state] is "delivered". */
    suspend fun telegramPasswordRequest(token: String, requestId: String): TelegramPasswordRequestDto =
        execute(authenticatedRequest("api/telegram/tv-password-requests/$requestId", token).get().build())

    /** Phones waiting for this Home TV to approve their Telegram QR login (spec 004 FR-023). */
    suspend fun pendingPhoneLogins(token: String): List<PendingPhoneLoginDto> =
        execute<PendingPhoneLoginsDto>(authenticatedRequest("api/telegram/phone-logins/pending", token).get().build()).requests

    /** [error] must be a Telegram error name, never free text. */
    suspend fun postPhoneLoginResult(token: String, requestId: String, outcome: String, error: String? = null) {
        val body = json.encodeToString(buildJsonObject {
            put("outcome", outcome)
            error?.let { put("error", it) }
        })
        executeNoContent(authenticatedRequest("api/telegram/phone-logins/$requestId/result", token).post(body.toRequestBody(jsonMediaType)).build())
    }

    /** Registers a video from the household's library channel (spec 004 T007); idempotent by file. */
    suspend fun registerTelegramVideo(token: String, video: app.cablegram.telegram.TgVideo) {
        val body = json.encodeToString(buildJsonObject {
            put("source_kind", "telegram")
            put("origin_filename", video.fileName.ifBlank { "Telegram video ${video.messageId}" })
            put("origin_identity", app.cablegram.telegram.TelegramLibrarySync.originIdentity(video))
            put("stable_source_key", app.cablegram.telegram.TelegramLibrarySync.stableKey(video))
            if (video.file.size > 0) put("bytes_total", video.file.size)
            if (video.mimeType.isNotBlank()) put("playback_mime", video.mimeType.take(100))
            if (video.durationSeconds > 0) put("duration_seconds", video.durationSeconds)
            app.cablegram.telegram.TelegramLibrarySync.title(video)?.let { put("title", it) }
        })
        executeNoContent(authenticatedRequest("api/catalog/items", token).post(body.toRequestBody(jsonMediaType)).build())
    }

    suspend fun reconcileTelegramVideos(token: String, present: Set<String>) {
        val body = json.encodeToString(buildJsonObject {
            put("present", kotlinx.serialization.json.JsonArray(present.map { kotlinx.serialization.json.JsonPrimitive(it) }))
        })
        executeNoContent(authenticatedRequest("api/catalog/sources/telegram/reconcile", token).post(body.toRequestBody(jsonMediaType)).build())
    }

    /** TMDB references found in the library channel for its videos (CAB-60). */
    suspend fun postTelegramHints(token: String, hints: List<app.cablegram.telegram.TgTmdbHint>) {
        val body = json.encodeToString(buildJsonObject {
            put("hints", kotlinx.serialization.json.JsonArray(hints.map { hint ->
                buildJsonObject {
                    put("stable_source_key", "tgfile:${hint.uniqueId}")
                    put("tmdb_type", hint.tmdbType)
                    put("tmdb_id", hint.tmdbId)
                    if (hint.season != null && hint.episode != null) {
                        put("season_number", hint.season)
                        put("episode_number", hint.episode)
                    }
                    // #245: the post's own details; the server then needs no TMDB call for this video.
                    hint.card?.let { card ->
                        put("card", buildJsonObject {
                            put("title", card.title)
                            card.year?.let { put("year", it) }
                            if (card.genres.isNotEmpty()) put("genres", kotlinx.serialization.json.JsonArray(card.genres.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                            card.runtimeMinutes?.let { put("runtime_minutes", it) }
                            card.overview?.let { put("overview", it) }
                        })
                    }
                    hint.posterMessageId?.let { put("poster_message_id", it) }
                }
            }))
        })
        executeNoContent(authenticatedRequest("api/catalog/sources/telegram/hints", token).post(body.toRequestBody(jsonMediaType)).build())
    }

    suspend fun telegramLogoutAck(token: String) {
        executeNoContent(authenticatedRequest("api/telegram/logout-ack", token).post("{}".toRequestBody(jsonMediaType)).build())
    }

    /** A cheap authenticated call: fails with 401 once this TV's session is revoked or its account deleted (CAB-37). */
    /** Throws on a rejected session; returns each profile's effective UI language (null from servers before languages). */
    suspend fun checkSession(token: String): Map<String, String>? =
        execute<MeSessionDto>(authenticatedRequest("api/me", token).get().build())
            .profileLanguages?.associate { it.id to it.uiLanguage }

    /** CAB-67: minutes an approved profile of this account stays open without use on a shared TV (default 240). */
    suspend fun sharedTvIdleMinutes(token: String): Int =
        execute<MeHouseholdDto>(authenticatedRequest("api/me", token).get().build()).household?.sharedTvIdleMinutes ?: 240

    /** Revokes this TV's own device on the control plane (best effort on unpair). */
    suspend fun revokeSelf(token: String) {
        executeNoContent(authenticatedRequest("api/devices/self", token).delete().build())
    }

    suspend fun getCommands(token: String): TvCommandLibrary =
        execute(authenticatedRequest("api/control/commands?delivery=ack", token).get().build())

    /** CAB-57: what the player is doing, for the phone's remote. */
    suspend fun reportPlayback(report: PlaybackReport, token: String) {
        val body = json.encodeToString(buildJsonObject {
            put("state", report.state)
            report.videoId?.let { put("video_id", it) }
            report.originId?.let { put("origin_id", it) }
            report.positionMs?.let { put("position_ms", it) }
            report.volume?.let { put("volume", it.coerceIn(0, 100)) }
            report.subtitle?.let { put("subtitle", it.toJson(withDelay = true)) }
            report.subtitleTracks?.let { tracks -> put("subtitle_tracks", buildJsonArray { tracks.take(40).forEach { add(it.toJson(withDelay = false)) } }) }
            put("seq", report.seq)
        })
        executeNoContent(authenticatedRequest("api/control/playback", token).put(body.toRequestBody(jsonMediaType)).build())
    }

    suspend fun completeCommand(commandId: String, token: String) {
        executeNoContent(authenticatedRequest("api/control/commands/$commandId/complete", token).post("{}".toRequestBody(jsonMediaType)).build())
    }

    suspend fun rejectCommand(commandId: String, reason: String, token: String) {
        val body = json.encodeToString(buildJsonObject { put("reason", reason) })
        executeNoContent(authenticatedRequest("api/control/commands/$commandId/reject", token).post(body.toRequestBody(jsonMediaType)).build())
    }

    /** Opens the low-latency TV command channel. Completion is sent by the
     * caller only after the command has been dispatched to the TV UI/player. */
    fun openCommandSocket(
        token: String,
        onCommand: (TvCommand) -> Unit,
        onClosed: (WebSocket) -> Unit,
        onReady: () -> Unit = {},
        onReceipt: (String) -> Unit = {},
        /** The server's hint that something this TV shows changed: a scope and, for My List, a profile. Never data. */
        onChanged: (scope: String, profileId: String?) -> Unit = { _, _ -> },
    ): WebSocket {
        val socketUrl = url("api/control/commands/socket")
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://")
        val request = Request.Builder().url(socketUrl).header("Authorization", "Bearer $token").build()
        return client.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val root = json.parseToJsonElement(text).jsonObject
                    when (root["type"]?.jsonPrimitive?.content) {
                        "command" -> onCommand(json.decodeFromJsonElement<TvCommand>(root.getValue("command")))
                        "ready" -> onReady()
                        "receipt" -> onReceipt(root.getValue("id").jsonPrimitive.content)
                        "changed" -> root["scope"]?.jsonPrimitive?.contentOrNull?.let { scope ->
                            onChanged(scope, root["profileId"]?.jsonPrimitive?.contentOrNull)
                        }
                    }
                }.onFailure { webSocket.close(1008, "invalid_message") }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = onClosed(webSocket)
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = onClosed(webSocket)
        })
    }

    internal fun commandTransport(): CommandTransport = object : CommandTransport {
        override fun connect(token: String, onReady: () -> Unit, onCommand: (TvCommand) -> Unit,
                             onReceipt: (String) -> Unit, onClosed: () -> Unit,
                             onChanged: (String, String?) -> Unit): CommandConnection {
            val socket = openCommandSocket(token, onCommand, { onClosed() }, onReady, onReceipt, onChanged)
            return object : CommandConnection {
                override fun send(text: String) = socket.send(text)
                override fun close() { socket.cancel() }
            }
        }
        override suspend fun poll(token: String) = getCommands(token).commands
        override suspend fun result(token: String, record: CommandRecord) {
            if (record.status == "complete") completeCommand(record.command.id, token)
            else rejectCommand(record.command.id, record.reason ?: "unsupported_command", token)
        }
    }

    suspend fun reportPlaybackState(
        videoId: String?, positionSeconds: Int, durationSeconds: Int?, isPlaying: Boolean,
        volume: Int, muted: Boolean, engine: String? = null, token: String,
        profileId: String? = null,
    ) {
        val activeVideoId = videoId?.takeIf { it.isNotBlank() } ?: return
        // R-3: playback states ride the progress endpoint as state changes, so
        // pause/stop/completed are persisted, not just playing positions.
        val state = when {
            isPlaying -> "playing"
            positionSeconds > 0 && durationSeconds != null && durationSeconds > 0 &&
                positionSeconds >= durationSeconds * 95 / 100 -> "completed"
            else -> "paused"
        }
        runCatching {
            updateProgress(
                videoId = activeVideoId,
                positionSeconds = positionSeconds,
                token = token,
                profileId = profileId,
                state = state,
                durationSeconds = durationSeconds,
            )
        }
    }

    suspend fun attachProfile(profileId: String, token: String) {}

    suspend fun detachProfile(profileId: String, token: String) {}

    /** A saved, already-synchronized subtitle travels with the playback whichever path carries the video. */
    suspend fun getPlayback(
        videoId: String,
        token: String,
        lanPin: String? = null,
        onStatus: (String) -> Unit = {},
        onAwaitingApproval: () -> Unit = {},
        telegramUrl: suspend (String) -> String? = { null },
        telegramPhoneId: () -> String? = { null },
        /** Spec 006: the local stream for a cloud copy that needs a header (Google Drive); see [resolvePlayback]. */
        cloudStream: (url: String, headers: Map<String, String>) -> String? = { _, _ -> null },
    ): PlaybackResponse {
        val playback = resolvePlayback(videoId, token, lanPin, onStatus, onAwaitingApproval, telegramUrl, telegramPhoneId, cloudStream)
        if (cachedCapabilities?.features?.subtitles == false) return playback
        if (playback.status != "ready" || playback.subtitles.isNotEmpty()) return playback
        val subtitles = runCatching { fetchSmartSubtitles(videoId, token) }.getOrDefault(emptyList())
        return if (subtitles.isEmpty()) playback else playback.copy(subtitles = subtitles)
    }

    /** Saved Cablegram subtitle tracks for [videoId], already synchronized. */
    suspend fun fetchSmartSubtitles(videoId: String, token: String): List<SubtitleTrack> = fetchSubtitlePlayback(videoId, token).subtitles

    /** The saved Cablegram subtitles and the timing fixes for tracks inside the file. */
    suspend fun fetchSubtitlePlayback(videoId: String, token: String): SubtitlePlaybackResponse {
        if (cachedCapabilities?.features?.subtitles == false) return SubtitlePlaybackResponse()
        return execute(authenticatedRequest("api/subtitles/playback/item/$videoId", token).get().build())
    }

    private suspend fun resolvePlayback(
        videoId: String,
        token: String,
        lanPin: String? = null,
        onStatus: (String) -> Unit = {},
        onAwaitingApproval: () -> Unit = {},
        /** Spec 004: a local URL for a `tg:<chat>:<message>` source through this TV's Telegram, or null. */
        telegramUrl: suspend (String) -> String? = { null },
        /** The phone that can stream Telegram titles to this TV (spec 004 US8); null when unknown. */
        telegramPhoneId: () -> String? = { null },
        /**
         * Spec 006: a local URL that plays [url] with [headers] for a player that cannot send them (LibVLC), or null when
         * there is none. Used only for a cloud copy that needs a header (Google Drive).
         */
        cloudStream: (url: String, headers: Map<String, String>) -> String? = { _, _ -> null },
    ): PlaybackResponse {
        val catalog = execute<CatalogResponse>(authenticatedRequest("api/catalog/items", token).get().build())
        val item = catalog.items.firstOrNull { it.id == videoId }
            ?: throw IllegalStateException("Video is not available")

        // T075 / R-5 (Constitution VI): a private item MUST NOT start streaming
        // until the authorized phone approves this exact attempt. No approval →
        // no URL, regardless of LAN availability or cached media.
        if (item.sources.any { it.isPrivate }) {
            return privatePlaybackFlow(videoId, item.title, null, token, lanPin, onStatus, onAwaitingApproval, cloudStream)
        }

        if (item.sources.any { it.kind == "web" }) {
            onStatus("Refreshing the original video link…")
            return resolveWebPlayback(videoId, token)
        }

        // Spec 004 FR-008: phone over Wi‑Fi, then Telegram, then the relay. Telegram needs neither the
        // phone nor its mobile data.
        val telegramSource = item.sources.firstOrNull {
            it.kind == "telegram" && it.availability != "unavailable" && !it.originIdentity.isNullOrBlank()
        }
        val telegram = telegramSource?.originIdentity?.let { telegramUrl(it) }
        // runCatching: unit tests run without android.util.Log.
        runCatching { PairLog.i("Playback sources: ${item.sources.joinToString { it.kind + "/" + (it.availability ?: "-") }}; telegram on TV: ${if (telegramSource == null) "no source" else if (telegram == null) "none" else "yes"}") }
        // A phone copy that was freed up after Save to Telegram (archived, unavailable) is not a source to try.
        val source = item.sources.firstOrNull {
            it.isPhoneSource() && it.archiveState != "archived" && it.availability != "unavailable"
        }
        // Spec 005: a copy in the household's own R2 bucket. The control plane turns it into a short-lived
        // presigned URL, so playback needs neither the phone nor the relay.
        val hasR2 = item.sources.any { it.kind == OWN_CLOUD && it.availability != "unavailable" && it.archiveState != "archived" }
        // Spec 006: for Google Drive the answer also carries the bearer header and a short expiry, so the whole response is kept.
        var ownCloudLooked = false
        var ownCloudFound: PlaybackResponse? = null
        var ownCloudLimited = false
        var ownCloudFailureReason: String? = null
        val ownCloud: suspend () -> PlaybackResponse? = {
            if (!ownCloudLooked) {
                ownCloudLooked = true
                ownCloudFound = try {
                    resolveWebPlayback(videoId, token).takeIf { it.status == "ready" && it.url != null }
                        ?.let { withLocalCloudStream(it, cloudStream) }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: ApiException) {
                    if (failure.statusCode in 500..599) {
                        ownCloudFailureReason = "unknown"
                    } else when (failure.error) {
                        "429", "provider_rate_limited" -> {
                            ownCloudLimited = true
                            ownCloudFailureReason = "cloud_limited"
                        }
                        "credentials_rejected" -> ownCloudFailureReason = "cloud_credentials_rejected"
                        "source_unavailable" -> ownCloudFailureReason = "cloud_disconnected"
                        else -> {
                            if (failure.statusCode == 429) {
                                ownCloudLimited = true
                                ownCloudFailureReason = "cloud_limited"
                            } else {
                                ownCloudFailureReason = "unknown"
                            }
                        }
                    }
                    null
                } catch (_: Exception) {
                    ownCloudFailureReason = "unknown"
                    null
                }
            }
            ownCloudFound
        }
        val cloudNotice = { reason: String, label: String ->
            PlaybackResponse(
                status = "denied",
                failureReason = reason,
                prepareLabel = label,
                title = item.title,
                posterUrl = item.posterUrl,
            )
        }
        val limitedNotice = {
            cloudNotice(
                "cloud_limited",
                "Your cloud storage is limiting downloads of this video. Try again in a little while.",
            )
        }
        if (source == null && hasR2) {
            val phoneResolver: (suspend () -> String?)? = if (telegramSource != null) {
                { runCatching { telegramThroughPhone(token, item, telegramSource, telegramPhoneId(), lanPin)?.url }.getOrNull() }
            } else null
            ownCloud()?.let {
                return it.copy(
                    title = item.title,
                    posterUrl = item.posterUrl,
                    fallbackUrl = telegram,
                    fallbackResolver = if (telegram == null) phoneResolver else null,
                )
            }
            if (telegram != null) {
                return PlaybackResponse(
                    status = "ready",
                    url = telegram,
                    title = item.title,
                    posterUrl = item.posterUrl,
                    fallbackResolver = phoneResolver,
                )
            }
            if (telegramSource != null) {
                val viaPhone = telegramThroughPhone(token, item, telegramSource, telegramPhoneId(), lanPin)
                if (viaPhone != null) return viaPhone
                return PlaybackResponse(
                    status = "denied",
                    failureReason = "telegram_not_connected",
                    prepareLabel = "Telegram isn't connected on this TV or your phone.",
                    title = item.title,
                    posterUrl = item.posterUrl,
                )
            }
            val reason = ownCloudFailureReason ?: "cloud_disconnected"
            val label = when (reason) {
                "cloud_limited" -> "Your cloud storage is limiting downloads of this video. Try again in a little while."
                "cloud_credentials_rejected" -> "Your cloud storage credentials were rejected. Reconnect your storage on your phone."
                "cloud_disconnected" -> "Your cloud storage is disconnected. Reconnect your storage on your phone."
                else -> "This video can't play right now."
            }
            return cloudNotice(reason, label)
        }
        if (source == null) {
            // No Telegram session on this TV (temporary TV, or not signed in yet): the phone streams it.
            val viaPhone = if (telegram == null && telegramSource != null) telegramThroughPhone(token, item, telegramSource, telegramPhoneId(), lanPin) else null
            return if (viaPhone != null) {
                viaPhone
            } else if (telegram != null) {
                // If Telegram stalls on this TV, the phone's own Telegram session can carry the rest; found only then.
                val resolver: (suspend () -> String?)? = if (telegramSource != null) {
                    { runCatching { telegramThroughPhone(token, item, telegramSource, telegramPhoneId(), lanPin)?.url }.getOrNull() }
                } else null
                PlaybackResponse(status = "ready", url = telegram, title = item.title, posterUrl = item.posterUrl, fallbackResolver = resolver)
            } else {
                PlaybackResponse(
                    status = "denied",
                    failureReason = if (telegramSource != null) "telegram_not_connected" else (ownCloudFailureReason ?: "unknown"),
                    prepareLabel = if (telegramSource == null) "This video is not available"
                    else "Telegram isn't connected on this TV or your phone.",
                    title = item.title,
                    posterUrl = item.posterUrl,
                )
            }
        }
        val identity = source.originIdentity
        val me = execute<MeDto>(authenticatedRequest("api/me", token).get().build())
        val phoneReplaced = source.servingDeviceId != null &&
            me.devices.any { it.kind == "phone" && it.id == source.servingDeviceId && !it.revokedAt.isNullOrBlank() }
        if (phoneReplaced) {
            if (hasR2) {
                ownCloud()?.let { return it.copy(title = item.title, posterUrl = item.posterUrl, fallbackUrl = telegram) }
                if (ownCloudLimited && telegram == null) return limitedNotice()
            }
            if (telegram != null) {
                return PlaybackResponse(status = "ready", url = telegram, title = item.title, posterUrl = item.posterUrl)
            }
            return PlaybackResponse(
                status = "denied",
                failureReason = "phone_replaced",
                prepareLabel = "This video was on your previous phone install. Add the video again on your phone.",
                title = item.title,
                posterUrl = item.posterUrl,
            )
        }
        val phone = servingPhone(me.devices, source)
        val host = phone?.lastLanHost
        var phoneLostFile = false
        if (phone != null && !identity.isNullOrBlank()) {
            // LAN first; the relay carries the same request when the phone isn't reachable here.
            val lanRes = if (!host.isNullOrBlank()) lanStreamResult(phone, "media/$identity", lanPin) else LanStreamResult.Unreachable
            val lan = when (lanRes) {
                is LanStreamResult.Ready -> lanRes.url
                is LanStreamResult.Rejected -> {
                    if (lanRes.code == 404 && lanRes.error == "not_in_library") phoneLostFile = true
                    null
                }
                is LanStreamResult.Unreachable -> null
            }
            val relay = if (!phoneLostFile) relayUrl(phone, "media/$identity", lanPin, null, token) else null
            // Spec 005: LAN, then the user's R2 bucket, then the relay. R2 beats the relay because it
            // costs the phone's mobile data and Cablegram's relay quota nothing.
            if (lan == null && hasR2) {
                ownCloud()?.let {
                    return it.copy(title = item.title, posterUrl = item.posterUrl, fallbackUrl = telegram ?: relay)
                }
            }
            val primary = lan ?: relay
            if (primary != null) {
                return PlaybackResponse(
                    status = "ready",
                    url = primary,
                    title = item.title,
                    posterUrl = item.posterUrl,
                    fallbackUrl = if (lan != null) telegram ?: (if (hasR2) null else relay) else telegram,
                    // Looked up only if the LAN stalls: the cloud copy first, the relay when it cannot be reached. A fallback is a
                    // bare URL and must not carry a cloud token: Drive is used through the local CloudStreamServer URL, which holds
                    // the token itself, and a copy that would still need a header is skipped.
                    fallbackResolver = if (lan != null && telegram == null && hasR2) ({ ownCloud()?.takeIf { it.headers.isEmpty() }?.url ?: relay }) else null,
                )
            }
        }
        if (phoneLostFile) {
            if (hasR2) {
                ownCloud()?.let { return it.copy(title = item.title, posterUrl = item.posterUrl, fallbackUrl = telegram) }
                if (ownCloudLimited && telegram == null) return limitedNotice()
            }
            if (telegram != null) {
                return PlaybackResponse(status = "ready", url = telegram, title = item.title, posterUrl = item.posterUrl)
            }
            return PlaybackResponse(
                status = "denied",
                failureReason = "phone_lost_file",
                prepareLabel = "This video isn't on your phone. Add the video again on your phone.",
                title = item.title,
                posterUrl = item.posterUrl,
            )
        }
        // No phone to ask on this Wi‑Fi and no relay: the bucket still has it.
        if (hasR2) {
            ownCloud()?.let { return it.copy(title = item.title, posterUrl = item.posterUrl, fallbackUrl = telegram) }
            if (ownCloudLimited && telegram == null) return limitedNotice()
            if (ownCloudFailureReason != null && telegram == null && telegramSource == null) {
                val label = when (ownCloudFailureReason) {
                    "cloud_limited" -> "Your cloud storage is limiting downloads of this video. Try again in a little while."
                    "cloud_credentials_rejected" -> "Your cloud storage credentials were rejected. Reconnect your storage on your phone."
                    "cloud_disconnected" -> "Your cloud storage is disconnected. Reconnect your storage on your phone."
                    else -> "This video can't play right now."
                }
                return cloudNotice(ownCloudFailureReason!!, label)
            }
        }
        if (telegram != null) {
            return PlaybackResponse(status = "ready", url = telegram, title = item.title, posterUrl = item.posterUrl)
        }
        if (telegramSource != null) {
            val viaPhone = telegramThroughPhone(token, item, telegramSource, telegramPhoneId(), lanPin)
            if (viaPhone != null) return viaPhone
            return PlaybackResponse(
                status = "denied",
                failureReason = "telegram_not_connected",
                prepareLabel = "Telegram isn't connected on this TV or your phone.",
                title = item.title,
                posterUrl = item.posterUrl,
            )
        }
        return PlaybackResponse(
            status = "preparing",
            prepareStage = PHONE_OFFLINE_STAGE,
            prepareLabel = "Waiting for your phone on this Wi‑Fi",
            title = item.title,
            posterUrl = item.posterUrl,
        )
    }

    /**
     * T075: request a one-time approval for this playback attempt, then poll
     * until the phone approves (→ redeem token, return ready URL) or denies /
     * expires (→ denied state; TV MUST NOT start playback).
     */
    private suspend fun privatePlaybackFlow(
        videoId: String,
        title: String?,
        posterUrl: String?,
        token: String,
        lanPin: String?,
        onStatus: (String) -> Unit = {},
        onAwaitingApproval: () -> Unit = {},
        cloudStream: (String, Map<String, String>) -> String? = { _, _ -> null },
    ): PlaybackResponse {
        val request = runCatching {
            val body = json.encodeToString(buildJsonObject { put("media_item_id", videoId) })
            execute<GrantRequestDto>(
                authenticatedRequest("api/playback/private-approvals", token)
                    .post(body.toRequestBody(jsonMediaType)).build(),
            )
        }.getOrNull() ?: return PlaybackResponse(
            status = "denied",
            prepareLabel = "The control service is unreachable right now — try again in a moment",
            title = title,
            posterUrl = posterUrl,
        )
        val attemptId = request.attemptId
        onStatus("Waiting for your phone to approve. Tap Allow once in the Cablegram phone notification.")
        onAwaitingApproval()
        var settled = false
        try {
            return awaitApproval(attemptId, videoId, title, posterUrl, token, lanPin, cloudStream).also { settled = it.status == "ready" || it.prepareLabel == DENIED_LABEL }
        } finally {
            // Timed out or the viewer left: withdraw the request so phones stop
            // offering an approval nobody is waiting for.
            if (!settled) withContext(kotlinx.coroutines.NonCancellable) {
                runCatching {
                    executeNoContent(
                        authenticatedRequest("api/playback/private-approvals/$attemptId/cancel", token)
                            .post("{}".toRequestBody(jsonMediaType)).build(),
                    )
                }
            }
        }
    }

    private suspend fun awaitApproval(
        attemptId: String,
        videoId: String,
        title: String?,
        posterUrl: String?,
        token: String,
        lanPin: String?,
        cloudStream: (String, Map<String, String>) -> String? = { _, _ -> null },
    ): PlaybackResponse {
        var waited = 0
        while (waited < GRANT_WAIT_SECONDS * 1000) {
            delay(2000)
            waited += 2000
            val status = runCatching {
                execute<GrantStatusDto>(
                    authenticatedRequest("api/playback/private-approvals/$attemptId", token).get().build(),
                ).status
            }.getOrNull()
            when (status) {
                "approved" -> {
                    val current = execute<CatalogResponse>(authenticatedRequest("api/catalog/items", token).get().build())
                        .items.firstOrNull { it.id == videoId }
                    if (current?.sources?.any { it.kind == "web" || it.kind == "cloud_object" } == true) {
                        return resolveWebPlayback(videoId, token, attemptId)
                    }
                    // Spec 006: as for any title, the phone over Wi-Fi comes before the household's own cloud (R2, Drive),
                    // which costs internet bandwidth and the provider's download limits. One approval opens one path only,
                    // so the phone is checked before the approval is spent: the cloud copy is used when it doesn't answer.
                    val phoneSource = current?.sources?.firstOrNull {
                        it.isPhoneSource() && it.archiveState != "archived" && it.availability != "unavailable"
                    }
                    val hasOwnCloud = current?.sources?.any {
                        it.kind == OWN_CLOUD && it.availability != "unavailable" && it.archiveState != "archived"
                    } == true
                    var devices: List<DeviceHintDto>? = null
                    suspend fun devices() = devices ?: execute<MeDto>(authenticatedRequest("api/me", token).get().build()).devices.also { devices = it }
                    val phoneOnLan = phoneSource?.let { servingPhone(devices(), it) }
                    if (hasOwnCloud && (phoneOnLan == null || !answersOnLan(phoneOnLan))) {
                        // A private title in Google Drive needs the local stream too, or the player reaches Drive without its header.
                        return withLocalCloudStream(resolveWebPlayback(videoId, token, attemptId), cloudStream)
                    }
                    val source = phoneSource ?: current?.sources?.firstOrNull { it.kind != OWN_CLOUD && !it.originIdentity.isNullOrBlank() }
                    val identity = source?.originIdentity ?: return deniedPlayback(title, posterUrl)
                    val phone = phoneOnLan ?: servingPhone(devices(), source) ?: return deniedPlayback(title, posterUrl)
                    // Consume this approval once and get the pass the phone
                    // requires before it streams a private title.
                    val pass = runCatching {
                        execute<LanPassDto>(
                            authenticatedRequest("api/playback/private-approvals/$attemptId/start", token)
                                .post("{}".toRequestBody(jsonMediaType)).build(),
                        )
                    }.getOrNull() ?: return PlaybackResponse(
                        status = "denied",
                        prepareLabel = "This approval was already used or expired. Start playback again on the TV.",
                        title = title,
                        posterUrl = posterUrl,
                    )
                    val lan = phone.lastLanHost?.takeIf { it.isNotBlank() }?.let { lanStreamUrl(phone, "media/$identity", lanPin, pass.lanPass) }
                    val relay = relayUrl(phone, "media/$identity", lanPin, pass.lanPass, token)
                    return PlaybackResponse(
                        status = "ready",
                        url = lan ?: relay ?: return deniedPlayback(title, posterUrl),
                        title = title,
                        posterUrl = posterUrl,
                        attemptId = attemptId,
                        fallbackUrl = if (lan != null) relay else null,
                    )
                }
                "denied", "consumed", "expired" -> return PlaybackResponse(
                    status = "denied",
                    prepareLabel = when (status) {
                        "denied" -> DENIED_LABEL
                        else -> "This request expired. Start playback again on the TV."
                    },
                    title = title,
                    posterUrl = posterUrl,
                )
                // pending → KEEP polling this same attempt (do NOT return:
                // returning would make the outer loop create a brand-new
                // approval attempt every few seconds → notification flood).
                // The label is reported by the caller's Resolving screen.
            }
        }
        return PlaybackResponse(
            status = "denied",
            prepareLabel = "No approval came in time. Start playback again when your phone is nearby.",
            title = title,
            posterUrl = posterUrl,
        )
    }

    private suspend fun resolveWebPlayback(videoId: String, token: String, attemptId: String? = null): PlaybackResponse {
        val body = json.encodeToString(buildJsonObject {
            put("media_item_id", videoId)
            attemptId?.let { put("attempt_id", it) }
        })
        return execute(
            authenticatedRequest("api/playback/resolve", token)
                .post(body.toRequestBody(jsonMediaType))
                .build(),
        )
    }

    /**
     * A bearer header the player cannot send (LibVLC, Google Drive) is added by the TV's local stream instead, so the token
     * stays out of the URL. Anything else, including a web title's Referer or User-Agent, is left as the server sent it.
     */
    private fun withLocalCloudStream(resolved: PlaybackResponse, cloudStream: (String, Map<String, String>) -> String?): PlaybackResponse {
        val url = resolved.url ?: return resolved
        if (resolved.headers.keys.none { it.equals("Authorization", ignoreCase = true) }) return resolved
        val local = cloudStream(url, resolved.headers) ?: return resolved
        return resolved.copy(url = local, headers = emptyMap())
    }

    private fun deniedPlayback(title: String?, posterUrl: String?) = PlaybackResponse(
        status = "denied",
        prepareLabel = "Playback wasn't approved on the phone",
        title = title,
        posterUrl = posterUrl,
    )

    private companion object {
        const val GRANT_WAIT_SECONDS = 60
        const val DENIED_LABEL = "Playback wasn't approved on the phone"
    }

    suspend fun getLoadingVideos(token: String): List<String> = try {
        execute<LoadingVideosResponse>(authenticatedRequest("api/videos/loading-videos", token).get().build()).videos
    } catch (_: Exception) {
        emptyList()
    }

    suspend fun requestTranscode(videoId: String, reason: String, token: String): TranscodeResponse {
        throw IllegalStateException("Cablegram does not transcode household files. Play from the phone on this network.")
    }

    suspend fun deleteFailedVideo(videoId: String, token: String) {}

    suspend fun updateProgress(
        videoId: String,
        positionSeconds: Int,
        token: String,
        profileId: String? = null,
        state: String = "playing",
        durationSeconds: Int? = null,
        clientUpdatedAt: Long? = null,
    ) {
        val pid = profileId ?: return
        val body = json.encodeToString(buildJsonObject {
            put("position_seconds", positionSeconds)
            put("state", state)
            durationSeconds?.let { put("duration_seconds", it) }
            clientUpdatedAt?.let { iso ->
                put(
                    "client_updated_at",
                    java.time.Instant.ofEpochMilli(iso).toString(),
                )
            }
        })
        val request = authenticatedRequest("api/profiles/$pid/progress/$videoId", token)
            .put(body.toRequestBody(jsonMediaType))
            .build()
        executeNoContent(request)
    }

    /** My List is stored per profile on the server and shared by every TV. */
    suspend fun setMyList(profileId: String, videoIds: List<String>, inMyList: Boolean, token: String) {
        val body = json.encodeToString(buildJsonObject {
            put("item_ids", kotlinx.serialization.json.JsonArray(videoIds.map { kotlinx.serialization.json.JsonPrimitive(it) }))
            put("present", inMyList)
        })
        executeNoContent(authenticatedRequest("api/profiles/$profileId/my-list", token).put(body.toRequestBody(jsonMediaType)).build())
    }

    private fun authenticatedRequest(path: String, token: String) = Request.Builder()
        .url(url(path))
        .header("Authorization", "Bearer $token")

    private fun url(path: String): String = "${baseUrl.trimEnd('/')}/${path.trimStart('/')}"

    private val relayTickets = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    /**
     * Spec 003: the relay URL for a phone path. The short-lived ticket (`rt`) authorizes this TV at
     * the relay because LibVLC cannot send headers; `token`/`pass` are checked by the phone as on LAN.
     * Null when the control plane cannot issue a ticket (offline, relay disabled).
     */
    /** `/telegram/<unique file id>` on the phone that holds the Telegram session, over the LAN or the relay. */
    private suspend fun telegramThroughPhone(
        token: String, item: CatalogItemDto, source: CatalogSourceDto, phoneId: String?, lanPin: String?,
    ): PlaybackResponse? {
        val uniqueId = source.stableSourceKey?.removePrefix("tgfile:")?.takeIf { it.isNotBlank() } ?: return null
        val me = execute<MeDto>(authenticatedRequest("api/me", token).get().build())
        // The id the TV remembers is from when it last loaded the library. A phone that re-linked Telegram since (reinstall,
        // cleared data) has a new device id and the old record stays behind, offline: ask the server who serves it now.
        val servingId = runCatching { telegramLink(token).phoneDeviceId }.getOrNull() ?: phoneId
        val phone = me.devices.firstOrNull { it.kind == "phone" && it.revokedAt.isNullOrBlank() && (servingId == null || it.id == servingId) } ?: return null
        val notConnected = PlaybackResponse(
            status = "denied",
            failureReason = "telegram_not_connected",
            prepareLabel = "Telegram isn't connected on this TV or your phone.",
            title = item.title,
            posterUrl = item.posterUrl,
        )
        val lanRes = if (!phone.lastLanHost.isNullOrBlank()) lanStreamResult(phone, "telegram/$uniqueId", lanPin) else null
        if (lanRes is LanStreamResult.Rejected && lanRes.error == TELEGRAM_NOT_SIGNED_IN) return notConnected
        val lan = (lanRes as? LanStreamResult.Ready)?.url
        val relay = relayUrl(phone, "telegram/$uniqueId", lanPin, null, token)
        // Not on this Wi-Fi: ask through the relay before the player gets a URL that would only fail.
        if (lan == null && relay != null && phoneSaysTelegramSignedOut(relay)) return notConnected
        val primary = lan ?: relay ?: return null
        return PlaybackResponse(
            status = "ready", url = primary, title = item.title, posterUrl = item.posterUrl,
            fallbackUrl = if (lan != null) relay else null,
        )
    }

    /**
     * One byte of [relayUrl], to hear the phone's answer before playback. Only its explicit "no Telegram session" counts; a
     * slow phone (still starting Telegram), a timeout or any other answer leaves playback to try as before.
     */
    private suspend fun phoneSaysTelegramSignedOut(relayUrl: String): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(relayUrl).header("Range", "bytes=0-0").get().build()
        runCatching {
            probeClient.newCall(request).execute().use { response ->
                response.code == 503 &&
                    json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject["error"]?.jsonPrimitive?.content == TELEGRAM_NOT_SIGNED_IN
            }
        }.getOrDefault(false)
    }

    private val probeClient by lazy {
        client.newBuilder()
            .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    private suspend fun relayUrl(phone: DeviceHintDto, path: String, capability: String?, privatePass: String?, token: String): String? {
        val phoneId = phone.id ?: return null
        val cached = relayTickets[phoneId]?.takeIf { it.second - System.currentTimeMillis() > 15 * 60_000L }?.first
        val ticket = cached ?: runCatching {
            val body = json.encodeToString(buildJsonObject { put("phone_device_id", phoneId) })
            val issued = execute<RelayTicketDto>(authenticatedRequest("api/relay/ticket", token).post(body.toRequestBody(jsonMediaType)).build())
            val expiresAt = runCatching { java.time.Instant.parse(issued.expiresAt).toEpochMilli() }.getOrDefault(System.currentTimeMillis() + 3_600_000L)
            relayTickets[phoneId] = issued.ticket to expiresAt
            issued.ticket
        }.getOrNull() ?: return null
        return okhttp3.HttpUrl.Builder()
            .scheme(if (baseUrl.startsWith("https")) "https" else "http")
            .host(baseUrl.toHttpUrl().host)
            .port(baseUrl.toHttpUrl().port)
            .addPathSegments("relay/v1/p/$phoneId/$path")
            .apply {
                capability?.let { addQueryParameter("token", it) }
                privatePass?.let { addQueryParameter("pass", it) }
                addQueryParameter("rt", ticket)
            }
            .build()
            .toString()
    }

    /** Whether the phone's library server answers on this Wi-Fi at all; any HTTP reply counts, nothing is fetched. */
    private suspend fun answersOnLan(phone: DeviceHintDto): Boolean = withContext(Dispatchers.IO) {
        val url = lanUrl(phone, "library")?.build() ?: return@withContext false
        val quick = lanClient.newBuilder().readTimeout(1_500, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        runCatching { quick.newCall(Request.Builder().url(url).head().build()).execute().use { true } }.getOrDefault(false)
    }

    /**
     * The phone's LAN server, over TLS with its pinned certificate (CAB-48). Null when the phone announced no address, or
     * no certificate: there is no plain-HTTP LAN path any more.
     */
    private fun lanUrl(phone: DeviceHintDto, path: String): okhttp3.HttpUrl.Builder? {
        val host = phone.lastLanHost?.takeIf { it.isNotBlank() } ?: return null
        val pin = phone.lanCertSha256?.takeIf { it.matches(CERT_SHA256) } ?: return null
        val port = phone.lastLanPort ?: 8765
        LanTls.remember(host, port, pin)
        return okhttp3.HttpUrl.Builder().scheme("https").host(host).port(port).addPathSegments(path)
    }

    /** A poster on the phone; the image loader adds [capability] as a header ([LanPosterAuth]), never the URL (CAB-44). */
    private fun lanPosterUrl(phone: DeviceHintDto, path: String, capability: String?): String? {
        val url = lanUrl(phone, path)?.build() ?: return null
        if (!capability.isNullOrBlank()) LanPosterAuth.remember(url.host, url.port, capability)
        return url.toString()
    }

    sealed interface LanStreamResult {
        data class Ready(val url: String) : LanStreamResult
        data class Rejected(val code: Int, val error: String?) : LanStreamResult
        data object Unreachable : LanStreamResult
    }

    /**
     * CAB-44: the player cannot send a header, so it gets a short-lived link the phone issues for this one title and this
     * TV; the capability goes only in this request's header. Returns [LanStreamResult.Ready] with the playback URL,
     * [LanStreamResult.Rejected] if the phone explicitly rejects with a code/error, or [LanStreamResult.Unreachable]
     * when the phone doesn't answer on this Wi-Fi.
     */
    internal suspend fun lanStreamResult(phone: DeviceHintDto, path: String, capability: String?, privatePass: String? = null): LanStreamResult {
        val media = lanUrl(phone, path) ?: return LanStreamResult.Unreachable
        val linkUrl = lanUrl(phone, "links/$path") ?: return LanStreamResult.Unreachable
        if (!privatePass.isNullOrBlank()) media.addQueryParameter("pass", privatePass)
        // Without a capability the phone refuses the stream anyway; the player reports that as it always has.
        if (capability.isNullOrBlank()) {
            val url = lanStream(media.build().toString()) ?: return LanStreamResult.Unreachable
            return LanStreamResult.Ready(url)
        }
        val request = Request.Builder()
            .url(linkUrl.build())
            .header("Authorization", "Bearer $capability")
            .get()
            .build()
        return withContext(Dispatchers.IO) {
            try {
                lanClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        val link = runCatching { json.decodeFromString<StreamLinkDto>(body).link.takeIf { it.isNotBlank() } }.getOrNull()
                        if (link != null) {
                            val streamUrl = lanStream(media.addQueryParameter(STREAM_LINK_PARAM, link).build().toString())
                            if (streamUrl != null) LanStreamResult.Ready(streamUrl) else LanStreamResult.Unreachable
                        } else {
                            LanStreamResult.Unreachable
                        }
                    } else {
                        val err = runCatching { json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.content }.getOrNull()
                        LanStreamResult.Rejected(response.code, err)
                    }
                }
            } catch (_: Exception) {
                LanStreamResult.Unreachable
            }
        }
    }

    private suspend fun lanStreamUrl(phone: DeviceHintDto, path: String, capability: String?, privatePass: String? = null): String? =
        when (val res = lanStreamResult(phone, path, capability, privatePass)) {
            is LanStreamResult.Ready -> res.url
            else -> null
        }

    /** A phone that isn't on this Wi-Fi must not hold up playback for long; its certificate is pinned (CAB-48). */
    private val lanClient by lazy {
        LanTls.pinned(
            client.newBuilder()
                .connectTimeout(1_500, java.util.concurrent.TimeUnit.MILLISECONDS)
                .readTimeout(3_000, java.util.concurrent.TimeUnit.MILLISECONDS)
                .callTimeout(5_000, java.util.concurrent.TimeUnit.MILLISECONDS)
                .build(),
        )
    }

    private suspend inline fun <reified T> execute(request: Request): T = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw decodeApiError(response.code, body, json)
            json.decodeFromString<T>(body)
        }
    }


    private suspend fun executeNoContent(request: Request): Unit = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw decodeApiError(response.code, response.body?.string().orEmpty(), json)
            }
        }
    }
}

@Serializable
private data class StreamLinkDto(val link: String)

private val CERT_SHA256 = Regex("[0-9a-f]{64}")

/** The query parameter a phone's stream link travels in (CAB-44). */
internal const val STREAM_LINK_PARAM = "link"

@Serializable
private data class AuthMethodsDto(
    @kotlinx.serialization.SerialName("tv_reviewer_email") val tvReviewerEmail: String? = null,
    @kotlinx.serialization.SerialName("telegram_bot") val telegramBot: TelegramBotMethodDto? = null,
)

@Serializable
private data class TelegramBotMethodDto(val username: String)

@Serializable
private data class LegalDocsDto(val terms: LegalDocDto, val privacy: LegalDocDto)

@Serializable
private data class LegalDocDto(val version: String, val url: String)

@Serializable
private data class TelegramStartDto(
    val id: String,
    @kotlinx.serialization.SerialName("api_id") val apiId: Int,
    @kotlinx.serialization.SerialName("api_hash") val apiHash: String,
    @kotlinx.serialization.SerialName("bot_username") val botUsername: String,
    @kotlinx.serialization.SerialName("start_param") val startParam: String,
    @kotlinx.serialization.SerialName("expires_at") val expiresAt: String,
)

@Serializable
private data class TelegramStartStateDto(val state: String)

@Serializable
private data class BotLinkStartDto(
    val id: String,
    @kotlinx.serialization.SerialName("bot_username") val botUsername: String,
    @kotlinx.serialization.SerialName("start_param") val startParam: String,
    @kotlinx.serialization.SerialName("expires_at") val expiresAt: String,
)

@Serializable
private data class DeleteTelegramStartDto(
    val id: String,
    @kotlinx.serialization.SerialName("bot_username") val botUsername: String,
    @kotlinx.serialization.SerialName("start_param") val startParam: String,
    @kotlinx.serialization.SerialName("poll_token") val pollToken: String,
    @kotlinx.serialization.SerialName("expires_at") val expiresAt: String,
)

@Serializable
private data class DeleteTelegramStatusDto(val status: String)

@Serializable
private data class MeFullDto(
    val user: MeUserDto? = null,
    val household: MeHouseholdBotDto? = null,
    val devices: List<MeDeviceFlagsDto> = emptyList(),
)

@Serializable
private data class MeUserDto(
    val email: String? = null,
    @kotlinx.serialization.SerialName("telegram_user_id") val telegramUserId: String? = null,
)

@Serializable
private data class MeHouseholdBotDto(
    @kotlinx.serialization.SerialName("telegram_bot_linked") val telegramBotLinked: Boolean = false,
    @kotlinx.serialization.SerialName("telegram_bot_blocked") val telegramBotBlocked: Boolean = false,
)

@Serializable
private data class MeDeviceFlagsDto(
    val kind: String = "",
    @kotlinx.serialization.SerialName("telegram_section") val telegramSection: Boolean = false,
    @kotlinx.serialization.SerialName("profile_lock_disabled") val profileLockDisabled: Boolean = false,
)

@Serializable
private data class DeviceSessionDto(
    @kotlinx.serialization.SerialName("session_id") val sessionId: String,
    val pin: String,
    @kotlinx.serialization.SerialName("pairing_token") val pairingToken: String,
    @kotlinx.serialization.SerialName("expires_at") val expiresAt: String,
)

@Serializable
private data class PairingPollDto(
    val status: String,
    @kotlinx.serialization.SerialName("access_token") val accessToken: String? = null,
    @kotlinx.serialization.SerialName("lan_capability") val lanCapability: String? = null,
)

@Serializable
private data class CatalogResponse(val items: List<CatalogItemDto> = emptyList())

@Serializable
private data class CatalogItemDto(
    val id: String,
    @kotlinx.serialization.SerialName("created_at") val createdAt: String? = null,
    @kotlinx.serialization.SerialName("in_my_list") val inMyList: Boolean = false,
    val title: String? = null,
    @kotlinx.serialization.SerialName("duration_seconds") @kotlinx.serialization.Serializable(with = WholeSecondsSerializer::class) val durationSeconds: Int? = null,
    @kotlinx.serialization.SerialName("poster_url") val posterUrl: String? = null,
    @kotlinx.serialization.SerialName("backdrop_url") val backdropUrl: String? = null,
    val genres: List<String> = emptyList(),
    val director: String? = null,
    @kotlinx.serialization.SerialName("release_year") val releaseYear: Int? = null,
    val year: Int? = null,
    @kotlinx.serialization.SerialName("tmdb_id") val tmdbId: Int? = null,
    @kotlinx.serialization.SerialName("media_type") val mediaType: String = "movie",
    @kotlinx.serialization.SerialName("season_number") val seasonNumber: Int? = null,
    @kotlinx.serialization.SerialName("episode_number") val episodeNumber: Int? = null,
    @kotlinx.serialization.SerialName("episode_title") val episodeTitle: String? = null,
    val overview: String? = null,
    @kotlinx.serialization.SerialName("match_status") val matchStatus: String = "matched",
    val sources: List<CatalogSourceDto> = emptyList(),
    val progress: CatalogProgressDto? = null,
    val collections: List<CollectionRef> = emptyList(),
    @kotlinx.serialization.SerialName("channel_poster") val channelPoster: ChannelPosterDto? = null,
)

/** #245: the library channel message whose photo is the title's poster. */
@Serializable
private data class ChannelPosterDto(@kotlinx.serialization.SerialName("message_id") val messageId: Long)

@Serializable
private data class CatalogSourceDto(
    val kind: String? = null,
    @kotlinx.serialization.SerialName("origin_identity") val originIdentity: String? = null,
    @kotlinx.serialization.SerialName("origin_filename") val originFilename: String? = null,
    @kotlinx.serialization.SerialName("private") val isPrivate: Boolean = false,
    @kotlinx.serialization.SerialName("serving_device_id") val servingDeviceId: String? = null,
    val availability: String? = null,
    @kotlinx.serialization.SerialName("stable_source_key") val stableSourceKey: String? = null,
    @kotlinx.serialization.SerialName("archive_state") val archiveState: String? = null,
)

/** Reads a seconds value that may arrive fractional (the web TV reports the player's time, e.g. 3662.465) as whole seconds. */
private object WholeSecondsSerializer : kotlinx.serialization.KSerializer<Int> {
    override val descriptor = kotlinx.serialization.descriptors.PrimitiveSerialDescriptor(
        "WholeSeconds", kotlinx.serialization.descriptors.PrimitiveKind.INT,
    )
    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): Int =
        kotlin.math.round(decoder.decodeDouble()).toInt()
    override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, value: Int) = encoder.encodeInt(value)
}

@Serializable
private data class CatalogProgressDto(
    @kotlinx.serialization.SerialName("position_seconds") @kotlinx.serialization.Serializable(with = WholeSecondsSerializer::class) val positionSeconds: Int? = null,
    @kotlinx.serialization.SerialName("duration_seconds") @kotlinx.serialization.Serializable(with = WholeSecondsSerializer::class) val durationSeconds: Int? = null,
    val state: String? = null,
    @kotlinx.serialization.SerialName("updated_at") val updatedAt: String? = null,
)

@Serializable
private data class MeDto(val devices: List<DeviceHintDto> = emptyList())

@Serializable
private data class MeSessionDto(
    @kotlinx.serialization.SerialName("profile_languages") val profileLanguages: List<ProfileLanguageDto>? = null,
)

@Serializable
private data class ProfileLanguageDto(
    val id: String,
    @kotlinx.serialization.SerialName("ui_language") val uiLanguage: String = "en",
)

@Serializable
private data class MeHouseholdDto(val household: HouseholdSettingsDto? = null)

@Serializable
private data class HouseholdSettingsDto(
    @kotlinx.serialization.SerialName("shared_tv_idle_minutes") val sharedTvIdleMinutes: Int? = null,
)

@Serializable
internal data class RelayTicketDto(
    val ticket: String,
    @kotlinx.serialization.SerialName("expires_at") val expiresAt: String,
)

@Serializable
internal data class DeviceHintDto(
    val id: String? = null,
    val kind: String? = null,
    @kotlinx.serialization.SerialName("revoked_at") val revokedAt: String? = null,
    @kotlinx.serialization.SerialName("last_lan_host") val lastLanHost: String? = null,
    @kotlinx.serialization.SerialName("last_lan_port") val lastLanPort: Int? = null,
    /** CAB-48: the SHA-256 of the phone's LAN server certificate, which this TV pins. */
    @kotlinx.serialization.SerialName("lan_cert_sha256") val lanCertSha256: String? = null,
)

/** Playback is waiting for the serving phone to come online on the LAN. */
internal const val PHONE_OFFLINE_STAGE = "phone_offline"

/** The phone's answer when it has no Telegram session to stream from (contracts/playback-failures.md). */
private const val TELEGRAM_NOT_SIGNED_IN = "telegram_not_signed_in"

/**
 * The phone that serves a title: the source's own serving device when known.
 * A household accumulates phone records (reinstalls, second phones); picking
 * the first one with a LAN hint streams from a stale address. Revoked phones
 * never serve.
 */
internal fun servingPhone(devices: List<DeviceHintDto>, servingDeviceId: String?): DeviceHintDto? {
    val phones = devices.filter { it.kind == "phone" && it.revokedAt.isNullOrBlank() }
    val serving = servingDeviceId?.let { id -> phones.firstOrNull { it.id == id } }
    // The known serving phone has not announced a LAN address yet: wait for it
    // instead of asking a different phone for a file it does not have.
    if (serving != null) return serving.takeIf { !it.lastLanHost.isNullOrBlank() }
    // Legacy sources carry no serving device; a revoked/re-registered one is gone.
    return phones.firstOrNull { !it.lastLanHost.isNullOrBlank() }
}

/** `own_cloud` is a copy in the household's own cloud storage (specs 005, 006), not a phone to ask. */
private const val OWN_CLOUD = "own_cloud"

private fun CatalogSourceDto.isPhoneSource() = kind != "telegram" && kind != OWN_CLOUD && !originIdentity.isNullOrBlank()

private fun servingPhone(devices: List<DeviceHintDto>, source: CatalogSourceDto?) =
    servingPhone(devices, source?.servingDeviceId)

@Serializable
private data class GrantRequestDto(
    @kotlinx.serialization.SerialName("attempt_id") val attemptId: String,
    @kotlinx.serialization.SerialName("expires_at") val expiresAt: String,
)

@Serializable
private data class GrantStatusDto(val status: String)

@Serializable
private data class LanPassDto(@kotlinx.serialization.SerialName("lan_pass") val lanPass: String)

/** T077: kept — the control plane still serves library ad copy (`api/ads`). */
@Serializable
data class LibraryAds(
    val enabled: Boolean = false,
    val headline: String? = null,
    val body: String? = null,
)

@Serializable
data class TelegramLinkDto(
    val linked: Boolean = false,
    @kotlinx.serialization.SerialName("telegram_user_id") val telegramUserId: kotlinx.serialization.json.JsonPrimitive? = null,
    @kotlinx.serialization.SerialName("display_name") val displayName: String? = null,
    @kotlinx.serialization.SerialName("library_chat_id") val libraryChatId: kotlinx.serialization.json.JsonPrimitive? = null,
    @kotlinx.serialization.SerialName("telegram_logout_required") val logoutRequired: Boolean = false,
    /** False for a temporary TV without the owner's opt-in: it plays Telegram titles through the phone. */
    @kotlinx.serialization.SerialName("telegram_direct") val telegramDirect: Boolean = true,
    @kotlinx.serialization.SerialName("trust_level") val trustLevel: String = "home",
    /** The phone whose Telegram session can stream titles to this TV. */
    @kotlinx.serialization.SerialName("phone_device_id") val phoneDeviceId: String? = null,
    /** Whether the account has two-step verification, as the household phone reported it; null when unknown. */
    @kotlinx.serialization.SerialName("two_step") val twoStep: Boolean? = null,
) {
    val userId: Long? get() = telegramUserId?.content?.toLongOrNull()
    val chatId: Long? get() = libraryChatId?.content?.toLongOrNull()
}

@Serializable
data class PendingPhoneLoginsDto(val requests: List<PendingPhoneLoginDto> = emptyList())

@Serializable
data class PendingPhoneLoginDto(
    @kotlinx.serialization.SerialName("request_id") val requestId: String,
    @kotlinx.serialization.SerialName("login_link") val loginLink: String,
    @kotlinx.serialization.SerialName("phone_name") val phoneName: String = "Phone",
    @kotlinx.serialization.SerialName("expires_in_ms") val expiresInMs: Long = 60_000,
)

@Serializable
data class TelegramTvLoginDto(@kotlinx.serialization.SerialName("request_id") val requestId: String)

@Serializable
data class TelegramPasswordRequestDto(val state: String, val sealed: String? = null)

@Serializable
data class TelegramTvLoginStateDto(val state: String, val error: String? = null)

private val episodeInFileName =
    Regex("(?i)(?<![a-z0-9])s(\\d{1,2})[ ._-]*e(\\d{1,3})(?!\\d)|(?<![a-z0-9])(\\d{1,2})x(\\d{2,3})(?!\\d)")

/** Season and episode from a file name such as "Silo.S01E09.1080p.mkv" or "Show 2x05.mp4"; null when it has none. */
internal fun episodeFromFileName(name: String?): Pair<Int, Int>? {
    val match = episodeInFileName.find(name?.substringAfterLast('/') ?: return null) ?: return null
    val season = (match.groupValues[1].ifEmpty { match.groupValues[3] }).toIntOrNull() ?: return null
    val episode = (match.groupValues[2].ifEmpty { match.groupValues[4] }).toIntOrNull() ?: return null
    return season to episode
}

/** Only the fields the server accepts, with the bounds it checks (a value it cannot read drops only that field). */
private fun ReportedSubtitle.toJson(withDelay: Boolean) = buildJsonObject {
    put("kind", kind)
    id?.take(100)?.let { put("id", it) }
    key?.let { put("key", it) }
    language?.take(20)?.let { put("language", it) }
    label?.take(120)?.let { put("label", it) }
    text?.let { put("text", it) }
    if (withDelay) delayMs?.let { put("delay_ms", it.coerceIn(-1_200_000L, 1_200_000L)) }
}
