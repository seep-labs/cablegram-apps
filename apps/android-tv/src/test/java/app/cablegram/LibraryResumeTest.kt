package app.cablegram

import app.cablegram.data.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LibraryResumeTest {
    private val film = Video(id = "film", resumePositionSeconds = 2887, durationSeconds = 8342)
    private val other = Video(id = "other", resumePositionSeconds = 653)

    @Test fun movesTheStoppedTitleToWherePlaybackStopped() {
        val updated = listOf(film, other).withStoppedAt("film", 3069, 8342)
        assertEquals(3069, updated[0].resumePositionSeconds)
        assertEquals(653, updated[1].resumePositionSeconds)
    }

    @Test fun aTitleNotInContinueWatchingJoinsIt() {
        val fresh = film.copy(resumePositionSeconds = null)
        assertEquals(120, listOf(fresh).withStoppedAt("film", 120, 8342).single().resumePositionSeconds)
    }

    @Test fun aFinishedTitleLeavesContinueWatching() {
        val done = listOf(film).withStoppedAt("film", 8000, 8342, nowMs = 5).single()
        assertNull(done.resumePositionSeconds)
        assertEquals(true, done.finished)
        assertEquals(5L, done.watchedAtMs)
    }

    @Test fun anUnknownDurationKeepsThePosition() {
        assertEquals(500, listOf(film).withStoppedAt("film", 500, null).single().resumePositionSeconds)
    }

    @Test fun otherTitlesAreUntouched() {
        val list = listOf(film, other)
        assertEquals(list, list.withStoppedAt("missing", 100, 200))
    }
}
