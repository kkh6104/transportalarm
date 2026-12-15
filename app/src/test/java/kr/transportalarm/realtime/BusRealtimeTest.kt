package kr.transportalarm.realtime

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
}
