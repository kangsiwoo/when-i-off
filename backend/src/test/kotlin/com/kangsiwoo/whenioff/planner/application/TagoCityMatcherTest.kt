package com.kangsiwoo.whenioff.planner.application

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.kangsiwoo.whenioff.external.kakao.KakaoRegion
import com.kangsiwoo.whenioff.external.tago.bus.TagoCity
import com.kangsiwoo.whenioff.support.Fixtures
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** 카카오·TAGO 모두 2026-12-09 실 응답 fixture로 맞춘다 (#107). */
class TagoCityMatcherTest {
    private val mapper = jacksonObjectMapper()

    private val cities: List<TagoCity> =
        mapper
            .readTree(Fixtures.read("tago/getCtyCodeList_ok.json"))
            .path("response")
            .path("body")
            .path("items")
            .path("item")
            .map { TagoCity(it.path("citycode").asText(), it.path("cityname").asText()) }

    /** `fixtures/kakao/coord2regioncode_{place}.json`의 법정동(B) 행. */
    private fun legalRegion(place: String): KakaoRegion =
        mapper
            .readTree(Fixtures.read("kakao/coord2regioncode_$place.json"))
            .path("documents")
            .first { it.path("region_type").asText() == "B" }
            .let {
                KakaoRegion(
                    "B",
                    it.path("region_1depth_name").asText(),
                    it.path("region_2depth_name").asText(),
                    it.path("region_3depth_name").asText(),
                    it.path("code").asText(),
                )
            }

    private fun codesAt(place: String): List<String> =
        TagoCityMatcher.match(legalRegion(place), cities).map { it.cityCode }

    private fun codesFor(
        depth1: String,
        depth2: String,
    ): List<String> = TagoCityMatcher.match(KakaoRegion("B", depth1, depth2, "", null), cities).map { it.cityCode }

    @Test
    fun `a metropolitan city matches by its first-level name`() {
        assertEquals(listOf("23"), codesAt("incheon_cityhall"))
        assertEquals(listOf("25"), codesAt("daejeon_cityhall")) // TAGO 이름은 "대전광역시/계룡시"
    }

    @Test
    fun `a city with districts matches by the city part of the second level`() {
        assertEquals(listOf("31240"), codesAt("dongtan_station")) // 경기도 | 화성시 동탄구
        assertEquals(listOf("31010"), codesAt("suwon_cityhall")) // 경기도 | 수원시 팔달구
    }

    @Test
    fun `Gwangju in Gyeonggi and Gwangju Metropolitan City do not mix`() {
        assertEquals(listOf("31250"), codesAt("gwangju_gyeonggi_cityhall"))
        // 카카오는 광주광역시를 통합 뒤 이름(전남광주통합특별시 | 서구)으로 준다
        assertEquals(listOf("24"), codesAt("gwangju_metro_cityhall"))
    }

    @Test
    fun `a city under the merged first-level name matches by its own name, not Gwangju`() {
        // 전남광주통합특별시 | 목포시 → 목포시(36010)이지 광주광역시(24)가 아니다
        assertEquals(listOf("36010"), codesAt("mokpo_cityhall"))
    }

    @Test
    fun `a region TAGO bundles with another city is found through either name`() {
        // 충청남도 | 계룡시 — 따로 있는 계룡시가 먼저, 대전광역시/계룡시가 다음
        assertEquals(listOf("34070", "25"), codesAt("gyeryong_cityhall"))
        // 강원특별자치도 | 횡성군 → 원주시/횡성군
        assertEquals(listOf("32020"), codesAt("hoengseong_office"))
    }

    @Test
    fun `Sejong matches with an empty second level`() {
        assertEquals(listOf("12"), codesAt("sejong_cityhall"))
    }

    @Test
    fun `Seoul is not covered`() {
        assertEquals(emptyList(), codesAt("seoul_cityhall"))
    }

    @Test
    fun `a province that TAGO lists as one city falls back to the province name`() {
        assertEquals(listOf("39"), codesFor("제주특별자치도", "서귀포시"))
    }

    @Test
    fun `a county TAGO does not list falls through to a same-named county elsewhere`() {
        // 강원 고성군은 TAGO에 없고 경남 고성군(38340)만 있다. 후보로는 잡히지만 정류장 좌표 대조에서 걸러진다
        assertEquals(listOf("38340"), codesFor("강원특별자치도", "고성군"))
    }
}
