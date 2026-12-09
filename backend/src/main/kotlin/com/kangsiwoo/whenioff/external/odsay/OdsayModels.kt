package com.kangsiwoo.whenioff.external.odsay

import com.fasterxml.jackson.databind.JsonNode

/**
 * `searchPubTransPathT` 결과 (#105). 필드 이름은 ODsay 그대로 두고, 값이 없거나 읽을 수 없으면 null이다 —
 * 무엇을 채울지는 변환(`RouteCandidateConverter`)이 정한다. 값을 지어내지 않는다.
 *
 * ODsay는 같은 필드를 문자열(`passStopList.stations[].x`)이나 숫자(`subPath.startX`)로 주고, ID도
 * 숫자(`startID`)나 문자열(`startLocalStationID`)로 섞어 준다. 그래서 ID는 전부 문자열, 좌표·시간은 숫자로 읽는다.
 */
data class OdsaySearchResult(
    /** 0 도시내, 1·2 도시간. 도시간 결과는 모양이 달라 경로 후보로 쓰지 않는다. */
    val searchType: Int?,
    val paths: List<OdsayPath>,
)

data class OdsayPath(
    /** 1 지하철, 2 버스, 3 버스+지하철 (도시내). */
    val pathType: Int?,
    val info: OdsayPathInfo,
    val subPaths: List<OdsaySubPath>,
)

data class OdsayPathInfo(
    /** 분. */
    val totalTime: Int?,
    /** 미터. */
    val totalWalk: Int?,
    /** 원. */
    val payment: Int?,
    val busTransitCount: Int?,
    val subwayTransitCount: Int?,
    val totalDistance: Double?,
    val firstStartStation: String?,
    val lastEndStation: String?,
)

data class OdsaySubPath(
    /** 1 지하철, 2 버스, 3 도보 (4 열차, 5 고속버스, 6 시외버스, 7 항공 — 도시간). */
    val trafficType: Int?,
    /** 미터. */
    val distance: Double?,
    /** 분. */
    val sectionTime: Int?,
    val stationCount: Int?,
    /** 같은 구간을 달리는 노선이 여럿이면 여러 개 (버스). 첫 번째를 탄다고 본다. */
    val lanes: List<OdsayLane>,
    val startName: String?,
    val startX: Double?,
    val startY: Double?,
    val startId: String?,
    val startStationProviderCode: Int?,
    val startLocalStationId: String?,
    val endName: String?,
    val endX: Double?,
    val endY: Double?,
    val endId: String?,
    val endStationProviderCode: Int?,
    val endLocalStationId: String?,
    /** 지하철 방면 이름. */
    val way: String?,
    val stations: List<OdsayStation>,
) {
    val isWalk: Boolean get() = trafficType == TRAFFIC_WALK
    val isSubway: Boolean get() = trafficType == TRAFFIC_SUBWAY
    val isBus: Boolean get() = trafficType == TRAFFIC_BUS

    companion object {
        const val TRAFFIC_SUBWAY = 1
        const val TRAFFIC_BUS = 2
        const val TRAFFIC_WALK = 3
    }
}

data class OdsayLane(
    /** 지하철 노선명 (`수도권 2호선`). */
    val name: String?,
    /** 버스 번호. */
    val busNo: String?,
    /** 버스 노선 유형 (코드 정의표). */
    val type: Int?,
    /** ODsay 버스 노선 ID. */
    val busId: String?,
    /** 지역 BIS 노선 ID (경기 = GBIS routeId, TAGO는 `GGB` + 이 값). */
    val busLocalBlId: String?,
    val busCityCode: Int?,
    /** BIS 제공 지역 코드 (2 경기, 4 서울 …). */
    val busProviderCode: Int?,
    /** 지하철 노선 번호 (2 = 2호선, 91 = GTX-A …). */
    val subwayCode: Int?,
    val subwayCityCode: Int?,
)

data class OdsayStation(
    val index: Int?,
    val stationId: String?,
    val stationName: String?,
    val x: Double?,
    val y: Double?,
    val stationProviderCode: Int?,
    val localStationId: String?,
    val arsId: String?,
)

/** JSON → [OdsaySearchResult]. 봉투(`result`) 확인은 `OdsayClient`가 한다. */
object OdsayParser {
    fun parse(result: JsonNode): OdsaySearchResult =
        OdsaySearchResult(
            searchType = int(result, "searchType"),
            paths = array(result, "path").map(::path),
        )

    private fun path(node: JsonNode): OdsayPath {
        val info = node.path("info")
        return OdsayPath(
            pathType = int(node, "pathType"),
            info =
                OdsayPathInfo(
                    totalTime = int(info, "totalTime"),
                    totalWalk = int(info, "totalWalk"),
                    payment = int(info, "payment"),
                    busTransitCount = int(info, "busTransitCount"),
                    subwayTransitCount = int(info, "subwayTransitCount"),
                    totalDistance = double(info, "totalDistance"),
                    firstStartStation = text(info, "firstStartStation"),
                    lastEndStation = text(info, "lastEndStation"),
                ),
            subPaths = array(node, "subPath").map(::subPath),
        )
    }

    private fun subPath(node: JsonNode): OdsaySubPath =
        OdsaySubPath(
            trafficType = int(node, "trafficType"),
            distance = double(node, "distance"),
            sectionTime = int(node, "sectionTime"),
            stationCount = int(node, "stationCount"),
            lanes = array(node, "lane").map(::lane),
            startName = text(node, "startName"),
            startX = double(node, "startX"),
            startY = double(node, "startY"),
            startId = text(node, "startID"),
            startStationProviderCode = int(node, "startStationProviderCode"),
            startLocalStationId = text(node, "startLocalStationID"),
            endName = text(node, "endName"),
            endX = double(node, "endX"),
            endY = double(node, "endY"),
            endId = text(node, "endID"),
            endStationProviderCode = int(node, "endStationProviderCode"),
            endLocalStationId = text(node, "endLocalStationID"),
            way = text(node, "way"),
            stations = array(node.path("passStopList"), "stations").map(::station),
        )

    private fun lane(node: JsonNode): OdsayLane =
        OdsayLane(
            name = text(node, "name"),
            busNo = text(node, "busNo"),
            type = int(node, "type"),
            busId = text(node, "busID"),
            busLocalBlId = text(node, "busLocalBlID"),
            busCityCode = int(node, "busCityCode"),
            busProviderCode = int(node, "busProviderCode"),
            subwayCode = int(node, "subwayCode"),
            subwayCityCode = int(node, "subwayCityCode"),
        )

    private fun station(node: JsonNode): OdsayStation =
        OdsayStation(
            index = int(node, "index"),
            stationId = text(node, "stationID"),
            stationName = text(node, "stationName"),
            x = double(node, "x"),
            y = double(node, "y"),
            stationProviderCode = int(node, "stationProviderCode"),
            localStationId = text(node, "localStationID"),
            arsId = text(node, "arsID"),
        )

    private fun array(
        node: JsonNode,
        field: String,
    ): List<JsonNode> {
        val v = node.path(field)
        return when {
            v.isArray -> v.toList()
            v.isObject -> listOf(v)
            else -> emptyList()
        }
    }

    /** 문자열·숫자 모두 문자열로. 빈 값과 ODsay가 쓰는 `"null"` 문자열은 null. */
    internal fun text(
        node: JsonNode,
        field: String,
    ): String? {
        val v = node.path(field)
        if (v.isMissingNode || v.isNull || v.isContainerNode) return null
        val s = v.asText().trim()
        return if (s.isEmpty() || s == "null") null else s
    }

    internal fun double(
        node: JsonNode,
        field: String,
    ): Double? {
        val v = node.path(field)
        val d =
            when {
                v.isNumber -> v.asDouble()
                v.isTextual -> v.asText().trim().toDoubleOrNull()
                else -> null
            }
        return d?.takeIf { it.isFinite() }
    }

    internal fun int(
        node: JsonNode,
        field: String,
    ): Int? {
        val v = node.path(field)
        return when {
            v.isIntegralNumber && v.canConvertToInt() -> v.asInt()
            v.isNumber -> null
            v.isTextual -> v.asText().trim().toIntOrNull()
            else -> null
        }
    }
}
