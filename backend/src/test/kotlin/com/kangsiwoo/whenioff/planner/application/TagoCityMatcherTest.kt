package com.kangsiwoo.whenioff.planner.application

import com.kangsiwoo.whenioff.external.kakao.KakaoRegion
import com.kangsiwoo.whenioff.external.tago.bus.TagoCity
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class TagoCityMatcherTest {
    // 카카오 쪽 이름은 2026-12 실 응답(fixtures/kakao/coord2regioncode_*.json), TAGO 쪽은 합성 목록이다
    private val cities =
        listOf(
            TagoCity("12", "세종특별시"),
            TagoCity("23", "인천광역시"),
            TagoCity("24", "광주광역시"),
            TagoCity("25", "대전광역시"),
            TagoCity("31010", "수원시"),
            TagoCity("31240", "화성시"),
            TagoCity("31250", "광주시"),
            TagoCity("32400", "고성군"),
            TagoCity("38340", "고성군"),
            TagoCity("39", "제주도"),
        )

    private fun codes(
        depth1: String,
        depth2: String,
    ): List<String> = TagoCityMatcher.match(KakaoRegion("B", depth1, depth2, "", null), cities).map { it.cityCode }

    @Test
    fun `a metropolitan city matches by its first-level name`() {
        assertEquals(listOf("23"), codes("인천광역시", "남동구"))
    }

    @Test
    fun `a city with districts matches by the city part of the second level`() {
        assertEquals(listOf("31240"), codes("경기도", "화성시 동탄구"))
        assertEquals(listOf("31010"), codes("경기도", "수원시 팔달구"))
    }

    @Test
    fun `Gwangju in Gyeonggi and Gwangju Metropolitan City do not mix`() {
        assertEquals(listOf("31250"), codes("경기도", "광주시"))
        // 실 응답에서 광주광역시는 통합 뒤 이름으로 온다. TAGO 이름을 품으므로 후보가 된다
        assertEquals(listOf("24"), codes("전남광주통합특별시", "서구"))
    }

    @Test
    fun `Sejong matches with an empty second level`() {
        assertEquals(listOf("12"), codes("세종특별자치시", ""))
    }

    @Test
    fun `Seoul is not covered`() {
        assertEquals(emptyList(), codes("서울특별시", "중구"))
    }

    @Test
    fun `the same county name in two provinces yields both`() {
        assertEquals(listOf("32400", "38340"), codes("강원특별자치도", "고성군"))
    }

    @Test
    fun `a province that TAGO lists as one city falls back to the province name`() {
        assertEquals(listOf("39"), codes("제주특별자치도", "제주시"))
    }
}
