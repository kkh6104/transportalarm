package kr.transportalarm.tracking

import org.junit.Assert.assertEquals
import org.junit.Test

class ProgressTrackerTest {
    // 북쪽으로 약 300m 간격의 정류장 6개
    private val stops = (0 until 6).map { TripStop("S$it", 37.50 + it * 0.0027, 127.0, it + 1) }

    private fun at(i: Double) = 37.50 + i * 0.0027

    @Test fun advancesAlongRoute() {
        val t = ProgressTracker(stops, 0)
        assertEquals(ProgressTracker.Match.ON_ROUTE, t.update(at(0.5), 127.0, 10f))
        assertEquals(0, t.lastPassed)
        t.update(at(1.0), 127.0, 10f)
        assertEquals(1, t.lastPassed)
        t.update(at(2.9), 127.0, 10f) // 정류장 3 직전(50m 이내)
        assertEquals(3, t.lastPassed)
    }

    @Test fun neverGoesBackward() {
        val t = ProgressTracker(stops, 0)
        t.update(at(3.0), 127.0, 10f)
        t.update(at(1.2), 127.0, 10f)
        assertEquals(3, t.lastPassed)
    }

    @Test fun offRouteIsIgnored() {
        val t = ProgressTracker(stops, 0)
        assertEquals(ProgressTracker.Match.OFF_ROUTE, t.update(at(2.0), 127.01, 10f)) // 약 880m 동쪽
        assertEquals(0, t.lastPassed)
    }

    @Test fun realtimeAdvanceOnlyForward() {
        val t = ProgressTracker(stops, 2)
        t.advanceTo(1)
        assertEquals(2, t.lastPassed)
        t.advanceTo(4)
        assertEquals(4, t.lastPassed)
    }
}
