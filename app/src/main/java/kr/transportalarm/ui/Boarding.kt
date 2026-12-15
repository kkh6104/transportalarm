package kr.transportalarm.ui

import kr.transportalarm.data.PatternStopEntity
import kr.transportalarm.data.PatternWithRoute
import kr.transportalarm.tracking.Geo

data class RoutePath(val pattern: PatternWithRoute, val stops: List<PatternStopEntity>) {
    fun from(index: Int) = if (pattern.circular == 1)
        stops.drop(index) + stops.take(index + 1) else stops.drop(index)
}

data class BoardingChoice(
    val path: RoutePath,
    val index: Int,
    val distance: Double?,
    val destinationOffset: Int?,
    val multipleDestinations: Boolean = false,
) {
    val board get() = path.stops[index]
    val following get() = path.from(index).drop(1)
}

private fun String.normalized() = replace(" ", "").replace(".", "").replace("·", "").lowercase()

fun boardingChoices(
    paths: List<RoutePath>, boarding: String, destination: String,
    location: Pair<Double, Double>?,
): List<BoardingChoice> {
    val origin = boarding.normalized()
    val target = destination.normalized()
    return paths.flatMap { path ->
        val stops = path.stops
        val names = stops.map { it.name.normalized() }
        stops.indices.mapNotNull { index ->
            if (!names[index].contains(origin)) return@mapNotNull null
            val ahead = if (path.pattern.circular == 1) stops.lastIndex else stops.lastIndex - index
            if (ahead < 1) return@mapNotNull null
            val matches = if (target.isEmpty()) emptyList() else
                (1..ahead).filter { names[(index + it) % stops.size].contains(target) }
            if (target.isNotEmpty() && matches.isEmpty()) return@mapNotNull null
            val stop = stops[index]
            val meters = location?.let { Geo.distanceM(it.first, it.second, stop.lat, stop.lng) }
            BoardingChoice(path, index, meters, matches.singleOrNull(), matches.size > 1)
        }
    }.sortedWith(compareBy(
        { origin.isNotEmpty() && it.board.name.normalized() != origin },
        { it.distance ?: 0.0 },
        { if (origin.isNotEmpty()) it.destinationOffset ?: 0 else 0 },
        { it.index },
    ))
}
