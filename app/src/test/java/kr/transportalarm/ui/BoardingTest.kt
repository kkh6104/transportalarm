package kr.transportalarm.ui

import kr.transportalarm.data.PatternStopEntity
import kr.transportalarm.data.PatternWithRoute
import org.junit.Assert.*
import org.junit.Test

class BoardingTest {
    private fun path(id: Long, vararg names: String, circular: Int = 0) = RoutePath(
        PatternWithRoute(id, "route", "BUS", "360", "", "방향 $id", circular),
        names.mapIndexed { i, name -> PatternStopEntity(id, i, "$i", name, 37.5, 127.0 + i * 0.01, i + 11) }
    )
    private val routes = listOf(path(1, "가", "중앙역", "나", "다"), path(2, "다", "나", "중앙역", "가"))

    @Test fun bothDirectionsShowDifferentNextStops() {
        val result = boardingChoices(routes, "중앙역", "", null)
        assertEquals(setOf("가", "나"), result.map { it.following.first().name }.toSet())
    }

    @Test fun selectsOnlyForwardDestinationAndPreservesSourceSequence() {
        val c = boardingChoices(routes, "중앙 역", "다", null).single()
        assertEquals(2, c.destinationOffset)
        assertEquals(12, c.board.srcSeq)
        assertEquals("다", c.path.from(c.index)[c.destinationOffset!!].name)
    }

    @Test fun terminalIsNotBoardable() {
        assertTrue(boardingChoices(routes.take(1), "다", "", null).isEmpty())
    }

    @Test fun circularWrapsToFirstStop() {
        val c = boardingChoices(listOf(path(3, "가", "나", "다", circular = 1)), "다", "나", null).single()
        assertEquals("가", c.following.first().name)
        assertEquals(2, c.destinationOffset)
    }

    @Test fun ambiguousDestinationRequiresSelection() {
        val c = boardingChoices(listOf(path(4, "가", "강남역12번출구", "지하철2호선강남역")), "가", "강남역", null).single()
        assertTrue(c.multipleDestinations)
        assertNull(c.destinationOffset)
    }

    @Test fun nearbyFirstWithoutSearch() {
        val c = boardingChoices(routes.take(1), "", "", 37.5 to 127.02).first()
        assertEquals("나", c.board.name)
    }
}
