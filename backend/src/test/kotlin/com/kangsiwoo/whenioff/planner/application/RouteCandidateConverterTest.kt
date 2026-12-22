package com.kangsiwoo.whenioff.planner.application

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.kangsiwoo.whenioff.common.geo.LatLng
import com.kangsiwoo.whenioff.external.odsay.OdsayParser
import com.kangsiwoo.whenioff.external.odsay.OdsaySearchResult
import com.kangsiwoo.whenioff.planner.api.RouteLegDraft
import com.kangsiwoo.whenioff.planner.api.TransitLineDraft
import com.kangsiwoo.whenioff.planner.api.TransitStopDraft
import com.kangsiwoo.whenioff.route.domain.LegType
import com.kangsiwoo.whenioff.support.Fixtures
import com.kangsiwoo.whenioff.transit.domain.TransitMode
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RouteCandidateConverterTest {
    private val mapper = jacksonObjectMapper()

    private fun fixture(name: String): OdsaySearchResult =
        OdsayParser.parse(mapper.readTree(Fixtures.read("odsay/$name")).path("result"))

    private fun inline(json: String): OdsaySearchResult = OdsayParser.parse(mapper.readTree(json))

    /** 모든 후보가 구간 교체 규칙을 지킨다: WALK로 시작·끝, WALK/TRANSIT 번갈아. */
    private fun assertAlternates(legs: List<RouteLegDraft>) {
        assertEquals(LegType.WALK, legs.first().legType)
        assertEquals(LegType.WALK, legs.last().legType)
        legs.zipWithNext().forEach { (a, b) -> assertTrue(a.legType != b.legType, "$a -> $b") }
    }

    @Test
    fun `converts the sample response into candidates in ODsay order`() {
        val conversion = RouteCandidateConverter().convert(fixture("searchPubTransPathT_ok.json"), ORIGIN, DEST)

        assertEquals(emptyList(), conversion.excluded)
        assertEquals(listOf(0, 1, 2, 3), conversion.candidates.map { it.index })
        conversion.candidates.forEach { assertAlternates(it.legs) }

        val subway = conversion.candidates[0]
        assertEquals(15 * 60, subway.totalTimeSec)
        assertEquals(486, subway.totalWalkM)
        assertEquals(0, subway.transfers)
        assertEquals(1400, subway.fare)
        assertEquals("도보 → 수도권 2호선 → 도보", subway.summary)
        val (walkIn, ride, walkOut) = subway.legs
        // 첫 도보: 요청한 출발지 → 승차역, 마지막 도보: 하차역 → 요청한 도착지
        assertEquals(listOf(ORIGIN.lat, ORIGIN.lng, 37.504577, 127.049271), walkIn.coords())
        assertEquals(165.0, walkIn.plannedDistanceM)
        assertEquals(120, walkIn.plannedTravelSec)
        assertEquals(listOf(37.513346, 127.100164, DEST.lat, DEST.lng), walkOut.coords())
        assertEquals(TransitMode.SUBWAY, ride.mode)
        assertEquals(TransitLineDraft("수도권 2호선", "ODSAY-SUBWAY", "2"), ride.line)
        assertEquals(TransitStopDraft("선릉", 37.504577, 127.049271, "ODSAY-SUBWAY", "220"), ride.boardStop)
        assertEquals(TransitStopDraft("잠실", 37.513346, 127.100164, "ODSAY-SUBWAY", "216"), ride.alightStop)
        assertEquals(8 * 60, ride.plannedTravelSec)
        assertEquals(4, ride.stationCount)
        assertNull(ride.alternativeLineNames)
    }

    @Test
    fun `bus legs keep the BIS provider namespace and local ids`() {
        val candidates =
            RouteCandidateConverter()
                .convert(
                    fixture("searchPubTransPathT_ok.json"),
                    ORIGIN,
                    DEST,
                ).candidates

        val seoulBus = candidates[1].legs[1]
        assertEquals(TransitMode.BUS, seoulBus.mode)
        assertEquals(TransitLineDraft("341", "ODSAY-P4", "100100056", "간선"), seoulBus.line)
        assertEquals("ODSAY-P4" to "122000156", seoulBus.boardStop!!.key())
        assertEquals("ODSAY-P4" to "123000045", seoulBus.alightStop!!.key())

        // 경기 버스(제공 지역 2)는 같은 서울 정류장도 경기 네임스페이스로 들어간다 — 실시간 연결이 제공 지역별이라서
        val gyeonggiBus = candidates[2].legs[1]
        assertEquals(TransitLineDraft("2000", "ODSAY-P2", "222000075", "직행좌석"), gyeonggiBus.line)
        assertEquals("ODSAY-P2" to "122000156", gyeonggiBus.boardStop!!.key())
        assertEquals(listOf("1700", "7007"), gyeonggiBus.alternativeLineNames)
        assertEquals("도보 → 2000 → 도보", candidates[2].summary)
    }

    @Test
    fun `a bus-subway-bus path keeps every walk between transfers`() {
        val path = RouteCandidateConverter().convert(fixture("searchPubTransPathT_ok.json"), ORIGIN, DEST).candidates[3]

        assertEquals(7, path.legs.size)
        assertEquals(2, path.transfers)
        assertEquals("도보 → 472 → 도보 → 수도권 9호선 → 도보 → 3315 → 도보", path.summary)
        // 환승 도보: 앞 구간 하차 정류장 → 다음 구간 승차역
        val transferWalk = path.legs[2]
        assertEquals(listOf(37.509744, 127.04424, 37.510134, 127.043409), transferWalk.coords())
        assertEquals(85.0, transferWalk.plannedDistanceM)
    }

    @Test
    fun `GTX-A attaches to the seeded line and stations, zero-distance transfer walks drop out of the summary`() {
        val converter = RouteCandidateConverter(SEEDED_GTX)

        val conversion = converter.convert(fixture("searchPubTransPathT_gtx_synthetic.json"), ORIGIN, DEST)

        val gtxThenSubway = conversion.candidates.first { it.index == 0 }
        assertAlternates(gtxThenSubway.legs)
        assertEquals(5, gtxThenSubway.legs.size)
        assertEquals(1, gtxThenSubway.transfers)
        assertEquals("도보 → GTX-A → 수도권 3호선 → 도보", gtxThenSubway.summary)
        val gtx = gtxThenSubway.legs[1]
        assertEquals(TransitMode.GTX, gtx.mode)
        assertEquals(TransitLineDraft("GTX-A", "GTX-A", "L09"), gtx.line)
        assertEquals(SEEDED_GTX.getValue("동탄"), gtx.boardStop)
        assertEquals(SEEDED_GTX.getValue("수서"), gtx.alightStop)
        // 같은 역 환승(거리 0): 거리 없음, 끝점은 GTX 수서(시드 좌표) → 3호선 수서(ODsay 좌표)
        val transfer = gtxThenSubway.legs[2]
        assertNull(transfer.plannedDistanceM)
        assertEquals(listOf(37.48694, 127.10194, 37.4873, 127.1013), transfer.coords())
        assertEquals(TransitLineDraft("수도권 3호선", "ODSAY-SUBWAY", "3"), gtxThenSubway.legs[3].line)
    }

    @Test
    fun `missing walks between or after transit are filled in without a distance`() {
        val candidate =
            RouteCandidateConverter(SEEDED_GTX)
                .convert(fixture("searchPubTransPathT_gtx_synthetic.json"), ORIGIN, DEST)
                .candidates
                .first { it.index == 1 }

        assertAlternates(candidate.legs)
        assertEquals(5, candidate.legs.size)
        val inserted = candidate.legs[2]
        assertNull(inserted.plannedDistanceM)
        assertNull(inserted.plannedTravelSec)
        val last = candidate.legs[4]
        assertNull(last.plannedDistanceM)
        assertEquals(listOf(37.493024, 127.013818, DEST.lat, DEST.lng), last.coords())
        assertEquals("도보 → GTX-A → 수도권 3호선 → 도보", candidate.summary)
    }

    @Test
    fun `a real response (Dongtan to COEX, 2026-12-09) maps GTX-A to the seed and buses to their BIS provider`() {
        val conversion =
            RouteCandidateConverter(SEEDED_GTX).convert(fixture("searchPubTransPathT_dongtan_coex.json"), ORIGIN, DEST)

        assertEquals(emptyList(), conversion.excluded)
        assertEquals(listOf(0, 1, 2, 3), conversion.candidates.map { it.index })
        conversion.candidates.forEach { assertAlternates(it.legs) }

        val viaSubway = conversion.candidates[0]
        assertEquals("도보 → 수도권 GTX-A → 수도권 수인.분당선 → 수도권 9호선 → 도보", viaSubway.summary)
        assertEquals(58 * 60, viaSubway.totalTimeSec)
        assertEquals(472, viaSubway.totalWalkM)
        assertEquals(2, viaSubway.transfers)
        assertEquals(4550, viaSubway.fare)
        val gtx = viaSubway.legs[1]
        assertEquals(TransitMode.GTX, gtx.mode)
        assertEquals(TransitLineDraft("수도권 GTX-A", "GTX-A", "L09"), gtx.line)
        assertEquals(SEEDED_GTX.getValue("동탄"), gtx.boardStop)
        assertEquals(SEEDED_GTX.getValue("수서"), gtx.alightStop)
        assertEquals(19 * 60, gtx.plannedTravelSec)
        assertEquals(TransitLineDraft("수도권 수인.분당선", "ODSAY-SUBWAY", "116"), viaSubway.legs[3].line)
        assertEquals("ODSAY-SUBWAY" to "1521", viaSubway.legs[3].boardStop!!.key())

        // 서울 마을버스는 제공지역 10, 서울 간선은 4
        val village = conversion.candidates[1].legs[3]
        assertEquals(TransitLineDraft("강남06", "ODSAY-P10", "122900005", "마을버스"), village.line)
        assertEquals("ODSAY-P10" to "122900002", village.boardStop!!.key())
        assertEquals(TransitLineDraft("401", "ODSAY-P4", "100100062", "간선"), conversion.candidates[2].legs[3].line)

        // 경기 광역버스는 제공지역 2(GBIS). 서울 안의 하차 정류장도 같은 제공지역 코드와 그 지역 ID로 온다
        val express = conversion.candidates[3].legs[1]
        assertEquals(TransitLineDraft("M4434(예약)", "ODSAY-P2", "233000462", "광역"), express.line)
        assertEquals("ODSAY-P2" to "233000979", express.boardStop!!.key())
        assertEquals("ODSAY-P2" to "121000946", express.alightStop!!.key())
    }

    @Test
    fun `intercity legs and legs without coordinates exclude the path with a reason`() {
        val conversion =
            RouteCandidateConverter(SEEDED_GTX).convert(fixture("searchPubTransPathT_gtx_synthetic.json"), ORIGIN, DEST)

        assertEquals(listOf(0, 1, 4), conversion.candidates.map { it.index })
        assertEquals(2, conversion.excluded.size)
        assertTrue(conversion.excluded[0].startsWith("path[2]: unsupported trafficType [4]"), conversion.excluded[0])
        assertEquals("path[3]: leg 4: board stop coordinates missing", conversion.excluded[1])
    }

    @Test
    fun `a bus without BIS ids falls back to ODsay ids`() {
        val bus =
            RouteCandidateConverter(SEEDED_GTX)
                .convert(fixture("searchPubTransPathT_gtx_synthetic.json"), ORIGIN, DEST)
                .candidates
                .first { it.index == 4 }
                .legs[1]

        assertEquals(TransitLineDraft("7000", "ODSAY", "52001", "광역"), bus.line)
        assertEquals("ODSAY" to "300101", bus.boardStop!!.key())
        assertEquals("ODSAY" to "300202", bus.alightStop!!.key())
    }

    @Test
    fun `GTX-A stations that are not seeded fall back to ODsay station ids under the GTX mode`() {
        val gtx =
            RouteCandidateConverter()
                .convert(fixture("searchPubTransPathT_gtx_synthetic.json"), ORIGIN, DEST)
                .candidates
                .first()
                .legs[1]

        assertEquals(TransitMode.GTX, gtx.mode)
        assertEquals(TransitLineDraft("GTX-A", "GTX-A", "L09"), gtx.line)
        assertEquals(TransitStopDraft("동탄", 37.2003, 127.0955, "ODSAY-SUBWAY", "9104"), gtx.boardStop)
    }

    @Test
    fun `when only one GTX-A end is seeded both ends use ODsay ids so the direction stays unknown`() {
        // 시드 역이 한쪽만 붙으면 LegDirectionResolver가 하차 순서를 모른 채 방향을 골라 반대 방향 시간표를 줄 수 있다
        for (missing in listOf("수서", "동탄")) {
            val gtx =
                RouteCandidateConverter(SEEDED_GTX - missing)
                    .convert(fixture("searchPubTransPathT_gtx_synthetic.json"), ORIGIN, DEST)
                    .candidates
                    .first()
                    .legs[1]

            assertEquals("ODSAY-SUBWAY" to "9104", gtx.boardStop!!.key(), "$missing 시드 없음")
            assertEquals("ODSAY-SUBWAY" to "9101", gtx.alightStop!!.key(), "$missing 시드 없음")
        }
    }

    @Test
    fun `walk-only paths, missing ids and same board-alight stops are excluded rather than invented`() {
        val walk = """{"trafficType":3,"distance":100,"sectionTime":2}"""
        val info = """{"totalTime":20,"totalWalk":100,"payment":1400}"""

        fun subway(
            startId: String,
            endId: String,
        ) = """{"trafficType":1,"sectionTime":10,"lane":[{"name":"수도권 2호선","subwayCode":2}],
               "startName":"A","startX":127.0,"startY":37.0,"startID":$startId,
               "endName":"B","endX":127.1,"endY":37.1,"endID":$endId}"""
        val result =
            inline(
                """{"searchType":0,"path":[
                   {"info":$info,"subPath":[$walk]},
                   {"info":$info,"subPath":[$walk,${subway("null", "2")},$walk]},
                   {"info":$info,"subPath":[$walk,${subway("7", "7")},$walk]},
                   {"info":{"totalWalk":100},"subPath":[$walk,${subway("1", "2")},$walk]},
                   {"info":$info,"subPath":[$walk,${subway("1", "2")},$walk]}]}""",
            )

        val conversion = RouteCandidateConverter().convert(result, ORIGIN, DEST)

        assertEquals(listOf(4), conversion.candidates.map { it.index })
        assertEquals(
            listOf(
                "path[0]: no transit subPath",
                "path[1]: leg 2: board station id missing",
                "path[2]: leg 2: board and alight stop are the same (7)",
                "path[3]: info.totalTime missing",
            ),
            conversion.excluded,
        )
    }

    private fun RouteLegDraft.coords() = listOf(startLat, startLng, endLat, endLng)

    private fun TransitStopDraft.key() = stdgCd to externalId

    companion object {
        private val ORIGIN = LatLng(37.50449, 127.04853)
        private val DEST = LatLng(37.51365, 127.10272)

        /** `db/seed/R__seed_gtx_a.sql`의 역 (테스트 프로필은 시드를 넣지 않는다). */
        private val SEEDED_GTX =
            mapOf(
                "수서" to TransitStopDraft("수서", 37.48694, 127.10194, "GTX-A", "X108"),
                "성남" to TransitStopDraft("성남", 37.39472222, 127.11944444, "GTX-A", "X109"),
                "구성" to TransitStopDraft("구성", 37.31611111, 127.10777778, "GTX-A", "X110"),
                "동탄" to TransitStopDraft("동탄", 37.201167, 127.095111, "GTX-A", "X111"),
            )
    }
}
