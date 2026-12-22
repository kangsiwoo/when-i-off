package com.kangsiwoo.whenioff.planner.application

import com.kangsiwoo.whenioff.common.api.ConflictException
import com.kangsiwoo.whenioff.common.geo.LatLng
import com.kangsiwoo.whenioff.external.tago.bus.TagoCity
import com.kangsiwoo.whenioff.external.tago.bus.TagoRoute
import com.kangsiwoo.whenioff.external.tago.bus.TagoRouteStop
import com.kangsiwoo.whenioff.planner.api.LinkedStopResponse
import com.kangsiwoo.whenioff.planner.api.RealtimeLinkLegResponse
import com.kangsiwoo.whenioff.planner.api.RealtimeLinkResponse
import com.kangsiwoo.whenioff.planner.api.RealtimeLinkStatus
import com.kangsiwoo.whenioff.route.application.CommuteRouteService
import com.kangsiwoo.whenioff.route.domain.LegType
import com.kangsiwoo.whenioff.route.domain.RouteLeg
import com.kangsiwoo.whenioff.route.domain.RouteLegRepository
import com.kangsiwoo.whenioff.transit.application.TagoMasterSyncService
import com.kangsiwoo.whenioff.transit.domain.TransitLineRepository
import com.kangsiwoo.whenioff.transit.domain.TransitMode
import com.kangsiwoo.whenioff.transit.domain.TransitStop
import com.kangsiwoo.whenioff.transit.domain.TransitStopRepository
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import kotlin.math.roundToInt

private val log = KotlinLogging.logger {}

/**
 * 플래너로 만든 버스 구간을 TAGO 노선·정류장에 잇는다 (#107).
 *
 * 플래너 노선(`ODSAY-P{n}`)은 `has_realtime_api=false`라 폴링도 시간표도 없다. 구간마다
 *  1. 승차 정류장(못 찾으면 하차 정류장) 좌표 → TAGO 도시 후보 ([TagoCityDirectory])
 *  2. 도시마다 번호가 정확히 같은 노선(없으면 괄호 접미사를 뗀 번호) → 경유 정류장
 *  3. 승차·하차 정류장을 좌표·순서로 맞춘다 ([TagoStopMatcher]). 노선이 여럿이면 ID가 ODsay 지역 ID로 끝나는 노선,
 *     그다음 정류장 수가 적은 노선
 *  4. 고른 노선 하나만 TAGO 동기화와 같은 방식으로 저장하고 구간의 노선·승차·하차를 바꾼다
 *
 * 외부 호출은 트랜잭션 밖에서 하고, 구간 하나를 바꿀 때만 짧게 트랜잭션을 연다. 중간에 TAGO가 실패하면 앞 구간은 이미
 * 바뀐 채로 오류가 난다 — 다시 부르면 바뀐 구간은 [RealtimeLinkStatus.ALREADY_LINKED]로 건너뛰므로 그대로 이어진다.
 * 찾는 사이 구간의 노선·승차·하차가 바뀌었거나 구간이 지워졌으면 건드리지 않고 409다(노선·정류장도 저장하지 않는다).
 * 예전 플래너 노선·정류장 행은 지우지 않는다(다른 경로가 쓸 수 있다).
 */
@Service
class RealtimeLinkService(
    private val routeService: CommuteRouteService,
    private val legRepository: RouteLegRepository,
    private val cityDirectory: TagoCityDirectory,
    private val tagoSync: TagoMasterSyncService,
    private val lineRepository: TransitLineRepository,
    private val stopRepository: TransitStopRepository,
    private val transactionTemplate: TransactionTemplate,
) {
    fun link(routeId: Long): RealtimeLinkResponse {
        val route = routeService.findOwned(routeId)
        val busLegs =
            legRepository
                .findWithTransitByCommuteRoute(route)
                .filter { it.legType == LegType.TRANSIT && it.transitLine?.mode == TransitMode.BUS }
        val results = busLegs.map(::linkLeg)
        return RealtimeLinkResponse(routeId, results, results.count { it.status == RealtimeLinkStatus.LINKED })
    }

    private fun linkLeg(leg: RouteLeg): RealtimeLinkLegResponse {
        val line = leg.transitLine!!
        val board = leg.boardStop!!
        val alight = leg.alightStop!!

        fun result(
            status: RealtimeLinkStatus,
            message: String,
        ) = RealtimeLinkLegResponse(leg.id!!, leg.seqOrder, line.name, status, message)

        if (!PlannerNamespaces.isPlannerBus(line.stdgCd)) {
            return if (line.hasRealtimeApi) {
                result(RealtimeLinkStatus.ALREADY_LINKED, "실시간 노선에 이미 연결되어 있습니다")
            } else {
                result(RealtimeLinkStatus.NOT_PLANNER_LINE, "직접 등록한 노선이라 바꾸지 않습니다")
            }
        }

        val boardProbe = probe(board)
        val alightProbe = probe(alight)
        val tried = mutableListOf<String>()
        val regions = mutableListOf<String>()
        var routesFound = false
        for (point in listOf(boardProbe.point, alightProbe.point)) {
            val lookup = cityDirectory.citiesAt(point)
            lookup.regionName?.let { if (it !in regions) regions += it }
            for (city in lookup.cities.filter { it.cityName !in tried }) {
                tried += city.cityName
                val routes = exactRoutes(city, line.name)
                if (routes.isEmpty()) continue
                routesFound = true
                val best = bestMatch(city, routes, line.externalId, boardProbe, alightProbe) ?: continue
                return save(leg, city, best)
            }
        }

        val where = regions.joinToString(", ").ifEmpty { "위치를 알 수 없음" }
        return when {
            tried.isEmpty() -> result(RealtimeLinkStatus.NOT_COVERED, "$where — TAGO가 제공하지 않는 지역입니다")
            !routesFound ->
                result(RealtimeLinkStatus.ROUTE_NOT_FOUND, "${tried.joinToString(", ")}에 ${line.name}번 노선이 없습니다")
            else ->
                result(
                    RealtimeLinkStatus.STOPS_NOT_MATCHED,
                    "${tried.joinToString(", ")}의 ${line.name}번에서 ${board.name} → ${alight.name}을 찾지 못했습니다",
                )
        }
    }

    // ODsay 이름에 붙은 괄호 접미사("42(순환)")는 TAGO에 없을 수 있다. 정확한 이름으로 못 찾을 때만 떼고 다시 본다 —
    // TAGO에는 `M4108`과 `M4108(예약)`이 따로 있어 처음부터 떼면 다른 노선을 고를 수 있다.
    private fun exactRoutes(
        city: TagoCity,
        lineName: String,
    ): List<TagoRoute> {
        val names = listOf(lineName.trim(), lineName.replace(SUFFIX, "").trim()).filter { it.isNotEmpty() }.distinct()
        for (name in names) {
            val matched = tagoSync.findExactRoutes(city.cityCode, name).matched
            if (matched.isNotEmpty()) return matched
        }
        return emptyList()
    }

    private class Chosen(
        val route: TagoRoute,
        val stops: List<TagoRouteStop>,
        val match: StopPairMatch,
    )

    private fun bestMatch(
        city: TagoCity,
        routes: List<TagoRoute>,
        localRouteId: String?,
        board: StopProbe,
        alight: StopProbe,
    ): Chosen? =
        routes
            .mapNotNull { route ->
                val stops = tagoSync.routeStops(city.cityCode, route.routeId)
                TagoStopMatcher.match(stops, board, alight)?.let { Chosen(route, stops, it) }
            }.minWithOrNull(
                compareBy<Chosen> { if (TagoStopMatcher.idMatches(it.route.routeId, localRouteId)) 0 else 1 }
                    .thenBy { it.match.hops }
                    .thenBy { it.match.boardDistanceM + it.match.alightDistanceM },
            )

    private fun save(
        leg: RouteLeg,
        city: TagoCity,
        chosen: Chosen,
    ): RealtimeLinkLegResponse {
        val match = chosen.match
        transactionTemplate.executeWithoutResult {
            // 외부 호출이 도는 몇 초~몇십 초 사이에 구간을 고치거나 지웠을 수 있다. 그 편집을 덮어쓰지 않는다.
            val fresh = legRepository.findByIdForUpdate(leg.id!!)
            if (fresh == null || !sameTransit(fresh, leg)) {
                throw ConflictException(
                    "TAGO에서 찾는 동안 ${leg.transitLine!!.name}번 구간이 바뀌었거나 지워져 연결하지 않았습니다. " +
                        "경로를 확인하고 다시 연결해 주세요",
                )
            }
            tagoSync.saveRoutes(city.cityCode, chosen.route.routeNo, mapOf(chosen.route to chosen.stops))
            val line =
                lineRepository.findByModeAndStdgCdAndExternalId(TransitMode.BUS, city.cityCode, chosen.route.routeId)
                    ?: error("TAGO line ${city.cityCode}/${chosen.route.routeId} was not saved")
            fresh.transitLine = line
            fresh.boardStop = savedStop(city, match.board.nodeId)
            fresh.alightStop = savedStop(city, match.alight.nodeId)
            legRepository.save(fresh)
        }
        log.info {
            "realtime link: leg ${leg.id} ${leg.transitLine?.name} → ${city.cityCode}/${chosen.route.routeId} " +
                "(${match.board.nodeId} → ${match.alight.nodeId}, ${match.hops} stops)"
        }
        return RealtimeLinkLegResponse(
            legId = leg.id!!,
            seqOrder = leg.seqOrder,
            lineName = leg.transitLine!!.name,
            status = RealtimeLinkStatus.LINKED,
            message = "${city.cityName} ${chosen.route.routeNo}번에 연결했습니다",
            cityCode = city.cityCode,
            routeId = chosen.route.routeId,
            boardStop = LinkedStopResponse(match.board.nodeNm, match.board.nodeId, match.boardDistanceM.roundToInt()),
            alightStop =
                LinkedStopResponse(
                    match.alight.nodeNm,
                    match.alight.nodeId,
                    match.alightDistanceM.roundToInt(),
                ),
        )
    }

    private fun sameTransit(
        a: RouteLeg,
        b: RouteLeg,
    ): Boolean =
        a.transitLine?.id == b.transitLine?.id &&
            a.boardStop?.id == b.boardStop?.id &&
            a.alightStop?.id == b.alightStop?.id

    private fun savedStop(
        city: TagoCity,
        nodeId: String,
    ): TransitStop =
        stopRepository.findByModeAndStdgCdAndExternalId(TransitMode.BUS, city.cityCode, nodeId)
            ?: error("TAGO stop ${city.cityCode}/$nodeId was not saved")

    private fun probe(stop: TransitStop) = StopProbe(stop.name, LatLng(stop.lat, stop.lng), stop.externalId)

    companion object {
        private val SUFFIX = Regex("\\(.*\\)\\s*$")
    }
}
