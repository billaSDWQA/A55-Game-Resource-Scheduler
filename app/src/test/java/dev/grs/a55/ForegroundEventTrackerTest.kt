package dev.grs.a55

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundEventTrackerTest {
    @Test fun foregroundEventSetsActivePackage() {
        val tracker = ForegroundEventTracker()
        tracker.onForeground("com.example.game", 100)
        assertEquals("com.example.game", tracker.activePackage)
        assertEquals(100L, tracker.lastEventTimestamp)
    }

    @Test fun newerForegroundReplacesPreviousPackage() {
        val tracker = ForegroundEventTracker()
        tracker.onForeground("game.one", 100)
        tracker.onForeground("game.two", 200)
        assertEquals("game.two", tracker.activePackage)
    }

    @Test fun staleEventsAreIgnored() {
        val tracker = ForegroundEventTracker()
        tracker.onForeground("game.current", 200)
        tracker.onForeground("game.stale", 100)
        assertEquals("game.current", tracker.activePackage)
        assertEquals(200L, tracker.lastEventTimestamp)
    }

    @Test fun backgroundOnlyClearsMatchingActivePackage() {
        val tracker = ForegroundEventTracker()
        tracker.onForeground("game.one", 100)
        tracker.onForeground("game.two", 200)
        tracker.onBackground("game.one", 300)
        assertEquals("game.two", tracker.activePackage)
        tracker.onBackground("game.two", 400)
        assertEquals(null, tracker.activePackage)
    }

    @Test fun gameCategoryIsExact() {
        assertTrue(GameCategory.isGame(GameCategory.GAME))
        assertFalse(GameCategory.isGame(1))
        assertFalse(GameCategory.isGame(-1))
    }
}
