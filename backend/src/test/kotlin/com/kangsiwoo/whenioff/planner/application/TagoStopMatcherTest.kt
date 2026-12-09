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

    @Test
    fun `short ids are not trusted for suffix matching`() {
        assertEquals(false, TagoStopMatcher.idMatches("GGB233001448", "1448"))
        assertEquals(true, TagoStopMatcher.idMatches("GGB233001448", "233001448"))
    }
}
