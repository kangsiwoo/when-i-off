package com.kangsiwoo.whenioff.planner.api

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.kangsiwoo.whenioff.common.auth.ApiTokenFilter
import com.kangsiwoo.whenioff.common.config.WioProperties
import com.kangsiwoo.whenioff.planner.application.OdsayResultCache
import com.kangsiwoo.whenioff.polling.PollingCycleService
import com.kangsiwoo.whenioff.support.Fixtures
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 주소 검색·경로 후보·후보로 경로 만들기 (#105). 카카오·ODsay는 MockWebServer fixture로 대신한다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RoutePlannerApiIT
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val objectMapper: ObjectMapper,
        private val jdbcTemplate: JdbcTemplate,
        private val properties: WioProperties,
        private val pollingCycleService: PollingCycleService,
        private val odsayCache: OdsayResultCache,
    ) {
        @BeforeEach
        fun cleanUp() {
            jdbcTemplate.execute("TRUNCATE commute_routes, transit_lines, transit_stops, traffic_signals CASCADE")
            dispatcher.reset()
            // 테스트마다 같은 좌표에 다른 fixture를 쓰므로 캐시를 비운다
            odsayCache.clear()
        }

        // ---- 주소 검색 ----

        @Test
        fun `places returns address results and does not fall back when there are any`() {
            dispatcher.responses[ADDRESS] = { Fixtures.json("kakao/address_ok.json") }

            mockMvc
                .perform(get("/api/v1/places").param("query", "전북 삼성동 100").authed())
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].kind").value("ADDRESS"))
                .andExpect(jsonPath("$[0].name").value("전북 익산시 망산길 11-17"))
                .andExpect(jsonPath("$[0].address").value("전북 익산시 부송동 100"))
                .andExpect(jsonPath("$[0].lat").value(35.97664845766847))
                .andExpect(jsonPath("$[0].lng").value(126.99597295767953))

            assertEquals(listOf(ADDRESS), dispatcher.paths())
            assertEquals("KakaoAK $KAKAO_KEY", dispatcher.requests.single().getHeader("Authorization"))
        }

        @Test
        fun `places falls back to keyword search when the address search is empty`() {
            dispatcher.responses[ADDRESS] = { Fixtures.json("kakao/address_empty.json") }
            dispatcher.responses[KEYWORD] = { Fixtures.json("kakao/keyword_ok.json") }

            mockMvc
                .perform(get("/api/v1/places").param("query", "카카오프렌즈").authed())
                .andExpect(status().isOk)
                .andExpect(jsonPath("$[0].kind").value("PLACE"))
                .andExpect(jsonPath("$[0].name").value("카카오프렌즈 코엑스점"))
                .andExpect(jsonPath("$[0].roadAddress").value("서울 강남구 영동대로 513"))
                .andExpect(jsonPath("$[0].category").value("가정,생활 > 문구,사무용품 > 디자인문구 > 카카오프렌즈"))

            assertEquals(listOf(ADDRESS, KEYWORD), dispatcher.paths())
        }

        @Test
        fun `a blank query is 400 without calling Kakao`() {
            mockMvc
                .perform(get("/api/v1/places").param("query", "   ").authed())
                .andExpect(status().isBadRequest)

            assertEquals(emptyList(), dispatcher.paths())
        }

        @Test
        fun `Kakao quota errors are 502 with the Kakao code`() {
            dispatcher.responses[ADDRESS] = {
                Fixtures.json("kakao/error_limit_exceeded.json").setResponseCode(400)
            }

            mockMvc
                .perform(get("/api/v1/places").param("query", "동탄역").authed())
                .andExpect(status().isBadGateway)
                .andExpect(jsonPath("$.kakaoErrorCode").value("-10"))
        }

        @Test
        fun `places requires the api token`() {
            mockMvc.perform(get("/api/v1/places").param("query", "동탄역")).andExpect(status().isUnauthorized)
        }

        // ---- 경로 후보 ----

        @Test
        fun `candidates converts the ODsay result and sends lng as X`() {
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/searchPubTransPathT_ok.json") }

            candidates()
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.candidates.length()").value(4))
                .andExpect(jsonPath("$.excludedCount").value(0))
                .andExpect(jsonPath("$.candidates[0].summary").value("도보 → 수도권 2호선 → 도보"))
                .andExpect(jsonPath("$.candidates[0].totalTimeSec").value(900))
                .andExpect(jsonPath("$.candidates[1].legs[1].line.stdgCd").value("ODSAY-P4"))
                .andExpect(jsonPath("$.candidates[1].legs[1].line.externalId").value("100100056"))

            val url = dispatcher.requests.single().requestUrl!!
            assertEquals("$ORIGIN_LNG", url.queryParameter("SX"))
            assertEquals("$ORIGIN_LAT", url.queryParameter("SY"))
            assertEquals("$DEST_LNG", url.queryParameter("EX"))
            assertEquals("$DEST_LAT", url.queryParameter("EY"))
            assertEquals(ODSAY_KEY, url.queryParameter("apiKey"))
        }

        @Test
        fun `the same origin and destination is served from the cache without calling ODsay again`() {
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/searchPubTransPathT_ok.json") }

            candidates().andExpect(status().isOk).andExpect(jsonPath("$.candidates.length()").value(4))
            candidates().andExpect(status().isOk).andExpect(jsonPath("$.candidates.length()").value(4))

            assertEquals(1, dispatcher.requests.size)
        }

        @Test
        fun `a failed search is not cached`() {
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/error_auth_failed.json") }
            candidates().andExpect(status().isBadGateway)

            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/searchPubTransPathT_ok.json") }
            candidates().andExpect(status().isOk)

            assertEquals(2, dispatcher.requests.size)
        }

        @Test
        fun `candidates counts excluded paths`() {
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/searchPubTransPathT_gtx_synthetic.json") }

            candidates()
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.candidates.length()").value(3))
                .andExpect(jsonPath("$.excludedCount").value(2))
        }

        @Test
        fun `points within 700m are 422 with a user-facing detail`() {
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/error_within_700m.json") }

            candidates()
                .andExpect(status().isUnprocessableEntity)
                .andExpect(jsonPath("$.odsayErrorCode").value("-98"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("700m")))
        }

        @Test
        fun `an intercity result is 422`() {
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/intercity.json") }

            candidates()
                .andExpect(status().isUnprocessableEntity)
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("도시 간 이동")))
        }

        @Test
        fun `an ODsay auth failure is 502 and hints at the registered IP`() {
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/error_auth_failed.json") }

            candidates()
                .andExpect(status().isBadGateway)
                .andExpect(jsonPath("$.odsayErrorCode").value("500"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("IP")))
        }

        @Test
        fun `out-of-range coordinates are 400 without calling ODsay`() {
            mockMvc
                .perform(
                    get("/api/v1/route-planner/candidates")
                        .param("originLat", "91")
                        .param("originLng", "$ORIGIN_LNG")
                        .param("destinationLat", "$DEST_LAT")
                        .param("destinationLng", "$DEST_LNG")
                        .authed(),
                ).andExpect(status().isBadRequest)

            assertEquals(emptyList(), dispatcher.paths())
        }

        // ---- 후보로 경로 만들기 ----

        @Test
        fun `creating a route from a candidate makes lines, stops and legs in one go`() {
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/searchPubTransPathT_ok.json") }
            val bus341 = candidateJson()["candidates"][1]

            val detail = createRoute("341 출근", bus341).andExpect(status().isCreated).json()

            val route = detail["route"]
            assertEquals("341 출근", route["name"].asText())
            assertEquals(ORIGIN_LAT, route["originLat"].asDouble())
            assertEquals("09:00:00", route["defaultTargetArrivalTime"].asText())
            assertEquals(listOf("WEEKDAY"), route["defaultTargetDayTypes"].map { it.asText() })
            assertTrue(route["isActive"].asBoolean())
            val legs = detail["legs"]
            assertEquals(listOf("WALK", "TRANSIT", "WALK"), legs.map { it["legType"].asText() })
            val ride = legs[1]
            assertEquals("341", ride["transitLine"]["name"].asText())
            assertEquals("ODSAY-P4", ride["transitLine"]["stdgCd"].asText())
            assertEquals("간선", ride["transitLine"]["agency"].asText())
            assertEquals(false, ride["transitLine"]["hasRealtimeApi"].asBoolean())
            assertEquals("123000045", ride["alightStop"]["externalId"].asText())
            assertEquals(19 * 60, ride["plannedTravelSec"].asInt())
            assertEquals(98.0, legs[0]["plannedDistanceM"].asDouble())
            // 후보 생성은 ODsay를 다시 부르지 않는다
            assertEquals(listOf(ODSAY), dispatcher.paths())

            mockMvc
                .perform(get("/api/v1/commute-routes/${route["id"].asLong()}").authed())
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.legs.length()").value(3))
        }

        @Test
        fun `two routes sharing a stop reuse the same stop row`() {
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/searchPubTransPathT_ok.json") }
            val candidates = candidateJson()["candidates"]

            // 341(선릉역 → 잠실역1번.11번출구)과 472 → 9호선 → 3315(… → 잠실역1번.11번출구)는 하차 정류장이 같다
            val first = createRoute("341", candidates[1]).andExpect(status().isCreated).json()
            val second = createRoute("환승", candidates[3]).andExpect(status().isCreated).json()
            // 같은 후보로 한 번 더 만들어도 노선·정류장은 늘지 않는다
            createRoute("341 다시", candidates[1]).andExpect(status().isCreated)

            assertEquals(
                first["legs"][1]["alightStopId"].asLong(),
                second["legs"][5]["alightStopId"].asLong(),
            )
            assertEquals(1, count("transit_stops WHERE stdg_cd = 'ODSAY-P4' AND external_id = '123000045'"))
            // 341: 2개, 환승 경로: 6개 중 1개 겹침
            assertEquals(7, count("transit_stops"))
            assertEquals(4, count("transit_lines"))
            assertEquals(3, count("commute_routes"))
        }

        @Test
        fun `GTX-A legs attach to the seeded line and stations`() {
            val lineId = seedGtxA()
            // 실제 응답 (동탄 → 코엑스, 2026-12-09): GTX-A 동탄→수서 → 수인분당선 수서→선정릉 → 9호선 선정릉→봉은사
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/searchPubTransPathT_dongtan_coex.json") }
            val gtxThenSubway = candidateJson()["candidates"][0]
            assertEquals("X111", gtxThenSubway["legs"][1]["boardStop"]["externalId"].asText())

            val detail = createRoute("GTX 출근", gtxThenSubway).andExpect(status().isCreated).json()

            val gtx = detail["legs"][1]
            assertEquals(lineId, gtx["transitLineId"].asLong())
            assertEquals("GTX-A (수서~동탄)", gtx["transitLine"]["name"].asText()) // 시드 행은 고치지 않는다
            assertEquals(stopId("X111"), gtx["boardStopId"].asLong())
            assertEquals(stopId("X108"), gtx["alightStopId"].asLong())
            assertEquals(1, count("transit_lines WHERE mode = 'GTX'"))
            assertEquals(4, count("transit_stops WHERE mode = 'GTX'"))
            // 수인분당선·9호선 노선 2개, 역 4개가 새로 생긴다
            assertEquals(2, count("transit_lines WHERE stdg_cd = 'ODSAY-SUBWAY'"))
            assertEquals(4, count("transit_stops WHERE stdg_cd = 'ODSAY-SUBWAY'"))
        }

        @Test
        fun `keys outside the planner namespaces are rejected and nothing is written`() {
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/searchPubTransPathT_ok.json") }
            val tampered = candidateJson()["candidates"][1].deepCopy<JsonNode>()
            // TAGO cityCode로 바꿔 보내면 폴링이 TAGO로 보낼 노선이 생길 수 있다 — 막아야 한다
            (tampered["legs"][1]["line"] as ObjectNode).put("stdgCd", "31240")

            createRoute("변조", tampered)
                .andExpect(status().isBadRequest)
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("namespaces")))

            assertEquals(0, count("commute_routes"))
            assertEquals(0, count("transit_lines"))
            assertEquals(0, count("transit_stops"))
        }

        @Test
        fun `a GTX-A stop that is not in the seed is rejected instead of created`() {
            seedGtxA()
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/searchPubTransPathT_gtx_synthetic.json") }
            val tampered = candidateJson()["candidates"][0].deepCopy<JsonNode>()
            (tampered["legs"][1]["boardStop"] as ObjectNode).put("externalId", "X999")

            createRoute("시드 밖 GTX 역", tampered)
                .andExpect(status().isBadRequest)
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("not in the seed")))

            assertEquals(4, count("transit_stops WHERE mode = 'GTX'"))
            assertEquals(0, count("commute_routes"))
        }

        @Test
        fun `a leg order the leg rules reject rolls back the lines and stops created before it`() {
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/searchPubTransPathT_ok.json") }
            val candidate = candidateJson()["candidates"][1]
            val transitFirst = objectMapper.createObjectNode()
            transitFirst.putArray("legs").add(candidate["legs"][1]).add(candidate["legs"][2])

            createRoute("순서 오류", transitFirst)
                .andExpect(status().isBadRequest)
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("WALK")))

            assertEquals(0, count("commute_routes"))
            assertEquals(0, count("transit_lines"))
            assertEquals(0, count("transit_stops"))
        }

        @Test
        fun `a transit leg without a stop is 400`() {
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/searchPubTransPathT_ok.json") }
            val candidate = candidateJson()["candidates"][1].deepCopy<JsonNode>()
            (candidate["legs"][1] as ObjectNode).remove("boardStop")

            createRoute("정류장 없음", candidate)
                .andExpect(status().isBadRequest)
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("boardStop")))
        }

        @Test
        fun `active planner routes never reach TAGO polling`() {
            seedGtxA()
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/searchPubTransPathT_ok.json") }
            val seoul = candidateJson()["candidates"]
            seoul.forEachIndexed { i, c -> createRoute("서울 $i", c).andExpect(status().isCreated) }
            dispatcher.responses[ODSAY] = { Fixtures.json("odsay/searchPubTransPathT_gtx_synthetic.json") }
            candidateJson()["candidates"].forEachIndexed {
                i,
                c,
                ->
                createRoute("GTX $i", c).andExpect(status().isCreated)
            }

            assertEquals(0, count("transit_lines WHERE has_realtime_api"))
            val result = pollingCycleService.runCycle()

            assertEquals(emptySet(), result.busCityCodes)
            assertEquals(0, result.legsPredicted)
            assertEquals(emptySet(), result.failedCodes)
        }

        // ---- helpers ----

        private fun MockHttpServletRequestBuilder.authed(): MockHttpServletRequestBuilder =
            header(ApiTokenFilter.HEADER, properties.apiToken)

        private fun ResultActions.json(): JsonNode =
            objectMapper.readTree(andReturn().response.getContentAsString(StandardCharsets.UTF_8))

        private fun candidates(): ResultActions =
            mockMvc.perform(
                get("/api/v1/route-planner/candidates")
                    .param("originLat", "$ORIGIN_LAT")
                    .param("originLng", "$ORIGIN_LNG")
                    .param("destinationLat", "$DEST_LAT")
                    .param("destinationLng", "$DEST_LNG")
                    .authed(),
            )

        private fun candidateJson(): JsonNode = candidates().andExpect(status().isOk).json()

        private fun createRoute(
            name: String,
            candidate: JsonNode,
        ): ResultActions =
            mockMvc.perform(
                post("/api/v1/route-planner/routes")
                    .authed()
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        objectMapper.writeValueAsString(
                            mapOf(
                                "name" to name,
                                "direction" to "TO_WORK",
                                "origin" to mapOf("lat" to ORIGIN_LAT, "lng" to ORIGIN_LNG),
                                "destination" to mapOf("lat" to DEST_LAT, "lng" to DEST_LNG),
                                "defaultTargetArrivalTime" to "09:00",
                                // 후보 응답을 그대로 돌려보낸다 (index·summary 같은 다른 필드는 무시된다)
                                "candidate" to candidate,
                            ),
                        ),
                    ),
            )

        private fun count(fromWhere: String): Int =
            jdbcTemplate.queryForObject("SELECT count(*) FROM $fromWhere", Int::class.java)!!

        private fun stopId(externalId: String): Long =
            jdbcTemplate.queryForObject(
                "SELECT id FROM transit_stops WHERE mode = 'GTX' AND stdg_cd = 'GTX-A' AND external_id = ?",
                Long::class.java,
                externalId,
            )!!

        /** `db/seed/R__seed_gtx_a.sql`의 노선·역 (테스트 프로필은 시드를 넣지 않는다). */
        private fun seedGtxA(): Long {
            jdbcTemplate.execute(
                """
                INSERT INTO transit_lines (mode, stdg_cd, external_id, name, has_realtime_api)
                VALUES ('GTX', 'GTX-A', 'L09', 'GTX-A (수서~동탄)', false)
                """.trimIndent(),
            )
            jdbcTemplate.execute(
                """
                INSERT INTO transit_stops (mode, stdg_cd, external_id, name, lat, lng) VALUES
                    ('GTX', 'GTX-A', 'X108', '수서', 37.48694, 127.10194),
                    ('GTX', 'GTX-A', 'X109', '성남', 37.39472222, 127.11944444),
                    ('GTX', 'GTX-A', 'X110', '구성', 37.31611111, 127.10777778),
                    ('GTX', 'GTX-A', 'X111', '동탄', 37.201167, 127.095111)
                """.trimIndent(),
            )
            return jdbcTemplate.queryForObject(
                "SELECT id FROM transit_lines WHERE mode = 'GTX' AND stdg_cd = 'GTX-A' AND external_id = 'L09'",
                Long::class.java,
            )!!
        }

        /** 카카오·ODsay 응답을 경로로 골라 주고, 받은 요청을 남긴다. 등록하지 않은 경로는 404. */
        class PlannerDispatcher : Dispatcher() {
            val responses = ConcurrentHashMap<String, () -> MockResponse>()
            val requests = java.util.concurrent.CopyOnWriteArrayList<RecordedRequest>()

            fun reset() {
                responses.clear()
                requests.clear()
            }

            fun paths(): List<String> = requests.map { it.requestUrl!!.encodedPath }

            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = request.requestUrl?.encodedPath ?: return MockResponse().setResponseCode(404)
                return responses[path]?.invoke() ?: MockResponse().setResponseCode(404).setBody("not found")
            }
        }

        companion object {
            const val ADDRESS = "/kakao/v2/local/search/address.json"
            const val KEYWORD = "/kakao/v2/local/search/keyword.json"
            const val ODSAY = "/odsay/v1/api/searchPubTransPathT"
            const val KAKAO_KEY = "test-kakao-key"
            const val ODSAY_KEY = "test+odsay/key="

            // 선릉 근처 → 잠실 근처 (fixture가 선릉→잠실 경로다)
            const val ORIGIN_LAT = 37.50449
            const val ORIGIN_LNG = 127.04853
            const val DEST_LAT = 37.51365
            const val DEST_LNG = 127.10272

            val dispatcher = PlannerDispatcher()
            val server: MockWebServer =
                MockWebServer().apply {
                    dispatcher = this@Companion.dispatcher
                    start()
                }

            @JvmStatic
            @DynamicPropertySource
            fun externalApiProperties(registry: DynamicPropertyRegistry) {
                registry.add("wio.kakao.base-url") { server.url("/kakao").toString().trimEnd('/') }
                registry.add("wio.kakao.rest-api-key") { KAKAO_KEY }
                registry.add("wio.kakao.max-retries") { "0" }
                registry.add("wio.odsay.base-url") { server.url("/odsay/v1/api").toString().trimEnd('/') }
                registry.add("wio.odsay.api-key") { ODSAY_KEY }
                registry.add("wio.odsay.max-retries") { "0" }
            }
        }
    }
