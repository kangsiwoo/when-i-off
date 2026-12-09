package com.kangsiwoo.whenioff.planner.api

import com.kangsiwoo.whenioff.common.domain.DayType
import com.kangsiwoo.whenioff.route.domain.CommuteDirection
import com.kangsiwoo.whenioff.route.domain.LegType
import com.kangsiwoo.whenioff.transit.domain.TransitMode
import jakarta.validation.Valid
import jakarta.validation.constraints.DecimalMax
import jakarta.validation.constraints.DecimalMin
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotEmpty
import jakarta.validation.constraints.Size
import java.time.LocalTime

/** 검색 결과가 주소 검색에서 왔는지(ADDRESS), 키워드(장소) 검색에서 왔는지(PLACE). */
enum class PlaceKind {
    ADDRESS,
    PLACE,
}

/** 주소·장소 검색 결과 한 건 (#105, 카카오 로컬). 좌표는 WGS84. */
data class PlaceResponse(
    /** 화면에 크게 보일 이름: 장소명, 또는 도로명 주소의 건물 이름, 둘 다 없으면 주소 그대로. */
    val name: String,
    /** 지번 주소. */
    val address: String?,
    /** 도로명 주소. */
    val roadAddress: String?,
    /** 장소의 카테고리 (`교통,수송 > 지하철,전철 > …`). 주소 검색 결과는 없다. */
    val category: String?,
    val lat: Double,
    val lng: Double,
    val kind: PlaceKind,
)

data class RouteCandidatesResponse(
    /** ODsay 추천 순서 그대로. */
    val candidates: List<RouteCandidateResponse>,
    /**
     * ODsay가 준 경로 중 구간으로 바꿀 수 없어 뺀 수 — 시외 교통(열차·고속/시외버스·항공)이 섞였거나 좌표·ID가 빠진 경로.
     * 이유는 서버 로그에 남는다.
     */
    val excludedCount: Int,
)

/**
 * 경로 후보 한 개 (#105). `legs`를 그대로 `POST /route-planner/routes`의 `candidate.legs`로 돌려보내면 그 구간들로
 * 경로가 만들어진다 — 서버는 ODsay를 다시 부르지 않는다.
 */
data class RouteCandidateResponse(
    /** ODsay 결과에서의 순서 (0부터). */
    val index: Int,
    /** ODsay `totalTime`(분) × 60. 대기 시간이 들어 있어 구간 시간의 합과 다를 수 있다. */
    val totalTimeSec: Int,
    /** 총 도보 거리 (m). */
    val totalWalkM: Int?,
    /** 갈아타는 횟수 = 대중교통 구간 수 − 1. */
    val transfers: Int,
    /** 요금 (원, ODsay `payment`). */
    val fare: Int?,
    /** `도보 → 341 → 수도권 2호선 → 도보`. 같은 역 환승처럼 거리가 없는 도보는 빠진다. */
    val summary: String,
    /** WALK/TRANSIT이 번갈아 나오고 WALK로 시작·끝난다 (구간 교체 규칙과 같다). */
    val legs: List<RouteLegDraft>,
)

/**
 * 구간 초안. WALK는 끝점 좌표·거리, TRANSIT은 수단·노선·승하차 정류장·차내 시간을 채운다.
 * `plannedTravelSec`은 TRANSIT이면 차내 시간(초, 필수)이고, WALK면 ODsay 도보 시간(표시용, 저장하지 않음)이다.
 */
data class RouteLegDraft(
    val legType: LegType,
    @field:DecimalMin("-90.0") @field:DecimalMax("90.0") val startLat: Double? = null,
    @field:DecimalMin("-180.0") @field:DecimalMax("180.0") val startLng: Double? = null,
    @field:DecimalMin("-90.0") @field:DecimalMax("90.0") val endLat: Double? = null,
    @field:DecimalMin("-180.0") @field:DecimalMax("180.0") val endLng: Double? = null,
    val plannedDistanceM: Double? = null,
    val plannedTravelSec: Int? = null,
    val mode: TransitMode? = null,
    @field:Valid val line: TransitLineDraft? = null,
    @field:Valid val boardStop: TransitStopDraft? = null,
    @field:Valid val alightStop: TransitStopDraft? = null,
    /** 승차부터 하차까지 정차 수. */
    val stationCount: Int? = null,
    /** 같은 구간을 함께 달리는 다른 노선 이름 (표시용, 저장하지 않음). */
    val alternativeLineNames: List<String>? = null,
)

/**
 * 노선 초안. `stdgCd`+`externalId`는 `transit_lines`의 upsert 키(`mode`와 함께)이고 값의 범위는 ODsay ID 네임스페이스다
 * (DATA_MODEL "외부 ID", ADR 0004).
 */
data class TransitLineDraft(
    @field:NotBlank @field:Size(max = 100) val name: String,
    @field:NotBlank @field:Size(max = 32) val stdgCd: String,
    @field:NotBlank @field:Size(max = 64) val externalId: String,
    @field:Size(max = 50) val agency: String? = null,
)

data class TransitStopDraft(
    @field:NotBlank @field:Size(max = 100) val name: String,
    @field:DecimalMin("-90.0") @field:DecimalMax("90.0") val lat: Double,
    @field:DecimalMin("-180.0") @field:DecimalMax("180.0") val lng: Double,
    @field:NotBlank @field:Size(max = 32) val stdgCd: String,
    @field:NotBlank @field:Size(max = 64) val externalId: String,
)

data class LatLngRequest(
    @field:DecimalMin("-90.0") @field:DecimalMax("90.0") val lat: Double,
    @field:DecimalMin("-180.0") @field:DecimalMax("180.0") val lng: Double,
)

/** 고른 후보 — 후보 응답의 `legs`를 그대로 보낸다 (다른 필드는 있어도 무시한다). */
data class PlannedCandidateRequest(
    @field:NotEmpty @field:Size(max = 30) @field:Valid val legs: List<RouteLegDraft>,
)

/** 후보로 경로 만들기 (#105). 경로 필드는 `POST /commute-routes`와 같다. */
data class CreatePlannedRouteRequest(
    @field:NotBlank val name: String,
    val direction: CommuteDirection,
    @field:Valid val origin: LatLngRequest,
    @field:Valid val destination: LatLngRequest,
    val isActive: Boolean = true,
    /** KST 벽시계 (`09:00`). 없으면 일괄 추천에서 빠진다. */
    val defaultTargetArrivalTime: LocalTime? = null,
    /** 생략하면 `[WEEKDAY]`, 빈 배열은 400. */
    @field:Size(min = 1) val defaultTargetDayTypes: Set<DayType>? = null,
    @field:Valid val candidate: PlannedCandidateRequest,
)
