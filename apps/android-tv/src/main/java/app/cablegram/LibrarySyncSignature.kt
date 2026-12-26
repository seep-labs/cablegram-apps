package app.cablegram

import app.cablegram.data.Video

/** Everything that moves or redraws a card, so an unchanged title cannot hide a correction or an episode joining its show. */
internal fun librarySyncSignature(videos: List<Video>): String = videos.joinToString("|") { v ->
    "${v.id}:${v.ingestProgress}:${v.ingestStage}:${v.tier}:${v.inMyList}:${v.resumePositionSeconds}:${v.title}:${v.posterUrl}:${v.isPrivate}:${v.releaseYear}:${v.overview}:${v.mediaType}:" +
        "${v.tmdbId}:${v.seasonNumber}:${v.episodeNumber}:${v.episodeTitle}:${v.sourceKinds}:${v.unavailable}:${v.finished}:${v.watchedAtMs}"
}
