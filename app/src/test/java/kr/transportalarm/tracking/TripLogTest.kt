package kr.transportalarm.tracking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TripLogTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun unchangedGpsIsLoggedEveryThirtySeconds() {
        val filter = GpsLogFilter()
        assertTrue(filter.shouldRecord("노선 일치", 0))
        assertFalse(filter.shouldRecord("노선 일치", 5_000))
        assertFalse(filter.shouldRecord("노선 일치", 29_999))
        assertTrue(filter.shouldRecord("노선 일치", 30_000))
    }

    @Test fun changedGpsAndFirstFixAfterResetAreImmediate() {
        val filter = GpsLogFilter()
        assertTrue(filter.shouldRecord("노선 일치", 0))
        assertTrue(filter.shouldRecord("노선 이탈", 5_000))
        assertTrue(filter.shouldRecord("정확도 부족", 10_000))
        assertFalse(filter.shouldRecord("정확도 부족", 30_000))
        filter.reset()
        assertTrue(filter.shouldRecord("정확도 부족", 31_000))
    }

    @Test fun preservesOrderAcrossRestartAndClearsBothFiles() {
        val files = LogFiles(temp.root, limit = 10)
        files.append("탑승")
        files.append("알람")
        val reopened = LogFiles(temp.root, limit = 10)
        assertEquals("탑승\n알람\n", reopened.read())
        reopened.clear()
        reopened.clear()
        assertEquals("", files.read())
        reopened.append("복원")
        assertEquals("복원\n", files.read())
    }

    @Test fun rotatesByUtf8BytesWithoutSplittingLines() {
        val files = LogFiles(temp.root, limit = 8)
        for (line in listOf("가", "나", "다", "라", "마")) files.append(line)
        assertEquals("다\n라\n마\n", files.read())
    }
}
