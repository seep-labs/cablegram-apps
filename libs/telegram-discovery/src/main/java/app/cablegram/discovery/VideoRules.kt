package app.cablegram.discovery

// One rule for "is this a long video", shared by the scan, the picker and auto-add (spec 008 FR-006, FR-013).

/** A video-type document at least this big counts as a long video; with "any length" every one counts. */
internal const val DOCUMENT_MIN_BYTES = 100L * 1024 * 1024

internal fun documentMinBytes(minSeconds: Int): Long = if (minSeconds <= 0) 0L else DOCUMENT_MIN_BYTES

private val VIDEO_EXTENSIONS = listOf("mp4", "mkv", "mov", "avi", "webm", "m4v", "ts", "m2ts", "wmv", "flv", "3gp")

internal fun TransportVideo.looksLikeVideo() =
    mimeType.startsWith("video/") || VIDEO_EXTENSIONS.any { name.lowercase().endsWith(".$it") }

/** Whether a result of the [files] search (documents) or the video search is long enough, as the picker decides it. */
internal fun TransportVideo.isLongEnough(files: Boolean, minSeconds: Int): Boolean =
    if (files) looksLikeVideo() && sizeBytes >= documentMinBytes(minSeconds) else durationSeconds >= minSeconds
