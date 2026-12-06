package com.kangsiwoo.whenioff.external.odsay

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
import kotlin.test.assertTrue

class OdsayClientTest {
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

    private fun client(apiKey: String = "dec+oded/key=") =
        OdsayClient(
            executor =
                ExternalHttpExecutor(
                    restClient = RestClient.create(),
                    metrics = metrics,
                    source = ExternalSource.ODSAY,
                    maxRetries = 2,
                    retryBackoff = Duration.ZERO,
                ),
            objectMapper = jacksonObjectMapper(),
            baseUrl = server.url("/v1/api").toString(),
            apiKey = apiKey,
        )

    private fun search(client: OdsayClient = client()) =
        client.searchPubTransPathT(37.50449, 127.04853, 37.51365, 127.10272)

    private fun outcomes(): Map<CallOutcome, Long> =
        metrics.store
            .snapshot()
            .single { it.source == ExternalSource.ODSAY && it.op == OdsayClient.OP_SEARCH_PATH }
            .today.outcomes

    @Test
    fun `sends lng as X and lat as Y, encodes the key exactly once and parses the result`() {
        server.enqueue(Fixtures.json("odsay/searchPubTransPathT_ok.json"))

        val result = search()

        assertEquals(0, result.searchType)
        assertEquals(4, result.paths.size)
        val request = server.takeRequest()
        assertEquals(
            "/v1/api/searchPubTransPathT?SX=127.04853&SY=37.50449&EX=127.10272&EY=37.51365&apiKey=dec%2Boded%2Fkey%3D",
            request.path,
        )
        assertEquals(mapOf(CallOutcome.SUCCESS to 1L), outcomes())
    }

    @Test
    fun `an already percent-encoded key is sent verbatim`() {
        server.enqueue(Fixtures.json("odsay/searchPubTransPathT_ok.json"))

        search(client("abc%2Bdef%3D"))

        assertTrue(server.takeRequest().path!!.endsWith("&apiKey=abc%2Bdef%3D"))
    }

    @Test
    fun `blank key fails fast without calling ODsay or counting a call`() {
        assertThrows<OdsayNotConfiguredException> { search(client("")) }
        assertEquals(0, server.requestCount)
        assertEquals(0, metrics.todayCount(ExternalSource.ODSAY))
    }

    @Test
    fun `an object error envelope in a 200 is an api error and is not retried`() {
        server.enqueue(Fixtures.json("odsay/error_within_700m.json"))

        val e = assertThrows<OdsayApiException> { search() }

        assertEquals("-98", e.code)
        assertEquals("출, 도착지가 700m이내입니다.", e.msg)
        assertTrue(e.isNoRoute)
        assertEquals(1, server.requestCount)
        assertEquals(mapOf(CallOutcome.API_ERROR to 1L), outcomes())
    }

    @Test
    fun `a numeric error code is read as a string`() {
        server.enqueue(Fixtures.json("odsay/error_no_destination_stop.json"))

        val e = assertThrows<OdsayApiException> { search() }

        assertEquals("4", e.code)
        assertTrue(e.isNoRoute)
    }

    @Test
    fun `an array error envelope (auth failure) keeps its code and message`() {
        server.enqueue(Fixtures.json("odsay/error_auth_failed.json"))

        val e = assertThrows<OdsayApiException> { search() }

        assertEquals("500", e.code)
        assertTrue(e.msg.contains("ApiKeyAuthFailed"))
        assertTrue(!e.isNoRoute)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `5xx is retried up to maxRetries then raises a gateway exception`() {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(503).setBody("Service Unavailable")) }

        val e = assertThrows<OdsayGatewayException> { search() }

        assertEquals(503, e.status)
        assertEquals(3, server.requestCount)
        assertEquals(mapOf(CallOutcome.HTTP_ERROR to 3L), outcomes())
    }

    @Test
    fun `429 then success returns the success`() {
        server.enqueue(MockResponse().setResponseCode(429).setBody("Too Many Requests"))
        server.enqueue(Fixtures.json("odsay/searchPubTransPathT_ok.json"))

        assertEquals(4, search().paths.size)
        assertEquals(2, server.requestCount)
        assertEquals(mapOf(CallOutcome.HTTP_ERROR to 1L, CallOutcome.SUCCESS to 1L), outcomes())
    }

    @Test
    fun `a 200 without result or error is a gateway failure`() {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"foo":1}"""))

        val e = assertThrows<OdsayGatewayException> { search() }

        assertEquals(200, e.status)
        assertEquals(mapOf(CallOutcome.API_ERROR to 1L), outcomes())
    }

    @Test
    fun `a plain text 4xx is a gateway failure without retry`() {
        server.enqueue(MockResponse().setResponseCode(403).setBody("Forbidden"))

        val e = assertThrows<OdsayGatewayException> { search() }

        assertEquals(403, e.status)
        assertEquals(1, server.requestCount)
        assertEquals(mapOf(CallOutcome.HTTP_ERROR to 1L), outcomes())
    }
}
