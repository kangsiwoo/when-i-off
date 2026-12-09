package com.kangsiwoo.whenioff.planner.application

import com.kangsiwoo.whenioff.common.api.BadRequestException
import com.kangsiwoo.whenioff.common.geo.LatLng
import com.kangsiwoo.whenioff.external.odsay.OdsayClient
import com.kangsiwoo.whenioff.planner.api.RouteCandidatesResponse
import com.kangsiwoo.whenioff.planner.api.TransitStopDraft
import com.kangsiwoo.whenioff.transit.domain.TransitMode
import com.kangsiwoo.whenioff.transit.domain.TransitStopRepository
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.stereotype.Service

private val log = KotlinLogging.logger {}

/**
 * 좌표 두 개 → 경로 후보 (#105). ODsay를 한 번 부르고 결과를 구간 초안으로 바꾼다. 저장하지 않는다 — 고른 후보는
 * 클라이언트가 `POST /route-planner/routes`로 돌려보낸다(ODsay Basic은 일 30회라 같은 검색을 다시 부르지 않게).
 * 같은 출발·도착은 [OdsayResultCache]가 메모리에 둔 결과를 쓴다(기본 24시간).
 *
 * DB 트랜잭션 안에서 외부 API를 부르지 않는다. GTX-A 시드 역은 호출 전에 읽는다.
 */
@Service
class RouteCandidateService(
    private val odsay: OdsayClient,
    private val stopRepository: TransitStopRepository,
    private val cache: OdsayResultCache,
) {
    fun candidates(
        originLat: Double,
        originLng: Double,
        destinationLat: Double,
        destinationLng: Double,
    ): RouteCandidatesResponse {
        val origin = point("origin", originLat, originLng)
        val destination = point("destination", destinationLat, destinationLng)
        val gtxStations = seededGtxStations()

        val result =
            cache.getOrFetch(origin, destination) {
                odsay.searchPubTransPathT(origin.lat, origin.lng, destination.lat, destination.lng)
            }
        if (result.searchType != null && result.searchType != IN_CITY) {
            throw UnplannableRouteException(
                "도시 간 이동(열차·고속버스·시외버스·항공)이 필요한 거리라 경로 후보를 만들 수 없습니다.",
            )
        }
        val conversion = RouteCandidateConverter(gtxStations).convert(result, origin, destination)
        if (conversion.excluded.isNotEmpty()) {
            log.info { "route candidates: excluded ${conversion.excluded.size} ODsay path(s): ${conversion.excluded}" }
        }
        return RouteCandidatesResponse(conversion.candidates, conversion.excluded.size)
    }

    private fun seededGtxStations(): Map<String, TransitStopDraft> =
        stopRepository
            .findAllByModeAndStdgCd(TransitMode.GTX, PlannerNamespaces.GTX_A)
            .mapNotNull { stop ->
                val id = stop.externalId ?: return@mapNotNull null
                PlannerNamespaces.normalizeStationName(stop.name) to
                    TransitStopDraft(stop.name, stop.lat, stop.lng, PlannerNamespaces.GTX_A, id)
            }.toMap()

    private fun point(
        what: String,
        lat: Double,
        lng: Double,
    ): LatLng {
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0) throw BadRequestException("$what lat/lng out of range")
        return LatLng(lat, lng)
    }

    companion object {
        private const val IN_CITY = 0
    }
}
