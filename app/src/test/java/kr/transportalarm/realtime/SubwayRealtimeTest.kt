package kr.transportalarm.realtime

import kr.transportalarm.realtime.SubwayRealtime.Train
import kr.transportalarm.tracking.AlarmConfig
import kr.transportalarm.tracking.TripPlan
import kr.transportalarm.tracking.TripStop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubwayRealtimeTest {
    private val names = listOf("가", "나", "다", "라", "마", "바", "사")
    private val plan = TripPlan(
        routeId = "L1", routeType = "SUBWAY", routeName = "1호선", direction = "사 방면",
        stops = names.mapIndexed { i, n -> TripStop(n, 37.5 + i * 0.01, 127.0, i + 1) },
        destIndex = 6, alarm = AlarmConfig(),
    )

    private fun poll(rt: SubwayRealtime, vararg t: Pair<String, Train>) = rt.select(mapOf(*t), 0)

    @Test fun confirmsOnlyAfterTwoForwardMoves() {
        val rt = SubwayRealtime(plan, "")
        assertNull(poll(rt, "A" to Train("가", "0")))
        assertNull(poll(rt, "A" to Train("나", "0"))) // 한 번 움직임: 아직 확정 안 함
        assertEquals(2, poll(rt, "A" to Train("다", "0")))
        assertEquals(3, poll(rt, "A" to Train("라", "0")))
    }

    @Test fun singleStationaryCandidateIsNotConfirmed() {
        val rt = SubwayRealtime(plan, "")
        repeat(3) { assertNull(poll(rt, "B" to Train("가", "1"))) }
    }

    @Test fun dropsTrainThatGoesBackwardOrChangesDirection() {
        val rt = SubwayRealtime(plan, "")
        poll(rt, "A" to Train("나", "0"), "B" to Train("가", "1"))
        poll(rt, "A" to Train("가", "0"), "B" to Train("나", "0")) // A 는 뒤로, B 는 상하행이 바뀜
        assertNull(poll(rt, "A" to Train("나", "0"), "B" to Train("다", "0")))
    }

    @Test fun ambiguousCandidatesWaitUntilOneRemains() {
        val rt = SubwayRealtime(plan, "")
        poll(rt, "A" to Train("가", "0"), "C" to Train("나", "0"))
        poll(rt, "A" to Train("나", "0"), "C" to Train("다", "0"))
        assertNull(poll(rt, "A" to Train("다", "0"), "C" to Train("라", "0"))) // 둘 다 조건 충족
        assertEquals(4, poll(rt, "C" to Train("마", "0"))) // 하나만 남으면 확정
    }
}
