package com.kangsiwoo.whenioff.external.kakao

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.kangsiwoo.whenioff.external.http.ExternalHttpExecutor
import com.kangsiwoo.whenioff.external.metrics.CallOutcome
import com.kangsiwoo.whenioff.external.metrics.ExternalCallMetrics
import com.kangsiwoo.whenioff.external.metrics.ExternalSource
import com.kangsiwoo.whenioff.support.Fixtures
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.web.client.RestClient
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNull

class KakaoLocalClientTest {
    private lateinit var server: MockWebServer
    private lateinit var metrics: ExternalCallMetrics

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        metrics = Fixtures.metrics()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    private fun client(key: String = "test-rest-key") =
        KakaoLocalClient(
            executor =
                ExternalHttpExecutor(
                    restClient = RestClient.create(),
                    metrics = metrics,
                    source = ExternalSource.KAKAO,
                    maxRetries = 1,
                    retryBackoff = Duration.ZERO,
                ),
            objectMapper = jacksonObjectMapper(),
            baseUrl = server.url("/").toString(),
            restApiKey = key,
        )

    private fun outcomes(op: String): Map<CallOutcome, Long> =
        metrics.store
            .snapshot()
            .single { it.source == ExternalSource.KAKAO && it.op == op }
            .today.outcomes

    private fun error(
        status: Int,
        fixture: String,
    ) = MockResponse()
        .setResponseCode(status)
        .setHeader("Content-Type", "application/json")
        .setBody(Fixtures.read(fixture))

    @Test
    fun `address search sends the key only as a KakaoAK header and encodes the query`() {
        server.enqueue(Fixtures.json("kakao/address_ok.json"))

        val results = client().searchAddress("전북 삼성동 100")

        val request = server.takeRequest()
        assertEquals("KakaoAK test-rest-key", request.getHeader("Authorization"))
        assertEquals(
            "/v2/local/search/address.json?query=%EC%A0%84%EB%B6%81%20%EC%82%BC%EC%84%B1%EB%8F%99%20100&size=10",
            request.path,
        )
        val a = results.single()
        assertEquals("전북 익산시 부송동 100", a.addressName)
        assertEquals("REGION_ADDR", a.addressType)
        assertEquals(35.97664845766847, a.lat)
        assertEquals(126.99597295767953, a.lng)
        assertEquals("전북 익산시 부송동 100", a.jibunAddress)
        assertEquals("전북 익산시 망산길 11-17", a.roadAddress)
        // 빈 문자열 건물 이름은 없음으로 본다
        assertNull(a.buildingName)
        assertEquals(mapOf(CallOutcome.SUCCESS to 1L), outcomes(KakaoLocalClient.OP_ADDRESS))
    }

    @Test
    fun `keyword search parses places`() {
        server.enqueue(Fixtures.json("kakao/keyword_ok.json"))

        val place = client().searchKeyword("카카오프렌즈").single()

        assertEquals("/v2/local/search/keyword.json", server.takeRequest().requestUrl!!.encodedPath)
        assertEquals("카카오프렌즈 코엑스점", place.placeName)
        assertEquals("26338954", place.id)
        assertEquals("서울 강남구 영동대로 513", place.roadAddressName)
        assertEquals(37.51207412593136, place.lat)
        assertEquals(127.05902969025047, place.lng)
    }

    @Test
    fun `documents without readable coordinates are dropped`() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"meta":{"total_count":2},"documents":[
                       {"place_name":"좌표 없음","x":"","y":"37.5"},
                       {"place_name":"정상","x":"127.0","y":"37.5"}]}""",
                ),
        )

        assertEquals(listOf("정상"), client().searchKeyword("q").map { it.placeName })
    }

    @Test
    fun `empty address results come back as an empty list`() {
        server.enqueue(Fixtures.json("kakao/address_empty.json"))

        assertEquals(emptyList(), client().searchAddress("동탄역"))
    }

    @Test
    fun `blank key fails fast without calling Kakao`() {
        assertThrows<KakaoNotConfiguredException> { client("  ").searchAddress("동탄역") }
        assertEquals(0, server.requestCount)
        assertEquals(0, metrics.todayCount(ExternalSource.KAKAO))
    }

    @Test
    fun `quota exceeded (code envelope on 400) is an api error and is not retried`() {
        server.enqueue(error(400, "kakao/error_limit_exceeded.json"))

        val e = assertThrows<KakaoApiException> { client().searchAddress("동탄역") }

        assertEquals(400, e.status)
        assertEquals("-10", e.code)
        assertEquals("API limit has been exceeded.", e.msg)
        assertEquals(1, server.requestCount)
        assertEquals(mapOf(CallOutcome.API_ERROR to 1L), outcomes(KakaoLocalClient.OP_ADDRESS))
    }

    @Test
    fun `errorType envelope is read too`() {
        server.enqueue(error(403, "kakao/error_not_authorized.json"))

        val e = assertThrows<KakaoApiException> { client().searchKeyword("동탄역") }

        assertEquals("NotAuthorizedError", e.code)
        assertEquals(403, e.status)
    }

    @Test
    fun `a non-json 4xx is a gateway failure`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized"))

        val e = assertThrows<KakaoGatewayException> { client().searchAddress("동탄역") }

        assertEquals(401, e.status)
        assertEquals(mapOf(CallOutcome.HTTP_ERROR to 1L), outcomes(KakaoLocalClient.OP_ADDRESS))
    }

    @Test
    fun `5xx is retried and a following success is returned`() {
        server.enqueue(MockResponse().setResponseCode(502).setBody("Bad Gateway"))
        server.enqueue(Fixtures.json("kakao/keyword_ok.json"))

        assertEquals(1, client().searchKeyword("카카오프렌즈").size)
        assertEquals(2, server.requestCount)
        assertEquals(
            mapOf(CallOutcome.HTTP_ERROR to 1L, CallOutcome.SUCCESS to 1L),
            outcomes(KakaoLocalClient.OP_KEYWORD),
        )
    }

    @Test
    fun `5xx beyond max retries raises a gateway exception`() {
        repeat(2) { server.enqueue(MockResponse().setResponseCode(500).setBody("oops")) }

        val e = assertThrows<KakaoGatewayException> { client().searchKeyword("q") }

        assertEquals(500, e.status)
        assertEquals(2, server.requestCount)
    }
}
