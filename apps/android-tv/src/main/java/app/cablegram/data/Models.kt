package app.cablegram.data

import app.cablegram.BuildConfig
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
data class ServerFeatures(
    val artwork: Boolean = true,
    @SerialName("ai_title_resolution") val aiTitleResolution: Boolean = true,
    val subtitles: Boolean = true,
    val relay: Boolean = true,
    @SerialName("web_import") val webImport: Boolean = true,
    @SerialName("cloud_storage") val cloudStorage: Boolean = true,
    val telegram: Boolean = true,
    @SerialName("lan_playback") val lanPlayback: Boolean = true,
    @SerialName("profile_lock") val profileLock: Boolean = true,
)

/** `GET /api/server`. Defaults describe an older hosted server that predates the endpoint. */
@Serializable
data class ServerCapabilities(
    val edition: String = "hosted",
    val features: ServerFeatures = ServerFeatures(),
)

/** Loopback, `.local`/`.lan` names and private IPv4 ranges. Parsed, so a public name like `10.example.com` is not private. */
fun isPrivateLanHost(host: String): Boolean {
    val h = host.trim().lowercase().removeSurrounding("[", "]")
    if (h == "localhost" || h == "::1" || h.endsWith(".local") || h.endsWith(".lan")) return true
    val parts = h.split(".")
    if (parts.size != 4 || !parts.all { it.toIntOrNull() in 0..255 }) return false
    val a = parts[0].toInt()
    val b = parts[1].toInt()
    return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
}

/** Cleartext is accepted only for private-network hosts; everything else must be HTTPS. */
fun normalizeServerUrl(value: String): String? = runCatching {
    val uri = java.net.URI(value.trim())
    val host = uri.host ?: return null
    val ok = (uri.scheme == "https" || (uri.scheme == "http" && isPrivateLanHost(host))) &&
        uri.userInfo == null && uri.query == null && uri.fragment == null
    if (ok) "${uri.scheme}://${uri.rawAuthority}" else null
}.getOrNull()

@Serializable
data class AccountCredential(
    val sessionId: String,
    val token: String,
    val userId: String? = null,
    /** The LAN credential minted when this account's phone paired the TV; each account has its own. */
    val lanCapability: String? = null,
) {
    val effectiveUserId: String?
        get() = userId ?: extractUserIdFromToken(token)
}

fun extractUserIdFromToken(token: String): String? = tokenClaim(token, "sub")

/** The household a TV or phone token belongs to (its `household_id` claim). Not verified: only to match accounts here. */
fun extractHouseholdIdFromToken(token: String): String? = tokenClaim(token, "household_id")

private fun tokenClaim(token: String, claim: String): String? = runCatching {
    val parts = token.split(".")
    if (parts.size >= 2) {
        val payload = parts[1]
        val bytes = runCatching {
            android.util.Base64.decode(payload, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
        }.getOrElse {
            java.util.Base64.getUrlDecoder().decode(payload)
        }
        val jsonStr = String(bytes, Charsets.UTF_8)
        Json.parseToJsonElement(jsonStr).jsonObject[claim]?.jsonPrimitive?.content
    } else null
}.getOrNull()

@Serializable
data class DeviceSession(
    val sessionId: String,
    val pairingToken: String,
    val pin: String,
    val qrUrl: String,
    val phoneQrUrl: String? = null,
    val expiresAt: String,
)

@Serializable
data class PairingStatus(
    val status: String,
    val token: String? = null,
    @SerialName("sessionId") val sessionId: String? = null,
    @SerialName("phoneHost") val phoneHost: String? = null,
    @SerialName("phonePort") val phonePort: Int? = null,
    @SerialName("phonePublicBaseUrl") val phonePublicBaseUrl: String? = null,
    @SerialName("lan_capability") val lanCapability: String? = null,
)

@Serializable
data class TvCommand(
    val id: String,
    val command: String,
    val payload: Map<String, JsonElement> = emptyMap(),
    @SerialName("expires_at_ms") val expiresAtMs: Long? = null,
    /** Time left when the server sent it; lets a TV with a wrong clock compute a local deadline. */
    @SerialName("expires_in_ms") val expiresInMs: Long? = null,
    /** Absolute seek from this process's media session; never read from a relay/Cast JSON payload. */
    @kotlinx.serialization.Transient val localSeekToMs: Long? = null,
)

@Serializable
data class TvCommandLibrary(val commands: List<TvCommand> = emptyList())

@Serializable
data class TvPlaybackState(
    val videoId: String? = null,
    val title: String? = null,
    val artworkUrl: String? = null,
    val positionSeconds: Int = 0,
    val durationSeconds: Int? = null,
    val isPlaying: Boolean = false,
    val volume: Int = 100,
    val muted: Boolean = false,
    val updatedAt: String = "",
    val stale: Boolean = false,
)

@Serializable
data class TvPlaybackStateResponse(val state: TvPlaybackState? = null)

@Serializable
data class Profile(
    val id: String,
    val name: String,
    @SerialName("profile_type") val profileType: String = "adult",
    @SerialName("pin_set") val pinSet: Boolean = false,
    @JsonNames("avatar_url")
    @SerialName("avatarUrl") val avatarUrl: String? = null,
    @SerialName("ui_language") val uiLanguage: String = "en",
    /** How this profile's subtitles look (#241); null or absent means the defaults. See [app.cablegram.player.SubtitleStyle]. */
    @SerialName("subtitle_style") val subtitleStyle: JsonElement? = null,
) {
    fun resolvedAvatarUrl(apiBaseUrl: String = BuildConfig.API_BASE_URL): String? {
        val url = avatarUrl?.trim().orEmpty()
        if (url.isEmpty()) return null
        if (url.startsWith("http://") || url.startsWith("https://") || url.startsWith("data:")) return url
        return apiBaseUrl.trimEnd('/') + "/" + url.trimStart('/')
    }
}

@Serializable
data class ProfileLibrary(val profiles: List<Profile> = emptyList())

@Serializable
data class ProfileSwitchRequest(
    @SerialName("requestId") val requestId: String,
    val status: String,
    @SerialName("profileName") val profileName: String? = null,
    @SerialName("bot_blocked") val botBlocked: Boolean = false,
)

data class TelegramStartResult(
    val id: String,
    val apiId: Int,
    val apiHash: String,
    val botUsername: String,
    val startParam: String,
    val expiresAt: String,
)

data class BotLinkStartResult(
    val id: String,
    val botUsername: String,
    val startParam: String,
    val expiresAt: String,
)

data class DeleteTelegramStartResult(
    val id: String,
    val botUsername: String,
    val startParam: String,
    val pollToken: String,
    val expiresAt: String,
)

/** Deleting the account from the TV: waiting for Delete account in the bot ([link] opens it), or how it ended. */
sealed interface TvAccountDeletion {
    /** [sentByTv]: the TV's own Telegram sent the bot the start; otherwise the person scans the QR code. */
    data class Waiting(val link: String, val sentByTv: Boolean = false) : TvAccountDeletion
    data object Cancelled : TvAccountDeletion
    data object Failed : TvAccountDeletion
}

data class MeOverview(
    val email: String?,
    val telegramUserId: String?,
    val telegramBotLinked: Boolean,
    val telegramBotBlocked: Boolean,
    val telegramSection: Boolean,
    val profileLockDisabled: Boolean,
)

@Serializable
data class VideoLibrary(val videos: List<Video> = emptyList())

/** One of the account's collections, as the catalog names it on a title. */
@Serializable
data class CollectionRef(val id: String, val name: String)

@Serializable
data class Video(
    val id: String,
    val title: String? = null,
    @SerialName("duration_seconds") val durationSeconds: Int? = null,
    @SerialName("file_size_bytes") val fileSizeBytes: Long? = null,
    @SerialName("thumbnail_file_id") val thumbnailFileId: String? = null,
    @SerialName("added_at") val addedAtTimestamp: String = "",
    // `ingesting` means the bot is still copying/remuxing this video for TV playback.
    val tier: String = "hot",
    @SerialName("resume_position_seconds") val resumePositionSeconds: Int? = null,
    /** Played to the end by this profile (then [resumePositionSeconds] is null). */
    val finished: Boolean = false,
    /** When this profile last played it, in epoch milliseconds; null when never, or from a server that doesn't say. */
    val watchedAtMs: Long? = null,
    @SerialName("release_year") val releaseYear: Int? = null,
    val resolution: String? = null,
    val overview: String? = null,
    @SerialName("poster_url") val posterUrl: String? = null,
    /** #245: the poster to draw when [posterUrl] (a channel photo on the phone) can't be loaded. */
    @SerialName("poster_fallback_url") val posterFallbackUrl: String? = null,
    @SerialName("backdrop_url") val backdropUrl: String? = null,
    val genres: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
    val director: String? = null,
    @SerialName("collection_name") val collectionName: String? = null,
    /** The account's own collections this title is in (Kids, Favourites…), from the catalog. */
    val collections: List<CollectionRef> = emptyList(),
    @SerialName("tmdb_id") val tmdbId: Int? = null,
    @SerialName("media_type") val mediaType: String = "movie",
    @SerialName("season_number") val seasonNumber: Int? = null,
    @SerialName("episode_number") val episodeNumber: Int? = null,
    @SerialName("episode_title") val episodeTitle: String? = null,
    @SerialName("match_status") val matchStatus: String = "pending",
    @SerialName("ingest_progress") val ingestProgress: Int? = null,
    @SerialName("ingest_stage") val ingestStage: String? = null,
    @SerialName("ingest_label") val ingestLabel: String? = null,
    @SerialName("in_my_list") val inMyList: Boolean = false,
    val playbackUrl: String? = null,
    val source: String? = null,
    val lanPlaybackUrl: String? = null,
    val cloudPlaybackUrl: String? = null,
    val relayPlaybackUrl: String? = null,
    val availableOnLan: Boolean = false,
    val availableOnCloud: Boolean = false,
    val availableOnRelay: Boolean = false,
    val originIdentity: String? = null,
    /** A private title: the TV shows a branded stand-in, never its own poster or backdrop. */
    val isPrivate: Boolean = false,
    /** Where the title can play from (catalog source kinds), for the poster's source badge. */
    val sourceKinds: List<String> = emptyList(),
    /** Every source is gone (e.g. the phone no longer has the file): shown dimmed with an Unavailable badge, as on the phone. */
    val unavailable: Boolean = false,
)

/** The poster badge naming where titles play from, e.g. "Phone · Telegram"; null when no source is available. */
fun sourceBadge(kinds: Collection<String>): String? =
    listOf(
        "telegram" to "Telegram",
        "own_cloud" to "Cloud",
        "cloud_object" to "Cloud",
        "phone_local" to "Phone",
        "web" to "Web",
    ).filter { (kind, _) -> kind in kinds }.map { it.second }.distinct().joinToString(" · ").ifEmpty { null }

/**
 * Phones identify titles by their own local id (the catalog's origin
 * identity); the TV library is keyed by catalog id. Accept either.
 */
fun findRemoteTitle(videos: List<Video>, videoId: String?): Video? {
    if (videoId.isNullOrBlank()) return null
    return videos.firstOrNull { it.id == videoId } ?: videos.firstOrNull { it.originIdentity == videoId }
}

fun Video.hasCompletedIngest(): Boolean {
    if (tier == "ingesting") return false
    if (ingestStage.equals("ready", ignoreCase = true) || (ingestProgress ?: 0) >= 100) return true
    return tier == "hot" || tier == "hot+r2" || tier == "r2" || tier == "evicted" || tier == "failed"
}

@Serializable
data class PlaybackResponse(
    val status: String,
    val url: String? = null,
    @SerialName("failure_reason") val failureReason: String? = null,
    @SerialName("mime_type") val mimeType: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val expiresAt: String? = null,
    val pollAfterSeconds: Int? = null,
    val resumePositionSeconds: Int? = null,
    val subtitles: List<SubtitleTrack> = emptyList(),
    val media: MediaInfo? = null,
    val loadingVideoUrl: String? = null,
    val prepareProgress: Int? = null,
    val prepareStage: String? = null,
    val prepareLabel: String? = null,
    val title: String? = null,
    @SerialName("poster_url") val posterUrl: String? = null,
    // T075 / R-5: one-time private playback approval fields.
    @SerialName("attempt_id") val attemptId: String? = null,
    @SerialName("approval_token") val approvalToken: String? = null,
    /**
     * Spec 003: the other path to the same bytes (relay when [url] is LAN, LAN when [url] is the
     * relay). The player switches to it when [url] is unreachable or stalls.
     */
    @kotlinx.serialization.Transient val fallbackUrl: String? = null,
    /**
     * The headers [fallbackUrl] needs, kept apart from [headers] so a cloud bearer token is never sent to a phone, a relay
     * or a local stream (spec 006). Empty for every fallback today.
     */
    @kotlinx.serialization.Transient val fallbackHeaders: Map<String, String> = emptyMap(),
    /**
     * Review fix 9: a fallback that costs requests to find (the phone's own Telegram session) is looked up
     * only when the player actually needs it, not before every Telegram playback starts.
     */
    @kotlinx.serialization.Transient val fallbackResolver: (suspend () -> String?)? = null,
)

/** A saved Cablegram subtitle: [id] changes whenever the person picks a new one, [label] is what the TV menu shows. */
data class SmartSubtitle(val id: String, val label: String, val content: String)

/** Inline subtitles (smart subtitles), in track order. */
fun PlaybackResponse.smartSubtitles(): List<SmartSubtitle> = subtitles.mapNotNull { track ->
    val content = track.content?.takeIf(String::isNotBlank) ?: return@mapNotNull null
    val name = track.label?.takeIf(String::isNotBlank) ?: track.language?.takeIf(String::isNotBlank) ?: "Subtitles"
    SmartSubtitle(track.trackId, "$name · Cablegram", content)
}

@Serializable
data class LoadingVideosResponse(
    val videos: List<String> = emptyList(),
)

/** The clip bucket behind its own domain (not the rate-limited r2.dev address); see [SignatureClips]. */
const val SIGNATURE_CLIP_BASE = "https://media.cablegram.app"
/** The same bucket's r2.dev address: a fallback only, it is rate-limited. */
const val LEGACY_CLIP_BASE = "https://pub-e1061ea99e4c4c17bf26411787d5a160.r2.dev"

/** The waiting clip: the Cablegram TV holding a "Your ad here" banner. It has no sound track, so it never holds the
 * TV's audio while a film starts. The older brand clips are still in the bucket. */
val DEFAULT_LOADING_VIDEOS = listOf(
    "$SIGNATURE_CLIP_BASE/gemini_generated_video_70f03baf-nosound.mp4",
)

/** The clips the opening plays on a cold launch, with their sound: the brand clips, not the ad placeholder above. */
val OPENING_VIDEOS = listOf(
    "$SIGNATURE_CLIP_BASE/71d5c9fa12bcb2c00065650ec0a9c036_1788595470(1).mp4",
    "$SIGNATURE_CLIP_BASE/8ce3920ad5938019cd4da4a35b10e4d3_1788596836%20copy.mp4",
    "$SIGNATURE_CLIP_BASE/Italy.mp4",
    "$SIGNATURE_CLIP_BASE/Japan.mp4",
    "$SIGNATURE_CLIP_BASE/Paris.mp4",
    "$SIGNATURE_CLIP_BASE/Persian.mp4",
    "$SIGNATURE_CLIP_BASE/a0973935ccd2cacdf98b9957473a7b46_1788595113.mp4",
    "$SIGNATURE_CLIP_BASE/a4571b080d6c76759e3bb973c3ca8ce8_1788597900%20copy.mp4",
    "$SIGNATURE_CLIP_BASE/africa.mp4",
    "$SIGNATURE_CLIP_BASE/arabic.mp4",
    "$SIGNATURE_CLIP_BASE/brazil.mp4",
    "$SIGNATURE_CLIP_BASE/c51e98d6da756d6f38c62a2651a7cc8f_1788595799%20copy.mp4",
    "$SIGNATURE_CLIP_BASE/germany.mp4",
    "$SIGNATURE_CLIP_BASE/mexico.mp4",
    "$SIGNATURE_CLIP_BASE/russia.mp4",
)

fun getRandomOpeningVideoUrl(): String = if (SignatureClips.enabled) SignatureClips.pick(OPENING_VIDEOS) else ""

fun getRandomLoadingVideoUrl(): String = if (SignatureClips.enabled) SignatureClips.pick(DEFAULT_LOADING_VIDEOS) else ""

const val TELEGRAM_PASSWORD_VIDEO_URL = "$SIGNATURE_CLIP_BASE/custom/pass.mp4"

const val PRIVACY_POLICY_URL = "https://cablegram.app/privacy.html"
const val SOURCE_CODE_URL = "https://github.com/seep-labs/cablegram-apps"
const val DEMO_ID_PREFIX = "demo:"

fun isDemoVideoId(videoId: String): Boolean = videoId.startsWith(DEMO_ID_PREFIX)

private data class DemoTitle(
    val slug: String,
    val title: String,
    val url: String,
    val posterUrl: String,
    val overview: String,
    val year: Int,
    val durationSeconds: Int,
)

private const val DEMO_FILM_BASE = "https://samples.cablegram.app"

// Blender Foundation films under CC BY 3.0, the same files as a store reviewer's library.
private val DEMO_TITLES = listOf(
    DemoTitle(
        slug = "sintel",
        title = "Sintel",
        url = "$DEMO_FILM_BASE/sintel.mp4",
        posterUrl = "$DEMO_FILM_BASE/sintel.jpg",
        overview = "© Blender Foundation | durian.blender.org. Licensed under CC BY 3.0.",
        year = 2010,
        durationSeconds = 888,
    ),
    DemoTitle(
        slug = "tears-of-steel",
        title = "Tears of Steel",
        url = "$DEMO_FILM_BASE/tears-of-steel.mp4",
        posterUrl = "$DEMO_FILM_BASE/tears-of-steel.jpg",
        overview = "(CC) Blender Foundation | mango.blender.org. Licensed under CC BY 3.0.",
        year = 2012,
        durationSeconds = 734,
    ),
)

fun demoLibraryVideos(): List<Video> = DEMO_TITLES.map { item ->
    Video(
        id = DEMO_ID_PREFIX + item.slug,
        title = item.title,
        durationSeconds = item.durationSeconds,
        addedAtTimestamp = "1970-01-01T00:00:00Z",
        tier = "hot",
        overview = item.overview,
        releaseYear = item.year,
        posterUrl = item.posterUrl,
        backdropUrl = item.posterUrl,
        genres = listOf("Demo"),
        mediaType = "movie",
        matchStatus = "matched",
        ingestProgress = 100,
        ingestStage = "ready",
        ingestLabel = "Ready",
    )
}

fun demoPlaybackUrl(videoId: String): String? {
    val slug = videoId.removePrefix(DEMO_ID_PREFIX)
    return DEMO_TITLES.firstOrNull { it.slug == slug }?.url
}

@Serializable
data class MediaInfo(
    val videoCodec: String? = null,
    val videoProfile: String? = null,
    val videoBitDepth: Int? = null,
    val videoLevel: Int? = null,
    val width: Int? = null,
    val height: Int? = null,
    val audioCodec: String? = null,
    val audioChannels: Int? = null,
)

@Serializable
data class TranscodeResponse(
    val status: String,
    val pollAfterSeconds: Int? = null,
)

@Serializable
data class SubtitleTrack(
    val trackId: String,
    val language: String? = null,
    val label: String? = null,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val url: String,
    /** Synchronized WebVTT delivered inline so no second authenticated fetch is needed (smart subtitles). */
    val content: String? = null,
)

@Serializable
data class SubtitlePlaybackResponse(
    val subtitles: List<SubtitleTrack> = emptyList(),
    /** Timing fixes for tracks inside the file, by [EmbeddedSubtitleKeys] key. */
    val embeddedTimings: List<EmbeddedTiming> = emptyList(),
)

@Serializable
data class EmbeddedTiming(val track: String, val offsetMs: Long)

@Serializable
private data class ApiError(
    val error: String? = null,
    val message: String? = null,
)

class ApiException(
    val statusCode: Int,
    override val message: String,
    val error: String? = null,
) : Exception(message)

/**
 * Set by the app: called when the control plane says this TV's end time has passed (`401 device_expired`,
 * spec 004 US8), so it can wipe what it stored. A process-wide hook, because the error can surface from any call.
 */
@Volatile internal var onDeviceExpired: (() -> Unit)? = null

internal fun decodeApiError(statusCode: Int, body: String, json: kotlinx.serialization.json.Json): ApiException {
    val parsed = runCatching { json.decodeFromString<ApiError>(body) }.getOrNull()
    if (statusCode == 401 && parsed?.error == "device_expired") onDeviceExpired?.invoke()
    return ApiException(
        statusCode,
        parsed?.message ?: parsed?.error ?: "Request failed ($statusCode)",
        parsed?.error,
    )
}

/**
 * Whether a renewed playback needs the player reloaded. A signed URL (R2) changes with every renewal; a Drive URL stays
 * the same and only the bearer header changes, so the headers count too (spec 006).
 */
fun playbackNeedsReload(current: PlaybackResponse, renewed: PlaybackResponse): Boolean =
    renewed.url != null && (renewed.url != current.url || renewed.headers != current.headers)
