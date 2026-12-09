package com.kangsiwoo.whenioff.planner.application

import com.kangsiwoo.whenioff.common.geo.Geo
import com.kangsiwoo.whenioff.common.geo.LatLng
import com.kangsiwoo.whenioff.external.tago.bus.TagoRouteStop

/** 경로 구간의 승차·하차 정류장 하나 (좌표와, 있으면 ODsay 지역 ID). */
data class StopProbe(
    val name: String,
    val point: LatLng,
    val localId: String?,
)

data class StopPairMatch(
    val board: TagoRouteStop,
    val alight: TagoRouteStop,
    val boardDistanceM: Double,
    val alightDistanceM: Double,
    /** 두 정류장 사이 정류장 순번 차이. 작을수록 실제 탄 구간일 가능성이 높다. */
    val hops: Int,
    val idMatched: Boolean,
)

/**
 * TAGO 노선의 경유 정류장 목록에서 구간의 승차·하차 정류장을 찾는다 (#107).
 *
 *  - 좌표가 [MAX_DISTANCE_M] 안이면 후보다. ODsay와 TAGO는 같은 정류장도 좌표가 수십 m 다를 수 있다. 길 건너 반대 방향
 *    정류장도 이 안에 들므로 거리만으로는 방향을 못 가린다 → 순서로 가린다
 *  - 승차가 하차보다 앞(같은 방향 코드 안에서 `nodeord`가 작음)이어야 한다. 경기 노선은 왕복을 한 방향으로 이어 주므로
 *    반대편 정류장 쌍은 순서가 뒤집혀 빠진다
 *  - 여러 쌍이 남으면 정류장 수가 가장 적은 쌍(실제로 탄 구간), 그다음 ID가 맞는 쌍, 그다음 거리 합이 작은 쌍
 *  - 경기 TAGO ID는 `GGB` + GBIS 지역 ID라서 ODsay 지역 ID로 끝나면 같은 정류장이다(실 fixture로 확인). 이때는 좌표가
 *    [MAX_ID_DISTANCE_M]까지 벌어져도 받는다
 *  - 통과 지점(`(미정차)`)과 좌표·순번이 없는 정류장은 뺀다
 */
object TagoStopMatcher {
    const val MAX_DISTANCE_M = 120.0
    const val MAX_ID_DISTANCE_M = 500.0
    private const val MIN_ID_LENGTH = 6

    fun match(
        stops: List<TagoRouteStop>,
        board: StopProbe,
        alight: StopProbe,
    ): StopPairMatch? {
        val usable = stops.filter { !it.isPassThrough && it.seqNo != null && it.lat != null && it.lng != null }
        val boards = candidates(usable, board)
        val alights = candidates(usable, alight)
        return boards
            .flatMap { b ->
                alights
                    .filter { a -> a.stop.directionCode == b.stop.directionCode && a.stop.seqNo!! > b.stop.seqNo!! }
                    .map { a ->
                        StopPairMatch(
                            board = b.stop,
                            alight = a.stop,
                            boardDistanceM = b.distanceM,
                            alightDistanceM = a.distanceM,
                            hops = a.stop.seqNo!! - b.stop.seqNo!!,
                            idMatched = b.idMatched && a.idMatched,
                        )
                    }
            }.minWithOrNull(
                compareBy<StopPairMatch> { it.hops }
                    .thenBy { if (it.idMatched) 0 else 1 }
                    .thenBy { it.boardDistanceM + it.alightDistanceM },
            )
    }

    /** ODsay 지역 ID로 끝나는 TAGO ID인가 (`GGB233000979` ↔ `233000979`). 짧은 ID는 우연히 겹칠 수 있어 보지 않는다. */
    fun idMatches(
        tagoId: String,
        localId: String?,
    ): Boolean = localId != null && localId.length >= MIN_ID_LENGTH && tagoId.endsWith(localId)

    private class Candidate(
        val stop: TagoRouteStop,
        val distanceM: Double,
        val idMatched: Boolean,
    )

    private fun candidates(
        stops: List<TagoRouteStop>,
        probe: StopProbe,
    ): List<Candidate> =
        stops.mapNotNull { stop ->
            val distance = Geo.haversineM(probe.point, LatLng(stop.lat!!, stop.lng!!))
            val idMatched = idMatches(stop.nodeId, probe.localId)
            val limit = if (idMatched) MAX_ID_DISTANCE_M else MAX_DISTANCE_M
            if (distance <= limit) Candidate(stop, distance, idMatched) else null
        }
}
