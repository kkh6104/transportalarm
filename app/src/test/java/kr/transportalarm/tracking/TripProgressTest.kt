package kr.transportalarm.tracking

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TripProgressTest {
    private val minute = 60_000L

    @Test fun notFiredMeansNoResume() {
        assertNull(TripProgress(3).alarmRemainingMs(1_000, minute))
    }

    // 재현: 발동으로 기록한 직후, 재생 전에 프로세스가 끝난 경우 → 남은 시간만큼 다시 울림
    @Test fun killedRightAfterMarkingResumesFullDuration() {
        val p = TripProgress(3, alarmFired = true, alarmStartedAt = 10_000)
        assertEquals(minute - 500, p.alarmRemainingMs(10_500, minute))
    }

    // 재현: 울리는 도중 끝난 경우 → 남은 시간만 울림
    @Test fun killedWhileRingingResumesRemaining() {
        val p = TripProgress(3, alarmFired = true, alarmStartedAt = 0)
        assertEquals(20_000L, p.alarmRemainingMs(40_000, minute))
    }

    @Test fun finishedOrStoppedAlarmDoesNotResume() {
        assertNull(TripProgress(3, alarmFired = true, alarmStartedAt = 0, alarmDone = true).alarmRemainingMs(1_000, minute))
        assertNull(TripProgress(3, alarmFired = true, alarmStartedAt = 0).alarmRemainingMs(2 * minute, minute))
    }

    @Test fun immediateAlarmStartsOnceAndOnlyRestoresWhenInterrupted() {
        assertEquals(minute, TripProgress(0).playbackMs(true, true, 1000, minute))
        val ringing = TripProgress(0, alarmFired = true, alarmStartedAt = 1000)
        assertNull(ringing.playbackMs(false, true, 2000, minute))
        assertEquals(59_000L, ringing.playbackMs(true, true, 2000, minute))
        assertNull(ringing.copy(alarmDone = true).playbackMs(true, true, 2000, minute))
    }

    @Test fun legacyLoopDirectionIsCorrectedExactlyOnce() {
        val plan = TripPlan("SUBWAY_2호선", "SUBWAY", "2호선", "외선순환",
            listOf(TripStop("시청", 37.5, 127.0, 0), TripStop("을지로입구", 37.5, 127.1, 0)),
            1, AlarmConfig())
        val legacy = JSONObject(plan.toJson())
        legacy.remove("line2DirectionFixed")
        val restored = TripPlan.fromJson(legacy.toString())
        assertEquals("내선순환", restored.direction)
        assertEquals(restored, TripPlan.fromJson(restored.toJson()))
    }

    @Test fun stoppedAlarmStaysSilentAfterAnotherRestart() {
        val active = TripProgress(0, alarmFired = true, alarmStartedAt = 1000)
        assertEquals(58_000L, active.playbackMs(true, true, 3000, minute))
        val stopped = active.copy(alarmDone = true)
        assertNull(stopped.playbackMs(true, true, 4000, minute))
        assertNull(stopped.playbackMs(false, true, 5000, minute))
    }
}
