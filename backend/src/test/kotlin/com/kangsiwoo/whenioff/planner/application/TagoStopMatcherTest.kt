package com.kangsiwoo.whenioff.planner.application

import com.kangsiwoo.whenioff.common.geo.LatLng
import com.kangsiwoo.whenioff.external.tago.bus.TagoRouteStop
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TagoStopMatcherTest {
    private fun stop(
        nodeId: String,
        name: String,
        ord: Int,
        lat: Double,
        lng: Double,
        updown: String = "",
    ) = TagoRouteStop(nodeId, name, "", "$ord", "$lat", "$lng", updown)

    // 화성 4108(GGB233000270)의 실 경유 정류장 일부 (fixtures/tago/getRouteAcctoThrghSttnList_ok.json)
    private val gyeonggi =
        listOf(
            stop("GGB233001448", "나루마을.월드반도", 1, 37.1908, 127.0765167),
            stop("GGB277102522", "새강마을사거리(미정차)", 2, 37.1930333, 127.0724167),
            stop("GGB233001450", "솔빛마을.화성동탄중앙도서관", 3, 37.1958167, 127.0696333),
            stop("GGB233001281", "예당마을.롯데캐슬(중)", 7, 37.21095, 127.0720667),
            stop("GGB101000002", "국가인권위.안중근활동터(중)", 26, 37.5643167, 126.98785),
        )

    // 대전 노선(updowncd 있음)의 실 경유 정류장 일부 (fixtures/tago/getRouteAcctoThrghSttnList_updowncd.json)
    private val daejeon =
        listOf(
            stop("DJB8002358", "중앙시장", 45, 36.328297, 127.43441, "0"),
            stop("DJB8003054", "대전역/역전시장", 46, 36.33012, 127.433365, "0"),
            stop("DJB8002635", "중앙시장", 50, 36.329105, 127.43359, "1"),
        )

    private fun probe(
        name: String,
        lat: Double,
        lng: Double,
        id: String? = null,
    ) = StopProbe(name, LatLng(lat, lng), id)

    @Test
    fun `board and alight are matched by distance and order`() {
        // ODsay 좌표는 TAGO와 수십 m 어긋날 수 있다
        val match =
            TagoStopMatcher.match(
                gyeonggi,
                probe("나루마을", 37.19100, 127.07670),
                probe("예당마을", 37.21080, 127.07220),
            )

        assertNotNull(match)
        assertEquals("GGB233001448", match.board.nodeId)
        assertEquals("GGB233001281", match.alight.nodeId)
        assertEquals(6, match.hops)
        assertTrue(match.boardDistanceM < 30)
    }

    @Test
    fun `a pass-through point is never a board stop`() {
        val match =
            TagoStopMatcher.match(
                gyeonggi,
                probe("새강마을사거리", 37.1930333, 127.0724167),
                probe("예당마을", 37.21095, 127.0720667),
            )

        assertNull(match)
    }

    @Test
    fun `alight before board is not a match`() {
        val match =
            TagoStopMatcher.match(
                gyeonggi,
                probe("예당마을", 37.21095, 127.0720667),
                probe("나루마을", 37.1908, 127.0765167),
            )

        assertNull(match)
    }

    @Test
    fun `when the board point sits on the opposite-direction stop the same-direction stop is chosen`() {
        // 중앙시장은 방향별 정류장이 약 115m 떨어져 있다. 승차 좌표가 하행(1) 쪽에 찍혀도 하차(대전역)가 상행(0)에만
        // 있으니 상행 중앙시장을 고른다
        val match =
            TagoStopMatcher.match(
                daejeon,
                probe("중앙시장", 36.329105, 127.43359),
                probe("대전역/역전시장", 36.33012, 127.433365),
            )

        assertNotNull(match)
        assertEquals("DJB8002358", match.board.nodeId)
        assertEquals("0", match.board.directionCode)
        assertEquals(1, match.hops)
    }

    @Test
    fun `a stop farther than the distance limit is accepted when its id ends with the ODsay local id`() {
        // 좌표가 약 200m 어긋났지만 GGB + 지역 ID가 같다
        val match =
            TagoStopMatcher.match(
                gyeonggi,
                probe("나루마을", 37.19260, 127.07652, id = "233001448"),
                probe("예당마을", 37.21095, 127.0720667, id = "233001281"),
            )

        assertNotNull(match)
        assertEquals("GGB233001448", match.board.nodeId)
        assertTrue(match.idMatched)
        assertTrue(match.boardDistanceM > TagoStopMatcher.MAX_DISTANCE_M)
    }

    @Test
    fun `without an id match a far stop is not a candidate`() {
        val match =
            TagoStopMatcher.match(
                gyeonggi,
                probe("나루마을", 37.19260, 127.07652),
                probe("예당마을", 37.21095, 127.0720667),
            )

        assertNull(match)
    }

    /** 합성 노선: 남북으로 곧은 길 위의 위치(m)와 옆으로 비킨 거리(m)로 정류장을 놓는다. */
    private fun at(
        alongM: Double,
        lateralM: Double = 0.0,
    ) = LatLng(36.0 + alongM / 111_195.0, 128.0 + lateralM / 89_960.0)

    private fun synthetic(
        ord: Int,
        alongM: Double,
        lateralM: Double = 0.0,
        name: String = "정류장$ord",
        nodeId: String = "SYN9000000%02d".format(ord),
    ) = at(alongM, lateralM).let { stop(nodeId, name, ord, it.lat, it.lng) }

    // 승차 정류장(1)과 하차 정류장(10) 바로 옆 100m에 안쪽 이웃(2, 9)이 있다
    private val closeNeighbours =
        listOf(synthetic(1, 0.0), synthetic(2, 100.0)) +
            (3..8).map { synthetic(it, it * 600.0) } +
            listOf(synthetic(9, 5900.0), synthetic(10, 6000.0))

    @Test
    fun `exact stops with matching ids beat neighbours that make the ride shorter`() {
        val match =
            TagoStopMatcher.match(
                closeNeighbours,
                StopProbe("승차", at(0.0), "900000001"),
                StopProbe("하차", at(6000.0), "900000010"),
            )

        assertNotNull(match)
        assertEquals("SYN900000001", match.board.nodeId)
        assertEquals("SYN900000010", match.alight.nodeId)
        assertTrue(match.idMatched)
    }

    @Test
    fun `an id match on one end beats a closer neighbour`() {
        // 승차 좌표가 이웃 쪽으로 70m 어긋났다. 하차 쪽은 지역 ID가 없다
        val match =
            TagoStopMatcher.match(
                closeNeighbours,
                StopProbe("승차", at(70.0), "900000001"),
                StopProbe("하차", at(6000.0), null),
            )

        assertNotNull(match)
        assertEquals("SYN900000001", match.board.nodeId)
        assertEquals("SYN900000010", match.alight.nodeId)
    }

    @Test
    fun `without ids the closer stops beat neighbours that make the ride shorter`() {
        val match =
            TagoStopMatcher.match(
                closeNeighbours,
                StopProbe("승차", at(20.0), null),
                StopProbe("하차", at(5980.0), null),
            )

        assertNotNull(match)
        assertEquals("SYN900000001", match.board.nodeId)
        assertEquals("SYN900000010", match.alight.nodeId)
        assertEquals(9, match.hops)
    }

    @Test
    fun `on an out-and-back route a slightly closer stop across the road does not win`() {
        // 왕복이 한 방향으로 이어지는 노선. 회차(4) 바로 앞이라 길 건너 정류장(3)에서 타도 정류장 수 차이는 2뿐이다
        val outAndBack =
            listOf(
                synthetic(1, 0.0),
                synthetic(2, 1000.0),
                synthetic(3, 2000.0),
                synthetic(4, 3000.0),
                synthetic(5, 2000.0, lateralM = 30.0),
                synthetic(6, 1000.0, lateralM = 30.0),
                synthetic(7, 0.0, lateralM = 30.0),
            )

        // 돌아오는 길(5 → 7)인데 승차 좌표는 가는 쪽(3)에 더 가깝게 찍혔다
        val match =
            TagoStopMatcher.match(
                outAndBack,
                StopProbe("승차", at(2000.0, lateralM = 10.0), null),
                StopProbe("하차", at(0.0, lateralM = 30.0), null),
            )

        assertNotNull(match)
        assertEquals(5, match.board.seqNo)
        assertEquals(7, match.alight.seqNo)
    }

    @Test
    fun `when a route visits the same stop twice the visit closer to the alight stop is chosen`() {
        // 2번에서 가지(3)로 들어갔다가 같은 정류장(4)으로 돌아 나온다 — 거리도 ID도 같다
        val spur =
            listOf(
                synthetic(1, 0.0),
                synthetic(2, 1000.0, nodeId = "SYN900000050"),
                synthetic(3, 1000.0, lateralM = 800.0),
                synthetic(4, 1000.0, nodeId = "SYN900000050"),
                synthetic(5, 2000.0),
            )

        val match =
            TagoStopMatcher.match(
                spur,
                StopProbe("승차", at(1000.0), "900000050"),
                StopProbe("하차", at(2000.0), "900000005"),
            )

        assertNotNull(match)
        assertEquals(4, match.board.seqNo)
        assertEquals(1, match.hops)
    }

    @Test
    fun `short ids are not trusted for suffix matching`() {
        assertEquals(false, TagoStopMatcher.idMatches("GGB233001448", "1448"))
        assertEquals(true, TagoStopMatcher.idMatches("GGB233001448", "233001448"))
    }
}
