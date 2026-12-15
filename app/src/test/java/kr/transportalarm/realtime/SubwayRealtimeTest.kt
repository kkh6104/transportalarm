package kr.transportalarm.realtime

import kr.transportalarm.realtime.SubwayRealtime.Train
import kr.transportalarm.tracking.AlarmConfig
import kr.transportalarm.tracking.TripPlan
import kr.transportalarm.tracking.TripStop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubwayRealtimeTest {
    private val names = listOf("가", "나", "다", "라", "마", "바", "사", "아", "자", "차", "카", "타")

    private fun plan(direction: String = "타 방면", routeName: String = "1호선") = TripPlan(
        routeId = "L1", routeType = "SUBWAY", routeName = routeName, direction = direction,
        stops = names.mapIndexed { i, n -> TripStop(n, 37.5 + i * 0.01, 127.0, i + 1) },
        destIndex = names.size - 1, alarm = AlarmConfig(),
    )

    /** GPS 가 끊긴 뒤 sinceMin 분 지난 상태 */
    private fun blind(lp: Int, sinceMin: Double = 1.0) = RealtimeContext(lp, false, (sinceMin * 60_000).toLong())
    private fun gps(lp: Int) = RealtimeContext(lp, true, 5_000)

    // 종착역이 "타"(앞쪽)인 열차는 이 방향, "가"(뒤쪽, 목록에 없음 취급)인 열차는 반대 방향
    private fun fwd(st: String) = Train(st, "1", "타")
    private fun back(st: String) = Train(st, "0", "")

    @Test fun confirmsSingleTrainAfterTwoForwardMoves() {
        val rt = SubwayRealtime(plan(), "")
        assertNull(rt.select(mapOf("A" to fwd("가")), blind(0)))
        assertNull(rt.select(mapOf("A" to fwd("나")), blind(0, 2.0))) // 한 번 움직임: 아직 확정 안 함
        assertEquals(2, rt.select(mapOf("A" to fwd("다")), blind(0, 3.0)))
        assertEquals("A", rt.vehicle)
        assertEquals(3, rt.select(mapOf("A" to fwd("라")), blind(0, 4.0)))
    }

    @Test fun stationaryTrainIsNotConfirmed() {
        val rt = SubwayRealtime(plan(), "")
        repeat(3) { assertNull(rt.select(mapOf("B" to fwd("가")), blind(0))) }
    }

    // 재현 1: 외선을 고른 2호선에서 상하행 0(내선) 열차가 목록상 두 번 전진해도 확정하면 안 됨
    @Test fun line2InnerTrainIsIgnoredWhenOuterChosen() {
        val rt = SubwayRealtime(plan("외선순환", "2호선"), "")
        val inner = { st: String -> Train(st, "0", "") }
        assertNull(rt.select(mapOf("X" to inner("가")), blind(0)))
        assertNull(rt.select(mapOf("X" to inner("나")), blind(0, 2.0)))
        assertNull(rt.select(mapOf("X" to inner("다")), blind(0, 3.0)))
        assertNull(rt.vehicle)
    }

    @Test fun line2OuterTrainIsAcceptedWhenOuterChosen() {
        val rt = SubwayRealtime(plan("외선순환", "2호선"), "")
        val outer = { st: String -> Train(st, "1", "") }
        rt.select(mapOf("Y" to outer("가")), blind(0))
        rt.select(mapOf("Y" to outer("나")), blind(0, 2.0))
        assertEquals(2, rt.select(mapOf("Y" to outer("다")), blind(0, 3.0)))
    }

    // 재현 1(일반 노선): 종착역으로 배운 방향과 다른 상하행 열차는 앞으로 움직여도 제외
    @Test fun oppositeUpdnIsIgnoredOnNormalLine() {
        val rt = SubwayRealtime(plan(), "")
        // 같은 방향 열차 하나(종착 "타")가 함께 보여야 방향을 배웁니다. 그 열차는 범위 밖에 둡니다.
        val ref = "R" to fwd("카")
        rt.select(mapOf(ref, "X" to back("가")), blind(0))
        rt.select(mapOf(ref, "X" to back("나")), blind(0, 2.0))
        assertNull(rt.select(mapOf(ref, "X" to back("다")), blind(0, 3.0)))
    }

    // 재현 2: 실제 열차는 한 번, 앞 열차는 두 번 움직였을 때 앞 열차를 고르면 안 됨
    @Test fun leadingTrainIsNotChosenWhenTwoCandidates() {
        val rt = SubwayRealtime(plan(), "")
        rt.select(mapOf("MINE" to fwd("가"), "LEAD" to fwd("나")), blind(0, 1.0))
        rt.select(mapOf("MINE" to fwd("가"), "LEAD" to fwd("다")), blind(0, 2.0))
        assertNull(rt.select(mapOf("MINE" to fwd("나"), "LEAD" to fwd("라")), blind(0, 3.0)))
        assertNull(rt.vehicle)
    }

    // 재현 2: GPS 가 오래 끊긴 뒤 실제 열차가 확인 지점보다 세 정거장 앞에서 처음 보여도 후보가 됨
    @Test fun trainFarAheadAfterLongGapIsStillFound() {
        val rt = SubwayRealtime(plan(), "")
        assertNull(rt.select(mapOf("A" to fwd("라")), blind(0, 3.0))) // 3분 → 4역까지 갈 수 있음
        assertNull(rt.select(mapOf("A" to fwd("마")), blind(0, 4.0)))
        assertEquals(5, rt.select(mapOf("A" to fwd("바")), blind(0, 5.0)))
    }

    @Test fun trainBeyondReachIsIgnored() {
        val rt = SubwayRealtime(plan(), "")
        // 1분 지났는데 다섯 정거장 앞: 내 열차일 수 없음
        assertNull(rt.select(mapOf("A" to fwd("바")), blind(0, 1.0)))
        assertNull(rt.select(mapOf("A" to fwd("사")), blind(0, 1.5)))
        assertNull(rt.select(mapOf("A" to fwd("아")), blind(0, 2.0)))
    }

    @Test fun bigJumpDisqualifies() {
        val rt = SubwayRealtime(plan(), "")
        rt.select(mapOf("A" to fwd("가")), blind(0, 10.0))
        rt.select(mapOf("A" to fwd("마")), blind(0, 10.5)) // 20초 만에 4역: 순환선 되감김 같은 잘못된 값
        assertNull(rt.select(mapOf("A" to fwd("바")), blind(0, 11.0)))
        assertNull(rt.vehicle)
    }

    // GPS 가 잡히는 동안 내 위치와 함께 움직인 열차를 찾아 두고, 끊기면 바로 그 열차로 진행
    @Test fun trainLearnedWhileGpsGoodIsUsedWhenGpsLost() {
        val rt = SubwayRealtime(plan(), "")
        rt.select(mapOf("MINE" to fwd("가"), "LEAD" to fwd("나")), gps(0))
        rt.select(mapOf("MINE" to fwd("나"), "LEAD" to fwd("라")), gps(1)) // 앞 열차는 두 정거장 벌어져 빠짐
        assertEquals("MINE", rt.vehicle)
        assertEquals(3, rt.select(mapOf("MINE" to fwd("라"), "LEAD" to fwd("바")), blind(1, 1.0)))
    }

    @Test fun confirmedTrainDisagreeingWithGpsIsDropped() {
        val rt = SubwayRealtime(plan(), "")
        rt.vehicle = "A"
        rt.select(mapOf("A" to fwd("마")), gps(0))
        assertNull(rt.vehicle)
    }

    @Test fun confirmedTrainCanCrossFourStopsAfterNetworkGap() {
        val rt = SubwayRealtime(plan(), "")
        rt.select(mapOf("A" to fwd("가")), gps(0))
        rt.select(mapOf("A" to fwd("나")), gps(1))
        val ctx = blind(1, 5.0).copy(sinceVehicleMs = 300_000)
        assertEquals(5, rt.select(mapOf("A" to fwd("바")), ctx))
    }

    @Test fun restoredVehicleCannotJumpAndCanBeReacquired() {
        val rt = SubwayRealtime(plan(), "")
        rt.vehicle = "A"
        assertNull(rt.select(mapOf("A" to fwd("카")), blind(1)))
        assertNull(rt.vehicle)
        rt.select(mapOf("A" to fwd("나")), blind(1))
        rt.select(mapOf("A" to fwd("다")), blind(1, 2.0))
        assertEquals(3, rt.select(mapOf("A" to fwd("라")), blind(1, 3.0)))
    }

    @Test fun unknownDirectionCannotConfirmAndLearnedDirectionSurvivesMissingTerminal() {
        val rt = SubwayRealtime(plan(), "")
        for (name in names.take(3)) assertNull(rt.select(mapOf("X" to back(name)), blind(0)))
        rt.select(mapOf("A" to fwd("가")), gps(0))
        rt.select(mapOf("A" to fwd("나")), gps(1))
        assertNull(rt.select(mapOf("A" to back("다")), blind(1)))
        assertNull(rt.vehicle)
    }

    @Test fun directionChangeNeedsTwoConsistentObservationsAndClearsOldMatches() {
        val rt = SubwayRealtime(plan(), "")
        rt.select(mapOf("A" to fwd("가")), gps(0))
        rt.select(mapOf("A" to fwd("나")), gps(1))
        assertEquals("A", rt.vehicle)
        val corrected = mapOf("B" to Train("다", "0", "타"))
        assertNull(rt.select(corrected, gps(2)))
        assertEquals("1", rt.learnedUpdn)
        assertEquals("A", rt.vehicle)
        rt.select(corrected, gps(2))
        assertEquals("0", rt.learnedUpdn)
        assertNull(rt.vehicle)
        rt.select(mapOf("B" to Train("라", "0", "타")), gps(3))
        assertEquals("B", rt.vehicle)
    }

    @Test fun recentGpsDoesNotShortenVehicleObservationGap() {
        val rt = SubwayRealtime(plan(), "")
        rt.select(mapOf("A" to fwd("가")), gps(0))
        rt.select(mapOf("A" to fwd("나")), gps(1))
        val progress = kr.transportalarm.tracking.TripProgress(2, vehicleAt = 10_000L, lastFixAt = 70_000L)
        val ctx = blind(2, 2.0).copy(sinceVehicleMs = progress.vehicleElapsedMs(190_000L))
        assertEquals(5, rt.select(mapOf("A" to fwd("바")), ctx))
    }
}
