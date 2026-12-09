package com.kangsiwoo.whenioff.planner.api

/** 구간을 TAGO에 이은 결과 (#107). */
enum class RealtimeLinkStatus {
    /** 이번에 TAGO 노선·정류장으로 바꿨다. */
    LINKED,

    /** 이미 실시간 노선(TAGO)에 붙어 있다. 아무것도 바꾸지 않았다. */
    ALREADY_LINKED,

    /** 플래너가 만들지 않은 버스 노선이다(수동 등록 등). 건드리지 않는다. */
    NOT_PLANNER_LINE,

    /** 승차·하차 정류장 위치가 TAGO가 덮지 않는 곳이다(서울 — #90). */
    NOT_COVERED,

    /** 그 도시의 TAGO에 번호가 같은 노선이 없다. */
    ROUTE_NOT_FOUND,

    /** 번호가 같은 노선은 있지만 승차·하차 정류장을 순서대로 찾지 못했다. */
    STOPS_NOT_MATCHED,
}

data class LinkedStopResponse(
    val name: String,
    val nodeId: String,
    /** 경로 구간에 있던 정류장 좌표와 고른 TAGO 정류장 사이 거리(m, 반올림). */
    val distanceM: Int,
)

data class RealtimeLinkLegResponse(
    val legId: Long,
    val seqOrder: Int,
    val lineName: String,
    val status: RealtimeLinkStatus,
    /** 사람이 읽는 설명 — 어느 도시에서 찾았는지, 왜 못 찾았는지. */
    val message: String,
    val cityCode: String? = null,
    val routeId: String? = null,
    val boardStop: LinkedStopResponse? = null,
    val alightStop: LinkedStopResponse? = null,
)

data class RealtimeLinkResponse(
    val routeId: Long,
    /** 버스 TRANSIT 구간만 담는다(지하철·GTX는 TAGO 대상이 아니다). */
    val legs: List<RealtimeLinkLegResponse>,
    val linked: Int,
)
