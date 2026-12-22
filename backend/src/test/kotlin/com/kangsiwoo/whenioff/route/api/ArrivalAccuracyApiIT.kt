package com.kangsiwoo.whenioff.route.api

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.kangsiwoo.whenioff.common.auth.ApiTokenFilter
import com.kangsiwoo.whenioff.common.auth.DefaultUser
import com.kangsiwoo.whenioff.common.config.WioProperties
import com.kangsiwoo.whenioff.route.application.LegArrivalAccuracyService
import com.kangsiwoo.whenioff.route.domain.RouteLegRepository
import com.kangsiwoo.whenioff.transit.application.LegDirectionResolver
import com.kangsiwoo.whenioff.transit.domain.TransitArrivalPollRepository
import com.kangsiwoo.whenioff.transit.domain.TransitInferredArrivalRepository
import com.kangsiwoo.whenioff.transit.domain.TransitLeadTimeCalibrationRepository
import jakarta.persistence.EntityManagerFactory
import org.hibernate.SessionFactory
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `GET /route-legs/{id}/arrival-accuracy` (#118). 조회 기록은 폴러가, 추정 도착과 남은 시간별 보정은 analytics가 쓰는
 * 테이블이라 SQL로 직접 넣는다. 노선·정류장은 지어낸 것이다.
 */
@SpringBootTest(properties = ["spring.jpa.properties.hibernate.generate_statistics=true"])
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ArrivalAccuracyApiIT {
    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var objectMapper: ObjectMapper

    @Autowired lateinit var jdbcTemplate: JdbcTemplate

    @Autowired lateinit var properties: WioProperties

    @Autowired lateinit var entityManagerFactory: EntityManagerFactory

    @Autowired lateinit var routeLegRepository: RouteLegRepository

    @Autowired lateinit var pollRepository: TransitArrivalPollRepository

    @Autowired lateinit var inferredArrivalRepository: TransitInferredArrivalRepository

    @Autowired lateinit var leadTimeRepository: TransitLeadTimeCalibrationRepository

    @Autowired lateinit var directionResolver: LegDirectionResolver

    /** DB가 마이크로초까지만 담으므로 초로 자른 시각을 기준으로 넣고 비교한다. */
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)

    @BeforeEach
    fun cleanUp() {
        jdbcTemplate.execute("TRUNCATE commute_routes, transit_lines, transit_stops CASCADE")
        jdbcTemplate.update("DELETE FROM users WHERE id <> ?", DefaultUser.ID)
    }

    @Test
    fun `realtime leg without any data gives empty lists and no last poll`() {
        val f = seedRoute()

        val body = getAccuracy(f.transitLegId).andExpect { status { isOk() } }.json()

        assertEquals(f.transitLegId, body["routeLegId"].asLong())
        assertTrue(body["realtime"].asBoolean())
        assertFalse(body.has("lastPolledAt"))
        assertFalse(body.has("lastPollVehicleCount"))
        assertEquals(0, body["pollsLast24h"].asInt())
        assertEquals(0, body["recentArrivals"].size())
        assertEquals(0, body["leadTimeRows"].size())
        assertTrue(Duration.between(now, Instant.parse(body["generatedAt"].asText())).abs() < Duration.ofMinutes(5))
    }

    @Test
    fun `returns the last poll, the 24h poll count, recent arrivals and lead time rows in order`() {
        val f = seedRoute()
        insertPoll(f.lineId, f.boardId, now.minus(Duration.ofHours(25)), 9) // 24시간 밖
        insertPoll(f.lineId, f.boardId, now.minus(Duration.ofHours(23)), 3)
        insertPoll(f.lineId, f.boardId, now.minus(Duration.ofMinutes(2)), 0) // 차가 0대여도 조회는 살아 있다
        insertPoll(f.lineId, f.boardId, now.minus(Duration.ofMinutes(3)), 2)
        val old = now.minus(Duration.ofHours(30))
        val recent = now.minus(Duration.ofMinutes(20))
        insertArrival(f.lineId, f.boardId, old)
        insertArrival(f.lineId, f.boardId, recent)
        insertLeadTime(f.lineId, f.boardId, 600, 900, bias = 75, stddev = 130, n = 12)
        insertLeadTime(f.lineId, f.boardId, 0, 120, bias = -5, stddev = 20, n = 3)

        val body = getAccuracy(f.transitLegId).andExpect { status { isOk() } }.json()

        assertEquals(now.minus(Duration.ofMinutes(2)), Instant.parse(body["lastPolledAt"].asText()))
        assertEquals(0, body["lastPollVehicleCount"].asInt())
        assertEquals(3, body["pollsLast24h"].asInt())

        val arrivals = body["recentArrivals"]
        assertEquals(listOf(recent, old), arrivals.map { Instant.parse(it["arrivedAt"].asText()) })
        assertEquals(recent.minusSeconds(30), Instant.parse(arrivals[0]["lastSeenAt"].asText()))
        assertEquals(recent.plusSeconds(30), Instant.parse(arrivals[0]["goneAt"].asText()))

        val rows = body["leadTimeRows"]
        assertEquals(listOf(0 to 120, 600 to 900), rows.map { it["leadStartSec"].asInt() to it["leadEndSec"].asInt() })
        assertEquals(-5, rows[0]["biasSec"].asInt())
        assertEquals(75, rows[1]["biasSec"].asInt())
        assertEquals(130, rows[1]["stddevSec"].asInt())
        assertEquals(12, rows[1]["sampleCount"].asInt())
        assertTrue(rows[1]["updatedAt"].asText().endsWith("Z"))
    }

    @Test
    fun `recent arrivals are capped at 20 and the query count does not grow with rows`() {
        val f = seedRoute()
        // 25대. 마지막 두 대는 같은 조회에서 함께 사라졌다(seq 1, 2).
        val newest = now.minus(Duration.ofMinutes(10))
        for (i in 0 until 24) insertArrival(f.lineId, f.boardId, newest.minus(Duration.ofMinutes(15L * i)))
        insertArrival(f.lineId, f.boardId, newest, seq = 2)
        for (i in 0 until 6) insertLeadTime(f.lineId, f.boardId, i * 300, (i + 1) * 300, bias = i, stddev = 60, n = 7)
        val statistics = entityManagerFactory.unwrap(SessionFactory::class.java).statistics
        statistics.clear()

        val body = getAccuracy(f.transitLegId).andExpect { status { isOk() } }.json()

        assertEquals(
            6,
            statistics.prepareStatementCount,
            "leg, last poll, poll count, line stops, arrivals, lead time rows",
        )
        val arrivals = body["recentArrivals"].map { Instant.parse(it["arrivedAt"].asText()) }
        assertEquals(20, arrivals.size)
        assertEquals(arrivals.sortedDescending(), arrivals)
        assertEquals(listOf(newest, newest), arrivals.take(2))
        assertEquals(6, body["leadTimeRows"].size())
    }

    @Test
    fun `rows of other lines and stops are not mixed in`() {
        val f = seedRoute()
        val other = seedRoute(lineName = "가상 200", boardName = "가상 정류장 C", alightName = "가상 정류장 D")
        // 같은 노선의 다른 정류장(하차), 다른 노선의 같은 정류장.
        for ((line, stop) in listOf(f.lineId to f.alightId, other.lineId to f.boardId)) {
            insertPoll(line, stop, now.minus(Duration.ofMinutes(1)), 4)
            insertArrival(line, stop, now.minus(Duration.ofMinutes(5)))
            insertLeadTime(line, stop, 0, 120, bias = 99, stddev = 99, n = 9)
        }

        val body = getAccuracy(f.transitLegId).andExpect { status { isOk() } }.json()

        assertFalse(body.has("lastPolledAt"))
        assertEquals(0, body["pollsLast24h"].asInt())
        assertEquals(0, body["recentArrivals"].size())
        assertEquals(0, body["leadTimeRows"].size())
    }

    @Test
    fun `leg the poller cannot query is not realtime`() {
        val noApi = seedRoute(hasRealtimeApi = false)
        val noExternalId = seedRoute(lineName = "가상 300", lineExternalId = null)
        val gtx = seedRoute(lineName = "가상 급행", mode = "GTX")
        // 길 건너편처럼 그 노선이 서지 않는 정류장. 폴러가 방향을 못 찾아 조회하지 않는다.
        val offLine = seedRoute(lineName = "가상 400", boardOnLine = false)

        for (legId in listOf(noApi, noExternalId, gtx, offLine).map { it.transitLegId }) {
            val body = getAccuracy(legId).andExpect { status { isOk() } }.json()
            assertFalse(body["realtime"].asBoolean())
        }
    }

    @Test
    fun `polling is idle only when it is on and outside its windows`() {
        val f = seedRoute()
        // test 프로필은 폴링이 꺼져 있다. 꺼진 폴링은 쉬는 것이 아니다.
        assertFalse(getAccuracy(f.transitLegId).json()["pollingIdle"].asBoolean())

        // 폴링을 켜고 앱을 띄우면 스케줄러가 돌아 버리므로 서비스만 따로 만든다.
        fun idleAt(
            kst: String,
            enabled: Boolean = true,
        ): Boolean {
            val polling = WioProperties.Polling(enabled = enabled, windows = listOf("06:30-09:30"))
            return LegArrivalAccuracyService(
                routeLegRepository,
                pollRepository,
                inferredArrivalRepository,
                leadTimeRepository,
                directionResolver,
                properties.copy(polling = polling),
                Clock.fixed(Instant.parse("2026-09-21T$kst+09:00"), ZoneOffset.UTC),
            ).accuracy(f.transitLegId).pollingIdle
        }

        assertTrue(idleAt("12:00:00"))
        assertFalse(idleAt("08:00:00"))
        assertTrue(idleAt("06:31:00")) // 첫 조회가 아직일 수 있다
        assertFalse(idleAt("12:00:00", enabled = false))
    }

    @Test
    fun `WALK leg gives 400`() {
        val f = seedRoute()
        getAccuracy(f.walkLegId)
            .andExpect { status { isBadRequest() } }
            .andExpect { content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) } }
            .andExpect { jsonPath("$.detail") { value("arrival accuracy is only available for a TRANSIT leg") } }
    }

    @Test
    fun `unknown leg and another user's leg give the same 404`() {
        getAccuracy(999_999)
            .andExpect { status { isNotFound() } }
            .andExpect { content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) } }
            .andExpect { jsonPath("$.detail") { value("route leg 999999 not found") } }

        val others = seedRoute(userId = insertUser())
        insertPoll(others.lineId, others.boardId, now, 1)
        for (legId in listOf(others.transitLegId, others.walkLegId)) {
            getAccuracy(legId)
                .andExpect { status { isNotFound() } }
                .andExpect { jsonPath("$.detail") { value("route leg $legId not found") } }
        }
    }

    @Test
    fun `requires the api token`() {
        val f = seedRoute()
        mockMvc.get("/api/v1/route-legs/${f.transitLegId}/arrival-accuracy").andExpect { status { isUnauthorized() } }
    }

    // --- fixtures ---

    private data class Seeded(
        val lineId: Long,
        val boardId: Long,
        val alightId: Long,
        val walkLegId: Long,
        val transitLegId: Long,
    )

    /** WALK(1) → TRANSIT(2). 기본은 폴러가 조회할 수 있는 버스다. */
    private fun seedRoute(
        lineName: String = "가상 100",
        boardName: String = "가상 정류장 A",
        alightName: String = "가상 정류장 B",
        mode: String = "BUS",
        hasRealtimeApi: Boolean = true,
        lineExternalId: String? = "TEST-$lineName",
        userId: Long = DefaultUser.ID,
        boardOnLine: Boolean = true,
    ): Seeded {
        val lineId =
            insert(
                """
                INSERT INTO transit_lines (mode, name, stdg_cd, external_id, has_realtime_api)
                VALUES (?::transit_mode, ?, '00000', ?, ?) RETURNING id
                """,
                mode,
                lineName,
                // 노선의 (stdg_cd, external_id)는 유일하다. 한 테스트에서 기본 노선을 두 번 만들 수 있게 순번을 붙인다.
                lineExternalId?.let { "$it-${sequence++}" },
                hasRealtimeApi,
            )
        val boardId = insertStop(mode, boardName)
        val alightId = insertStop(mode, alightName)
        if (boardOnLine) insertLineStop(lineId, boardId, 1)
        insertLineStop(lineId, alightId, 2)
        val routeId =
            insert(
                """
                INSERT INTO commute_routes (user_id, name, direction, origin_lat, origin_lng, destination_lat,
                                            destination_lng)
                VALUES (?, ?, 'TO_WORK', 37.0, 127.0, 37.1, 127.1) RETURNING id
                """,
                userId,
                "$boardName → $alightName",
            )
        val walkLegId =
            insert(
                """
                INSERT INTO route_legs (commute_route_id, seq_order, leg_type, start_lat, start_lng, end_lat, end_lng,
                                        planned_distance_m)
                VALUES (?, 1, 'WALK', 37.0, 127.0, 37.0, 127.01, 400) RETURNING id
                """,
                routeId,
            )
        val transitLegId =
            insert(
                """
                INSERT INTO route_legs (commute_route_id, seq_order, leg_type, transit_line_id, board_stop_id,
                                        alight_stop_id, planned_travel_sec)
                VALUES (?, 2, 'TRANSIT', ?, ?, ?, 1200) RETURNING id
                """,
                routeId,
                lineId,
                boardId,
                alightId,
            )
        return Seeded(lineId, boardId, alightId, walkLegId, transitLegId)
    }

    private var sequence = 0

    private fun insert(
        sql: String,
        vararg args: Any?,
    ): Long = jdbcTemplate.queryForObject(sql.trimIndent(), Long::class.java, *args)!!

    private fun insertUser(): Long =
        insert("INSERT INTO users (email, display_name) VALUES ('other@when-i-off.local', 'other') RETURNING id")

    private fun insertStop(
        mode: String,
        name: String,
    ): Long =
        insert(
            """
            INSERT INTO transit_stops (mode, name, lat, lng, stdg_cd, external_id)
            VALUES (?::transit_mode, ?, 37.0, 127.0, '00000', ?) RETURNING id
            """,
            mode,
            name,
            "TEST-STOP-${sequence++}",
        )

    private fun insertLineStop(
        lineId: Long,
        stopId: Long,
        seqNo: Int,
    ) {
        jdbcTemplate.update(
            "INSERT INTO transit_line_stops (transit_line_id, stop_id, direction_code, seq_no) VALUES (?, ?, '0', ?)",
            lineId,
            stopId,
            seqNo,
        )
    }

    private fun insertPoll(
        lineId: Long,
        stopId: Long,
        polledAt: Instant,
        vehicleCount: Int,
    ) {
        jdbcTemplate.update(
            """
            INSERT INTO transit_arrival_polls (transit_line_id, stop_id, polled_at, source, vehicle_count)
            VALUES (?, ?, ?, 'TAGO_ARVL', ?)
            """.trimIndent(),
            lineId,
            stopId,
            polledAt.atOffset(ZoneOffset.UTC),
            vehicleCount,
        )
    }

    /** 1분 간격 폴링에서 사라진 차: 마지막으로 보인 조회와 안 보인 조회가 도착 시각 앞뒤 30초다. */
    private fun insertArrival(
        lineId: Long,
        stopId: Long,
        arrivedAt: Instant,
        seq: Int = 1,
    ) {
        jdbcTemplate.update(
            """
            INSERT INTO transit_inferred_arrivals (transit_line_id, stop_id, arrived_at, first_seen_at, last_seen_at,
                                                   gone_at, seq, observation_count)
            VALUES (?, ?, ?, ?, ?, ?, ?, 10)
            """.trimIndent(),
            lineId,
            stopId,
            arrivedAt.atOffset(ZoneOffset.UTC),
            arrivedAt.minus(Duration.ofMinutes(10)).atOffset(ZoneOffset.UTC),
            arrivedAt.minusSeconds(30).atOffset(ZoneOffset.UTC),
            arrivedAt.plusSeconds(30).atOffset(ZoneOffset.UTC),
            seq,
        )
    }

    private fun insertLeadTime(
        lineId: Long,
        stopId: Long,
        start: Int,
        end: Int,
        bias: Int,
        stddev: Int,
        n: Int,
    ) {
        jdbcTemplate.update(
            """
            INSERT INTO transit_lead_time_calibration (transit_line_id, stop_id, lead_start_sec, lead_end_sec, bias_sec,
                                                       stddev_sec, sample_count)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            lineId,
            stopId,
            start,
            end,
            bias,
            stddev,
            n,
        )
    }

    private fun getAccuracy(legId: Long): ResultActionsDsl =
        mockMvc.get("/api/v1/route-legs/$legId/arrival-accuracy") {
            header(ApiTokenFilter.HEADER, properties.apiToken)
        }

    private fun ResultActionsDsl.json(): JsonNode = objectMapper.readTree(andReturn().response.contentAsString)
}
