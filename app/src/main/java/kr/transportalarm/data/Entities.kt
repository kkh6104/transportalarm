package kr.transportalarm.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index

/** 노선 (버스 노선 또는 지하철 호선). */
@Entity(tableName = "route", primaryKeys = ["id"])
data class RouteEntity(
    val id: String,
    /** BUS 또는 SUBWAY */
    val type: String,
    /** 노선 번호/이름: "146", "2호선" */
    val name: String,
    /** 부가 설명: "간선 · 상계주공7단지 ↔ 강남역" */
    val detail: String,
)

/** 한 노선의 한 방향 운행 경로(정류장 순서). */
@Entity(
    tableName = "pattern",
    primaryKeys = ["id"],
    indices = [Index(value = ["route_id"])],
)
data class PatternEntity(
    val id: Long,
    @ColumnInfo(name = "route_id") val routeId: String,
    /** 방면 표시: "강남역 방면", "외선순환" */
    val direction: String,
    /** 2호선 본선처럼 순환하면 1 */
    val circular: Int,
)

@Entity(
    tableName = "pattern_stop",
    primaryKeys = ["pattern_id", "seq"],
    indices = [Index(value = ["lat", "lng"])],
)
data class PatternStopEntity(
    @ColumnInfo(name = "pattern_id") val patternId: Long,
    val seq: Int,
    /** 버스: 정류소 ID(station), 지하철: 역 코드 */
    @ColumnInfo(name = "stop_id") val stopId: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    /** 버스: 원본 노선 순번(실시간 위치 대조용), 지하철: 0 */
    @ColumnInfo(name = "src_seq") val srcSeq: Int,
)

@Entity(tableName = "meta", primaryKeys = ["key"])
data class MetaEntity(
    val key: String,
    val value: String,
)
