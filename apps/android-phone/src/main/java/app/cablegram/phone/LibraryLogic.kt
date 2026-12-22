package app.cablegram.phone

enum class StorageBadge { Local, Cloud, Both, Saving, Failed, Unavailable, NotOnPhone, Telegram }

fun storageBadge(item: LibraryItem): StorageBadge = when {
    item.transferStatus == TRANSFER_SAVING -> StorageBadge.Saving
    item.transferStatus == TRANSFER_FAILED && !item.cloudObjectPresent -> StorageBadge.Failed
    item.sourceKind == "telegram" -> if (item.sourceAvailable == false) StorageBadge.Unavailable else StorageBadge.Telegram
    // A web title streams from its link: nothing of it is on the phone.
    item.sourceKind == "web" -> StorageBadge.Cloud
    // Saved to Telegram: still on the phone too (Both), or only in Telegram once the phone copy was freed.
    item.telegramCopy && item.sourceAvailable == false -> StorageBadge.Telegram
    item.telegramCopy && !item.cloudObjectPresent -> StorageBadge.Both
    // Saved to the user's own R2 bucket: same two states.
    item.ownCloudCopy && item.sourceAvailable == false -> StorageBadge.Cloud
    item.ownCloudCopy && !item.cloudObjectPresent -> StorageBadge.Both
    item.sourceAvailable == false -> when {
        item.cloudObjectPresent -> StorageBadge.Cloud
        item.householdOnly -> StorageBadge.NotOnPhone
        else -> StorageBadge.Unavailable
    }
    item.storageState == STORAGE_BOTH || (item.copied && item.cloudObjectPresent) -> StorageBadge.Both
    item.storageState == STORAGE_CLOUD || (!item.copied && item.cloudObjectPresent) -> StorageBadge.Cloud
    else -> StorageBadge.Local
}

fun storageBadgeLabel(badge: StorageBadge, resources: android.content.res.Resources): String = resources.getString(when (badge) {
    StorageBadge.Local -> R.string.ui_on_phone_9557b8
    StorageBadge.Cloud -> R.string.ui_cloud_b977b9
    StorageBadge.Both -> R.string.ui_badge_phone_cloud
    StorageBadge.Saving -> R.string.ui_saving_23e392
    StorageBadge.Failed -> R.string.ui_badge_save_failed
    StorageBadge.Unavailable -> R.string.ui_badge_unavailable
    StorageBadge.NotOnPhone -> R.string.ui_badge_not_on_phone
    StorageBadge.Telegram -> R.string.ui_cloud_telegram_798118
})

fun storageStatusLine(item: LibraryItem, resources: android.content.res.Resources): String = when (storageBadge(item)) {
    StorageBadge.Local -> resources.getString(R.string.ui_on_phone_9557b8)
    StorageBadge.Cloud -> resources.getString(R.string.ui_cloud_b977b9)
    StorageBadge.Both -> resources.getString(R.string.ui_available_on_phone_cloud_50eb85)
    StorageBadge.Saving -> resources.getString(R.string.ui_on_phone_saving_561d79)
    StorageBadge.Failed -> resources.getString(R.string.ui_cloud_save_failed_open_to_retry_a39bc6)
    StorageBadge.Unavailable -> resources.getString(R.string.ui_source_unavailable_title_kept_in_library_1c80a2)
    StorageBadge.NotOnPhone -> resources.getString(R.string.ui_in_your_household_library_file_not_on_this_phone_698618)
    StorageBadge.Telegram -> resources.getString(R.string.ui_cloud_telegram_798118)
}

/**
 * A new, unmatched Telegram title (spec 004 T008) is marked for the owner once, after [graceMs], and never again.
 * Nothing is looked up automatically: details come from Edit artwork.
 */
fun needsTelegramMatchPrompt(matchStatus: String?, createdAt: java.time.Instant?, now: java.time.Instant, alreadyPrompted: Boolean, graceMs: Long = 90_000): Boolean =
    !alreadyPrompted && matchStatus == "unmatched" && createdAt != null &&
        now.toEpochMilli() - createdAt.toEpochMilli() >= graceMs

fun continueWatching(items: List<LibraryItem>): List<LibraryItem> =
    items.filter(::isStarted)
        .sortedByDescending { it.lastWatchedAt.orEmpty() }

fun recentlyAdded(items: List<LibraryItem>): List<LibraryItem> =
    items.sortedByDescending { it.importedAt }.take(20)

fun movies(items: List<LibraryItem>): List<LibraryItem> =
    items.filter { it.mediaType != "tv" }

fun tvShows(items: List<LibraryItem>): List<LibraryItem> =
    items.filter { it.mediaType == "tv" }

fun watchFraction(item: LibraryItem): Float {
    val duration = item.durationSeconds ?: return 0f
    if (duration <= 0) return 0f
    return (item.positionSeconds.toFloat() / duration).coerceIn(0f, 1f)
}

fun remainingLabel(item: LibraryItem, resources: android.content.res.Resources): String {
    val duration = item.durationSeconds ?: return ""
    val left = (duration - item.positionSeconds).coerceAtLeast(0)
    return formatDuration(left)?.let { resources.getString(R.string.ui_left_bc8cab, it) }.orEmpty()
}

fun formatDuration(seconds: Int?): String? {
    if (seconds == null || seconds <= 0) return null
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024) return "%.1f MB".format(mb)
    return "%.1f GB".format(mb / 1024.0)
}

fun formatRate(bytesPerSec: Long): String {
    if (bytesPerSec <= 0) return ""
    return "${formatBytes(bytesPerSec)}/s"
}

fun etaLabel(remainingBytes: Long, bytesPerSec: Long, resources: android.content.res.Resources): String {
    if (bytesPerSec <= 0) return ""
    val seconds = (remainingBytes / bytesPerSec).toInt().coerceAtLeast(1)
    return if (seconds < 60) resources.getString(R.string.ui_sec_remaining_209f74, seconds) else resources.getString(R.string.ui_min_remaining_9ef9c7, (seconds + 59) / 60)
}

fun transferFraction(item: LibraryItem): Float {
    val total = item.uploadTotal ?: item.fileSizeBytes ?: return 0f
    if (total <= 0) return 0f
    return ((item.uploadBytes ?: 0).toFloat() / total).coerceIn(0f, 1f)
}

fun searchLibrary(items: List<LibraryItem>, query: String): List<LibraryItem> {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return items
    return items.filter { item ->
        item.title.lowercase().contains(needle) ||
            item.filename.lowercase().contains(needle) ||
            item.year?.toString() == needle ||
            item.genres.any { it.lowercase().contains(needle) }
    }
}

fun libraryMediaBytes(items: List<LibraryItem>): Long =
    items.filter { it.copied }.sumOf { it.fileSizeBytes ?: 0L }

/** Bytes copied to the household's own storage (Drive or R2). */
fun cloudMediaBytes(items: List<LibraryItem>): Long =
    items.filter { it.ownCloudCopy }.sumOf { it.fileSizeBytes ?: 0L }

fun cloudAvailableBytes(items: List<LibraryItem>, cap: Long = CABLEGRAM_CLOUD_CAP_BYTES, unlimited: Boolean = false): Long {
    if (unlimited) return Long.MAX_VALUE / 4
    return (cap - cloudMediaBytes(items)).coerceAtLeast(0)
}

/**
 * Free up space: only once a verified copy exists off this phone (Telegram after Save to Telegram, or the household's own
 * storage, which the control plane verifies by size before it records the copy). A copy kept inside the app on this phone
 * does not count (CAB-38).
 */
fun canRemoveLocalCopy(item: LibraryItem): Boolean =
    item.sourceAvailable != false && (item.telegramCopy || item.ownCloudCopy) && item.copied && item.transferStatus != TRANSFER_SAVING

/**
 * The phone still has this title's video: stored inside the app, or readable at its original place on the phone (a title
 * imported by reference has `copied` false but plays from there). A source known to be gone does not count.
 */
fun phoneStillHoldsVideo(item: LibraryItem): Boolean =
    item.copied || (item.sourceUri != null && item.sourceAvailable != false)

/**
 * Remove just the copy in the household's own storage (spec 006). Only while this phone still holds the video: removing the
 * only copy of a title is a different, bigger step ("Remove title"), so it is not offered here.
 */
fun canRemoveOwnCloudCopy(item: LibraryItem): Boolean =
    item.ownCloudCopy && item.ownCloudSourceId != null && phoneStillHoldsVideo(item) && item.transferStatus != TRANSFER_SAVING

/** The catalog id of a title's usable copy in the household's own storage, or null. */
fun ownCloudSourceIdOf(sources: List<RemoteCatalogSource>): String? =
    sources.firstOrNull { it.kind == "own_cloud" && it.archiveState != "archived" && it.availability != "unavailable" }?.id

/**
 * Save to Telegram (spec 004 T011). Private titles never go to Telegram: the channel would hold a copy that any
 * device signed in to the account can play, which the phone's approval for private titles is meant to prevent.
 */
fun canSaveToTelegram(item: LibraryItem): Boolean =
    item.sourceKind == "phone_local" && !item.telegramCopy && !item.isPrivate && !item.householdOnly &&
        item.sourceAvailable != false && item.transferStatus != TRANSFER_SAVING

/** Why a file can't be saved to Telegram before any upload starts, or null when it fits (2 GB, or 4 GB with Premium). */
fun telegramUploadRefusal(sizeBytes: Long, limitBytes: Long): String? = when {
    sizeBytes <= 0 -> "Cablegram can't tell how big this video is."
    sizeBytes > limitBytes -> "This video is ${formatGigabytes(sizeBytes)} GB. Telegram accepts files up to ${formatGigabytes(limitBytes)} GB " +
        "on your account" + if (limitBytes < 3_000L * 1024 * 1024) " (4 GB with Telegram Premium)." else "."
    else -> null
}

private fun formatGigabytes(bytes: Long): String = String.format(java.util.Locale.US, "%.1f", bytes / (1024.0 * 1024 * 1024))

/**
 * Web titles are not saved: Cablegram no longer keeps copies of web videos on its server (CAB-27), and saving them to the
 * household's own storage is not built yet. They still play from the original link.
 */
fun canSaveToCloud(item: LibraryItem): Boolean =
    item.sourceKind != "telegram" && item.sourceKind != "web" && item.sourceAvailable != false && !item.cloudObjectPresent && !item.ownCloudCopy && item.transferStatus != TRANSFER_SAVING

fun freeUpCandidates(items: List<LibraryItem>): List<LibraryItem> =
    items.filter(::canRemoveLocalCopy).sortedByDescending { it.fileSizeBytes ?: 0L }

fun freeUpBytes(items: List<LibraryItem>): Long =
    freeUpCandidates(items).sumOf { it.fileSizeBytes ?: 0L }

fun itemMatchesCollection(item: LibraryItem, collectionId: String): Boolean =
    collectionId in item.collectionIds

fun cloudFiles(items: List<LibraryItem>): List<LibraryItem> =
    items.filter { it.ownCloudCopy }.sortedByDescending { it.fileSizeBytes ?: 0L }

fun needsTitleInput(vararg labels: String?): Boolean = firstCatalogHint(*labels) == null

enum class ImportMetadataAction { PromptForCorrection, Ready }

fun importMetadataAction(@Suppress("UNUSED_PARAMETER") item: LibraryItem): ImportMetadataAction =
    ImportMetadataAction.Ready

/**
 * A readable filename may skip title correction only after the local probe
 * produced artwork. Placeholder-only items still need the frame chooser.
 */
fun needsArtworkChoice(item: LibraryItem): Boolean =
    item.artworkOrigin == ARTWORK_PLACEHOLDER &&
        item.posterPath.isNullOrBlank() &&
        item.posterUrl.isNullOrBlank()

fun catalogMayReplaceArtwork(item: LibraryItem): Boolean =
    !item.artworkUserSelected

/** #245: the title shows its library channel post's photo, which a catalog (TMDB) poster doesn't replace. */
fun channelPosterKept(item: LibraryItem): Boolean =
    item.artworkOrigin == ARTWORK_CHANNEL && item.channelPosterMessageId != null && item.channelPosterShown == item.channelPosterMessageId

fun catalogPosterMayReplace(item: LibraryItem): Boolean = catalogMayReplaceArtwork(item) && !channelPosterKept(item)

private val householdPosterPath = Regex("/api/catalog/items/[^/]+/poster$")

/** The server's copy of a cover a phone uploaded; the phone that shared it keeps drawing its own file. */
fun isHouseholdPosterUrl(url: String?): Boolean = url != null && householdPosterPath.containsMatchIn(url)

/**
 * CAB-29: only a cover made on this phone (a video frame or the user's image) can be saved to the
 * household. Catalog covers already reach TVs by URL, and private videos keep everything local.
 */
fun canSaveArtworkToHousehold(item: LibraryItem): Boolean =
    // #245: a library channel photo stays on the phone; TVs get it from the phone.
    !item.isPrivate && item.artworkOrigin != ARTWORK_CHANNEL && !item.posterPath.isNullOrBlank() &&
        (item.posterUrl.isNullOrBlank() || isHouseholdPosterUrl(item.posterUrl))

fun artworkSavedToHousehold(item: LibraryItem): Boolean =
    item.householdArtworkVersion == item.posterVersion && canSaveArtworkToHousehold(item)

enum class HouseholdArtworkStep { None, Upload, Remove }

/** Frames stay on the phone unless the user saved exactly this cover; anything else uploaded is removed. */
fun householdArtworkStep(item: LibraryItem): HouseholdArtworkStep = when {
    artworkSavedToHousehold(item) ->
        if (item.householdArtworkUploadedVersion == item.posterVersion) HouseholdArtworkStep.None else HouseholdArtworkStep.Upload
    item.householdArtworkUploadedVersion != null -> HouseholdArtworkStep.Remove
    else -> HouseholdArtworkStep.None
}

fun visibleBrowseEntries(entries: List<BrowseEntry>, videosOnly: Boolean): List<BrowseEntry> {
    // Flow 2 (legacy parity): browse lists video files only. The `videosOnly`
    // parameter is kept for call-site compatibility but never weakens the
    // filter — pictures/audio/documents never appear.
    val shown = entries.filterNot { isHiddenBrowseName(it.name) }
        .filter { it.isDirectory || it.isVideo || canAddAsVideo(it) }
    return shown.sortedWith(compareByDescending<BrowseEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
}

fun canAddAsVideo(entry: BrowseEntry): Boolean {
    if (entry.isDirectory) return false
    if (entry.isVideo) return true
    val type = entry.mime.lowercase()
    if (type.startsWith("image/") || type.startsWith("audio/") || type.startsWith("text/")) return false
    if (type == "application/pdf") return false
    val ext = entry.name.substringAfterLast('.', "").lowercase()
    if (ext in NON_VIDEO_EXTS) return false
    // Unknown/generic mime: only recognize known video extensions.
    if (type.startsWith("video/") || type == "application/vnd.rn-realmedia") return true
    return ext in VIDEO_EXTS
}

private val NON_VIDEO_EXTS = setOf(
    "jpg", "jpeg", "png", "gif", "webp", "heic", "bmp",
    "mp3", "m4a", "aac", "flac", "wav", "ogg",
    "pdf", "txt", "json", "xml", "html", "apk",
)

fun isHiddenBrowseName(name: String): Boolean {
    val stem = name.trim().trimEnd('/').lowercase()
    return stem in HIDDEN_BROWSE_NAMES || stem.startsWith('.')
}

private val HIDDEN_BROWSE_NAMES = setOf("android", "lost+found", "thumbnails", ".thumbnails", ".trashed", "recycle bin")

fun previewFrameTimesUs(durationMs: Long, count: Int = 4, random: kotlin.random.Random = kotlin.random.Random.Default): List<Long> {
    val n = count.coerceIn(1, 8)
    if (durationMs <= 0L) return List(n) { index -> 1_000_000L * (index + 1) }
    val durationUs = durationMs * 1_000L
    val start = (durationUs * 12 / 100).coerceAtLeast(500_000L)
    val end = (durationUs * 88 / 100).coerceAtMost(durationUs - 250_000L).coerceAtLeast(start + 1)
    val span = (end - start).coerceAtLeast(1L)
    return List(n) { index ->
        val slot = span.toDouble() / n
        val center = start + slot * (index + 0.5)
        val jitter = (random.nextDouble() - 0.5) * slot * 0.6
        (center + jitter).toLong().coerceIn(start, end)
    }
}

/** A file in the videos folder, as the sweep sees it. */
internal data class VideoFileInfo(val name: String, val lastModified: Long)

/** Files younger than this are left alone: something may still be writing them. */
private const val SWEEP_GRACE_MS = 60_000L

/**
 * Names to delete from the videos folder: `.part` files and files no library row points to. A name in
 * [importing] (or a file changed within the last minute) is never touched.
 */
internal fun orphanedVideoFiles(
    files: List<VideoFileInfo>,
    referenced: Set<String>,
    importing: Set<String>,
    now: Long,
): List<String> = files.filter { file ->
    val final = file.name.removeSuffix(".part")
    val kept = final in importing || now - file.lastModified < SWEEP_GRACE_MS || (!file.name.endsWith(".part") && file.name in referenced)
    !kept
}.map { it.name }

internal enum class SharedImportResume { Finish, Copy, Drop }

/** What to do with a shared import a previous run left unfinished. */
internal fun sharedImportResume(alreadyRegistered: Boolean, sourceReadable: Boolean): SharedImportResume = when {
    alreadyRegistered -> SharedImportResume.Finish
    sourceReadable -> SharedImportResume.Copy
    else -> SharedImportResume.Drop
}

