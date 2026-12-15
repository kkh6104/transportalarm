package kr.transportalarm.realtime

import kotlinx.coroutines.runBlocking
import kr.transportalarm.tracking.AlarmConfig
import kr.transportalarm.tracking.TripPlan
import kr.transportalarm.tracking.TripStop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BusRealtimeTest {
    private val plan = TripPlan("1", "BUS", "1", "종점",
        (1..10).map { TripStop("S$it", 37.5 + it * 0.003, 127.0, it) }, 9, AlarmConfig())
    private val gps = RealtimeContext(0, true, 0, 37.503, 127.0)
    private val far = BusRealtime.Bus("front", 3, 37.509, 127.0)

    @Test fun distanceLimitAlsoAppliesToFallback() {
        val rt = BusRealtime(plan, "")
        assertNull(rt.select(listOf(far), gps))
        assertNull(rt.select(listOf(far), gps.copy(gpsFresh = false)))
        assertNull(rt.vehicle)
    }

    @Test fun restoredVehicleMustAgreeWithGpsAndTravelTime() {
        val rt = BusRealtime(plan, "")
        rt.vehicle = far.vehId
        assertNull(rt.select(listOf(far.copy(sectOrd = 9)), RealtimeContext(0, false, 0)))
        assertNull(rt.vehicle)
        assertEquals(0, rt.select(listOf(far, BusRealtime.Bus("mine", 1, 37.503, 127.0)), gps))
        assertEquals("mine", rt.vehicle)
        assertNull(rt.select(listOf(far), gps))
        assertNull(rt.vehicle)
    }

    @Test fun delayedVehicleSurvivesGpsLoss() {
        val rt = BusRealtime(plan, "")
        val mine = BusRealtime.Bus("mine", 1, 37.503, 127.0)
        assertEquals(0, rt.select(listOf(mine), gps))
        // GPS는 다음 정류장까지 이동했지만 차량 API는 330m 뒤의 이전 정류장입니다.
        val next = gps.copy(lastPassed = 1, lat = 37.506)
        assertEquals(0, rt.select(listOf(mine), next))
        assertEquals("mine", rt.vehicle)
        assertEquals(2, rt.select(listOf(mine.copy(sectOrd = 3, lat = 37.509)), next.copy(gpsFresh = false)))
    }

    @Test fun knownBusIsKeptOnlyWithinSequenceWindow() {
        val rt = BusRealtime(plan, "")
        rt.vehicle = far.vehId
        assertEquals(3, rt.select(listOf(far.copy(sectOrd = 4)), gps))
        assertNull(rt.select(listOf(far.copy(sectOrd = 5)), gps))
        assertNull(rt.vehicle)
    }

    @Test fun singleBusWithoutLocationCannotBeIdentified() {
        val rt = BusRealtime(plan, "")
        assertNull(rt.select(listOf(far.copy(sectOrd = 1)), RealtimeContext(0, false, 0)))
        assertNull(rt.vehicle)
    }

    @Test fun gpsRecoveryDuringPollPreventsRealtimeAdvance() = runBlocking {
        var context = gps.copy(gpsFresh = false)
        val source = object : RealtimeSource {
            override var vehicle: String? = "mine"
            override suspend fun poll(current: () -> RealtimeContext): Int {
                check(!current().gpsFresh)
                context = gps.copy(lastPassed = 1)
                return 9
            }
        }
        val result = source.pollForProgress { context }
        assertEquals(9, result.index)
        assertEquals(1, result.context.lastPassed)
        assertNull(result.advanceTo)
    }
}
