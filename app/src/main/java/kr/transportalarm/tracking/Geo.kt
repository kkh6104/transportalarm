package kr.transportalarm.tracking

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sqrt

/** 서울 정도의 좁은 범위에서 쓰는 평면 근사 계산. */
object Geo {
    private const val M_PER_DEG_LAT = 111_320.0

    fun mPerDegLng(lat: Double) = M_PER_DEG_LAT * cos(lat * PI / 180)

    fun distanceM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dy = (lat2 - lat1) * M_PER_DEG_LAT
        val dx = (lng2 - lng1) * mPerDegLng((lat1 + lat2) / 2)
        return sqrt(dx * dx + dy * dy)
    }

    /** 북쪽 0°, 시계 방향 방위각. */
    fun bearing(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dy = (lat2 - lat1) * M_PER_DEG_LAT
        val dx = (lng2 - lng1) * mPerDegLng((lat1 + lat2) / 2)
        val deg = atan2(dx, dy) * 180 / PI
        return (deg + 360) % 360
    }

    fun angleDiff(a: Double, b: Double): Double {
        val d = abs(a - b) % 360
        return if (d > 180) 360 - d else d
    }

    data class Projection(val distanceM: Double, val t: Double)

    /** 점 p 를 선분 a→b 에 투영했을 때 거리와 위치 비율 t(0..1). */
    fun project(pLat: Double, pLng: Double, aLat: Double, aLng: Double, bLat: Double, bLng: Double): Projection {
        val kx = mPerDegLng(pLat)
        val ax = (aLng - pLng) * kx; val ay = (aLat - pLat) * M_PER_DEG_LAT
        val bx = (bLng - pLng) * kx; val by = (bLat - pLat) * M_PER_DEG_LAT
        val vx = bx - ax; val vy = by - ay
        val len2 = vx * vx + vy * vy
        val t = if (len2 == 0.0) 0.0 else (-(ax * vx + ay * vy) / len2).coerceIn(0.0, 1.0)
        val cx = ax + t * vx; val cy = ay + t * vy
        return Projection(sqrt(cx * cx + cy * cy), t)
    }
}
