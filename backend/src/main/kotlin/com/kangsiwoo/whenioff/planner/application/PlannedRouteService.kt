package com.kangsiwoo.whenioff.planner.application

import com.kangsiwoo.whenioff.common.api.BadRequestException
import com.kangsiwoo.whenioff.planner.api.CreatePlannedRouteRequest
import com.kangsiwoo.whenioff.planner.api.RouteLegDraft
import com.kangsiwoo.whenioff.planner.api.TransitLineDraft
import com.kangsiwoo.whenioff.planner.api.TransitStopDraft
import com.kangsiwoo.whenioff.route.api.CommuteRouteDetailResponse
import com.kangsiwoo.whenioff.route.api.CreateCommuteRouteRequest
import com.kangsiwoo.whenioff.route.api.RouteLegRequest
import com.kangsiwoo.whenioff.route.application.CommuteRouteService
import com.kangsiwoo.whenioff.route.application.RouteLegService
import com.kangsiwoo.whenioff.route.domain.LegType
import com.kangsiwoo.whenioff.transit.domain.TransitLine
import com.kangsiwoo.whenioff.transit.domain.TransitLineRepository
import com.kangsiwoo.whenioff.transit.domain.TransitMode
import com.kangsiwoo.whenioff.transit.domain.TransitStop
import com.kangsiwoo.whenioff.transit.domain.TransitStopRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * 고른 후보로 경로를 한 번에 만든다 (#105). 한 트랜잭션에서
 *  1. 노선·정류장을 `(mode, stdg_cd, external_id)`로 찾고 없으면 만든다 — 이미 있는 행은 고치지 않는다
 *     (다른 경로가 그 정류장에 geofence를 걸고 있을 수 있어서, 먼저 만든 값을 유지한다)
 *  2. 경로를 만들고(`CommuteRouteService.create`와 같다)
 *  3. 구간을 `RouteLegService.replaceLegs`로 넣는다 — 구간 규칙·검증은 구간 편집과 똑같이 거친다
 * 하나라도 실패하면 아무것도 남지 않는다.
 *
 * 새로 만드는 노선은 `has_realtime_api=false`다. ODsay 네임스페이스는 TAGO `cityCode`가 아니므로 폴링
 * (`PollingCycleService`, BUS + hasRealtimeApi + stdgCd)이 TAGO로 보내면 안 된다. TAGO/GBIS와 잇는 것은 후속 작업이다.
 * `transit_line_stops`는 채우지 않는다 — ODsay는 승차~하차 구간만 주고 노선 전체의 정류장 순서·방향은 주지 않아서
 * 시드·TAGO 행과 같은 `(direction_code, seq_no)` 의미로 넣을 수 없다. 비어 있으면 `LegDirectionResolver`가 방향을
 * null로 돌려주고, 그 구간은 폴링·시간표 조회에서 빠진다(GTX-A는 두 역이 모두 시드에 있으면 방향이 잡힌다).
 */
@Service
class PlannedRouteService(
    private val commuteRouteService: CommuteRouteService,
    private val routeLegService: RouteLegService,
    private val lineRepository: TransitLineRepository,
    private val stopRepository: TransitStopRepository,
) {
    @Transactional
    fun create(request: CreatePlannedRouteRequest): CommuteRouteDetailResponse {
        val drafts = request.candidate.legs
        val lines = mutableMapOf<Triple<TransitMode, String, String>, TransitLine>()
        val stops = mutableMapOf<Triple<TransitMode, String, String>, TransitStop>()
        val legs =
            drafts.mapIndexed { i, draft ->
                val seq = i + 1
                when (draft.legType) {
                    LegType.WALK -> walk(seq, draft)
                    LegType.TRANSIT -> transit(seq, draft, lines, stops)
                }
            }
        val route =
            commuteRouteService.create(
                CreateCommuteRouteRequest(
                    name = request.name,
                    direction = request.direction,
                    originLat = request.origin.lat,
                    originLng = request.origin.lng,
                    destinationLat = request.destination.lat,
                    destinationLng = request.destination.lng,
                    isActive = request.isActive,
                    defaultTargetArrivalTime = request.defaultTargetArrivalTime,
                    defaultTargetDayTypes = request.defaultTargetDayTypes,
                ),
            )
        return routeLegService.replaceLegs(route.id, legs)
    }

    private fun walk(
        seq: Int,
        draft: RouteLegDraft,
    ): RouteLegRequest {
        if (draft.startLat == null || draft.startLng == null || draft.endLat == null || draft.endLng == null) {
            throw BadRequestException("leg $seq (WALK): startLat/startLng/endLat/endLng are required")
        }
        return RouteLegRequest(
            seqOrder = seq,
            legType = LegType.WALK,
            startLat = draft.startLat,
            startLng = draft.startLng,
            endLat = draft.endLat,
            endLng = draft.endLng,
            // 같은 역 환승처럼 거리 0인 도보는 "거리 없음"으로 둔다 (구간 교체 API의 plannedDistanceM은 양수만 받는다).
            plannedDistanceM = draft.plannedDistanceM?.takeIf { it > 0 },
        )
    }

    private fun transit(
        seq: Int,
        draft: RouteLegDraft,
        lines: MutableMap<Triple<TransitMode, String, String>, TransitLine>,
        stops: MutableMap<Triple<TransitMode, String, String>, TransitStop>,
    ): RouteLegRequest {
        val prefix = "leg $seq (TRANSIT)"
        val mode = draft.mode ?: throw BadRequestException("$prefix: mode is required")
        val lineDraft = draft.line ?: throw BadRequestException("$prefix: line is required")
        val boardDraft = draft.boardStop ?: throw BadRequestException("$prefix: boardStop is required")
        val alightDraft = draft.alightStop ?: throw BadRequestException("$prefix: alightStop is required")
        val travelSec =
            draft.plannedTravelSec?.takeIf { it > 0 }
                ?: throw BadRequestException("$prefix: plannedTravelSec must be positive")
        val line = line(prefix, mode, lineDraft, lines)
        val board = stop(prefix, mode, boardDraft, stops)
        val alight = stop(prefix, mode, alightDraft, stops)
        return RouteLegRequest(
            seqOrder = seq,
            legType = LegType.TRANSIT,
            transitLineId = line.id,
            boardStopId = board.id,
            alightStopId = alight.id,
            plannedTravelSec = travelSec,
        )
    }

    private fun line(
        prefix: String,
        mode: TransitMode,
        draft: TransitLineDraft,
        cache: MutableMap<Triple<TransitMode, String, String>, TransitLine>,
    ): TransitLine {
        val stdgCd = draft.stdgCd.trim()
        val externalId = draft.externalId.trim()
        if (!PlannerNamespaces.lineAllowed(mode, stdgCd, externalId)) {
            throw BadRequestException(
                "$prefix: line key ($mode, $stdgCd, $externalId) is outside the route planner namespaces",
            )
        }
        return cache.getOrPut(Triple(mode, stdgCd, externalId)) {
            lineRepository.findByModeAndStdgCdAndExternalId(mode, stdgCd, externalId)
                ?: lineRepository.save(
                    TransitLine(
                        mode = mode,
                        name = draft.name.trim(),
                        stdgCd = stdgCd,
                        externalId = externalId,
                        agency = draft.agency?.trim()?.ifBlank { null },
                        hasRealtimeApi = false,
                    ),
                )
        }
    }

    private fun stop(
        prefix: String,
        mode: TransitMode,
        draft: TransitStopDraft,
        cache: MutableMap<Triple<TransitMode, String, String>, TransitStop>,
    ): TransitStop {
        val stdgCd = draft.stdgCd.trim()
        val externalId = draft.externalId.trim()
        if (!PlannerNamespaces.stopAllowed(mode, stdgCd)) {
            throw BadRequestException(
                "$prefix: stop key ($mode, $stdgCd, $externalId) is outside the route planner namespaces",
            )
        }
        return cache.getOrPut(Triple(mode, stdgCd, externalId)) {
            val existing = stopRepository.findByModeAndStdgCdAndExternalId(mode, stdgCd, externalId)
            // GTX-A 네임스페이스는 시드가 주인이다. 시드에 없는 역은 변환기가 ODSAY-SUBWAY로 보내므로 여기서 만들지 않는다.
            if (existing == null && stdgCd == PlannerNamespaces.GTX_A) {
                throw BadRequestException("$prefix: GTX-A stop $externalId is not in the seed")
            }
            existing
                ?: stopRepository.save(
                    TransitStop(
                        mode = mode,
                        name = draft.name.trim(),
                        lat = draft.lat,
                        lng = draft.lng,
                        stdgCd = stdgCd,
                        externalId = externalId,
                    ),
                )
        }
    }
}
