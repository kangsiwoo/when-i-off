package com.kangsiwoo.whenioff.planner.application

import com.kangsiwoo.whenioff.common.geo.LatLng
import com.kangsiwoo.whenioff.external.odsay.OdsayLane
import com.kangsiwoo.whenioff.external.odsay.OdsayPath
import com.kangsiwoo.whenioff.external.odsay.OdsaySearchResult
import com.kangsiwoo.whenioff.external.odsay.OdsayStation
import com.kangsiwoo.whenioff.external.odsay.OdsaySubPath
import com.kangsiwoo.whenioff.planner.api.RouteCandidateResponse
import com.kangsiwoo.whenioff.planner.api.RouteLegDraft
import com.kangsiwoo.whenioff.planner.api.TransitLineDraft
import com.kangsiwoo.whenioff.planner.api.TransitStopDraft
import com.kangsiwoo.whenioff.route.domain.LegType
import com.kangsiwoo.whenioff.transit.domain.TransitMode

/** 변환 결과: 쓸 수 있는 후보와, 뺀 경로마다의 이유. */
data class CandidateConversion(
    val candidates: List<RouteCandidateResponse>,
    val excluded: List<String>,
)

/**
 * ODsay 경로 → 경로 후보·구간 초안 (#105). DB·HTTP 없는 순수 변환이다.
 *
 * 구간 규칙은 `RouteLegService`와 같다: WALK로 시작·끝나고 WALK/TRANSIT이 번갈아 나온다. ODsay는 같은 역 환승을
 * 거리 0의 도보로 주지만, 도보를 아예 빼고 대중교통을 붙여 주는 경우와 첫·마지막 도보가 없는 경우도 대비해 그 자리에
 * 도보를 끼워 넣는다(거리 없음). 연속 도보는 하나로 합친다.
 *
 * ODsay 도보 구간에는 좌표가 없다. 끝점은 이웃 대중교통 구간의 승하차 정류장(처음·끝은 요청한 출발·도착)에서 가져온다.
 * 값을 지어내지 않는다 — 정류장 좌표, 노선·정류장 ID, 차내 시간, 총 소요시간 중 하나라도 없으면 그 경로는 빼고 이유를 남긴다.
 *
 * @param gtxStations GTX-A 시드 역. 정규화한 이름([PlannerNamespaces.normalizeStationName]) → 초안
 */
class RouteCandidateConverter(
    private val gtxStations: Map<String, TransitStopDraft> = emptyMap(),
) {
    fun convert(
        result: OdsaySearchResult,
        origin: LatLng,
        destination: LatLng,
    ): CandidateConversion {
        val candidates = mutableListOf<RouteCandidateResponse>()
        val excluded = mutableListOf<String>()
        result.paths.forEachIndexed { index, path ->
            try {
                candidates += convertPath(index, path, origin, destination)
            } catch (e: Unconvertible) {
                excluded += "path[$index]: ${e.message}"
            }
        }
        return CandidateConversion(candidates, excluded)
    }

    private class Unconvertible(
        message: String,
    ) : RuntimeException(message)

    private sealed interface Slot {
        data class Walk(
            val distanceM: Double?,
            val sectionTimeMin: Int?,
        ) : Slot

        data class Transit(
            val subPath: OdsaySubPath,
        ) : Slot
    }

    private fun convertPath(
        index: Int,
        path: OdsayPath,
        origin: LatLng,
        destination: LatLng,
    ): RouteCandidateResponse {
        val unsupported =
            path.subPaths
                .map { it.trafficType }
                .filter { it !in SUPPORTED_TRAFFIC }
                .distinct()
        if (unsupported.isNotEmpty()) throw Unconvertible("unsupported trafficType $unsupported (intercity or unknown)")
        if (path.subPaths.none { !it.isWalk }) throw Unconvertible("no transit subPath")
        val totalTimeMin = path.info.totalTime?.takeIf { it > 0 } ?: throw Unconvertible("info.totalTime missing")

        val slots = slots(path.subPaths)
        // 대중교통 초안을 먼저 만들어야 도보 끝점(정류장 좌표)을 정할 수 있다.
        val transitDrafts =
            slots
                .withIndex()
                .filter { it.value is Slot.Transit }
                .associate { (i, slot) -> i to transit(i + 1, (slot as Slot.Transit).subPath) }
        val boardAt = transitDrafts.mapValues { it.value.boardStop!!.latLng() }
        val alightAt = transitDrafts.mapValues { it.value.alightStop!!.latLng() }
        val legs =
            slots.mapIndexed { i, slot ->
                when (slot) {
                    is Slot.Transit -> transitDrafts.getValue(i)
                    is Slot.Walk -> {
                        // 도보 앞뒤는 늘 대중교통이다(slots 규칙). 처음·끝 도보만 출발·도착 좌표를 쓴다.
                        val start = if (i == 0) origin else alightAt.getValue(i - 1)
                        val end = if (i == slots.lastIndex) destination else boardAt.getValue(i + 1)
                        RouteLegDraft(
                            legType = LegType.WALK,
                            startLat = start.lat,
                            startLng = start.lng,
                            endLat = end.lat,
                            endLng = end.lng,
                            plannedDistanceM = slot.distanceM?.takeIf { it > 0 },
                            plannedTravelSec = slot.sectionTimeMin?.let { it * 60 },
                        )
                    }
                }
            }
        val transitCount = transitDrafts.size
        return RouteCandidateResponse(
            index = index,
            totalTimeSec = totalTimeMin * 60,
            totalWalkM = path.info.totalWalk,
            transfers = transitCount - 1,
            fare = path.info.payment,
            summary = summary(legs),
            legs = legs,
        )
    }

    private fun slots(subPaths: List<OdsaySubPath>): List<Slot> {
        val slots = mutableListOf<Slot>()
        for (sub in subPaths) {
            if (sub.isWalk) {
                val last = slots.lastOrNull()
                slots +=
                    if (last is Slot.Walk) {
                        slots.removeAt(slots.lastIndex)
                        Slot.Walk(sum(last.distanceM, sub.distance), sum(last.sectionTimeMin, sub.sectionTime))
                    } else {
                        Slot.Walk(sub.distance, sub.sectionTime)
                    }
            } else {
                if (slots.isEmpty() || slots.last() is Slot.Transit) slots += Slot.Walk(null, null)
                slots += Slot.Transit(sub)
            }
        }
        if (slots.last() is Slot.Transit) slots += Slot.Walk(null, null)
        return slots
    }

    private fun transit(
        seq: Int,
        sub: OdsaySubPath,
    ): RouteLegDraft {
        val prefix = "leg $seq"
        val sectionTime = sub.sectionTime?.takeIf { it > 0 } ?: throw Unconvertible("$prefix: sectionTime missing")
        val lane = sub.lanes.firstOrNull() ?: throw Unconvertible("$prefix: lane missing")
        val first = sub.stations.firstOrNull()
        val last = sub.stations.lastOrNull()
        val boardName = sub.startName ?: first?.stationName ?: throw Unconvertible("$prefix: startName missing")
        val alightName = sub.endName ?: last?.stationName ?: throw Unconvertible("$prefix: endName missing")
        val boardAt =
            point(sub.startX, sub.startY) ?: point(first?.x, first?.y)
                ?: throw Unconvertible("$prefix: board stop coordinates missing")
        val alightAt =
            point(sub.endX, sub.endY) ?: point(last?.x, last?.y)
                ?: throw Unconvertible("$prefix: alight stop coordinates missing")

        val draft =
            when {
                sub.isBus -> bus(prefix, sub, lane, first, last, boardName, alightName, boardAt, alightAt)
                sub.isSubway && lane.subwayCode == PlannerNamespaces.GTX_A_SUBWAY_CODE ->
                    gtx(prefix, sub, lane, first, last, boardName, alightName, boardAt, alightAt)
                else -> subway(prefix, sub, lane, first, last, boardName, alightName, boardAt, alightAt)
            }
        val board = draft.boardStop!!
        val alight = draft.alightStop!!
        if (board.stdgCd == alight.stdgCd && board.externalId == alight.externalId) {
            throw Unconvertible("$prefix: board and alight stop are the same (${board.externalId})")
        }
        return draft.copy(plannedTravelSec = sectionTime * 60, stationCount = sub.stationCount)
    }

    private fun bus(
        prefix: String,
        sub: OdsaySubPath,
        lane: OdsayLane,
        first: OdsayStation?,
        last: OdsayStation?,
        boardName: String,
        alightName: String,
        boardAt: LatLng,
        alightAt: LatLng,
    ): RouteLegDraft {
        val busNo = lane.busNo ?: throw Unconvertible("$prefix: busNo missing")
        val provider = lane.busProviderCode
        val localRoute = lane.busLocalBlId
        val (lineNs, lineId) =
            when {
                provider != null && localRoute != null -> PlannerNamespaces.busProvider(provider) to localRoute
                lane.busId != null -> PlannerNamespaces.ODSAY to lane.busId
                else -> throw Unconvertible("$prefix: bus route id missing")
            }
        val boardKey =
            busStopKey(
                sub.startStationProviderCode ?: first?.stationProviderCode,
                sub.startLocalStationId ?: first?.localStationId,
                sub.startId ?: first?.stationId,
            ) ?: throw Unconvertible("$prefix: board stop id missing")
        val alightKey =
            busStopKey(
                sub.endStationProviderCode ?: last?.stationProviderCode,
                sub.endLocalStationId ?: last?.localStationId,
                sub.endId ?: last?.stationId,
            ) ?: throw Unconvertible("$prefix: alight stop id missing")
        return RouteLegDraft(
            legType = LegType.TRANSIT,
            mode = TransitMode.BUS,
            line = TransitLineDraft(busNo, lineNs, lineId, lane.type?.let(BUS_TYPES::get)),
            boardStop = TransitStopDraft(boardName, boardAt.lat, boardAt.lng, boardKey.first, boardKey.second),
            alightStop = TransitStopDraft(alightName, alightAt.lat, alightAt.lng, alightKey.first, alightKey.second),
            alternativeLineNames = alternatives(sub, busNo),
        )
    }

    private fun busStopKey(
        providerCode: Int?,
        localId: String?,
        odsayId: String?,
    ): Pair<String, String>? =
        when {
            providerCode != null && localId != null -> PlannerNamespaces.busProvider(providerCode) to localId
            odsayId != null -> PlannerNamespaces.ODSAY to odsayId
            else -> null
        }

    private fun subway(
        prefix: String,
        sub: OdsaySubPath,
        lane: OdsayLane,
        first: OdsayStation?,
        last: OdsayStation?,
        boardName: String,
        alightName: String,
        boardAt: LatLng,
        alightAt: LatLng,
    ): RouteLegDraft {
        val code = lane.subwayCode ?: throw Unconvertible("$prefix: subwayCode missing")
        val name = lane.name ?: throw Unconvertible("$prefix: subway line name missing")
        val boardId = sub.startId ?: first?.stationId ?: throw Unconvertible("$prefix: board station id missing")
        val alightId = sub.endId ?: last?.stationId ?: throw Unconvertible("$prefix: alight station id missing")
        val ns = PlannerNamespaces.ODSAY_SUBWAY
        return RouteLegDraft(
            legType = LegType.TRANSIT,
            mode = TransitMode.SUBWAY,
            line = TransitLineDraft(name, ns, code.toString()),
            boardStop = TransitStopDraft(boardName, boardAt.lat, boardAt.lng, ns, boardId),
            alightStop = TransitStopDraft(alightName, alightAt.lat, alightAt.lng, ns, alightId),
            alternativeLineNames = alternatives(sub, name),
        )
    }

    private fun gtx(
        prefix: String,
        sub: OdsaySubPath,
        lane: OdsayLane,
        first: OdsayStation?,
        last: OdsayStation?,
        boardName: String,
        alightName: String,
        boardAt: LatLng,
        alightAt: LatLng,
    ): RouteLegDraft {
        // 한쪽만 시드 역에 붙이면 LegDirectionResolver가 하차 순서를 모른 채 코드가 앞선 방향을 골라 반대 방향 시간표를
        // 줄 수 있다. 그럴 때는 둘 다 ODsay 키로 두어 방향을 모르는 구간으로 남긴다.
        val seededBoard = gtxStations[PlannerNamespaces.normalizeStationName(boardName)]
        val seededAlight = gtxStations[PlannerNamespaces.normalizeStationName(alightName)]
        val board =
            seededBoard?.takeIf { seededAlight != null }
                ?: TransitStopDraft(
                    boardName,
                    boardAt.lat,
                    boardAt.lng,
                    PlannerNamespaces.ODSAY_SUBWAY,
                    sub.startId ?: first?.stationId ?: throw Unconvertible("$prefix: board station id missing"),
                )
        val alight =
            seededAlight?.takeIf { seededBoard != null }
                ?: TransitStopDraft(
                    alightName,
                    alightAt.lat,
                    alightAt.lng,
                    PlannerNamespaces.ODSAY_SUBWAY,
                    sub.endId ?: last?.stationId ?: throw Unconvertible("$prefix: alight station id missing"),
                )
        // 노선 이름은 ODsay 표기(없으면 코드 정의표의 이름). 시드 노선이 있으면 그 행에 붙고 이름은 바꾸지 않는다.
        val name = lane.name ?: "GTX-A"
        return RouteLegDraft(
            legType = LegType.TRANSIT,
            mode = TransitMode.GTX,
            line = TransitLineDraft(name, PlannerNamespaces.GTX_A, PlannerNamespaces.GTX_A_LINE_ID),
            boardStop = board,
            alightStop = alight,
        )
    }

    private fun alternatives(
        sub: OdsaySubPath,
        chosen: String,
    ): List<String>? =
        sub.lanes
            .drop(1)
            .mapNotNull { it.busNo ?: it.name }
            .filter { it != chosen }
            .distinct()
            .ifEmpty { null }

    private fun TransitStopDraft.latLng() = LatLng(lat, lng)

    private fun point(
        x: Double?,
        y: Double?,
    ): LatLng? {
        if (x == null || y == null) return null
        if (y !in -90.0..90.0 || x !in -180.0..180.0 || (x == 0.0 && y == 0.0)) return null
        return LatLng(y, x)
    }

    private fun summary(legs: List<RouteLegDraft>): String =
        legs
            .withIndex()
            .mapNotNull { (i, leg) ->
                when (leg.legType) {
                    LegType.TRANSIT -> leg.line!!.name
                    // 같은 역 환승처럼 거리가 없는 중간 도보는 요약에서 뺀다.
                    LegType.WALK ->
                        if (i == 0 || i == legs.lastIndex || (leg.plannedDistanceM ?: 0.0) > 0) WALK_LABEL else null
                }
            }.joinToString(" → ")

    private fun sum(
        a: Double?,
        b: Double?,
    ): Double? = if (a == null && b == null) null else (a ?: 0.0) + (b ?: 0.0)

    private fun sum(
        a: Int?,
        b: Int?,
    ): Int? = if (a == null && b == null) null else (a ?: 0) + (b ?: 0)

    companion object {
        private val SUPPORTED_TRAFFIC =
            setOf(OdsaySubPath.TRAFFIC_SUBWAY, OdsaySubPath.TRAFFIC_BUS, OdsaySubPath.TRAFFIC_WALK)
        private const val WALK_LABEL = "도보"

        /** ODsay 버스노선 타입 (코드 정의표). `transit_lines.agency`에 넣는다. */
        val BUS_TYPES: Map<Int, String> =
            mapOf(
                1 to "일반",
                2 to "좌석",
                3 to "마을버스",
                4 to "직행좌석",
                5 to "공항버스",
                6 to "간선급행",
                10 to "외곽",
                11 to "간선",
                12 to "지선",
                13 to "순환",
                14 to "광역",
                15 to "급행",
                16 to "관광버스",
                20 to "농어촌버스",
                22 to "경기도 시외형버스",
                26 to "급행간선",
                30 to "한강버스",
            )
    }
}
