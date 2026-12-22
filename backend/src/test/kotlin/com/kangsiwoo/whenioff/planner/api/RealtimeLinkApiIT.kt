package com.kangsiwoo.whenioff.planner.api

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.kangsiwoo.whenioff.common.auth.ApiTokenFilter
import com.kangsiwoo.whenioff.common.config.WioProperties
import com.kangsiwoo.whenioff.support.Fixtures
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 플래너 버스 구간 → TAGO 연결 (#107). 카카오 `coord2regioncode`는 실 응답 fixture, TAGO 노선·경유 정류장은 #17의
 * 실 응답 fixture(화성 4108), 도시 목록만 합성 fixture다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RealtimeLinkApiIT
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val objectMapper: ObjectMapper,
        private val jdbcTemplate: JdbcTemplate,
        private val properties: WioProperties,
    ) {
        @BeforeEach
        fun cleanUp() {
            jdbcTemplate.execute("TRUNCATE commute_routes, transit_lines, transit_stops, traffic_signals CASCADE")
            dispatcher.reset()
        }

        @Test
        fun `a Gyeonggi planner bus leg is moved onto the TAGO line and stops`() {
            val routeId = createRoute()

            link(routeId)
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.linked").value(1))
                .andExpect(jsonPath("$.legs.length()").value(1))
                .andExpect(jsonPath("$.legs[0].status").value("LINKED"))
                .andExpect(jsonPath("$.legs[0].cityCode").value("31240"))
                .andExpect(jsonPath("$.legs[0].routeId").value("GGB233000270"))
                .andExpect(jsonPath("$.legs[0].boardStop.nodeId").value("GGB233001448"))
                .andExpect(jsonPath("$.legs[0].alightStop.nodeId").value("GGB233001281"))

            val leg =
                jdbcTemplate.queryForMap(
                    """
                    SELECT l.stdg_cd, l.external_id, l.has_realtime_api, b.external_id AS board, a.external_id AS alight
                    FROM route_legs r
                    JOIN transit_lines l ON l.id = r.transit_line_id
                    JOIN transit_stops b ON b.id = r.board_stop_id
                    JOIN transit_stops a ON a.id = r.alight_stop_id
                    WHERE r.commute_route_id = ? AND r.leg_type = 'TRANSIT'
                    """.trimIndent(),
                    routeId,
                )
            assertEquals("31240", leg["stdg_cd"])
            assertEquals("GGB233000270", leg["external_id"])
            assertEquals(true, leg["has_realtime_api"])
            assertEquals("GGB233001448", leg["board"])
            assertEquals("GGB233001281", leg["alight"])
            // 검색에는 M4108·M4108(예약)도 나오지만 번호가 같은 4108만 저장한다
            assertEquals(
                listOf("4108"),
                jdbcTemplate.queryForList("SELECT name FROM transit_lines WHERE stdg_cd = '31240'", String::class.java),
            )
            val routeSearch = dispatcher.requests.single { it.op() == "getRouteNoList" }.requestUrl!!
            assertEquals("31240", routeSearch.queryParameter("cityCode"))
            assertEquals("4108", routeSearch.queryParameter("routeNo"))
        }

        @Test
        fun `linking again skips legs that are already linked`() {
            val routeId = createRoute()
            link(routeId).andExpect(status().isOk)
            dispatcher.requests.clear()

            link(routeId)
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.linked").value(0))
                .andExpect(jsonPath("$.legs[0].status").value("ALREADY_LINKED"))

            assertTrue(dispatcher.requests.isEmpty(), "no external call for an already linked leg")
        }

        @Test
        fun `a name with a suffix TAGO does not use is retried without it`() {
            val routeId = createRoute(lineName = "4108(출근)")

            link(routeId).andExpect(jsonPath("$.legs[0].status").value("LINKED"))

            assertEquals(
                listOf("4108(출근)", "4108"),
                dispatcher.requests
                    .filter { it.op() == "getRouteNoList" }
                    .map { it.requestUrl!!.queryParameter("routeNo") },
            )
        }

        @Test
        fun `a leg in Seoul is reported as not covered without searching TAGO routes`() {
            dispatcher.responses[REGION] = { Fixtures.json("kakao/coord2regioncode_seoul_cityhall.json") }
            val routeId = createRoute()

            link(routeId)
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.linked").value(0))
                .andExpect(jsonPath("$.legs[0].status").value("NOT_COVERED"))
                .andExpect(jsonPath("$.legs[0].message").value("서울특별시 중구 — TAGO가 제공하지 않는 지역입니다"))

            assertTrue(dispatcher.requests.none { it.op() == "getRouteNoList" })
            assertEquals(1, count("transit_lines WHERE stdg_cd = 'ODSAY-P2'"))
        }

        @Test
        fun `a route number TAGO does not have is reported`() {
            dispatcher.responses["getRouteNoList"] = { Fixtures.json("tago/getRouteNoList_empty.json") }
            val routeId = createRoute()

            link(routeId)
                .andExpect(jsonPath("$.legs[0].status").value("ROUTE_NOT_FOUND"))
                .andExpect(jsonPath("$.legs[0].message").value("화성시에 4108번 노선이 없습니다"))
        }

        @Test
        fun `stops that are not on the TAGO route are reported and nothing is saved`() {
            // 같은 번호지만 전혀 다른 곳(대전)의 좌표
            val routeId =
                createRoute(board = Triple("어딘가", 36.3283, 127.4344), alight = Triple("저기", 36.3301, 127.4334))

            link(routeId).andExpect(jsonPath("$.legs[0].status").value("STOPS_NOT_MATCHED"))

            assertEquals(0, count("transit_lines WHERE stdg_cd = '31240'"))
        }

        @Test
        fun `a TAGO key error is a 502 with the TAGO result code and leaves the leg alone`() {
            dispatcher.responses["getRouteNoList"] = { Fixtures.json("tago/service_key_not_registered.json") }
            val routeId = createRoute()

            link(routeId)
                .andExpect(status().isBadGateway)
                .andExpect(jsonPath("$.tagoResultCode").value("30"))

            assertEquals(1, count("transit_lines WHERE stdg_cd = 'ODSAY-P2'"))
        }

        @Test
        fun `a leg edited while TAGO was being searched is left alone and reported as 409`() {
            val routeId = createRoute()
            val edited =
                jdbcTemplate.queryForObject(
                    """
                    INSERT INTO transit_stops (mode, stdg_cd, external_id, name, lat, lng)
                    VALUES ('BUS', 'ODSAY-P2', 'P2-EDITED', '고친 하차 정류장', 37.2, 127.07) RETURNING id
                    """.trimIndent(),
                    Long::class.java,
                )!!
            duringStopLookup {
                jdbcTemplate.update(
                    "UPDATE route_legs SET alight_stop_id = ? WHERE commute_route_id = ? AND leg_type = 'TRANSIT'",
                    edited,
                    routeId,
                )
            }

            link(routeId)
                .andExpect(status().isConflict)
                .andExpect(jsonPath("$.detail").value(containsString("4108번 구간이 바뀌었거나 지워져")))

            assertEquals(
                1,
                count(
                    "route_legs r JOIN transit_lines l ON l.id = r.transit_line_id " +
                        "WHERE l.stdg_cd = 'ODSAY-P2' AND r.alight_stop_id = $edited",
                ),
            )
            assertEquals(0, count("transit_lines WHERE stdg_cd = '31240'"))
        }

        @Test
        fun `a leg deleted while TAGO was being searched is reported as 409`() {
            val routeId = createRoute()
            duringStopLookup {
                jdbcTemplate.update(
                    "DELETE FROM route_legs WHERE commute_route_id = ? AND leg_type = 'TRANSIT'",
                    routeId,
                )
            }

            link(routeId).andExpect(status().isConflict)

            assertEquals(0, count("transit_lines WHERE stdg_cd = '31240'"))
        }

        @Test
        fun `an unknown route is 404`() {
            link(999_999).andExpect(status().isNotFound)
        }

        // ---- helpers ----

        private fun MockHttpServletRequestBuilder.authed(): MockHttpServletRequestBuilder =
            header(ApiTokenFilter.HEADER, properties.apiToken)

        private fun ResultActions.json(): JsonNode =
            objectMapper.readTree(andReturn().response.getContentAsString(StandardCharsets.UTF_8))

        private fun link(routeId: Long): ResultActions =
            mockMvc.perform(post("/api/v1/commute-routes/$routeId/realtime-link").authed())

        /** 마지막 외부 호출(경유 정류장)에 답하기 직전에 다른 요청이 구간을 고친 상황을 만든다. */
        private fun duringStopLookup(edit: () -> Unit) {
            dispatcher.responses["getRouteAcctoThrghSttnList"] = {
                edit()
                Fixtures.json("tago/getRouteAcctoThrghSttnList_ok.json")
            }
        }

        private fun count(fromWhere: String): Int =
            jdbcTemplate.queryForObject("SELECT count(*) FROM $fromWhere", Int::class.java)!!

        /** 화성 4108 한 구간짜리 플래너 경로. 좌표는 TAGO 실 정류장에서 20~30m 비켜 둔다(ODsay와 TAGO의 어긋남). */
        private fun createRoute(
            lineName: String = "4108",
            board: Triple<String, Double, Double> = Triple("나루마을.월드반도", 37.19100, 127.07670),
            alight: Triple<String, Double, Double> = Triple("예당마을.롯데캐슬", 37.21080, 127.07220),
        ): Long {
            fun stopDraft(
                s: Triple<String, Double, Double>,
                id: String,
            ) = mapOf(
                "name" to s.first,
                "lat" to s.second,
                "lng" to s.third,
                "stdgCd" to "ODSAY-P2",
                "externalId" to id,
            )
            val legs =
                listOf(
                    mapOf(
                        "legType" to "WALK",
                        "startLat" to 37.1905,
                        "startLng" to 127.0770,
                        "endLat" to board.second,
                        "endLng" to board.third,
                        "plannedDistanceM" to 80.0,
                    ),
                    mapOf(
                        "legType" to "TRANSIT",
                        "mode" to "BUS",
                        "plannedTravelSec" to 900,
                        "line" to mapOf("name" to lineName, "stdgCd" to "ODSAY-P2", "externalId" to "233000270"),
                        // 지역 ID를 일부러 비운다 — 좌표만으로 찾는지 본다(ID 일치는 단위 테스트에서)
                        "boardStop" to stopDraft(board, "P2-BOARD"),
                        "alightStop" to stopDraft(alight, "P2-ALIGHT"),
                    ),
                    mapOf(
                        "legType" to "WALK",
                        "startLat" to alight.second,
                        "startLng" to alight.third,
                        "endLat" to 37.2110,
                        "endLng" to 127.0730,
                        "plannedDistanceM" to 120.0,
                    ),
                )
            val body =
                mapOf(
                    "name" to "동탄 4108",
                    "direction" to "TO_WORK",
                    "origin" to mapOf("lat" to 37.1905, "lng" to 127.0770),
                    "destination" to mapOf("lat" to 37.2110, "lng" to 127.0730),
                    "candidate" to mapOf("legs" to legs),
                )
            return mockMvc
                .perform(
                    post("/api/v1/route-planner/routes")
                        .authed()
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)),
                ).andExpect(status().isCreated)
                .json()["route"]["id"]
                .asLong()
        }

        /** 카카오는 경로로, TAGO는 오퍼레이션 이름(마지막 경로 조각)으로 응답을 고른다. */
        class LinkDispatcher : Dispatcher() {
            val responses = ConcurrentHashMap<String, () -> MockResponse>()
            val requests = CopyOnWriteArrayList<RecordedRequest>()

            fun reset() {
                requests.clear()
                responses.clear()
                responses[REGION] = { Fixtures.json("kakao/coord2regioncode_dongtan_station.json") }
                responses["getCtyCodeList"] = { Fixtures.json("tago/getCtyCodeList_ok.json") }
                responses["getRouteNoList"] = { Fixtures.json("tago/getRouteNoList_ok.json") }
                responses["getRouteAcctoThrghSttnList"] = { Fixtures.json("tago/getRouteAcctoThrghSttnList_ok.json") }
            }

            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val url = request.requestUrl ?: return MockResponse().setResponseCode(404)
                val handler = responses[url.encodedPath] ?: responses[url.pathSegments.last()]
                return handler?.invoke() ?: MockResponse().setResponseCode(404).setBody("not found")
            }
        }

        companion object {
            const val REGION = "/kakao/v2/local/geo/coord2regioncode.json"

            private fun RecordedRequest.op(): String = requestUrl!!.pathSegments.last()

            val dispatcher = LinkDispatcher()
            val server: MockWebServer =
                MockWebServer().apply {
                    dispatcher = this@Companion.dispatcher
                    start()
                }

            @JvmStatic
            @DynamicPropertySource
            fun externalApiProperties(registry: DynamicPropertyRegistry) {
                registry.add("wio.kakao.base-url") { server.url("/kakao").toString().trimEnd('/') }
                registry.add("wio.kakao.rest-api-key") { "test-kakao-key" }
                registry.add("wio.kakao.max-retries") { "0" }
                registry.add("wio.tago.route-info-base-url") {
                    server.url("/tago/BusRouteInfoInqireService").toString().trimEnd('/')
                }
                registry.add("wio.tago.arrival-info-base-url") {
                    server.url("/tago/ArvlInfoInqireService").toString().trimEnd('/')
                }
                registry.add("wio.tago.service-key") { "test+key/=" }
                registry.add("wio.tago.max-retries") { "0" }
            }
        }
    }
