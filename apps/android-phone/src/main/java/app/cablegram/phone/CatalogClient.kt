package app.cablegram.phone

import android.util.Base64
import app.cablegram.phone.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resumeWithException
import okhttp3.Authenticator
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

class CatalogLookupException(val status: Int) : Exception("Catalog request failed")

class CatalogClient(
    private val baseUrl: String = BuildConfig.API_BASE_URL,
    /** Renews the two-hour access token on 401; omit only for anonymous calls. */
    private val tokens: AccountTokens? = null,
    private val client: OkHttpClient = app.cablegram.phone.cablegramHttpClient()
        .callTimeout(20, TimeUnit.SECONDS)
        .apply { if (tokens != null) authenticator(AccountAuthenticator(baseUrl, tokens)) }
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun subtitleRequest(path: String, token: String, method: String = "GET", body: String? = null): String = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/subtitles/$path")
            .header("Authorization", "Bearer $token")
            .method(method, body?.toRequestBody("application/json".toMediaType())).build()
        val longClient = client.newBuilder().callTimeout(20, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
        longClient.newCall(request).await().use { response ->
            val text = response.body?.string().orEmpty()
            check(response.isSuccessful) { runCatching { json.decodeFromString<ApiError>(text).error }.getOrNull() ?: "network_unavailable" }
            text
        }
    }

    suspend fun suggestTitles(query: String, token: String?): List<TitleSuggestion> = withContext(Dispatchers.IO) {
        if (token.isNullOrBlank() || query.trim().length < 2) return@withContext emptyList()
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/library/suggest?q=${java.net.URLEncoder.encode(query.trim(), "UTF-8")}")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use emptyList()
                json.decodeFromString<TitleSuggestResponse>(response.body?.string().orEmpty()).suggestions
            }
        }.getOrDefault(emptyList())
    }

    suspend fun enrich(
        query: String,
        token: String?,
        itemId: String?,
        mediaType: String? = null,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        year: Int? = null,
        imdbId: String? = null,
        strict: Boolean = false,
        /** Look this TMDB entry up by id (with [mediaType]); no search. */
        tmdbId: Int? = null,
    ): CatalogMetadata? = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject {
            put("query", query)
            if (!itemId.isNullOrBlank()) put("itemId", itemId)
            if (!mediaType.isNullOrBlank()) put("mediaType", mediaType)
            if (seasonNumber != null) put("seasonNumber", seasonNumber)
            if (episodeNumber != null) put("episodeNumber", episodeNumber)
            if (year != null) put("year", year)
            if (!imdbId.isNullOrBlank()) put("imdbId", imdbId)
            if (tmdbId != null) put("tmdbId", tmdbId)
        })
        val builder = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/library/enrich")
            .post(body.toRequestBody("application/json".toMediaType()))
        if (!token.isNullOrBlank()) builder.header("Authorization", "Bearer $token")
        runCatching {
            client.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    if (strict) throw CatalogLookupException(response.code)
                    return@use null
                }
                json.decodeFromString<MatchResponse>(response.body?.string().orEmpty()).metadata
            }
        }.getOrElse {
            if (strict || it is kotlinx.coroutines.CancellationException) throw it
            null
        }
    }

    /**
     * [itemId] is the household item the search is for: the server then keeps a title still taken from a Telegram
     * caption or file name away from the AI (CAB-42).
     */
    suspend fun resolveTitle(query: String, token: String?, strict: Boolean = false, itemId: String? = null): TitleResolveResponse = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject {
            put("query", query)
            itemId?.let { put("item_id", it) }
        })
        val builder = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/library/resolve-title")
            .post(body.toRequestBody("application/json".toMediaType()))
        if (!token.isNullOrBlank()) builder.header("Authorization", "Bearer $token")
        runCatching {
            client.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    if (strict) throw CatalogLookupException(response.code)
                    return@use TitleResolveResponse(found = false)
                }
                json.decodeFromString<TitleResolveResponse>(response.body?.string().orEmpty())
            }
        }.getOrElse {
            if (strict || it is kotlinx.coroutines.CancellationException) throw it
            TitleResolveResponse(found = false)
        }
    }

    suspend fun pingHealth(): String? = withContext(Dispatchers.IO) {
        val url = "${baseUrl.trimEnd('/')}/health"
        val fast = client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .build()
        runCatching {
            fast.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                if (response.isSuccessful) null else "HTTP ${response.code}"
            }
        }.onFailure { PairLog.e("health check failed $url", it) }
            .getOrElse { it.message ?: "unreachable" }
    }

    suspend fun downloadBytes(url: String): ByteArray? = withContext(Dispatchers.IO) {
        if (!url.startsWith("https://")) return@withContext null
        runCatching {
            client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                if (!response.isSuccessful) return@use null
                response.body?.bytes()
            }
        }.getOrNull()
    }

    suspend fun match(query: String): CatalogMetadata? = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject { put("query", query) })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/library/match")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                json.decodeFromString<MatchResponse>(response.body?.string().orEmpty()).metadata
            }
        }.getOrNull()
    }

    suspend fun announce(
        pin: String, host: String, port: Int, publicBaseUrl: String? = null, deviceId: String? = null, token: String? = null,
        hardwareId: String? = null,
        /** CAB-48: the SHA-256 of the LAN server's certificate, which TVs pin. */
        certSha256: String? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        if (deviceId.isNullOrBlank() || token.isNullOrBlank()) return@withContext false
        val body = json.encodeToString(buildJsonObject {
            put("lan_host", host)
            put("lan_port", port)
            certSha256?.let { put("lan_cert_sha256", it) }
            hardwareId?.let { put("hardware_id", it) }
        })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/devices/$deviceId")
            .header("Authorization", "Bearer $token")
            .patch(body.toRequestBody("application/json".toMediaType()))
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                PairLog.i("PATCH /api/devices/$deviceId HTTP ${response.code} ${PairLog.pinTail(pin)}")
                response.isSuccessful
            }
        }.onFailure { PairLog.e("announce request failed api=$baseUrl", it) }.getOrDefault(false)
    }

    /** Revokes this phone's refresh token (sign-out). Best effort. */
    suspend fun logout(refreshToken: String): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject { put("refresh_token", refreshToken) })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/auth/logout")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /**
     * Deletes the signed-in account and everything stored for it (`POST /api/account/delete`). The server checks
     * [password] before deleting, so a wrong one is a 401 `invalid_credentials`.
     *
     * The request goes out without the token-renewing authenticator: that would resend a wrong password after
     * every 401 and count twice against the 15-minute sign-in lock. An expired access token (401 `unauthorized`,
     * answered before the password is looked at) is renewed here instead, once, and the request is repeated.
     * The password is only ever in the request body; nothing here logs it.
     */
    /** Deletes the account, confirmed with a sign-in code mailed to its address (spec 007 FR-015). */
    suspend fun deleteAccount(token: String, code: String): AccountDeletionResult = withContext(Dispatchers.IO) {
        val first = postDeleteAccount(token, code)
        if (first != AccountDeletionResult.SessionExpired || tokens == null) return@withContext first
        val fresh = renewedAccessToken(token) ?: return@withContext first
        postDeleteAccount(fresh, code)
    }

    private fun postDeleteAccount(token: String, code: String): AccountDeletionResult {
        val body = json.encodeToString(buildJsonObject { put("code", code) })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/account/delete")
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            client.newBuilder().authenticator(Authenticator.NONE).build().newCall(request).execute().use { response ->
                val error = runCatching {
                    json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject["error"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                when {
                    response.code == 204 -> AccountDeletionResult.Deleted
                    response.code == 429 -> AccountDeletionResult.RateLimited
                    response.code == 401 && error == "invalid_credentials" -> AccountDeletionResult.WrongCode
                    response.code == 401 -> AccountDeletionResult.SessionExpired
                    else -> AccountDeletionResult.Failed
                }
            }
        } catch (_: java.io.IOException) {
            AccountDeletionResult.Offline
        }
    }

    /** A cheap authenticated call; its 401 makes [AccountAuthenticator] renew the token. Null when it did not change. */
    private fun renewedAccessToken(stale: String): String? {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/me")
            .header("Authorization", "Bearer $stale")
            .get()
            .build()
        runCatching { client.newCall(request).execute().close() }
        return tokens?.accountToken?.takeIf { it.isNotBlank() && it != stale }
    }

    /** POST JSON; returns (status, body) with status null when the server can't be reached. */
    private fun postJson(path: String, token: String?, body: kotlinx.serialization.json.JsonObject): Pair<Int?, kotlinx.serialization.json.JsonObject?> {
        val builder = Request.Builder()
            .url("${baseUrl.trimEnd('/')}$path")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
        token?.let { builder.header("Authorization", "Bearer $it") }
        return runCatching {
            client.newCall(builder.build()).execute().use { response ->
                val parsed = runCatching { json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject }.getOrNull()
                response.code to parsed
            }
        }.getOrDefault(null to null)
    }

    /** The signed-in account's email address; null when offline or Telegram-only. */
    suspend fun accountEmail(token: String): String? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/auth/email").header("Authorization", "Bearer $token").get().build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject["email"]?.jsonPrimitive?.contentOrNull
            }
        }.getOrNull()
    }

    /** Starts attaching an email to a Telegram-only account. */
    suspend fun startAddEmail(token: String, email: String): Int = withContext(Dispatchers.IO) {
        val (status, _) = postJson("/api/me/email/start", token, buildJsonObject { put("email", email) })
        status ?: 0
    }

    /** Verifies and attaches an email to a Telegram-only account. */
    suspend fun verifyAddEmail(token: String, email: String, code: String): Int = withContext(Dispatchers.IO) {
        val (status, _) = postJson("/api/me/email/verify", token, buildJsonObject { put("email", email); put("code", code) })
        status ?: 0
    }

    /** Enables or disables per-TV bot profile lock ("Ask in Telegram before opening"). */
    suspend fun setTvProfileLock(token: String, deviceId: String, on: Boolean): Boolean = withContext(Dispatchers.IO) {
        val body = buildJsonObject { put("on", on) }.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/devices/$deviceId/profile-lock")
            .header("Authorization", "Bearer $token")
            .put(body)
            .build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /** This month's relay usage for the household and this phone; null when offline. */
    suspend fun relayUsage(token: String, phoneDeviceId: String?): RelayUsage? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/relay/usage" + (phoneDeviceId?.let { "?device_id=$it" } ?: ""))
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                json.decodeFromString<RelayUsage>(response.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    /** Reports this phone's language without changing other accounts on a shared TV. */
    suspend fun syncDeviceLanguage(token: String, languageTag: String): Boolean = withContext(Dispatchers.IO) {
        val body = buildJsonObject { put("ui_language", languageTag) }.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/me/language")
            .header("Authorization", "Bearer $token").put(body).build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(false)
    }

    /** Household profiles (owner first); null when offline. */
    suspend fun setProfileLanguage(token: String, profileId: String, languageTag: String?): Boolean = withContext(Dispatchers.IO) {
        val body = buildJsonObject { put("ui_language", languageTag?.let(::JsonPrimitive) ?: JsonNull) }
            .toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/profiles/$profileId/language")
            .header("Authorization", "Bearer $token").patch(body).build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(false)
    }

    /** The profile's subtitle look on the TVs; null goes back to the defaults. The server tells the TVs to redraw. */
    suspend fun setProfileSubtitleStyle(token: String, profileId: String, style: SubtitleStyle?): Boolean = withContext(Dispatchers.IO) {
        val body = buildJsonObject { put("subtitle_style", style?.toJson() ?: JsonNull) }
            .toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/profiles/$profileId/subtitle-style")
            .header("Authorization", "Bearer $token").patch(body).build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(false)
    }

    suspend fun profiles(token: String): List<HouseholdProfile>? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/profiles")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                json.decodeFromString<HouseholdProfiles>(response.body?.string().orEmpty()).profiles
            }
        }.getOrNull()
    }

    /** Deletes a household profile with its progress and My List. Returns the HTTP status (null offline). */
    suspend fun deleteProfile(token: String, profileId: String): Int? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/profiles/$profileId")
            .header("Authorization", "Bearer $token")
            .delete()
            .build()
        runCatching { client.newCall(request).execute().use { it.code } }.getOrNull()
    }

    suspend fun telegramClientCredentials(token: String) =
        app.cablegram.telegram.fetchTelegramClientCredentials(client, baseUrl, token, allowInsecureLocal = true)

    // ---- Telegram as cloud storage (spec 004, contracts/telegram-link.md) ----

    /** The household's Telegram link; null when offline. */
    suspend fun telegramLink(token: String): TelegramLinkInfo? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/telegram/link")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                json.decodeFromString<TelegramLinkInfo>(response.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    /** Records the linked account and library channel (no secrets). Throws when offline. */
    suspend fun putTelegramLink(
        token: String,
        telegramUserId: Long,
        displayName: String,
        libraryChatId: Long,
        phoneDeviceId: String?,
        /** The newest connection wins: replace the household's other Telegram account instead of refusing (409). */
        replace: Boolean = false,
    ): TelegramLinkResult = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject {
            put("telegram_user_id", telegramUserId.toString())
            put("display_name", displayName.take(128))
            put("library_chat_id", libraryChatId.toString())
            phoneDeviceId?.let { put("phone_device_id", it) }
            if (replace) put("replace", true)
        })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/telegram/link")
            .header("Authorization", "Bearer $token")
            .put(body.toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            when {
                response.isSuccessful -> TelegramLinkResult(json.decodeFromString<TelegramLinkInfo>(text))
                response.code == 409 -> TelegramLinkResult(
                    link = null,
                    conflictName = runCatching {
                        json.parseToJsonElement(text).jsonObject["linked_display_name"]?.jsonPrimitive?.contentOrNull
                    }.getOrNull() ?: "another account",
                )
                else -> error("Could not save the Telegram link (${response.code})")
            }
        }
    }

    /** TVs waiting for this household's Telegram approval; null when offline. */
    suspend fun pendingTvLogins(token: String): List<PendingTvLogin>? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/telegram/tv-logins/pending")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                json.decodeFromString<PendingTvLogins>(response.body?.string().orEmpty()).requests
            }
        }.getOrNull()
    }

    /** TVs waiting for the Telegram two-step password; null when offline. */
    suspend fun pendingTvPasswordRequests(token: String): List<PendingTvPasswordRequest>? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/telegram/tv-password-requests/pending")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                json.decodeFromString<PendingTvPasswordRequests>(response.body?.string().orEmpty()).requests
            }
        }.getOrNull()
    }

    /** Tells TVs whether the linked Telegram account has two-step verification, so they ask for it before signing in. */
    suspend fun putTelegramTwoStep(token: String, twoStep: Boolean): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject { put("two_step", twoStep) })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/telegram/link/two-step")
            .header("Authorization", "Bearer $token")
            .put(body.toRequestBody("application/json".toMediaType()))
            .build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /** Sends the password, already sealed to the TV's key ([app.cablegram.telegram.PasswordSeal]); true when stored. */
    suspend fun sealTvPassword(token: String, requestId: String, sealed: String): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject { put("sealed", sealed) })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/telegram/tv-password-requests/$requestId/seal")
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    suspend fun cancelTvPassword(token: String, requestId: String): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/telegram/tv-password-requests/$requestId/cancel")
            .header("Authorization", "Bearer $token")
            .post("".toRequestBody("application/json".toMediaType()))
            .build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /** Reports the outcome of a TV login; [error] must be a Telegram error name (never free text). */
    suspend fun postTvLoginResult(token: String, requestId: String, outcome: String, error: String? = null): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject {
            put("outcome", outcome)
            error?.let { put("error", it) }
        })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/telegram/tv-logins/$requestId/result")
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /** Registers a video from the household's library channel (spec 004 US3); idempotent by Telegram file. */
    suspend fun registerTelegramVideo(token: String, video: app.cablegram.telegram.TgVideo) = withContext(Dispatchers.IO) {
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
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/catalog/items")
            .header("Authorization", "Bearer $token").post(body.toRequestBody("application/json".toMediaType())).build()
        client.newCall(request).execute().use { check(it.isSuccessful || it.code == 409) { "register ${it.code}" } }
    }

    /** Asks a Home TV to approve this phone's Telegram QR login (FR-023); the link goes to the TV, never to be stored. */
    suspend fun postPhoneLogin(token: String, loginLink: String, tvDeviceId: String, phoneDeviceId: String): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject {
            put("login_link", loginLink)
            put("tv_device_id", tvDeviceId)
            // The TV names this phone when it asks the owner to allow the sign-in.
            put("phone_device_id", phoneDeviceId)
        })
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/telegram/phone-logins")
            .header("Authorization", "Bearer $token").post(body.toRequestBody("application/json".toMediaType())).build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /** "Save to Telegram": adds the uploaded [video] as a Telegram source of the phone's title [localItemId]. */
    suspend fun attachTelegramCopy(token: String, localItemId: String, video: app.cablegram.telegram.TgVideo): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject {
            put("source_kind", "telegram")
            // The server knows this phone title by the id the phone gave it, not by its own item id.
            put("attach_to_origin_identity", localItemId)
            put("origin_filename", video.fileName.ifBlank { "Telegram video ${video.messageId}" })
            put("origin_identity", app.cablegram.telegram.TelegramLibrarySync.originIdentity(video))
            put("stable_source_key", app.cablegram.telegram.TelegramLibrarySync.stableKey(video))
            if (video.file.size > 0) put("bytes_total", video.file.size)
            if (video.mimeType.isNotBlank()) put("playback_mime", video.mimeType.take(100))
        })
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/catalog/items")
            .header("Authorization", "Bearer $token").post(body.toRequestBody("application/json".toMediaType())).build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /** TMDB references found in the library channel for its videos (CAB-60). */
    suspend fun postTelegramHints(token: String, hints: List<app.cablegram.telegram.TgTmdbHint>) = withContext(Dispatchers.IO) {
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
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/catalog/sources/telegram/hints")
            .header("Authorization", "Bearer $token").post(body.toRequestBody("application/json".toMediaType())).build()
        client.newCall(request).execute().use { check(it.isSuccessful) { "hints ${it.code}" } }
    }

    /** After a full channel scan: sources not in [present] are marked unavailable. */
    suspend fun reconcileTelegramVideos(token: String, present: Set<String>) = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject { put("present", buildJsonArray { present.forEach { add(it) } }) })
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/catalog/sources/telegram/reconcile")
            .header("Authorization", "Bearer $token").post(body.toRequestBody("application/json".toMediaType())).build()
        client.newCall(request).execute().use { check(it.isSuccessful) { "reconcile ${it.code}" } }
    }

    /** Renames a household title (PATCH /api/catalog/items/:id). */
    suspend fun patchTitle(token: String, itemId: String, title: String): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject { put("title", title) })
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/catalog/items/$itemId")
            .header("Authorization", "Bearer $token").patch(body.toRequestBody("application/json".toMediaType())).build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    suspend fun patchMetadata(token: String, item: LibraryItem): MetadataSyncResult = withContext(Dispatchers.IO) {
        val catalogId = item.catalogItemId ?: return@withContext MetadataSyncResult.Failed
        val editId = item.metadataEditId ?: return@withContext MetadataSyncResult.Failed
        val body = json.encodeToString(buildJsonObject {
            put("expected_revision", item.metadataRevision)
            put("edit_id", editId)
            for (field in item.pendingMetadataFields) when (field) {
                "title" -> put("title", item.title)
                "year" -> put("year", item.year?.let(::JsonPrimitive) ?: JsonNull)
                "overview" -> put("overview", item.overview?.let(::JsonPrimitive) ?: JsonNull)
                "mediaType" -> put("media_type", item.mediaType)
            }
        })
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/catalog/items/$catalogId")
            .header("Authorization", "Bearer $token").patch(body.toRequestBody("application/json".toMediaType())).build()
        runCatching {
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    val wire = Json.parseToJsonElement(text).jsonObject
                    if (wire["metadata_revision"]?.jsonPrimitive?.intOrNull == null || wire["user_metadata_fields"] == null) return@use MetadataSyncResult.Failed
                    val saved = json.decodeFromString<RemoteCatalogItem>(text)
                    val sentFields = item.pendingMetadataFields.map { if (it == "mediaType") "media_type" else it }.toSet()
                    if (saved.id != catalogId || saved.metadataRevision <= item.metadataRevision || !saved.userMetadataFields.containsAll(sentFields)) return@use MetadataSyncResult.Failed
                    MetadataSyncResult.Saved(saved)
                }
                else if (response.code == 409) {
                    val current = Json.parseToJsonElement(text).jsonObject["current"] ?: return@use MetadataSyncResult.Failed
                    MetadataSyncResult.Conflict(json.decodeFromString<RemoteCatalogItem>(current.toString()))
                } else MetadataSyncResult.Failed
            }
        }.getOrDefault(MetadataSyncResult.Failed)
    }

    /** Hides or deletes a title (`hide`, `delete`, `delete_source`); null when the request failed. */
    suspend fun removeTelegramTitle(token: String, itemId: String, mode: String, stableSourceKey: String? = null): TelegramRemovalResult? = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject {
            put("mode", mode)
            stableSourceKey?.let { put("stable_source_key", it) }
        })
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/catalog/items/$itemId/removal")
            .header("Authorization", "Bearer $token").post(body.toRequestBody("application/json".toMediaType())).build()
        runCatching {
            client.newCall(request).execute().use { r ->
                if (!r.isSuccessful) return@use null
                json.decodeFromString<TelegramRemovalResult>(r.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    /** Tells the control plane how a channel deletion ended; [error] is kept for the retry. */
    suspend fun reportTelegramDeletion(token: String, stableSourceKey: String, error: String? = null): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject {
            if (error == null) put("outcome", "deleted") else { put("outcome", "failed"); put("error", error.take(500)) }
        })
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/catalog/tombstones/$stableSourceKey/result")
            .header("Authorization", "Bearer $token").post(body.toRequestBody("application/json".toMediaType())).build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /** The account's collection routes for the library sync (contracts/collections.md). */
    fun collectionsApi(token: String): CollectionsApi = object : CollectionsApi {
        private val base = baseUrl.trimEnd('/')

        /** The status code and body, or null when the request never got an answer. */
        private suspend fun call(path: String, method: String, body: kotlinx.serialization.json.JsonObject? = null): Pair<Int, String>? = withContext(Dispatchers.IO) {
            val request = Request.Builder().url("$base$path").header("Authorization", "Bearer $token")
                .method(method, body?.let { json.encodeToString(it).toRequestBody("application/json".toMediaType()) } ?: if (method == "GET" || method == "DELETE") null else "".toRequestBody())
                .build()
            runCatching { client.newCall(request).execute().use { it.code to it.body?.string().orEmpty() } }.getOrNull()
        }

        private fun outcome(code: Int?): CallOutcome = when {
            code == null -> CallOutcome.Failed
            code in 200..299 -> CallOutcome.Ok
            code == 409 -> CallOutcome.Conflict
            // An older server has no rename route and answers 404 or 405 to it; the caller treats only a real 404 as "gone".
            code == 404 -> CallOutcome.NotFound
            else -> CallOutcome.Failed
        }

        private fun collection(text: String): RemoteCollection? = runCatching { json.decodeFromString<RemoteCollection>(text) }.getOrNull()

        override suspend fun list(): List<RemoteCollection>? {
            val answer = call("/api/catalog/collections", "GET") ?: return null
            if (answer.first !in 200..299) return null
            return runCatching { json.decodeFromString<RemoteCollectionList>(answer.second).collections }.getOrNull()
        }

        override suspend fun create(name: String): CollectionCall<RemoteCollection> {
            val answer = call("/api/catalog/collections", "POST", buildJsonObject { put("name", name) })
            return CollectionCall(outcome(answer?.first), answer?.takeIf { it.first in 200..299 }?.let { collection(it.second) })
        }

        override suspend fun rename(id: String, name: String): CollectionCall<RemoteCollection> {
            val answer = call("/api/catalog/collections/$id", "PATCH", buildJsonObject { put("name", name) })
            // A server older than the rename route answers 405, or 404 with "Route PATCH:… not found". Only the server's own
            // `collection_not_found` means the collection is gone; anything else keeps the rename pending.
            val gone = answer?.first == 404 && answer.second.contains("collection_not_found")
            val kind = if (answer?.first == 405 || (answer?.first == 404 && !gone)) CallOutcome.Failed else outcome(answer?.first)
            return CollectionCall(kind, answer?.takeIf { it.first in 200..299 }?.let { collection(it.second) })
        }

        override suspend fun delete(id: String): CollectionCall<Unit> = CollectionCall(outcome(call("/api/catalog/collections/$id", "DELETE")?.first), Unit)

        override suspend fun setMember(collectionId: String, itemId: String, present: Boolean): CollectionCall<Unit> =
            CollectionCall(outcome(call("/api/catalog/items/$itemId/collections/$collectionId", "PUT", buildJsonObject { put("present", present) })?.first), Unit)
    }

    suspend fun telegramTombstones(token: String): List<TelegramTombstone>? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/catalog/tombstones")
            .header("Authorization", "Bearer $token").get().build()
        runCatching {
            client.newCall(request).execute().use { r ->
                if (!r.isSuccessful) return@use null
                json.decodeFromString<TelegramTombstones>(r.body?.string().orEmpty()).tombstones
            }
        }.getOrNull()
    }

    suspend fun restoreTelegramTitle(token: String, stableSourceKey: String): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/catalog/tombstones/$stableSourceKey")
            .header("Authorization", "Bearer $token").delete().build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    // ---- TV trust and Telegram sessions (spec 004 US8) ----

    /** Changes a TV's trust (extend the end time, or opt in to direct Telegram). */
    /** Renames a TV of the account ("Living room"); phone-scope tokens only. */
    suspend fun renameDevice(token: String, deviceId: String, name: String): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject { put("display_name", name) })
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/devices/$deviceId")
            .header("Authorization", "Bearer $token").patch(body.toRequestBody("application/json".toMediaType())).build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    suspend fun setTvTrust(token: String, tvDeviceId: String, trust: TvTrust): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject {
            put("trust_level", if (trust.temporary) "temporary" else "home")
            if (trust.temporary) trust.expiresAt?.let { put("trust_expires_at", it.toString()) }
            put("telegram_direct_allowed", trust.telegramDirect)
        })
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/devices/$tvDeviceId")
            .header("Authorization", "Bearer $token").patch(body.toRequestBody("application/json".toMediaType())).build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /** Records the Telegram session a TV holds, so the phone can end it later. */
    suspend fun putTvTelegramSession(token: String, tvDeviceId: String, telegramSessionId: Long): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject { put("telegram_session_id", telegramSessionId.toString()) })
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/telegram/tv-sessions/$tvDeviceId")
            .header("Authorization", "Bearer $token").put(body.toRequestBody("application/json".toMediaType())).build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /** TV sessions to end now; null when offline. */
    suspend fun dueTvTelegramSessions(token: String): List<DueTvSession>? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/telegram/tv-sessions?due=true")
            .header("Authorization", "Bearer $token").get().build()
        runCatching {
            client.newCall(request).execute().use { r ->
                if (!r.isSuccessful) return@use null
                json.decodeFromString<DueTvSessions>(r.body?.string().orEmpty()).sessions
            }
        }.getOrNull()
    }

    /** [outcome] is `terminated`, `already_gone`, or `failed` with a Telegram error name. */
    suspend fun reportTvSessionEnded(token: String, tvDeviceId: String, outcome: String, error: String? = null): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject {
            put("outcome", outcome)
            error?.let { put("error", it) }
        })
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/telegram/tv-sessions/$tvDeviceId/terminated")
            .header("Authorization", "Bearer $token").post(body.toRequestBody("application/json".toMediaType())).build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /** "Sign out of Telegram" for one TV: the phone ends its session and the TV wipes its Telegram data. */
    suspend fun signOutTvTelegram(token: String, tvDeviceId: String): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/telegram/tv-sessions/$tvDeviceId/sign-out")
            .header("Authorization", "Bearer $token").post("{}".toRequestBody("application/json".toMediaType())).build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /** Disconnects Telegram for the household; TVs are told to log out. */
    suspend fun deleteTelegramLink(token: String): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/telegram/link")
            .header("Authorization", "Bearer $token")
            .delete()
            .build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /** Revokes a paired TV for the whole household (it is signed out and loses LAN access). */
    suspend fun revokeDevice(deviceId: String, token: String): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/devices/$deviceId")
            .header("Authorization", "Bearer $token")
            .delete()
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                PairLog.i("DELETE /api/devices/$deviceId HTTP ${response.code}")
                response.isSuccessful
            }
        }.onFailure { PairLog.e("revoke request failed api=$baseUrl", it) }.getOrDefault(false)
    }

    /** The server's error code from the last failed [pairPhone], e.g. `pin_expired` (CAB-62); null when offline. */
    var lastPairError: String? = null
        private set

    suspend fun pairPhone(pin: String, existingToken: String?, trust: TvTrust = TvTrust.Home): PhonePairResponse? = withContext(Dispatchers.IO) {
        if (existingToken.isNullOrBlank()) return@withContext null
        val body = json.encodeToString(buildJsonObject {
            put("pin", pin)
            if (trust.temporary) {
                put("trust_level", "temporary")
                trust.expiresAt?.let { put("trust_expires_at", it.toString()) }
                put("telegram_direct_allowed", trust.telegramDirect)
            }
        })
        val builder = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/auth/device/claim")
            .header("Authorization", "Bearer $existingToken")
            .post(body.toRequestBody("application/json".toMediaType()))
        runCatching {
            client.newCall(builder.build()).execute().use { response ->
                PairLog.i("POST /api/auth/device/claim HTTP ${response.code}")
                if (!response.isSuccessful) {
                    lastPairError = runCatching {
                        json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject["error"]?.jsonPrimitive?.contentOrNull
                    }.getOrNull()
                    return@use null
                }
                val parsed = json.decodeFromString<LanClaimResponse>(response.body?.string().orEmpty())
                PhonePairResponse(
                    token = existingToken,
                    needsName = false,
                    tvName = "TV",
                    lanCapability = parsed.lanCapability,
                    tvDeviceId = parsed.deviceId,
                )
            }
        }.onFailure { PairLog.e("phone pair failed", it) }.getOrNull()
    }

    // ---- Sign-in (spec 007): Google or an email code, no passwords ----

    /** How this server lets people in; null when it can't be reached. */
    suspend fun signInMethods(): SignInMethods? = withContext(Dispatchers.IO) { getPublic("/api/auth/methods") }

    /** `GET /api/server`; null when unreachable. A 404 means an older hosted server, which has every hosted feature. */
    suspend fun serverCapabilities(): ServerCapabilities? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/server").get().build()
        runCatching {
            client.newCall(request).execute().use { response ->
                when {
                    response.code == 404 -> ServerCapabilities.HostedDefault
                    !response.isSuccessful -> null
                    else -> json.decodeFromString<ServerCapabilities>(response.body?.string().orEmpty())
                }
            }
        }.getOrNull()
    }

    /** Device sign-in: the first phone enters the setup code printed by the server. */
    suspend fun claimSetupCode(code: String, deviceName: String): SignInResult = withContext(Dispatchers.IO) {
        signInStep("/api/auth/setup/claim", buildJsonObject {
            put("code", code)
            put("device_name", deviceName)
        })
    }

    /** Device sign-in: a new phone asks an existing phone to let it in; null when the server can't be reached. */
    suspend fun createJoinRequest(deviceName: String): JoinRequestCreated? = withContext(Dispatchers.IO) {
        val (status, body) = postJson("/api/auth/join-requests", null, buildJsonObject { put("device_name", deviceName) })
        if (status != 201 || body == null) null
        else runCatching { json.decodeFromJsonElement(JoinRequestCreated.serializer(), body) }.getOrNull()
    }

    /** Polls a join request with its secret; null when offline or the request is unknown. */
    suspend fun pollJoinRequest(id: String, pollSecret: String): JoinRequestPollResponse? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/auth/join-requests/$id")
            .header("Authorization", "Join $pollSecret").get().build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                json.decodeFromString<JoinRequestPollResponse>(response.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    /** Join requests from new phones waiting for this one's answer. */
    suspend fun fetchPendingJoinRequests(token: String): List<PendingApproval> = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/auth/join-requests/pending")
            .header("Authorization", "Bearer $token").get().build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use emptyList<PendingApproval>()
                json.decodeFromString<PendingJoinRequests>(response.body?.string().orEmpty()).requests.map { it.asApproval() }
            }
        }.getOrDefault(emptyList())
    }

    /** [code] is the one shown to the person who allowed it: the server checks that it belongs to this very request. */
    suspend fun answerJoinRequest(token: String, id: String, approve: Boolean, code: String? = null): Boolean = withContext(Dispatchers.IO) {
        val body = buildJsonObject { if (approve && code != null) put("short_code", code) }.toString()
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/auth/join-requests/$id/${if (approve) "approve" else "deny"}")
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json".toMediaType())).build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /** The current Terms and Privacy Policy; null when the server can't be reached. */
    suspend fun legalDocuments(): LegalDocuments? = withContext(Dispatchers.IO) { getPublic("/api/legal") }

    private inline fun <reified T> getPublic(path: String): T? {
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}$path").get().build()
        return runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                json.decodeFromString<T>(response.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    /**
     * Mails a sign-in code. The server answers the same whether or not the email has an account. Null: sent.
     * [forDeletion] makes the email say it confirms deleting the account instead of signing in (the code is the same).
     */
    suspend fun requestSignInCode(email: String, forDeletion: Boolean = false): SignInResult.Failed? = withContext(Dispatchers.IO) {
        val (status, body) = postJson("/api/auth/email-code/request", null, buildJsonObject {
            put("email", email)
            if (forDeletion) put("purpose", "delete_account")
        })
        if (status == 202) null else SignInResult.Failed(status, body.errorCode())
    }

    suspend fun verifySignInCode(email: String, code: String): SignInResult = withContext(Dispatchers.IO) {
        signInStep("/api/auth/email-code/verify", buildJsonObject { put("email", email); put("code", code) })
    }

    /** Signs in with a Google ID token; [nonce] is the one this sign-in asked Google to put in it. */
    suspend fun googleSignIn(idToken: String, nonce: String): SignInResult = withContext(Dispatchers.IO) {
        signInStep("/api/auth/google", buildJsonObject { put("id_token", idToken); put("nonce", nonce) })
    }

    /** Create your account: the person accepted these Terms and Privacy Policy versions and is 18 or older. */
    suspend fun signUp(ticket: String, name: String, legal: LegalDocuments): SignInResult = withContext(Dispatchers.IO) {
        signInStep("/api/auth/signup", buildJsonObject {
            put("signup_ticket", ticket)
            put("name", name)
            put("accepted", buildJsonObject {
                put("terms_version", legal.terms.version)
                put("privacy_version", legal.privacy.version)
            })
            put("age_confirmed", true)
        })
    }

    /** Accepts new Terms (spec 007 US4); null on success, otherwise the failure. */
    suspend fun acceptTerms(token: String, legal: LegalDocuments): SignInResult.Failed? = withContext(Dispatchers.IO) {
        val (status, body) = postJson("/api/auth/legal/accept", token, buildJsonObject {
            put("terms_version", legal.terms.version)
            put("privacy_version", legal.privacy.version)
        })
        if (status == 204) null else SignInResult.Failed(status, body.errorCode())
    }

    /** Whether the account must accept new Terms before going on; null when offline or on error. */
    suspend fun termsAcceptanceRequired(token: String): Boolean? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/me").header("Authorization", "Bearer $token").get().build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val legal = json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject["legal"]?.jsonObject
                legal?.get("acceptance_required")?.jsonPrimitive?.booleanOrNull ?: false
            }
        }.getOrNull()
    }

    /** Sign in with Telegram: the bot link for this phone to open (the person presses Start, then Allow). */
    suspend fun startTelegramSignIn(deviceLabel: String?): Pair<TelegramBotStart?, SignInResult.Failed?> = withContext(Dispatchers.IO) {
        val (status, reply) = postJson("/api/auth/telegram/start", null, buildJsonObject {
            put("platform", "android")
            deviceLabel?.trim()?.take(60)?.takeIf { it.isNotEmpty() }?.let { put("device_label", it) }
        })
        val started = if (status == 201 && reply != null) runCatching { json.decodeFromJsonElement(TelegramBotStart.serializer(), reply) }.getOrNull() else null
        if (started != null) started to null else null to SignInResult.Failed(status, reply.errorCode() ?: if (status == 201) "invalid_response" else null)
    }

    suspend fun pollTelegramSignIn(id: String, pollToken: String): TelegramSignInPoll = withContext(Dispatchers.IO) {
        val (status, reply) = getJson("/api/auth/telegram/status/$id", pollToken)
        when {
            status == null -> TelegramSignInPoll.Offline
            status == 410 || status == 401 || status == 404 -> TelegramSignInPoll.Expired
            status !in 200..299 || reply == null -> TelegramSignInPoll.Offline
            else -> when (reply["status"]?.jsonPrimitive?.contentOrNull) {
                "pending" -> TelegramSignInPoll.Waiting(confirming = false)
                "waiting_confirm" -> TelegramSignInPoll.Waiting(confirming = true)
                "denied" -> TelegramSignInPoll.Denied
                "expired" -> TelegramSignInPoll.Expired
                else -> TelegramSignInPoll.Done(signInReply(status, reply))
            }
        }
    }

    /** Delete an account that has no email: the person confirms in the Cablegram bot instead of with a mailed code. */
    suspend fun startTelegramDeletion(): TelegramBotStart? = withContext(Dispatchers.IO) {
        val (status, reply) = postJson("/api/account/delete/web-telegram-start", null, buildJsonObject {})
        if (status == 201 && reply != null) runCatching { json.decodeFromJsonElement(TelegramBotStart.serializer(), reply) }.getOrNull() else null
    }

    suspend fun pollTelegramDeletion(id: String, pollToken: String): TelegramDeletionPoll = withContext(Dispatchers.IO) {
        val (status, reply) = getJson("/api/account/delete/telegram-status/$id", pollToken)
        when {
            status == null -> TelegramDeletionPoll.Offline
            status == 401 || status == 404 -> TelegramDeletionPoll.Expired
            status !in 200..299 || reply == null -> TelegramDeletionPoll.Offline
            else -> when (reply["status"]?.jsonPrimitive?.contentOrNull) {
                "deleted" -> TelegramDeletionPoll.Deleted
                "pending" -> TelegramDeletionPoll.Pending
                "cancelled" -> TelegramDeletionPoll.Cancelled
                else -> TelegramDeletionPoll.Expired
            }
        }
    }

    private fun getJson(path: String, token: String?): Pair<Int?, kotlinx.serialization.json.JsonObject?> {
        val builder = Request.Builder().url("${baseUrl.trimEnd('/')}$path").get()
        token?.let { builder.header("Authorization", "Bearer $it") }
        return runCatching {
            client.newCall(builder.build()).execute().use { response ->
                val parsed = runCatching { json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject }.getOrNull()
                response.code to parsed
            }
        }.getOrDefault(null to null)
    }

    private fun signInStep(path: String, body: kotlinx.serialization.json.JsonObject): SignInResult {
        val (status, reply) = postJson(path, null, body)
        if (status == null || status !in 200..299 || reply == null) return SignInResult.Failed(status, reply.errorCode())
        return signInReply(status, reply)
    }

    /** An account (tokens), or a sign-up ticket for a new person. */
    private fun signInReply(status: Int, reply: kotlinx.serialization.json.JsonObject): SignInResult {
        if (reply["status"]?.jsonPrimitive?.contentOrNull == "signup_required") {
            val ticket = reply["signup_ticket"]?.jsonPrimitive?.contentOrNull ?: return SignInResult.Failed(status, "invalid_response")
            return SignInResult.SignupRequired(
                ticket = ticket,
                email = reply["email"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                name = reply["name"]?.jsonPrimitive?.contentOrNull,
            )
        }
        val parsed = runCatching { json.decodeFromJsonElement(AuthTokenResponse.serializer(), reply) }.getOrNull()
            ?: return SignInResult.Failed(status, "invalid_response")
        return SignInResult.SignedIn(
            PhonePairResponse(
                token = parsed.access_token,
                refreshToken = parsed.refresh_token,
                userId = parsed.user_id,
                displayName = parsed.display_name,
                needsName = parsed.display_name.isNullOrBlank(),
                householdId = parsed.household_id,
                phoneDeviceId = parsed.device_id,
            ),
        )
    }

    private fun kotlinx.serialization.json.JsonObject?.errorCode(): String? = this?.get("error")?.jsonPrimitive?.contentOrNull

    suspend fun registerPhoneDevice(token: String, hardwareId: String? = null): PhoneDeviceResponse? = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject { hardwareId?.let { put("hardware_id", it) } })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/devices/phone")
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                json.decodeFromString<PhoneDeviceResponse>(response.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    /**
     * R-2 companion: discover revoked TV capabilities. When the phone can reach
     * the control plane it learns which household devices are revoked; the LAN
     * server then stops accepting those TVs' capability tokens mid-stream.
     * Returns the set of revoked device ids (empty when offline / error).
     */
    suspend fun fetchRevokedDeviceIds(token: String): Set<String> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/me")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use emptySet<String>()
                val me = json.decodeFromString<MeResponse>(response.body?.string().orEmpty())
                me.devices.filter { !it.revokedAt.isNullOrBlank() }.map { it.id }.toSet()
            }
        }.getOrDefault(emptySet())
    }

    /** The signed-in household's name ("" when unnamed); null when offline or on error. */
    suspend fun householdName(token: String): String? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/me")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val household = json.decodeFromString<MeResponse>(response.body?.string().orEmpty()).household
                ((household as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull.orEmpty()
            }
        }.getOrNull()
    }

    /** Active (unrevoked) TVs in the signed-in household; null when offline. */
    suspend fun householdTvs(token: String): List<MeDevice>? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/me")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).await().use { response ->
                if (!response.isSuccessful) return@use null
                json.decodeFromString<MeResponse>(response.body?.string().orEmpty())
                    .devices.filter { it.kind == "tv" && it.revokedAt.isNullOrBlank() }
            }
        }.getOrNull()
    }

    /** Whether this phone's registered device still exists, unrevoked, in the signed-in household. */
    suspend fun phoneDeviceStatus(token: String, deviceId: String): PhoneDeviceStatus = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/me")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use PhoneDeviceStatus.Unknown
                val me = json.decodeFromString<MeResponse>(response.body?.string().orEmpty())
                val device = me.devices.firstOrNull { it.id == deviceId && it.kind == "phone" }
                if (device != null && device.revokedAt.isNullOrBlank()) PhoneDeviceStatus.Registered else PhoneDeviceStatus.Missing
            }
        }.getOrDefault(PhoneDeviceStatus.Unknown)
    }

    // ---- T075 / R-5: private playback approvals (Constitution VI) ----

    /** Ask the control plane which private playback attempts are waiting. */
    suspend fun fetchPendingPrivateApprovals(token: String): List<PendingApproval> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/playback/private-approvals/pending")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use emptyList<PendingApproval>()
                json.decodeFromString<PendingApprovalsResponse>(response.body?.string().orEmpty()).items
            }
        }.getOrDefault(emptyList())
    }

    suspend fun approvePrivatePlayback(token: String, attemptId: String): String? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/playback/private-approvals/$attemptId/approve")
            .header("Authorization", "Bearer $token")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                json.decodeFromString<ApprovalResponse>(response.body?.string().orEmpty()).token
            }
        }.getOrNull()
    }

    suspend fun denyPrivatePlayback(token: String, attemptId: String): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/playback/private-approvals/$attemptId/deny")
            .header("Authorization", "Bearer $token")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    // ---- Profile lock: a TV opens a profile once a phone allows it ----

    suspend fun fetchPendingProfileRequests(token: String): List<PendingApproval> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/profiles/switch-requests/pending")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use emptyList<PendingApproval>()
                json.decodeFromString<PendingProfileRequests>(response.body?.string().orEmpty()).items.map { it.asApproval() }
            }
        }.getOrDefault(emptyList())
    }

    /** False when the request was already answered, expired, or the server could not be reached. */
    suspend fun answerProfileRequest(token: String, requestId: String, allow: Boolean): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/profiles/switch-requests/$requestId/${if (allow) "approve" else "deny"}")
            .header("Authorization", "Bearer $token")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /** Whether TVs must ask a phone before opening a profile; null when offline. */
    suspend fun profileLock(token: String): Boolean? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/me")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val household = json.decodeFromString<MeResponse>(response.body?.string().orEmpty()).household
                ((household as? JsonObject)?.get("profile_lock") as? JsonPrimitive)?.booleanOrNull
            }
        }.getOrNull()
    }

    /** CAB-67: the account's idle time for shared TVs, in minutes; null when offline. */
    suspend fun sharedTvIdleMinutes(token: String): Int? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/me").header("Authorization", "Bearer $token").get().build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val household = json.decodeFromString<MeResponse>(response.body?.string().orEmpty()).household
                ((household as? JsonObject)?.get("shared_tv_idle_minutes") as? JsonPrimitive)?.intOrNull
            }
        }.getOrNull()
    }

    /** The idle time as the server saved it; null when it could not be saved. */
    suspend fun setSharedTvIdleMinutes(token: String, minutes: Int): Int? = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject { put("shared_tv_idle_minutes", minutes) })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/household")
            .header("Authorization", "Bearer $token")
            .patch(body.toRequestBody("application/json".toMediaType()))
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val household = json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject["household"]
                ((household as? JsonObject)?.get("shared_tv_idle_minutes") as? JsonPrimitive)?.intOrNull
            }
        }.getOrNull()
    }

    /** The lock as the server saved it; null when it could not be saved. */
    suspend fun setProfileLock(token: String, on: Boolean): Boolean? = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject { put("profile_lock", on) })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/household")
            .header("Authorization", "Bearer $token")
            .patch(body.toRequestBody("application/json".toMediaType()))
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val household = json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject["household"]
                ((household as? JsonObject)?.get("profile_lock") as? JsonPrimitive)?.booleanOrNull
            }
        }.getOrNull()
    }

    /** The TV device id owning [capability] in this household; null when unknown or offline. */
    suspend fun verifyLanCapability(token: String, capability: String): String? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/lan-capabilities/verify")
            .header("Authorization", "Bearer $token")
            .post(json.encodeToString(buildJsonObject { put("capability", capability) }).toRequestBody("application/json".toMediaType()))
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                json.parseToJsonElement(response.body?.string().orEmpty())
                    .let { (it as kotlinx.serialization.json.JsonObject)["tv_device_id"] }
                    ?.let { (it as kotlinx.serialization.json.JsonPrimitive).content }
            }
        }.getOrNull()
    }

    /** Confirms a TV's LAN pass for a private title; null when invalid or offline. */
    suspend fun verifyLanPass(token: String, pass: String): VerifiedPass? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/playback/lan-passes/verify")
            .header("Authorization", "Bearer $token")
            .post(json.encodeToString(buildJsonObject { put("pass", pass) }).toRequestBody("application/json".toMediaType()))
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = json.decodeFromString<LanPassResponse>(response.body?.string().orEmpty())
                VerifiedPass(
                    originIdentities = body.originIdentities.toSet(),
                    tvDeviceId = body.tvDeviceId,
                    expiresAtMs = java.time.Instant.parse(body.expiresAt).toEpochMilli(),
                )
            }
        }.getOrNull()
    }

    suspend fun setDisplayName(token: String, name: String): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject { put("displayName", name) })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/account/name")
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    /**
     * T078 / R-8: send a remote-control command to one TV. [Accepted] means the server stored it,
     * not that the TV ran it; see [commandStatus]. A network error is retried once with the same
     * body, so the same client-generated ID makes the retry harmless. If both attempts fail on the
     * network, the status is read once: the first attempt may have reached the server after all.
     */
    suspend fun postCommand(
        token: String,
        command: String,
        videoId: String? = null,
        targetDeviceId: String? = null,
        arguments: kotlinx.serialization.json.JsonObject = buildJsonObject {},
    ): CommandSend = withContext(Dispatchers.IO) {
        if (targetDeviceId.isNullOrBlank()) return@withContext CommandSend.Failed
        val id = java.util.UUID.randomUUID().toString()
        val payload = json.encodeToString(remoteCommandBody(command, targetDeviceId, videoId, arguments, id))
        suspend fun attempt(): CommandSend = client.newCall(
            Request.Builder()
                .url("${baseUrl.trimEnd('/')}/api/control/commands")
                .header("Authorization", "Bearer $token")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build(),
        ).await().use { response ->
            when {
                response.isSuccessful -> CommandSend.Accepted(id)
                // The server names the revoked or removed TV; anything else stays a plain failure.
                response.code == 400 && response.body?.string()?.contains("unknown_target_device") == true -> CommandSend.TargetGone
                else -> CommandSend.Failed
            }
        }
        try {
            attempt()
        } catch (_: java.io.IOException) {
            try {
                attempt()
            } catch (_: java.io.IOException) {
                // Stored by a request whose response was lost: the TV will run it, so report it as sent.
                if (commandStatus(token, id) is CommandStatus.Known) CommandSend.Accepted(id) else CommandSend.Failed
            } catch (_: Exception) { CommandSend.Failed }
        } catch (_: Exception) { CommandSend.Failed }
    }

    /** CAB-57: what the TV's player last reported; null when it could not be read (or the server is older). */
    suspend fun tvPlayback(token: String, deviceId: String): TvPlayback? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/control/playback/$deviceId")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).await().use { response ->
                if (!response.isSuccessful) return@use null
                val body = json.parseToJsonElement(response.body?.string().orEmpty()) as JsonObject
                TvPlayback(
                    state = (body["state"] as? JsonPrimitive)?.contentOrNull ?: "unknown",
                    videoId = (body["video_id"] as? JsonPrimitive)?.contentOrNull,
                    originId = (body["origin_id"] as? JsonPrimitive)?.contentOrNull,
                    positionMs = (body["position_ms"] as? JsonPrimitive)?.longOrNull,
                    ageMs = (body["age_ms"] as? JsonPrimitive)?.longOrNull,
                    online = (body["online"] as? JsonPrimitive)?.booleanOrNull ?: true,
                    volume = (body["volume"] as? JsonPrimitive)?.intOrNull,
                    subtitle = (body["subtitle"] as? JsonObject)?.let(::tvSubtitle),
                    subtitleTracks = (body["subtitle_tracks"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? JsonObject)?.let(::tvSubtitle) },
                )
            }
        }.getOrNull()
    }

    /** What the TV did with a command; null when the status could not be read right now. */
    suspend fun commandStatus(token: String, id: String): CommandStatus? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/control/commands/$id")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).await().use { response ->
                when {
                    // This endpoint answers an unknown command with `not_found`, which is not final:
                    // keep asking. Any other 404 (Fastify's route-not-found, or a proxy page) is a
                    // server without the endpoint, so the TV's result cannot be read.
                    response.code == 404 -> {
                        val error = runCatching {
                            (json.parseToJsonElement(response.body?.string().orEmpty()) as? JsonObject)
                                ?.get("error")?.jsonPrimitive?.contentOrNull
                        }.getOrNull()
                        if (error == "not_found") null else CommandStatus.Unsupported
                    }
                    !response.isSuccessful -> null
                    else -> {
                        val body = json.parseToJsonElement(response.body?.string().orEmpty()) as JsonObject
                        CommandStatus.Known(
                            state = (body["status"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                            reason = (body["reason"] as? JsonPrimitive)?.contentOrNull,
                            expiresInMs = (body["expires_in_ms"] as? JsonPrimitive)?.longOrNull,
                        )
                    }
                }
            }
        }.getOrNull()
    }

    suspend fun pushLibrary(
        token: String,
        items: List<LibraryItem>,
        deviceId: String? = null,
    ): Boolean {
        var all = true
        for (item in items) {
            if (!pushLibraryItem(token, item, deviceId)) all = false
        }
        return all
    }

    /** Flow 5: push one catalog item (with fingerprint); used by resumable sync. */
    suspend fun pushLibraryItem(
        token: String,
        item: LibraryItem,
        deviceId: String? = null,
        onImported: (String) -> Unit = {},
    ): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject {
            put("origin_filename", item.filename.ifBlank { item.title })
            put("origin_identity", item.id)
            if ("title" !in item.pendingMetadataFields && !isWeakLocalTitle(item)) put("title", item.title)
            // Echoing the server's own upload URL back would clear the uploaded image.
            item.posterUrl?.takeUnless(::isHouseholdPosterUrl)?.let { put("poster_url", it) }
            if (item.mediaType == "tv" && item.catalogIdentityUserSelected) {
                item.tmdbId?.let { put("series_identity", "tmdb:$it") }
                // Existing API accepts positive seasons; special season 0 remains a local choice.
                item.seasonNumber?.takeIf { it > 0 }?.let { put("season_number", it) }
                item.episodeNumber?.takeIf { it > 0 }?.let { put("episode_number", it) }
            }
            item.durationSeconds?.let { put("duration_seconds", it) }
            if ("mediaType" !in item.pendingMetadataFields) put("media_type", item.mediaType)
            put("private", item.isPrivate)
            if (item.genres.isNotEmpty()) put("genres", buildJsonArray { item.genres.forEach(::add) })
            if (item.sourceUri != null) {
                put("stable_source_key", item.sourceUri)
                put("phone_location", item.sourceUri)
            }
            item.fingerprint?.let { put("source_fingerprint", it) }
            if (!deviceId.isNullOrBlank()) put("serving_device_id", deviceId)
        })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/catalog/items")
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val imported = runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful && response.code != 409) return@use null
                response.body?.string()?.let { json.decodeFromString<CatalogImportResponse>(it) }
            }
        }.getOrNull() ?: return@withContext false
        onImported(imported.id)
        true
    }

    /** CAB-29: called only for a cover the user chose to save to the household. */
    suspend fun uploadPoster(token: String, itemId: String, bytes: ByteArray): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject {
            put("poster_data", Base64.encodeToString(bytes, Base64.NO_WRAP))
        })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/catalog/items/$itemId/poster")
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    suspend fun removePoster(token: String, itemId: String): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/catalog/items/$itemId/poster")
            .header("Authorization", "Bearer $token")
            .delete()
            .build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    suspend fun reconcileSources(token: String, sources: List<LibraryItem>, deviceId: String? = null, fingerprintOf: (LibraryItem) -> String? = { null }): Boolean = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject {
            deviceId?.let { put("serving_device_id", it) }
            put("present_sources", buildJsonArray {
                sources.forEach { item ->
                    buildJsonObject {
                        item.sourceUri?.let {
                            put("stable_source_key", it)
                            put("phone_location", it)
                        }
                        fingerprintOf(item)?.let { put("source_fingerprint", it) }
                    }.also(::add)
                }
            })
        })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/catalog/sources/reconcile")
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    suspend fun fetchCatalog(token: String, failOnError: Boolean = false): List<RemoteCatalogItem> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/catalog/items")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "Could not refresh the catalog (${response.code})" }
                json.decodeFromString<RemoteCatalogResponse>(response.body?.string().orEmpty()).items
            }
        }.getOrElse { if (failOnError) throw it else emptyList() }
    }

    suspend fun pullLibrary(token: String): List<LibraryItem>? = withContext(Dispatchers.IO) {
        val remote = fetchCatalog(token)
        if (remote.isEmpty()) return@withContext null
        remote.map { item ->
            val source = item.sources.firstOrNull()
            LibraryItem(
                id = source?.originIdentity ?: item.id,
                title = item.title ?: "Untitled",
                filename = source?.originFilename ?: item.title ?: "Untitled",
                durationSeconds = item.durationSeconds,
                posterUrl = item.posterUrl,
                importedAt = java.time.Instant.now().toString(),
            )
        }
    }

    suspend fun storageStatus(token: String): StorageStatusResponse? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/storage/status")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                json.decodeFromString<StorageStatusResponse>(response.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    /**
     * Connects the household's own R2 bucket (spec 005). The control plane checks the keys with a real write before it
     * keeps them. [secret] is sent once, over TLS, and is not kept by this class.
     */
    suspend fun connectR2(token: String, accountId: String, bucket: String, accessKeyId: String, secret: String): R2ConnectResult = withContext(Dispatchers.IO) {
        val body = json.encodeToString(buildJsonObject {
            put("account_id", accountId)
            put("bucket", bucket)
            put("access_key_id", accessKeyId)
            put("secret_access_key", secret)
        })
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/storage/connect/r2")
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) return@use R2ConnectResult(null)
                val text = response.body?.string().orEmpty()
                // Only a stable error string is kept; a 400 means a field the server did not accept.
                val code = runCatching { json.decodeFromString<ApiError>(text).error }.getOrNull()
                R2ConnectResult(code?.takeIf { it.matches(Regex("[a-z_]{1,40}")) } ?: if (response.code == 400) "invalid_request" else "http_${response.code}")
            }
        } catch (_: java.io.IOException) {
            R2ConnectResult("offline")
        }
    }

    /**
     * Starts the Google Drive sign-in (spec 006): the server makes the state and PKCE and answers with the Google URL to
     * open in a Custom Tab. [GoogleConnectStart.error] is the server's stable error string when it could not.
     */
    suspend fun connectGoogle(token: String): GoogleConnectStart = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/storage/connect/google")
            .header("Authorization", "Bearer $token")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    val url = runCatching { json.parseToJsonElement(text).jsonObject["authorize_url"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                    return@use if (url != null && url.startsWith("https://")) GoogleConnectStart(url, null) else GoogleConnectStart(null, "invalid_response")
                }
                val code = runCatching { json.decodeFromString<ApiError>(text).error }.getOrNull()
                GoogleConnectStart(null, code?.takeIf { it.matches(Regex("[a-z_]{1,40}")) } ?: "http_${response.code}")
            }
        } catch (_: java.io.IOException) {
            GoogleConnectStart(null, "offline")
        }
    }

    /** Save to Cloud against the household's own storage (specs 005, 006); [token] is the phone's account token. */
    fun ownCloudApi(token: String): OwnCloudApi = object : OwnCloudApi {
        private suspend fun call(path: String, method: String, body: String? = null): String = withContext(Dispatchers.IO) {
            val builder = Request.Builder().url("${baseUrl.trimEnd('/')}$path").header("Authorization", "Bearer $token")
            when (method) {
                "GET" -> builder.get()
                "DELETE" -> builder.delete()
                else -> builder.method(method, (body ?: "{}").toRequestBody("application/json".toMediaType()))
            }
            client.newCall(builder.build()).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    // Only the stable error string is kept; nothing the server echoed is shown or logged.
                    val code = runCatching { json.decodeFromString<ApiError>(text).error }.getOrNull()?.takeIf { it.matches(Regex("[a-z_]{1,40}")) }
                    throw R2ApiException(response.code, code ?: "http_${response.code}")
                }
                text
            }
        }

        override suspend fun start(originIdentity: String, sizeBytes: Long, contentType: String, fileName: String): R2UploadStart =
            json.decodeFromString(call("/api/storage/uploads", "POST", json.encodeToString(buildJsonObject {
                put("attach_to_origin_identity", originIdentity)
                put("size_bytes", sizeBytes)
                put("content_type", contentType)
                put("file_name", fileName)
            })))

        override suspend fun parts(uploadId: String, from: Int, count: Int): R2Parts =
            json.decodeFromString(call("/api/storage/uploads/$uploadId/parts?from=$from&count=$count", "GET"))

        override suspend fun complete(uploadId: String, parts: List<R2PartRef>): R2Done =
            json.decodeFromString(call("/api/storage/uploads/$uploadId/complete", "POST", json.encodeToString(buildJsonObject {
                put("parts", buildJsonArray { parts.forEach { add(buildJsonObject { put("part", it.part); put("etag", it.etag) }) } })
            })))

        override suspend fun session(uploadId: String): DriveSession =
            json.decodeFromString(call("/api/storage/uploads/$uploadId/session", "GET"))

        override suspend fun complete(uploadId: String): R2Done =
            json.decodeFromString(call("/api/storage/uploads/$uploadId/complete", "POST", "{}"))

        override suspend fun abort(uploadId: String) {
            call("/api/storage/uploads/$uploadId", "DELETE")
        }
    }

    /**
     * Where to read this phone title's copy in the household's own storage back from, with the headers that request needs
     * (a presigned R2 URL needs none; Google Drive needs a short-lived bearer token). Null if it has no copy.
     */
    suspend fun ownCloudReadUrl(token: String, originIdentity: String): ReadUrl? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/storage/read-url")
            .header("Authorization", "Bearer $token")
            .post(json.encodeToString(buildJsonObject { put("origin_identity", originIdentity) }).toRequestBody("application/json".toMediaType()))
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                parseReadUrl(response.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    /** Deletes one copy in the household's own storage: the control plane removes the file, and the title keeps its other sources. */
    suspend fun removeOwnCloudSource(token: String, sourceId: String): RemoveCopyResult = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/storage/sources/$sourceId")
            .header("Authorization", "Bearer $token")
            .delete()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) return@use RemoveCopyResult(null)
                val code = runCatching { json.decodeFromString<ApiError>(response.body?.string().orEmpty()).error }.getOrNull()
                RemoveCopyResult(code?.takeIf { it.matches(Regex("[a-z_]{1,40}")) } ?: "http_${response.code}")
            }
        } catch (_: java.io.IOException) {
            RemoveCopyResult("offline")
        }
    }

    suspend fun disconnectStorage(token: String): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/storage/disconnect")
            .header("Authorization", "Bearer $token")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    suspend fun ads(): AdsResponse? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}/api/ads").get().build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                json.decodeFromString<AdsResponse>(response.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    private fun isWeakLocalTitle(item: LibraryItem): Boolean {
        val filenameTitle = item.filename.substringBeforeLast('.').trim()
        return item.title.isBlank() || item.title == filenameTitle || item.title == item.filename
    }
}

/** How `POST /api/account/delete` ended, see [CatalogClient.deleteAccount]. */
enum class AccountDeletionResult { Deleted, WrongCode, RateLimited, SessionExpired, Offline, Failed }

enum class PhoneDeviceStatus { Registered, Missing, Unknown }

/**
 * Runs the call so that cancelling the coroutine cancels the request. A blocking `execute()` keeps
 * running until OkHttp's own timeout, which would defeat a caller's time budget.
 */
private suspend fun okhttp3.Call.await(): okhttp3.Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : okhttp3.Callback {
        override fun onFailure(call: okhttp3.Call, e: java.io.IOException) = cont.resumeWithException(e)
        override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) =
            cont.resume(response) { _, value, _ -> value.close() }
    })
}

internal fun tvSubtitle(o: JsonObject): TvSubtitle? {
    fun text(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull
    val kind = text("kind")?.takeIf { it in setOf("cablegram", "embedded", "off") } ?: return null
    return TvSubtitle(kind, text("id"), text("key"), text("language"), text("label"), (o["text"] as? JsonPrimitive)?.booleanOrNull ?: true, (o["delay_ms"] as? JsonPrimitive)?.longOrNull)
}
