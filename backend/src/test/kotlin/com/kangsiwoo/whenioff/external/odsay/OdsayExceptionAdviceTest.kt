package com.kangsiwoo.whenioff.external.odsay

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OdsayExceptionAdviceTest {
    private val advice = OdsayExceptionAdvice()

    @Test
    fun `missing key maps to 503 and names the env var`() {
        val problem = advice.handleNotConfigured(OdsayNotConfiguredException())

        assertEquals(503, problem.status)
        assertEquals("ODSAY_API_KEY", problem.properties?.get("missingKey"))
        assertEquals(OdsayExceptionAdvice.NOT_CONFIGURED_DETAIL, problem.detail)
    }

    @Test
    fun `no-route codes map to 422 with a user-facing detail`() {
        val problem = advice.handleApi(OdsayApiException("-98", "출, 도착지가 700m이내입니다."))

        assertEquals(422, problem.status)
        assertEquals("-98", problem.properties?.get("odsayErrorCode"))
        assertTrue(problem.detail!!.contains("700m"))
    }

    @Test
    fun `every no-route code has a detail and nothing else does`() {
        assertEquals(OdsayApiException.NO_ROUTE_CODES, OdsayExceptionAdvice.NO_ROUTE_DETAIL.keys)
    }

    @Test
    fun `auth failure maps to 502 with the key and IP hint`() {
        val problem =
            advice.handleApi(OdsayApiException("500", "[ApiKeyAuthFailed] ApiKey authentication failed."))

        assertEquals(502, problem.status)
        assertEquals("500", problem.properties?.get("odsayErrorCode"))
        assertTrue(problem.detail!!.contains("IP"))
    }

    @Test
    fun `other api errors and gateway failures map to 502`() {
        val param = advice.handleApi(OdsayApiException("-8", "필수 입력값 형식 및 범위 오류"))
        assertEquals(502, param.status)
        assertTrue(!param.detail!!.contains("IP"))

        val gateway = advice.handleGateway(OdsayGatewayException(503, "Service Unavailable"))
        assertEquals(502, gateway.status)
        assertEquals("HTTP503", gateway.properties?.get("odsayErrorCode"))
    }
}
